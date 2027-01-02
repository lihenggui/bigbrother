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

use super::test_parcels::{Listen, string16};
use super::*;

const CATALOG: &str = "android.content.pm.IPackageManager\t3\tgetPackageInfo\n\
    android.content.pm.IPackageManager\t70\tgetInstalledPackages\n\
    android.content.pm.IPackageManager\t9\tcheckPermission\n\
    android.content.IClipboard\t4\tgetPrimaryClip\n\
    android.content.IClipboard\t9999\taddPrimaryClipChangedListener\n\
    android.os.IPowerManager\t1\tacquireWakeLock\n\
    android.content.IContentProvider\t21\tCALL\n\
    android.content.IContentProvider\t1\tQUERY\n\
    garbage line\n";

#[test]
fn the_catalog_keeps_watched_methods_only() {
    let catalog = Catalog::parse(CATALOG);
    // The fixed codes, and the one call watched without a name.
    assert_eq!((catalog.reflected, catalog.len()), (4, 4 + FIXED.len() + 1));
    let own = ["com.me".to_string()];
    assert_eq!(
        catalog.subject(0, 70, &[], &[10100], &own).as_deref(),
        Some("binder:android.content.pm.IPackageManager/getInstalledPackages")
    );
    assert_eq!(
        catalog.subject(1, 4, &[], &[10100], &own).as_deref(),
        Some("binder:android.content.IClipboard/getPrimaryClip")
    );
    // Not watched, unknown code, unknown interface.
    assert_eq!(catalog.subject(0, 9, &[], &[10100], &own), None);
    assert_eq!(catalog.subject(0, 71, &[], &[10100], &own), None);
    assert_eq!(catalog.subject(99, 1, &[], &[10100], &own), None);
}

#[test]
fn calls_about_a_package_name_it_unless_it_is_the_callers() {
    let catalog = Catalog::parse(CATALOG);
    let own = ["com.me".to_string()];
    assert_eq!(
        catalog
            .subject(0, 3, &string16("com.tencent.mm"), &[10100], &own)
            .as_deref(),
        Some("binder:android.content.pm.IPackageManager/getPackageInfo#com.tencent.mm")
    );
    assert_eq!(
        catalog.subject(0, 3, &string16("com.me"), &[10100], &own),
        None
    );
    // Nor what the framework looks up on every app's behalf.
    let webview = string16("com.google.android.webview");
    assert_eq!(catalog.subject(0, 3, &webview, &[10100], &own), None);
    // Arguments that can't be read leave the call, without a name.
    for args in [&[][..], &[5, 0, 0, 0, b'a', 0], &string16("not a package!")] {
        assert_eq!(
            catalog.subject(0, 3, args, &[10100], &own).as_deref(),
            Some("binder:android.content.pm.IPackageManager/getPackageInfo")
        );
    }
}

#[test]
fn calls_about_the_callers_own_uid_are_skipped() {
    let catalog = Catalog::parse("android.content.pm.IPackageManager\t40\tgetPackagesForUid\n");
    let about = |uid: u32| catalog.subject(0, 40, &uid.to_le_bytes(), &[10100], &[]);
    assert_eq!(about(10100), None);
    assert_eq!(
        about(10200).as_deref(),
        Some("binder:android.content.pm.IPackageManager/getPackagesForUid")
    );
    // An isolated process asking about its own uid is about itself too,
    // although it is recorded under its app's.
    let isolated = |uid: u32| catalog.subject(0, 40, &uid.to_le_bytes(), &[99012, 10100], &[]);
    assert_eq!(isolated(99012), None);
    assert_eq!(isolated(10100), None);
    assert!(isolated(10200).is_some());
}

#[test]
fn the_kernel_map_has_a_bit_per_code() {
    let entries = Catalog::parse(CATALOG).map_entries();
    // Four interfaces from the catalog, three fixed ones, and the calls
    // without a name.
    assert_eq!(entries.len(), 7);
    let unnamed: Vec<_> = entries
        .iter()
        .filter(|(key, _)| *key == BINDER_UNNAMED_KEY)
        .collect();
    assert_eq!(unnamed.len(), 1);
    let connection = WATCHED
        .iter()
        .position(|(name, _)| *name == CONNECTION)
        .unwrap() as u64;
    assert_eq!(unnamed[0].1[0], connection | BINDER_NO_ARGS);
    assert_eq!(unnamed[0].1[1], 1 << 6);
    // Named calls to the connection: enableDisable and setEventRate,
    // the only calls that wake the daemon at once.
    let named = entries
        .iter()
        .find(|(key, value)| value[0] == connection | BINDER_WAKE && *key != BINDER_UNNAMED_KEY)
        .unwrap();
    assert_eq!(named.1[1], 1 << 2 | 1 << 3);
    assert_eq!(
        entries
            .iter()
            .filter(|(_, value)| value[0] & BINDER_WAKE != 0)
            .count(),
        1
    );
    let drm = WATCHED
        .iter()
        .position(|(name, _)| *name == DRM_PLUGIN)
        .unwrap() as u64;
    let drm_entry = entries.iter().find(|(_, value)| value[0] == drm).unwrap();
    assert_eq!(drm_entry.1[1], 1 << 11);
    let packages = entries.iter().find(|(_, value)| value[0] == 0).unwrap();
    assert_eq!(
        packages.0,
        key("android.content.pm.IPackageManager").unwrap()
    );
    assert_eq!(packages.1[1], 1 << 3);
    assert_eq!(packages.1[2], 1 << (70 - 64));
    assert!(packages.1[3..].iter().all(|word| *word == 0));
}

