// Copyright (C) 2026 Mercury Li
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License version 3 as
// published by the Free Software Foundation.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.

//! Recent access activity per sandbox item, for one isolated app or for all.
//!
//! Aggregates directly in SQLite per category and item so busy storage traffic
//! never crowds out camera, microphone or service requests, and scopes results
//! to the current sandbox installation.

use std::{
    collections::{BTreeMap, BTreeSet},
    io::Write as _,
    path::Path,
};

use rusqlite::params;
use serde::Serialize;

use crate::{
    appops, binder,
    packages::user_of,
    personal,
    record::Category,
    rules,
    sandbox_item::Item,
    store::{Reader, SandboxEntry, SandboxReader, recorded_rows},
    topic,
};

pub(crate) const CLIPBOARD_WRITES: &[&str] = &[
    "appop:android:write_clipboard",
    "binder:android.content.IClipboard/setPrimaryClip",
    "binder:android.content.IClipboard/setPrimaryClipAsPackage",
    "binder:android.content.IClipboard/clearPrimaryClip",
];

const BODY_SENSOR_APPOPS: &[&str] = &[
    "appop:android:body_sensors",
    "appop:android:activity_recognition",
    "appop:android:read_heart_rate",
    "appop:android:read_skin_temperature",
    "appop:android:read_oxygen_saturation",
];

const BODY_SENSOR_TYPES: &[&str] = &[
    "android.sensor.heart_rate",
    "android.sensor.heart_beat",
    "android.sensor.step_detector",
    "android.sensor.step_counter",
];

const SENSOR_ENABLE_PREFIX: &str = "binder:android.gui.SensorEventConnection/enableDisable@";

const INPUT_METHOD_CALL_PREFIX: &str = "binder:com.android.internal.view.IInputMethodManager/";

const INPUT_METHOD_SETTINGS: &[&str] = &[
    "setting:secure/default_input_method",
    "setting:secure/default_device_input_method",
];

/// The hours of app `?1` that can hold records from `?2` on.
const APP_SINCE: &str = "uid = ?1 AND hour >= ?2 / 3600";

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct RecentActivity {
    pub items: BTreeMap<Item, i64>,
}

/// What one isolated app asked for.
#[derive(Debug, PartialEq, Eq, Serialize)]
pub struct AppActivity {
    pub uid: u32,
    pub package: String,
    #[serde(flatten)]
    pub recent: RecentActivity,
}

#[derive(Serialize)]
struct AllActivity {
    apps: Vec<AppActivity>,
}

/// CLI entrypoint for `bbd sandbox recent`: `package` under `user`, or
/// every isolated app without one.
pub fn command(
    db: &Path,
    package: Option<&str>,
    user: u32,
    since: i64,
    json: bool,
) -> anyhow::Result<()> {
    let sandbox = SandboxReader::open(db)?;
    let reader = Reader::open(db)?;
    let mut out = std::io::stdout().lock();
    let Some(package) = package else {
        let apps = query_all(&sandbox, &reader, since)?;
        if json {
            writeln!(out, "{}", serde_json::to_string(&AllActivity { apps })?)?;
            return Ok(());
        }
        if apps.is_empty() {
            writeln!(out, "No recent activity.")?;
        }
        for app in &apps {
            writeln!(out, "{} ({})", app.package, app.uid)?;
            print_items(&mut out, &app.recent)?;
        }
        return Ok(());
    };
    let recent = query(&sandbox, &reader, package, user, since)?;
    if json {
        writeln!(out, "{}", serde_json::to_string(&recent)?)?;
    } else if recent.items.is_empty() {
        writeln!(out, "No recent activity.")?;
    } else {
        print_items(&mut out, &recent)?;
    }
    Ok(())
}

fn print_items(out: &mut impl std::io::Write, recent: &RecentActivity) -> anyhow::Result<()> {
    for (item, ts) in &recent.items {
        writeln!(out, "{:<20} {ts}", item.name())?;
    }
    Ok(())
}

