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

//! Recent access activity per sandbox item for one isolated app.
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
    store::{Reader, SandboxEntry},
    topic,
};

const CLIPBOARD_WRITES: &[&str] = &[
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

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct RecentActivity {
    pub items: BTreeMap<Item, i64>,
}

/// CLI entrypoint for `bbd sandbox recent`.
pub fn command(db: &Path, package: &str, user: u32, since: i64, json: bool) -> anyhow::Result<()> {
    let reader = Reader::open(db)?;
    let recent = query(&reader, package, user, since)?;
    if json {
        println!("{}", serde_json::to_string(&recent)?);
        return Ok(());
    }
    let mut out = std::io::stdout().lock();
    if recent.items.is_empty() {
        writeln!(out, "No recent activity.")?;
        return Ok(());
    }
    for (item, ts) in &recent.items {
        writeln!(out, "{:<20} {ts}", item.name())?;
    }
    Ok(())
}

/// Latest recorded access timestamp per sandbox item for the active sandbox
/// installation of `package` under `user` since `since`.
pub fn query(
    reader: &Reader,
    package: &str,
    user: u32,
    since: i64,
) -> anyhow::Result<RecentActivity> {
    let Some((entry, packages)) = find_active_entry(reader, package, user)? else {
        return Ok(RecentActivity::default());
    };
    // Exclude records from before the current Jail session (including activity
    // between release/re-enable and any previous owner of a recycled UID).
    let session_bound = entry
        .created
        .max(reader.sandbox_session(entry.uid)?.unwrap_or(0));
    let lower = since.max(session_bound);
    let mut items = BTreeMap::new();
    if let Some(ts) = latest_storage(reader, entry.uid, lower, session_bound, &packages)? {
        items.insert(Item::Storage, ts);
    }
    collect_non_storage(
        reader,
        entry.uid,
        lower,
        session_bound,
        &packages,
        &mut items,
    )?;
    Ok(RecentActivity { items })
}

fn find_active_entry(
    reader: &Reader,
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

fn latest_storage(
    reader: &Reader,
    uid: u32,
    since: i64,
    session_bound: i64,
    packages: &BTreeSet<String>,
) -> anyhow::Result<Option<i64>> {
    let mut stmt = reader.connection().prepare(
        "SELECT pkg, max(last_ts)
         FROM access
         WHERE uid = ?1 AND last_ts >= ?2 AND cat IN ('storage', 'provider')
         GROUP BY pkg",
    )?;
    let rows = stmt.query_map(params![uid, since], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
    })?;
    let mut latest = None;
    for row in rows {
        let (pkg, ts) = row?;
        // Same-hour upserts on a recycled UID keep the earlier row's pkg name,
        // so any timestamp strictly after the current session began is valid.
        if ts > session_bound || pkg.is_empty() || packages.contains(&pkg) {
            latest = Some(latest.map_or(ts, |prev: i64| prev.max(ts)));
        }
    }
    Ok(latest)
}

fn collect_non_storage(
    reader: &Reader,
    uid: u32,
    since: i64,
    session_bound: i64,
    packages: &BTreeSet<String>,
    items: &mut BTreeMap<Item, i64>,
) -> anyhow::Result<()> {
    let mut stmt = reader.connection().prepare(
        "SELECT cat, path, pkg, max(last_ts)
         FROM access
         WHERE uid = ?1 AND last_ts >= ?2
           AND cat IN ('system', 'personal', 'service', 'permission')
         GROUP BY cat, path, pkg",
    )?;
    let rows = stmt.query_map(params![uid, since], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, i64>(3)?,
        ))
    })?;
    for row in rows {
        let (cat, path, pkg, ts) = row?;
        if ts <= session_bound && !pkg.is_empty() && !packages.contains(&pkg) {
            continue;
        }
        let Some(item) = classify(&cat, &path) else {
            continue;
        };
        items
            .entry(item)
            .and_modify(|prev| *prev = (*prev).max(ts))
            .or_insert(ts);
    }
    Ok(())
}