#[test]
fn clipboard_metadata_calls_route_to_probes_and_not_subjects() {
    let catalog = Catalog::parse(
        "android.content.IClipboard\t1\tgetPrimaryClip\n\
         android.content.IClipboard\t2\thasPrimaryClip\n\
         android.content.IClipboard\t3\thasClipboardText\n\
         android.content.IClipboard\t4\tgetPrimaryClipDescription\n",
    );
    let clipboard = WATCHED
        .iter()
        .position(|(name, _)| *name == "android.content.IClipboard")
        .unwrap() as u32;
    assert_eq!(catalog.clipboard_probe(clipboard, 1), None);
    assert_eq!(
        catalog.clipboard_probe(clipboard, 2),
        Some(ClipboardProbeKind::HasClip)
    );
    assert_eq!(
        catalog.clipboard_probe(clipboard, 3),
        Some(ClipboardProbeKind::HasText)
    );
    assert_eq!(
        catalog.clipboard_probe(clipboard, 4),
        Some(ClipboardProbeKind::Description)
    );
    for code in 2..=4 {
        assert_eq!(catalog.subject(clipboard, code, &[], &[10100], &[]), None);
    }
    let entries = catalog.map_entries();
    let clip_entry = entries
        .iter()
        .find(|(_, value)| value[0] as u32 == clipboard)
        .unwrap();
    assert_ne!(clip_entry.1[0] & BINDER_NO_ARGS, 0);
}

#[test]
fn drm_property_reads_record_only_device_unique_id() {
    let catalog = Catalog::parse(CATALOG);
    let drm = WATCHED
        .iter()
        .position(|(name, _)| *name == DRM_PLUGIN)
        .unwrap() as u32;
    let recorded = catalog.subject(drm, 11, &string16("deviceUniqueId"), &[10100], &[]);
    assert_eq!(
        recorded.as_deref(),
        Some("binder:android.hardware.drm.IDrmPlugin/getPropertyByteArray")
    );
    assert_eq!(topic_of(recorded.as_deref().unwrap()), Some(topic::DRM_ID));
    assert_eq!(
        catalog.subject(drm, 11, &string16("metrics"), &[10100], &[]),
        None
    );
    assert_eq!(catalog.subject(drm, 11, &[], &[10100], &[]), None);
}

#[test]
fn only_reads_of_identifying_settings_are_recorded() {
    let catalog = Catalog::parse(CATALOG);
    let provider = WATCHED
        .iter()
        .position(|(name, _)| *name == CONTENT_PROVIDER)
        .unwrap() as u32;
    let call = |authority: &str, method: &str, arg: &str| {
        // Whatever precedes the strings is skipped over.
        let mut args = vec![0x5a; 137];
        for text in [authority, method, arg] {
            args.extend(string16(text));
        }
        catalog.subject(provider, 21, &args, &[10100], &[])
    };
    assert_eq!(
        call("settings", "GET_secure", "android_id").as_deref(),
        Some("setting:secure/android_id")
    );
    assert_eq!(
        call("settings", "GET_global", "device_name").as_deref(),
        Some("setting:global/device_name")
    );
    assert_eq!(
        call("settings", "GET_global", "adb_enabled").as_deref(),
        Some("setting:global/adb_enabled")
    );
    assert_eq!(
        topic_of("setting:global/adb_enabled"),
        Some(topic::DEBUGGING)
    );
    assert_eq!(
        call("settings", "GET_secure", "default_input_method").as_deref(),
        Some("setting:secure/default_input_method")
    );
    assert_eq!(
        topic_of("setting:secure/default_input_method"),
        Some(topic::ENABLED_SERVICES)
    );
    assert_eq!(
        call("settings", "GET_secure", "default_device_input_method").as_deref(),
        Some("setting:secure/default_device_input_method")
    );
    // Other settings, other tables, other providers.
    assert_eq!(call("settings", "GET_system", "screen_brightness"), None);
    assert_eq!(call("settings", "GET_global", "android_id"), None);
    assert_eq!(call("settings", "GET_secure", "android_id_x"), None);
    assert_eq!(call("com.example", "GET_secure", "android_id"), None);
    assert_eq!(
        topic_of("setting:secure/android_id"),
        Some(topic::ANDROID_ID)
    );
    assert_eq!(topic_of("setting:system/font_scale"), None);
}