/// What each isolated app asked for since `since`, leaving out the apps
/// that asked for nothing, by uid.
pub fn query_all(
    sandbox: &SandboxReader,
    reader: &Reader,
    since: i64,
) -> anyhow::Result<Vec<AppActivity>> {
    reader.require_split_schema()?;
    // Pin a single control-plane snapshot across entries and sessions.
    let entries = {
        let snap = sandbox.connection().unchecked_transaction()?;
        let mut entries = Vec::new();
        for entry in sandbox.sandbox_entries()? {
            if entry.enabled {
                let started = session_start(sandbox, &entry)?;
                entries.push((entry, started));
            }
        }
        snap.commit()?;
        entries
    };
    let mut apps = Vec::new();
    for (entry, started) in entries {
        let recent = activity_of(reader, entry.uid, since, started)?;
        if !recent.items.is_empty() {
            apps.push(AppActivity {
                uid: entry.uid,
                package: entry.package,
                recent,
            });
        }
    }
    apps.sort_unstable_by_key(|app| app.uid);
    Ok(apps)
}

/// Latest recorded access timestamp per sandbox item for the active sandbox
/// installation of `package` under `user` since `since`.
pub fn query(
    sandbox: &SandboxReader,
    reader: &Reader,
    package: &str,
    user: u32,
    since: i64,
) -> anyhow::Result<RecentActivity> {
    reader.require_split_schema()?;
    // Pin a single control-plane snapshot across entries, packages, and session.
    let (entry, started) = {
        let snap = sandbox.connection().unchecked_transaction()?;
        let Some((entry, _)) = find_active_entry(sandbox, package, user)? else {
            snap.commit()?;
            return Ok(RecentActivity::default());
        };
        let started = session_start(sandbox, &entry)?;
        snap.commit()?;
        (entry, started)
    };
    activity_of(reader, entry.uid, since, started)
}

/// When the current isolation of `entry` started.
fn session_start(sandbox: &SandboxReader, entry: &SandboxEntry) -> anyhow::Result<i64> {
    let session = sandbox.sandbox_session(entry.uid)?.unwrap_or(0);
    Ok(entry.created.max(session))
}

/// What the app asked for since `since`, in the isolation that began at `started`.
fn activity_of(
    reader: &Reader,
    uid: u32,
    since: i64,
    started: i64,
) -> anyhow::Result<RecentActivity> {
    // Exclude records from before or at the exact second the current Jail
    // session started (timestamps have 1s granularity, so same-second records
    // may belong to pre-Jail access or a prior owner of a recycled UID).
    let lower = since.max(started.saturating_add(1));
    let mut items = BTreeMap::new();
    if let Some(ts) = latest_storage(reader, uid, lower)? {
        items.insert(Item::Storage, ts);
    }
    collect_non_storage(reader, uid, lower, &mut items)?;
    Ok(RecentActivity { items })
}

fn find_active_entry(
    reader: &SandboxReader,
    package: &str,
    user: u32,
) -> anyhow::Result<Option<(SandboxEntry, BTreeSet<String>)>> {
    let mut best: Option<(SandboxEntry, BTreeSet<String>)> = None;
    for entry in reader.sandbox_entries()? {
        if !entry.enabled || user_of(entry.uid) != user {
            continue;
        }
        let mut pkgs = reader.sandbox_packages(entry.uid)?;
        pkgs.insert(entry.package.clone());
        if !pkgs.contains(package) {
            continue;
        }
        if best.as_ref().is_none_or(|(b, _)| entry.created > b.created) {
            best = Some((entry, pkgs));
        }
    }
    Ok(best)
}

fn latest_storage(reader: &Reader, uid: u32, since: i64) -> anyhow::Result<Option<i64>> {
    let mut stmt = reader.connection().prepare(&format!(
        "SELECT max(access.last_ts)
         FROM {}
         WHERE access.last_ts >= ?2 AND access.cat IN (?3, ?4)",
        recorded_rows(APP_SINCE)
    ))?;
    let latest: Option<i64> = stmt.query_row(
        params![
            uid,
            since,
            i64::from(Category::Storage.code()),
            i64::from(Category::Provider.code()),
        ],
        |r| r.get(0),
    )?;
    Ok(latest)
}