fn classify(cat: &str, path: &str) -> Option<Item> {
    let topic = match cat {
        c if c == Category::System.as_str() => rules::topic_of(path),
        c if c == Category::Personal.as_str() => personal::topic_of(path),
        c if c == Category::Service.as_str() => binder::topic_of(path),
        c if c == Category::Permission.as_str() => appops::topic_of(path),
        _ => None,
    }?;
    match topic {
        topic::CPU_MODEL => Some(Item::CpuInfo),
        topic::CONTACTS => Some(Item::Contacts),
        topic::MESSAGES | topic::CALL_LOG => Some(Item::Messages),
        topic::CALENDAR => Some(Item::Calendar),
        topic::ACCOUNTS => Some(Item::ClipboardAccounts),
        // Isolation only withholds reading the clipboard, not writing to it.
        topic::CLIPBOARD => (!CLIPBOARD_WRITES.contains(&path)).then_some(Item::ClipboardAccounts),
        topic::LOCATION | topic::WIFI_INFO => Some(Item::Location),
        topic::CAMERA => Some(Item::Camera),
        topic::MICROPHONE => Some(Item::Microphone),
        // Motion sensors such as the accelerometer are not governed by body_sensors.
        topic::SENSORS => is_body_sensor(path).then_some(Item::BodySensors),
        topic::ANDROID_ID | topic::PHONE_IDENTITY | topic::SIM_INFO => Some(Item::DeviceIds),
        topic::INSTALLED_APPS | topic::APP_PROBE | topic::USAGE_STATS => Some(Item::InstalledApps),
        // Binder package lookups targeting root managers are filtered by Installed apps.
        topic::ROOT_CHECK if cat == Category::Service.as_str() => Some(Item::InstalledApps),
        topic::NEARBY_DEVICES => Some(Item::NearbyDevices),
        _ => None,
    }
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
    }

    impl Fixture {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!(
                "bbd-test-sandbox-recent-{name}-{}",
                std::process::id()
            ));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            let writer = Writer::open(&dir.join("bb.db")).unwrap();
            Self { dir, writer }
        }

        fn reader(&self) -> Reader {
            Reader::open(&self.dir.join("bb.db")).unwrap()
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
            self.writer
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
                )
                .unwrap();
            let owned: Vec<String> = packages.iter().map(|p| (*p).into()).collect();
            self.writer.put_sandbox_packages(uid, &owned).unwrap();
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

        let recent = query(&f.reader(), "com.example.social", 0, 1000).unwrap();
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

        let recent = query(&f.reader(), "com.example.shared", 0, 1000).unwrap();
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

        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
        assert_eq!(recent.items.get(&Item::BodySensors), Some(&1120));
        assert_eq!(recent.items.get(&Item::ClipboardAccounts), Some(&1130));
        assert_eq!(recent.items.len(), 2);
    }

    #[test]
    fn maps_every_supported_item_from_its_records() {
        let mut f = Fixture::new("all-items");
        f.add_sandbox(10100, "com.example.app", 1000, &["com.example.app"]);
        let cases = [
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
                Category::Permission,
                "appop:android:get_accounts",
                1060,
                Item::ClipboardAccounts,
            ),
            (
                Category::Permission,
                "appop:android:fine_location",
                1070,
                Item::Location,
            ),
            (
                Category::Permission,
                "appop:android:camera",
                1080,
                Item::Camera,
            ),
            (
                Category::Permission,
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
                Category::Permission,
                "appop:android:read_phone_state",
                1110,
                Item::DeviceIds,
            ),
            (
                Category::Permission,
                "appop:android:get_usage_stats",
                1120,
                Item::InstalledApps,
            ),
            (
                Category::Permission,
                "appop:android:nearby_wifi_devices",
                1130,
                Item::NearbyDevices,
            ),
        ];
        for (cat, path, ts, _) in cases {
            f.record(10100, "com.example.app", cat, path, ts);
        }

        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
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
        f.add_sandbox_session(10100, "com.example.app", 1000, 1700, &["com.example.app"]);

        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
        assert!(recent.items.is_empty());

        // Activity after the current session began is shown.
        f.record(
            10100,
            "com.example.app",
            Category::Permission,
            "appop:android:camera",
            1750,
        );
        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
        assert_eq!(recent.items.get(&Item::Camera), Some(&1750));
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

        let recent = query(&f.reader(), "com.example.new", 0, 1000).unwrap();
        assert_eq!(recent.items.get(&Item::Camera), Some(&1250));
    }

    #[test]
    fn counts_binder_root_manager_lookups_under_installed_apps_only() {
        let mut f = Fixture::new("binder-root-check");
        f.add_sandbox(10100, "com.example.app", 1000, &["com.example.app"]);
        // Shell root check is not filtered by Installed apps.
        f.record(10100, "com.example.app", Category::Command, "exec:su", 1100);
        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
        assert!(recent.items.is_empty());

        // Binder package lookup targeting a root manager is covered by Installed apps.
        f.record(
            10100,
            "com.example.app",
            Category::Service,
            "binder:android.content.pm.IPackageManager/getPackageInfo#com.topjohnwu.magisk",
            1200,
        );
        let recent = query(&f.reader(), "com.example.app", 0, 1000).unwrap();
        assert_eq!(recent.items.get(&Item::InstalledApps), Some(&1200));
    }
}