#[test]
fn sensors_are_watched_without_the_devices_help() {
    let catalog = Catalog::parse("");
    assert_eq!(catalog.reflected, 0);
    let sensors = WATCHED
        .iter()
        .position(|(name, _)| *name == "android.gui.SensorServer")
        .unwrap() as u32;
    assert_eq!(
        catalog.subject(sensors, 2, &[], &[10100], &[]).as_deref(),
        Some("binder:android.gui.SensorServer/createSensorEventConnection")
    );
}

#[test]
fn sensor_connection_calls_are_requests_not_subjects() {
    let catalog = Catalog::parse("");
    let connection = WATCHED
        .iter()
        .position(|(name, _)| *name == CONNECTION)
        .unwrap() as u32;
    let mut enable = 3i32.to_le_bytes().to_vec();
    enable.extend(1i32.to_le_bytes());
    enable.extend(5_000_000i64.to_le_bytes());
    enable.extend([0; 12]);
    assert_eq!(
        catalog.sensor_request(connection, 2, &enable),
        Some(SensorRequest::Enable {
            handle: 3,
            period_ns: 5_000_000
        })
    );
    assert_eq!(
        catalog.sensor_request(connection, 6, &[]),
        Some(SensorRequest::Close)
    );
    // Never stored as calls of their own, and not watched otherwise.
    assert_eq!(catalog.subject(connection, 2, &enable, &[10100], &[]), None);
    assert_eq!(catalog.sensor_request(connection, 4, &[]), None);
    let server = WATCHED
        .iter()
        .position(|(name, _)| *name == "android.gui.SensorServer")
        .unwrap() as u32;
    assert_eq!(catalog.sensor_request(server, 2, &enable), None);
}

#[test]
fn every_watched_interface_has_a_distinct_key() {
    let keys: Vec<BinderKey> = interfaces()
        .map(|name| key(name).unwrap_or_else(|| panic!("{name} can't be watched")))
        .collect();
    for (i, a) in keys.iter().enumerate() {
        assert!(keys[i + 1..].iter().all(|b| a != b));
    }
    // Length, then the first 8 and the last 16 characters.
    let key = key("android.content.IClipboard").unwrap();
    assert_eq!(key[..4], 26u32.to_ne_bytes());
    assert_eq!(&key[4..20], b"a\0n\0d\0r\0o\0i\0d\0.\0");
    assert_eq!(&key[key.len() - 8..], b"o\0a\0r\0d\0");
    assert_eq!(super::key("too.short"), None);
}

#[test]
fn an_absent_package_is_marked_in_the_subject() {
    let subject = "binder:android.content.pm.IPackageManager/getPackageInfo#com.x";
    assert_eq!(asked_package(subject), Some("com.x"));
    let marked = mark_absent(subject).unwrap();
    assert_eq!(
        marked,
        "binder:android.content.pm.IPackageManager/getPackageInfo#!com.x"
    );
    assert_eq!(
        asked_package("binder:android.content.IClipboard/getPrimaryClip"),
        None
    );
    assert_eq!(
        mark_absent("binder:android.content.IClipboard/getPrimaryClip"),
        None
    );
}