fn collect_non_storage(
    reader: &Reader,
    uid: u32,
    since: i64,
    items: &mut BTreeMap<Item, i64>,
) -> anyhow::Result<()> {
    let mut stmt = reader.connection().prepare(&format!(
        "SELECT access.cat, path.path, max(access.last_ts)
         FROM {}
         CROSS JOIN path ON path.id = access.path_id
         WHERE access.last_ts >= ?2 AND access.cat IN (?3, ?4, ?5, ?6)
         GROUP BY access.cat, access.path_id",
        recorded_rows(APP_SINCE)
    ))?;
    let rows = stmt.query_map(
        params![
            uid,
            since,
            i64::from(Category::System.code()),
            i64::from(Category::Personal.code()),
            i64::from(Category::Service.code()),
            i64::from(Category::Permission.code()),
        ],
        |r| {
            Ok((
                r.get::<_, u8>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
            ))
        },
    )?;
    for row in rows {
        let (cat_code, path, ts) = row?;
        let Some(cat) = Category::from_code(cat_code) else {
            continue;
        };
        let Some(item) = classify(cat, &path) else {
            continue;
        };
        items
            .entry(item)
            .and_modify(|prev| *prev = (*prev).max(ts))
            .or_insert(ts);
    }
    Ok(())
}

fn classify(cat: Category, path: &str) -> Option<Item> {
    let topic = match cat {
        Category::System => rules::topic_of(path),
        Category::Personal => personal::topic_of(path),
        Category::Service => binder::topic_of(path),
        Category::Permission => appops::topic_of(path),
        _ => None,
    }?;
    match topic {
        topic::CPU_MODEL => Some(Item::CpuInfo),
        topic::CONTACTS => Some(Item::Contacts),
        topic::MESSAGES | topic::CALL_LOG => Some(Item::Messages),
        topic::CALENDAR => Some(Item::Calendar),
        topic::ACCOUNTS => Some(Item::Accounts),
        // Isolation only withholds reading the clipboard, not writing to it.
        topic::CLIPBOARD => (!CLIPBOARD_WRITES.contains(&path)).then_some(Item::Clipboard),
        topic::LOCATION | topic::WIFI_INFO => Some(Item::Location),
        topic::CAMERA => Some(Item::Camera),
        topic::MICROPHONE => Some(Item::Microphone),
        // Motion sensors such as the accelerometer are not governed by body_sensors.
        topic::SENSORS => is_body_sensor(path).then_some(Item::BodySensors),
        topic::ANDROID_ID | topic::DEVICE_NAME | topic::PHONE_IDENTITY | topic::SIM_INFO => {
            Some(Item::DeviceIds)
        }
        topic::INSTALLED_APPS | topic::APP_PROBE | topic::USAGE_STATS => Some(Item::InstalledApps),
        topic::ENABLED_SERVICES if is_input_method_query(path) => Some(Item::InstalledApps),
        // Binder package lookups targeting root managers are filtered by Installed apps.
        topic::ROOT_CHECK if cat == Category::Service => Some(Item::InstalledApps),
        topic::NEARBY_DEVICES => Some(Item::NearbyDevices),
        topic::DEBUGGING => Some(Item::DebugState),
        _ => None,
    }
}

fn is_input_method_query(path: &str) -> bool {
    path.starts_with(INPUT_METHOD_CALL_PREFIX) || INPUT_METHOD_SETTINGS.contains(&path)
}

fn is_body_sensor(path: &str) -> bool {
    if BODY_SENSOR_APPOPS.contains(&path) {
        return true;
    }
    let Some(rest) = path.strip_prefix(SENSOR_ENABLE_PREFIX) else {
        return false;
    };
    let sensor_type = rest.split(':').next().unwrap_or("");
    BODY_SENSOR_TYPES.contains(&sensor_type)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::{MODE_CALL, MODE_READ},
        store::{Counters, Writer},
    };

    struct Fixture {
        dir: std::path::PathBuf,
        writer: Writer,
        sandbox: crate::store::SandboxStore,
    }

    impl Fixture {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!(
                "bbd-test-sandbox-recent-{name}-{}",
                std::process::id()
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            let db = dir.join("bb.db");
            let writer = Writer::open(&db).unwrap();
            let sandbox = crate::store::SandboxStore::open(&db).unwrap();
            Self {
                dir,
                writer,
                sandbox,
            }
        }

        fn query(&self, package: &str, user: u32, since: i64) -> RecentActivity {
            let db = self.dir.join("bb.db");
            query(
                &SandboxReader::open(&db).unwrap(),
                &Reader::open(&db).unwrap(),
                package,
                user,
                since,
            )
            .unwrap()
        }

        fn add_sandbox(&self, uid: u32, package: &str, created: i64, packages: &[&str]) {
            self.add_sandbox_session(uid, package, created, created, packages);
        }

        fn add_sandbox_session(
            &self,
            uid: u32,
            package: &str,
            created: i64,
            session_started: i64,
            packages: &[&str],
        ) {
            let owned: Vec<String> = packages.iter().map(|p| (*p).into()).collect();
            self.sandbox
                .commit_sandbox_enable(
                    &SandboxEntry {
                        uid,
                        package: package.into(),
                        enabled: true,
                        android_id: "0123456789abcdef".into(),
                        saved_ops: String::new(),
                        saved_permissions: String::new(),
                        created,
                        settings: String::new(),
                        install_id: "a".repeat(32),
                    },
                    session_started,
                    &owned,
                    false,
                )
                .unwrap();
        }

        fn record(&mut self, uid: u32, pkg: &str, cat: Category, path: &str, ts: i64) {
            let mode = if matches!(cat, Category::Service) {
                MODE_CALL
            } else {
                MODE_READ
            };
            self.writer
                .record(uid, pkg, cat, path.into(), mode, false, ts, 0);
            self.writer.flush(&Counters::default(), ts).unwrap();
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    #[test]
    fn debugging_settings_map_to_debug_state_item() {
        for path in [
            "setting:global/adb_enabled",
            "setting:global/adb_wifi_enabled",
            "setting:secure/development_settings_enabled",
        ] {
            assert_eq!(classify(Category::Service, path), Some(Item::DebugState));
        }
    }

    #[test]
    fn input_method_queries_map_to_installed_apps_only() {
        for path in [
            "binder:com.android.internal.view.IInputMethodManager/getCurrentInputMethodInfoAsUser",
            "binder:com.android.internal.view.IInputMethodManager/getEnabledInputMethodList",
            "setting:secure/default_input_method",
            "setting:secure/default_device_input_method",
        ] {
            assert_eq!(classify(Category::Service, path), Some(Item::InstalledApps));
        }
        assert_eq!(
            classify(
                Category::Service,
                "binder:android.view.accessibility.IAccessibilityManager/getEnabledAccessibilityServiceList"
            ),
            None
        );
    }

    #[test]
    fn device_name_setting_maps_to_device_ids_item() {
        assert_eq!(
            classify(Category::Service, "setting:global/device_name"),
            Some(Item::DeviceIds)
        );
        assert_eq!(
            classify(Category::Service, "setting:secure/bluetooth_name"),
            Some(Item::DeviceIds)
        );
    }

    #[test]
    fn heavy_storage_activity_does_not_crowd_out_other_items() {
        let mut f = Fixture::new("crowding");
        f.add_sandbox(10100, "com.example.social", 1000, &["com.example.social"]);
        f.record(
            10100,
            "com.example.social",
            Category::Permission,
            "appop:android:camera",
            1100,
        );
        for i in 0..600 {
            f.record(
                10100,
                "com.example.social",
                Category::Storage,
                &format!("/storage/emulated/0/DCIM/img_{i}.jpg"),
                1200 + i,
            );
        }

        let recent = f.query("com.example.social", 0, 1000);
        assert_eq!(recent.items.get(&Item::Camera), Some(&1100));
        assert_eq!(recent.items.get(&Item::Storage), Some(&1799));
    }

    #[test]
    fn scopes_records_to_current_installation_and_shared_packages() {
        let mut f = Fixture::new("install-scope");
        // Old app had the same UID before replacement.
        f.record(
            10100,
            "com.example.old",
            Category::Permission,
            "appop:android:record_audio",
            1050,
        );
        // Same-second record attributed to the old package after replacement.
        f.record(
            10100,
            "com.example.old",
            Category::Permission,
            "appop:android:camera",
            2000,
        );
        // New installation entered Jail at 2000 with two shared-UID packages.
        f.add_sandbox(
            10100,
            "com.example.new",
            2000,
            &["com.example.new", "com.example.shared"],
        );
        f.record(
            10100,
            "com.example.shared",
            Category::Permission,
            "appop:android:bluetooth_scan",
            2050,
        );

        let recent = f.query("com.example.shared", 0, 1000);
        assert_eq!(recent.items.len(), 1);
        assert_eq!(recent.items.get(&Item::NearbyDevices), Some(&2050));
    }

    #[test]
    fn filters_clipboard_writes_and_motion_sensors() {
        let mut f = Fixture::new("filters");
        f.add_sandbox(10100, "com.example.app", 1000, &["com.example.app"]);
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:write_clipboard",
            1100,
        );
        f.record(
            10100,
            "com.example.app",
            Category::Service,
            "binder:android.content.IClipboard/setPrimaryClip",
            1105,
        );
        f.record(
            10100,
            "com.example.app",
            Category::Service,
            "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer",
            1110,
        );
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:read_heart_rate",
            1120,
        );
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:read_clipboard",
            1130,
        );

        let recent = f.query("com.example.app", 0, 1000);
        assert_eq!(recent.items.get(&Item::BodySensors), Some(&1120));
        assert_eq!(recent.items.get(&Item::Clipboard), Some(&1130));
        assert_eq!(recent.items.len(), 2);
    }

    fn supported_records() -> Vec<(Category, &'static str, i64, Item)> {
        use Category::Permission;
        vec![
            (
                Category::Provider,
                "content://media/external/images/media",
                1010,
                Item::Storage,
            ),
            (Category::System, "/proc/cpuinfo", 1020, Item::CpuInfo),
            (
                Category::Personal,
                "content://com.android.contacts/contacts",
                1030,
                Item::Contacts,
            ),
            (Category::Personal, "content://sms", 1040, Item::Messages),
            (
                Category::Personal,
                "content://com.android.calendar/events",
                1050,
                Item::Calendar,
            ),
            (
                Permission,
                "appop:android:get_accounts",
                1060,
                Item::Accounts,
            ),
            (
                Permission,
                "appop:android:read_clipboard",
                1061,
                Item::Clipboard,
            ),
            (
                Permission,
                "appop:android:fine_location",
                1070,
                Item::Location,
            ),
            (Permission, "appop:android:camera", 1080, Item::Camera),
            (
                Permission,
                "appop:android:record_audio",
                1090,
                Item::Microphone,
            ),
            (
                Category::Service,
                "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.step_counter:fast",
                1100,
                Item::BodySensors,
            ),
            (
                Permission,
                "appop:android:read_phone_state",
                1110,
                Item::DeviceIds,
            ),
            (
                Permission,
                "appop:android:get_usage_stats",
                1120,
                Item::InstalledApps,
            ),
            (
                Permission,
                "appop:android:nearby_wifi_devices",
                1130,
                Item::NearbyDevices,
            ),
        ]
    }

    #[test]
    fn maps_every_supported_item_from_its_records() {
        let mut f = Fixture::new("all-items");
        f.add_sandbox(10100, "com.example.app", 1000, &["com.example.app"]);
        let cases = supported_records();

        for &(cat, path, ts, _) in &cases {
            f.record(10100, "com.example.app", cat, path, ts);
        }

        let recent = f.query("com.example.app", 0, 1000);
        for (_, _, ts, item) in cases {
            assert_eq!(recent.items.get(&item), Some(&ts), "{item:?}");
        }
    }

    #[test]
    fn excludes_activity_between_jail_sessions() {
        let mut f = Fixture::new("re-enable");
        // Originally isolated at 1000, released, used camera at 1600, re-enabled at 1700.
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:camera",
            1600,
        );
        // Same-second access at Jail entry is ambiguous and also excluded.
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:camera",
            1700,
        );
        f.add_sandbox_session(10100, "com.example.app", 1000, 1700, &["com.example.app"]);

        let recent = f.query("com.example.app", 0, 1000);
        assert!(recent.items.is_empty());

        // Activity after the current session began is shown.
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:camera",
            1750,
        );
        let recent = f.query("com.example.app", 0, 1000);
        assert_eq!(recent.items.get(&Item::Camera), Some(&1750));
    }

    #[test]
    fn lists_each_isolated_app_within_its_own_session() {
        let mut f = Fixture::new("all-apps");
        let camera = "appop:android:camera";
        f.add_sandbox(10101, "com.example.second", 1500, &["com.example.second"]);
        f.add_sandbox(10100, "com.example.first", 1000, &["com.example.first"]);
        f.add_sandbox(10102, "com.example.quiet", 1000, &["com.example.quiet"]);
        // Before the second app was isolated, but not before the first was.
        f.record(
            10100,
            "com.example.first",
            Category::Permission,
            camera,
            1200,
        );
        f.record(
            10101,
            "com.example.second",
            Category::Permission,
            camera,
            1200,
        );
        f.record(
            10103,
            "com.example.free",
            Category::Permission,
            camera,
            1600,
        );
        let clipboard = "appop:android:read_clipboard";
        f.record(
            10101,
            "com.example.second",
            Category::Permission,
            clipboard,
            1700,
        );

        let db = f.dir.join("bb.db");
        let (sandbox, reader) = (
            SandboxReader::open(&db).unwrap(),
            Reader::open(&db).unwrap(),
        );
        let app = |uid, package: &str, item, ts| AppActivity {
            uid,
            package: package.into(),
            recent: RecentActivity {
                items: BTreeMap::from([(item, ts)]),
            },
        };
        let second = app(10101, "com.example.second", Item::Clipboard, 1700);
        assert_eq!(
            query_all(&sandbox, &reader, 1000).unwrap(),
            [app(10100, "com.example.first", Item::Camera, 1200), second]
        );
        assert_eq!(query_all(&sandbox, &reader, 1650).unwrap().len(), 1);
    }

    #[test]
    fn keeps_new_activity_after_same_hour_uid_reuse() {
        let mut f = Fixture::new("uid-reuse-same-hour");
        // Old app used camera earlier in the same hour; SQLite upsert keeps its pkg name.
        f.record(
            10100,
            "com.example.old",
            Category::Permission,
            "appop:android:camera",
            1100,
        );
        f.add_sandbox(10100, "com.example.new", 1200, &["com.example.new"]);
        // New app uses camera after entering Jail in the same hour.
        f.record(
            10100,
            "com.example.new",
            Category::Permission,
            "appop:android:camera",
            1250,
        );

        let recent = f.query("com.example.new", 0, 1000);
        assert_eq!(recent.items.get(&Item::Camera), Some(&1250));
    }

    #[test]
    fn counts_binder_root_manager_lookups_under_installed_apps_only() {
        let mut f = Fixture::new("binder-root-check");
        f.add_sandbox(10100, "com.example.app", 1000, &["com.example.app"]);
        // Shell root check is not filtered by Installed apps.
        f.record(10100, "com.example.app", Category::Command, "exec:su", 1100);
        let recent = f.query("com.example.app", 0, 1000);
        assert!(recent.items.is_empty());

        // Binder package lookup targeting a root manager is covered by Installed apps.
        f.record(
            10100,
            "com.example.app",
            Category::Service,
            "binder:android.content.pm.IPackageManager/getPackageInfo#com.topjohnwu.magisk",
            1200,
        );
        let recent = f.query("com.example.app", 0, 1000);
        assert_eq!(recent.items.get(&Item::InstalledApps), Some(&1200));
    }
}