#[test]
fn topic_follows_the_method_and_the_package_asked_about() {
    for (subject, want) in [
        (
            "binder:android.content.pm.IPackageManager/getPackageInfo#com.x",
            topic::INSTALLED_APPS,
        ),
        (
            "binder:android.content.pm.IPackageManager/getPackageInfo#eu.chainfire.supersu",
            topic::ROOT_CHECK,
        ),
        (
            "binder:android.content.pm.IPackageManager/getApplicationInfo#org.lsposed.manager",
            topic::ROOT_CHECK,
        ),
        (
            "binder:android.content.pm.IPackageManager/getPackageInfo#!eu.chainfire.supersu",
            topic::ROOT_CHECK,
        ),
        (
            "binder:android.content.pm.IPackageManager/getPackageInfo#!com.x",
            topic::APP_PROBE,
        ),
        (
            "binder:android.content.IClipboard/getPrimaryClip",
            topic::CLIPBOARD,
        ),
        (
            "binder:android.content.IClipboard/addPrimaryClipChangedListener",
            topic::CLIPBOARD,
        ),
        (
            "binder:android.content.IClipboard/setPrimaryClip",
            topic::CLIPBOARD,
        ),
        (
            "binder:android.content.IClipboard/setPrimaryClipAsPackage",
            topic::CLIPBOARD,
        ),
        (
            "binder:android.content.IClipboard/clearPrimaryClip",
            topic::CLIPBOARD,
        ),
        (
            "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.gyroscope:fast",
            topic::SENSORS,
        ),
        (
            "binder:com.android.internal.telephony.ITelephony/getImeiForSlot",
            topic::PHONE_IDENTITY,
        ),
        (
            "binder:com.android.internal.telephony.ITelephony/getAllCellInfo",
            topic::LOCATION,
        ),
    ] {
        assert_eq!(topic_of(subject), Some(want), "{subject}");
    }
    assert_eq!(topic_of("binder:android.content.IClipboard/clear"), None);
    // Turning a sensor off and closing the connection are not stored.
    assert_eq!(
        topic_of("binder:android.gui.SensorEventConnection/setEventRate"),
        None
    );
    assert_eq!(topic_of("binder:nonsense"), None);
    assert_eq!(topic_of("exec:su"), None);
    // Everything watched has a topic.
    for (interface, groups) in WATCHED.iter().filter(|(name, _)| *name != CONTENT_PROVIDER) {
        for method in groups.iter().flat_map(|(_, _, methods)| methods.iter()) {
            assert!(topic_of(&format!("{SCHEME}{interface}/{method}")).is_some());
        }
    }
}

#[test]
fn listening_for_cell_towers_is_recorded_as_location() {
    let registry = "com.android.internal.telephony.ITelephonyRegistry";
    let catalog = Catalog::parse(&format!("{registry}\t12\tlistenWithEventList\n"));
    let id = interfaces().position(|name| name == registry).unwrap() as u32;
    let listen = |events: &[i32]| {
        let args = Listen {
            events,
            ..Listen::default()
        }
        .args();
        catalog.subject(id, 12, &args, &[10100], &[])
    };
    let subject = listen(&[11]).unwrap();
    assert_eq!(subject, format!("binder:{registry}/listenWithEventList"));
    assert_eq!(topic_of(&subject), Some(topic::LOCATION));
    assert_eq!(listen(&[6]), None);
}

#[test]
fn sim_details_and_other_apps_traffic_have_their_topics() {
    let topic = |call: &str| topic_of(&format!("{SCHEME}{call}"));
    for call in [
        "com.android.internal.telephony.ISub/getActiveSubscriptionInfoList",
        "com.android.internal.telephony.ISub/getPhoneNumber",
        "com.android.internal.telephony.ITelephony/getUiccSlotsInfo",
    ] {
        assert_eq!(topic(call), Some(topic::PHONE_IDENTITY), "{call}");
    }
    for method in ["getSummaryForAllUid", "getHistoryIntervalForUid"] {
        assert_eq!(
            topic(&format!("android.net.INetworkStatsSession/{method}")),
            Some(topic::USAGE_STATS)
        );
    }
    // What the framework asks in every app.
    assert_eq!(
        topic("com.android.internal.telephony.ISub/getDefaultSubId"),
        None
    );
}

#[test]
fn a_query_of_another_apps_traffic_history_is_kept_but_not_of_its_own() {
    let session = "android.net.INetworkStatsSession";
    let catalog = Catalog::parse(&format!(
        "{session}\t8\tgetHistoryForUid\n{session}\t9\tgetHistoryIntervalForUid\n"
    ));
    let id = interfaces().position(|name| name == session).unwrap() as u32;
    // A network template of some length, the uid, the set, the tag and the
    // fields, and for an interval its start and end.
    let history = |code: u32, uid: u32| {
        let mut args = 1i32.to_le_bytes().to_vec();
        args.extend([0x5a; 44]);
        args.extend(uid.to_le_bytes());
        args.extend([0; 12]);
        if code == 9 {
            args.extend([0; 16]);
        }
        catalog.subject(id, code, &args, &[10100], &[])
    };
    for code in [8, 9] {
        assert_eq!(history(code, 10100), None);
        assert!(history(code, 10200).is_some());
    }
}

#[test]
fn fixed_codes_have_the_rules_of_their_watched_methods() {
    for (interface, method, _, rule) in FIXED {
        let id = WATCHED
            .iter()
            .position(|(name, _)| name == interface)
            .unwrap();
        match watched_method(id, method) {
            Some((_, watched)) => assert_eq!(watched, *rule, "{interface}/{method}"),
            // Followed only to keep track of a sensor, and never stored.
            None => assert_eq!(*method, SET_EVENT_RATE),
        }
    }
}
