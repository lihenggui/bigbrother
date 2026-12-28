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

use super::*;
use crate::{
    record::{MODE_CALL, MODE_CONNECT, MODE_EXEC, MODE_PROBE, MODE_QUERY, MODE_READ},
    store::{Counters, Writer},
    topic,
};

#[test]
fn files_queries_read_only_the_hours_of_their_apps() {
    let dir = std::env::temp_dir().join(format!("bbd-test-files-plan-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    writer.record(
        10100,
        "com.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        100,
        0,
    );
    writer.flush(&Counters::default(), 100).unwrap();
    let reader = Reader::open(&db).unwrap();
    let conn = reader.connection();
    for since in [0, 90] {
        for uids in [&[10100][..], &[10100, 10200]] {
            let (sql, uids) = files_query(conn, uids, since, false, None, None).unwrap();
            let mut plan = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}")).unwrap();
            let params = [
                Value::from(since),
                Value::Null,
                Value::Null,
                Value::Null,
                Value::from(10),
                Value::from(0),
                Value::Null,
            ];
            let steps: Vec<String> = plan
                .query_map(params_from_iter(params.iter().chain(&uids)), |row| {
                    row.get(3)
                })
                .unwrap()
                .collect::<rusqlite::Result<_>>()
                .unwrap();
            let access: Vec<_> = steps
                .iter()
                .filter(|step| step.contains(" access "))
                .collect();
            assert!(
                !access.is_empty()
                    && access
                        .iter()
                        .all(|step| step.contains("USING PRIMARY KEY (hour=? AND uid=?")),
                "{steps:?}"
            );
        }
    }
    conn.set_limit(Limit::SQLITE_LIMIT_VARIABLE_NUMBER, 8)
        .unwrap();
    let fallback = files(&reader, &[10100, 10200], &[], None, None, None, 0, 10, 0).unwrap();
    assert_eq!(fallback.len(), 1);
    assert_eq!(fallback[0].uid, 10100);
    assert!(
        files(&reader, &[10200, 10300], &[], None, None, None, 0, 10, 0)
            .unwrap()
            .is_empty()
    );
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_search_over_a_few_apps_looks_up_the_matching_paths() {
    let dir = std::env::temp_dir().join(format!("bbd-few-apps-plan-{}", std::process::id()));
    let db = dir.join("bb.db");
    let writer = Writer::open(&db).unwrap();
    let reader = Reader::open(&db).unwrap();
    let conn = reader.connection();
    let (sql, uids) = files_query(conn, &[10100, 10200], 0, true, None, None).unwrap();
    let params = [
        Value::from(0),
        Value::Null,
        Value::Null,
        Value::from("jpg".to_owned()),
        Value::from(10),
        Value::from(0),
        Value::Null,
    ];
    let steps: Vec<String> = conn
        .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
        .unwrap()
        .query_map(params_from_iter(params.iter().chain(&uids)), |row| {
            row.get(3)
        })
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap();
    assert!(
        steps.iter().any(
            |step| step.contains("SEARCH access USING INDEX access_path (path_id=? AND uid=?)")
        ),
        "{steps:?}"
    );
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn file_rows_tell_on_which_days_and_hours_an_access_succeeded_or_failed() {
    let dir = std::env::temp_dir().join(format!("bbd-test-occasions-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    let now = clock::now();
    let hour = now - now % HOUR;
    let path = "/storage/emulated/0/DCIM/a.jpg";
    // In the current hour, twice in the one before, then 36 hours, five
    // days and a hundred days before.
    for (ago, ok) in [
        (0, true),
        (1, true),
        (HOUR - 1, true),
        (36 * HOUR - 5, false),
        (5 * DAY, true),
        (100 * DAY, true),
    ] {
        writer.record(
            10100,
            "com.a",
            Category::Storage,
            path.into(),
            MODE_READ,
            ok,
            hour - ago,
            0,
        );
    }
    writer.flush(&Counters::default(), now).unwrap();
    let reader = Reader::open(&db).unwrap();
    // One app's rows, and a search of every app, which reads its page
    // hour by hour.
    for (uids, contains) in [(&[10100][..], None), (&[][..], Some("dcim"))] {
        let rows = files(&reader, uids, &[], None, None, contains, 0, 10, 0).unwrap();
        assert_eq!(rows.len(), 1);
        let row = &rows[0];
        // The last bit stands for everything older.
        let older = 1 << 62;
        assert_eq!(row.ok_days, 1 | 1 << 5 | older);
        assert_eq!(row.fail_days, 1 << 1);
        assert_eq!(row.ok_hours, 1 | 1 << 1 | older);
        assert_eq!(row.fail_hours, 1 << 36);
    }
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn commands_and_destinations_are_counted_and_explained() {
    let dir = std::env::temp_dir().join(format!("bbd-test-kinds-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 5_000_000 * 3600;
    for (cat, subject, mode, ok) in [
        (Category::Command, "exec:su", MODE_EXEC, false),
        (
            Category::Command,
            "exec:getprop ro.serialno",
            MODE_EXEC,
            true,
        ),
        (
            Category::Network,
            "net://127.0.0.1:5555",
            MODE_CONNECT,
            true,
        ),
        (Category::Personal, "content://sms/inbox", MODE_QUERY, true),
        (
            Category::Service,
            "binder:android.content.IClipboard/getPrimaryClip",
            MODE_CALL,
            true,
        ),
    ] {
        w.record(10100, "com.a", cat, subject.into(), mode, ok, t, 0);
    }
    w.flush(&Counters::default(), t).unwrap();

    let r = Reader::open(&db).unwrap();
    let apps = apps(&r, 0).unwrap();
    assert_eq!(
        (
            apps[0].command,
            apps[0].network,
            apps[0].personal,
            apps[0].service
        ),
        (2, 1, 1, 1)
    );
    assert_eq!(
        apps[0].topics,
        [
            "clipboard",
            "local_ports",
            "messages",
            "root_check",
            "system_properties"
        ]
    );
    let commands = files(
        &r,
        &[10100],
        &[Category::Command],
        None,
        None,
        None,
        0,
        10,
        0,
    )
    .unwrap();
    let su = commands.iter().find(|c| c.path == "exec:su").unwrap();
    assert_eq!((su.mode, su.ok, su.fail), (MODE_EXEC, 0, 1));
    assert_eq!(su.topic, Some("root_check"));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn the_timeline_lists_what_clipboard_and_sensor_entries_hold() {
    let dir = std::env::temp_dir().join(format!("bbd-timeline-subjects-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 1_000_000 * 3600;
    let read = "binder:android.content.IClipboard/getPrimaryClip".to_string();
    let write = "binder:android.content.IClipboard/setPrimaryClip".to_string();
    let sv = Category::Service;
    for (path, ts) in [(&read, t + 1), (&read, t + 2), (&write, t + 3)] {
        w.record(10100, "com.a", sv, path.clone(), MODE_CALL, true, ts, 0);
    }
    let refused = "appop:android:read_clipboard".to_string();
    w.record(
        10100,
        "com.a",
        Category::Permission,
        refused.clone(),
        MODE_READ,
        false,
        t + 4,
        0,
    );
    let mac = "/sys/class/net/wlan0/address".to_string();
    w.record(
        10100,
        "com.a",
        Category::Device,
        mac,
        MODE_READ,
        true,
        t + 5,
        0,
    );
    w.flush(&Counters::default(), t + 10).unwrap();
    let r = Reader::open(&db).unwrap();
    let page = timeline(&r, 0, t + 3600, 100).unwrap();
    let subjects = |cat: &str| {
        page.entries
            .iter()
            .find(|e| e.cat == cat)
            .unwrap()
            .subjects
            .as_ref()
            .map(|s| {
                s.iter()
                    .map(|s| (s.path.as_str(), s.ok, s.fail))
                    .collect::<Vec<_>>()
            })
    };
    assert_eq!(
        subjects("service"),
        Some(vec![(read.as_str(), 2, 0), (write.as_str(), 1, 0)])
    );
    assert_eq!(subjects("permission"), Some(vec![(refused.as_str(), 0, 1)]));
    // Not for other kinds, whose records the title already describes.
    assert_eq!(subjects("device"), None);
    drop(r);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn timeline_groups_by_hour_app_and_kind() {
    let dir = std::env::temp_dir().join(format!("bbd-timeline-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 1_000_000 * 3600;
    record_timeline_window(&mut w, t);
    let r = Reader::open(&db).unwrap();

    let page = timeline(&r, 0, t + 7200, 100).unwrap();
    assert!(page.next_before.is_none());
    let summary: Vec<_> = page
        .entries
        .iter()
        .map(|e| (e.hour_ts, e.uid, e.cat, e.topic, e.paths, e.files_read))
        .collect();
    assert_eq!(
        summary,
        vec![
            (t + 3600, 10200, "storage", None, 1, 0),
            // Within an hour, most recent activity first.
            (t, 10100, "device", Some(crate::topic::MAC_ADDRESS), 1, 0),
            (t, 10100, "storage", None, 3, 2),
        ]
    );
    let files = &page.entries[2];
    // The folder of what was read, not of what was only probed.
    assert_eq!(files.folder.as_deref(), Some("DCIM"));
    assert_eq!(files.modes, MODE_READ | MODE_PROBE);
    assert_eq!((page.entries[1].ok, page.entries[1].fail), (0, 1));

    // `before` leaves out the hours that start at or after it.
    let earlier = timeline(&r, 0, t + 3600, 100).unwrap();
    assert_eq!(earlier.entries.len(), 2);
    // `since` leaves out the hours that ended before it.
    assert_eq!(
        timeline(&r, t + 3600, t + 7200, 100).unwrap().entries.len(),
        1
    );

    // A page ends once the limit is reached, and says where to go on.
    let mut w = Writer::open(&db).unwrap();
    let old = t - 3 * 24 * 3600;
    w.record(
        10100,
        "com.a",
        Category::Storage,
        "/storage/emulated/0/DCIM/old.jpg".into(),
        MODE_READ,
        true,
        old,
        0,
    );
    w.flush(&Counters::default(), t + 3700).unwrap();
    let first = timeline(&r, 0, t + 7200, 1).unwrap();
    assert_eq!(first.entries.len(), 1);
    assert_eq!(first.next_before, Some(t + 3600));
    // The rest of an hour comes with it, even past the limit.
    let second = timeline(&r, 0, t + 3600, 1).unwrap();
    assert_eq!(second.entries.len(), 2);
    assert_eq!(second.next_before, Some(t));
    // Hours without records are passed over.
    let third = timeline(&r, 0, t, 1).unwrap();
    assert_eq!(third.entries.len(), 1);
    assert_eq!(third.entries[0].hour_ts, old - old.rem_euclid(3600));
    assert!(third.next_before.is_none());

    // An empty range is an empty page.
    assert!(
        timeline(&r, t + 7200, t + 9000, 10)
            .unwrap()
            .entries
            .is_empty()
    );
    drop(r);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn files_of_a_topic_are_picked_before_the_page_is_cut() {
    let dir = std::env::temp_dir().join(format!("bbd-topic-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let mac = "/sys/class/net/wlan0/address";
    // A system entry no topic names, as an older daemon may have stored.
    let unnamed = "/proc/unnamed";
    assert_eq!(rules::topic_of(unnamed), None);
    for (cat, path, ts) in [
        (Category::Device, mac, 100),
        (Category::System, unnamed, 200),
        (Category::Storage, "/storage/emulated/0/a.jpg", 300),
        (Category::Storage, "/storage/emulated/0/b.jpg", 400),
    ] {
        w.record(10100, "com.a", cat, path.into(), MODE_READ, true, ts, 0);
    }
    w.flush(&Counters::default(), 500).unwrap();
    let r = Reader::open(&db).unwrap();
    let paths = |uids: &[u32], topic, contains, since, offset| -> Vec<String> {
        files(&r, uids, &[], Some(topic), None, contains, since, 1, offset)
            .unwrap()
            .into_iter()
            .map(|row| row.path)
            .collect()
    };
    for since in [0, 50] {
        for uids in [&[10100][..], &[]] {
            assert_eq!(paths(uids, topic::MAC_ADDRESS, None, since, 0), [mac]);
            assert!(paths(uids, topic::MAC_ADDRESS, None, since, 1).is_empty());
            // A record without a topic is found by its path.
            assert_eq!(paths(uids, unnamed, None, since, 0), [unnamed]);
            assert_eq!(
                paths(uids, topic::MAC_ADDRESS, Some("WLAN0"), since, 0),
                [mac]
            );
            assert!(paths(uids, topic::MAC_ADDRESS, Some("jpg"), since, 0).is_empty());
        }
    }
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

fn record_timeline_window(w: &mut Writer, t: i64) {
    let st = Category::Storage;
    // Hour 0: two photos read, one Download file only probed, and a
    // look at the MAC address.
    for (path, mode, ts) in [
        ("/storage/emulated/0/DCIM/a.jpg", MODE_READ, t + 10),
        ("/storage/emulated/0/DCIM/b.jpg", MODE_READ, t + 20),
        ("/storage/emulated/0/Download/c.pdf", MODE_PROBE, t + 30),
    ] {
        w.record(10100, "com.a", st, path.into(), mode, true, ts, 0);
    }
    let mac = "/sys/class/net/wlan0/address".to_string();
    w.record(
        10100,
        "com.a",
        Category::Device,
        mac,
        MODE_READ,
        false,
        t + 40,
        0,
    );
    // Hour 1: another app's probe only.
    w.record(
        10200,
        "com.b",
        st,
        "/storage/emulated/0/Music".into(),
        MODE_PROBE,
        true,
        t + 3600 + 5,
        0,
    );
    w.flush(&Counters::default(), t + 3700).unwrap();
}

fn assert_second_matching_app(reader: &Reader, since: i64) {
    let page = files(
        reader,
        &[10100, 10200],
        &[Category::Storage],
        None,
        Some("/storage/emulated/0/DCIM"),
        Some("IMG"),
        since,
        1,
        1,
    )
    .unwrap();
    assert_eq!(page.len(), 1);
    assert_eq!(page[0].uid, 10200);
}

#[test]
fn files_are_filtered_by_text_category_and_app() {
    let dir = std::env::temp_dir().join(format!("bbd-contains-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 1_000_000 * 3600;
    for (uid, pkg, path) in [
        (10100, "com.a", "/storage/emulated/0/DCIM/IMG_1.jpg"),
        (10200, "com.b", "/storage/emulated/0/DCIM/IMG_1.jpg"),
        (10200, "com.b", "/storage/emulated/0/Music/a.mp3"),
    ] {
        w.record(
            uid,
            pkg,
            Category::Storage,
            path.into(),
            MODE_READ,
            true,
            t,
            0,
        );
    }
    w.flush(&Counters::default(), t + 10).unwrap();
    let r = Reader::open(&db).unwrap();
    let search = |uids: &[u32], cats: &[Category], text| {
        files(&r, uids, cats, None, None, Some(text), 0, 10, 0).unwrap()
    };
    let found = search(&[], &[], "img_1");
    let mut uids: Vec<u32> = found.iter().map(|f| f.uid).collect();
    uids.sort_unstable();
    assert_eq!(uids, vec![10100, 10200]);
    assert!(search(&[], &[], "nothing").is_empty());
    assert_second_matching_app(&r, 0);
    assert_second_matching_app(&r, t - 1);

    // Several categories at once, as the search asks for files and the
    // media library together.
    let mut w = Writer::open(&db).unwrap();
    let images = "content://media/external/images/media".to_string();
    w.record(
        10100,
        "com.a",
        Category::Provider,
        images,
        MODE_QUERY,
        true,
        t,
        40,
    );
    w.record(
        10100,
        "com.a",
        Category::System,
        "/proc/media".into(),
        MODE_READ,
        true,
        t,
        0,
    );
    w.flush(&Counters::default(), t + 20).unwrap();
    let both = search(&[], &[Category::Storage, Category::Provider], "media");
    assert_eq!(both.len(), 1);
    assert_eq!(both[0].cat, "provider");

    // Several apps at once, as the search asks for the apps it shows.
    let mine = search(&[10100, 10300], &[], "img_1");
    assert_eq!(mine.iter().map(|f| f.uid).collect::<Vec<_>>(), [10100]);
    assert!(search(&[10300], &[], "img_1").is_empty());
    drop(r);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn timeline_picks_package_deterministically_regardless_of_path_id_order() {
    let dir = std::env::temp_dir().join(format!("bbd-test-tlpkg-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 2_000_000 * 3600 + 10;
    // Intern `/z` before `/a` so `/z` gets the lower path_id, with lower pkg name.
    w.record(
        10100,
        "com.a",
        Category::Storage,
        "/storage/emulated/0/DCIM/z.jpg".into(),
        MODE_READ,
        true,
        t,
        0,
    );
    w.flush(&Counters::default(), t).unwrap();
    w.record(
        10100,
        "com.z",
        Category::Storage,
        "/storage/emulated/0/DCIM/a.jpg".into(),
        MODE_READ,
        true,
        t,
        0,
    );
    w.flush(&Counters::default(), t + 1).unwrap();

    let r = Reader::open(&db).unwrap();
    let tl = timeline(&r, 0, t + 3600, 10).unwrap();
    assert_eq!(tl.entries.len(), 1);
    assert_eq!(tl.entries[0].pkg, "com.z");
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn summaries_count_each_path_once_across_modes_and_hours() {
    let dir = std::env::temp_dir().join(format!("bbd-distinct-path-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    for (ts, pkg, mode, ok) in [
        (100, "com.z", MODE_PROBE, true),
        (3700, "com.a", MODE_READ, false),
        (7300, "com.a", MODE_READ, true),
    ] {
        w.record(
            10100,
            pkg,
            Category::Storage,
            "/storage/emulated/0/DCIM/a.jpg".into(),
            mode,
            ok,
            ts,
            0,
        );
    }
    w.record(
        10100,
        "com.a",
        Category::Storage,
        "/storage/emulated/0/Music/b.mp3".into(),
        MODE_PROBE,
        true,
        7500,
        0,
    );
    w.flush(&Counters::default(), 7500).unwrap();
    let r = Reader::open(&db).unwrap();
    let result = apps(&r, 0).unwrap();
    let row = &result[0];
    assert_eq!(
        (row.storage, row.files_read, row.ok, row.fail),
        (2, 1, 3, 1)
    );
    // The probed file that was also opened counts as read only.
    assert_eq!(row.files_found, 1);
    assert_eq!((row.pkg.as_str(), row.last_ts), ("com.z", 7500));
    assert_eq!(row.folder_count, 1);
    assert_eq!(row.folders, ["DCIM"]);
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn summaries_tell_what_an_app_obtained_apart_from_what_it_was_refused() {
    let dir = std::env::temp_dir().join(format!("bbd-obtained-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    for (cat, path, mode, ok) in [
        (Category::System, "/proc/cpuinfo", MODE_READ, true),
        (
            Category::Device,
            "/sys/block/mmcblk0/device/cid",
            MODE_READ,
            false,
        ),
        // Refused once and obtained once is obtained.
        (
            Category::Device,
            "/sys/class/net/eth0/address",
            MODE_READ,
            false,
        ),
        (
            Category::Device,
            "/sys/class/net/eth0/address",
            MODE_READ,
            true,
        ),
        (
            Category::Storage,
            "/storage/emulated/0/Movies/vcam.mp4",
            MODE_PROBE,
            false,
        ),
        (
            Category::Storage,
            "/storage/emulated/0/Music/b.mp3",
            MODE_PROBE,
            true,
        ),
        // A request with no record of a refusal counts as obtained, as
        // the reply is not seen; one the system refused does not.
        (
            Category::Service,
            "binder:android.content.pm.IPackageManager/getInstalledPackages",
            MODE_CALL,
            true,
        ),
        (
            Category::Service,
            "binder:android.content.IClipboard/getPrimaryClip",
            MODE_CALL,
            true,
        ),
        (
            Category::Permission,
            "appop:android:read_clipboard",
            MODE_READ,
            false,
        ),
    ] {
        w.record(10100, "com.a", cat, path.into(), mode, ok, 100, 0);
    }
    w.flush(&Counters::default(), 100).unwrap();
    let r = Reader::open(&db).unwrap();
    let row = &apps(&r, 0).unwrap()[0];
    assert_eq!(
        row.topics,
        [
            topic::CLIPBOARD,
            topic::CPU_MODEL,
            topic::DEVICE_SERIAL,
            topic::INSTALLED_APPS,
            topic::MAC_ADDRESS
        ]
    );
    assert_eq!(
        row.obtained,
        [topic::CPU_MODEL, topic::INSTALLED_APPS, topic::MAC_ADDRESS]
    );
    // A file that was not there was not found.
    assert_eq!((row.storage, row.files_read, row.files_found), (2, 0, 1));
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_request_a_refusal_and_a_success_each_change_what_an_app_obtained() {
    let dir = std::env::temp_dir().join(format!("bbd-asked-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let r = Reader::open(&db).unwrap();
    let request = "binder:android.content.IClipboard/getPrimaryClip";
    let answer = "appop:android:read_clipboard";
    // An hour apart: what an app is told of depends on all its rows.
    for (hour, cat, path, mode, ok, obtained) in [
        (1, Category::Service, request, MODE_CALL, true, true),
        (2, Category::Permission, answer, MODE_READ, false, false),
        (3, Category::Permission, answer, MODE_READ, true, true),
    ] {
        w.record(10100, "com.a", cat, path.into(), mode, ok, hour * 3600, 0);
        w.flush(&Counters::default(), hour * 3600).unwrap();
        let app = &apps(&r, 0).unwrap()[0];
        assert_eq!(app.topics, [topic::CLIPBOARD]);
        assert_eq!(!app.obtained.is_empty(), obtained, "hour {hour}");
    }
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn reports_use_only_the_part_of_the_hour_inside_the_range() {
    let dir = std::env::temp_dir().join(format!("bbd-range-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let path = "/storage/emulated/0/DCIM/a.jpg";
    for (ts, ok) in [(100, true), (1800, false), (2500, false)] {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            path.into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
        w.flush(&Counters::default(), ts).unwrap();
    }
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Music/b.mp3".into(),
        MODE_READ,
        true,
        3700,
        0,
    );
    // Read before the range starts and refused within it.
    for (ts, ok) in [(100, true), (2000, false)] {
        w.record(
            10200,
            "com.example.b",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), 3700).unwrap();
    let r = Reader::open(&db).unwrap();
    let apps = apps(&r, 1800).unwrap();
    assert_eq!((apps[0].files_read, apps[0].ok, apps[0].fail), (1, 1, 2));
    // The file read before the range is neither read nor found within it.
    assert_eq!(apps[0].files_found, 0);
    assert_eq!(apps[1].topics, [topic::MAC_ADDRESS]);
    assert!(apps[1].obtained.is_empty());
    assert_eq!(apps[0].folders, ["Music"]);
    let rows = files(&r, &[10100], &[], None, None, None, 1800, 50, 0).unwrap();
    assert_eq!((rows[1].first_ts, rows[1].ok, rows[1].fail), (1800, 0, 2));
    let page = timeline(&r, 1800, 5400, 10).unwrap();
    let first = &page.entries[1];
    assert_eq!(
        (first.first_ts, first.files_read, first.ok, first.fail),
        (1800, 0, 0, 2)
    );
    drop((w, r));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_split_hour_with_evicted_seconds_reports_only_proven_outcomes() {
    let dir = std::env::temp_dir().join(format!("bbd-evicted-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    for (uid, first, last) in [
        (10100, true, true),
        (10200, false, true),
        (10300, false, false),
    ] {
        for (ts, ok) in [(100, first), (2000, last)] {
            w.record(
                uid,
                "com.example.a",
                Category::Provider,
                "content://media/test".into(),
                MODE_QUERY,
                ok,
                ts,
                20,
            );
        }
    }
    w.flush(&Counters::default(), 2000).unwrap();
    rusqlite::Connection::open(&db)
        .unwrap()
        .execute("DELETE FROM detail", [])
        .unwrap();
    let r = Reader::open(&db).unwrap();
    let rows = files(&r, &[], &[], None, None, None, 1800, 50, 0).unwrap();
    assert_eq!(
        rows.iter()
            .map(|x| (x.uid, x.ok, x.fail, x.items, x.first_ts))
            .collect::<Vec<_>>(),
        [(10100, 1, 0, 0, 2000), (10300, 0, 1, 0, 2000)]
    );
    assert_eq!(apps(&r, 0).unwrap().len(), 3);
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn short_summaries_do_not_scan_older_hours() {
    let dir = std::env::temp_dir().join(format!("bbd-window-plan-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    for hour in 1..=720 {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/a.jpg".into(),
            MODE_READ,
            true,
            hour * 3600,
            0,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/DCIM/a.jpg".into(),
        MODE_READ,
        false,
        719 * 3600 + 10,
        0,
    );
    w.flush(&Counters::default(), 720 * 3600).unwrap();
    let r = Reader::open(&db).unwrap();
    let since = 719 * 3600 + 1;
    let sql = apps::rows_sql(since);
    let mut stmt = r.connection().prepare(&sql).unwrap();
    let mut rows = stmt.query(params![since]).unwrap();
    while rows.next().unwrap().is_some() {}
    drop(rows);
    assert_eq!(
        stmt.get_status(rusqlite::StatementStatus::FullscanStep),
        0,
        "{sql}"
    );
    drop(stmt);

    // A miss on a single interned path must not walk 720 hourly records.
    let (sql, uids) = search::key_query(r.connection(), &[]).unwrap();
    let mut stmt = r.connection().prepare(&sql).unwrap();
    let args = [
        Value::from(0),
        Value::Null,
        Value::Null,
        Value::from("absent".to_owned()),
    ];
    {
        let mut rows = stmt
            .query(params_from_iter(args.iter().chain(&uids)))
            .unwrap();
        assert!(rows.next().unwrap().is_none());
    }
    let steps = stmt.get_status(rusqlite::StatementStatus::VmStep);
    assert!(steps < 720, "a miss took {steps} SQLite steps");
    drop(stmt);
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn all_time_summaries_read_the_clustered_rows_without_timestamp_lookups() {
    let dir = std::env::temp_dir().join(format!("bbd-all-plan-{}", std::process::id()));
    let db = dir.join("bb.db");
    let w = Writer::open(&db).unwrap();
    let r = Reader::open(&db).unwrap();
    let sql = apps::rows_sql(0);
    let mut plan = r
        .connection()
        .prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
        .unwrap();
    let steps = plan
        .query_map(params![0], |row| row.get(3))
        .unwrap()
        .collect::<rusqlite::Result<Vec<String>>>()
        .unwrap();
    assert!(steps.iter().any(|s| s == "SCAN access"), "{steps:?}");
    drop(plan);
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn global_search_finds_the_newest_keys_without_grouping_the_history() {
    let dir = std::env::temp_dir().join(format!("bbd-key-plan-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    for hour in 1..=720 {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/a.jpg".into(),
            MODE_READ,
            true,
            hour * 3600,
            0,
        );
    }
    w.flush(&Counters::default(), 720 * 3600).unwrap();
    let r = Reader::open(&db).unwrap();
    let (sql, uids) = search::key_query(r.connection(), &[]).unwrap();
    let mut stmt = r.connection().prepare(&sql).unwrap();
    let args = [
        Value::from(0),
        Value::Null,
        Value::Null,
        Value::from("DCIM".to_owned()),
    ];
    {
        let mut rows = stmt
            .query(params_from_iter(args.iter().chain(&uids)))
            .unwrap();
        assert!(rows.next().unwrap().is_some());
    }
    let steps = stmt.get_status(rusqlite::StatementStatus::VmStep);
    assert!(steps < 720, "the first match took {steps} SQLite steps");
    drop(stmt);
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

fn record_search_history(w: &mut Writer, t: i64) {
    let a = "content://images/a";
    let b = "content://images/b";
    let provider = Category::Provider;
    // Insert b first so path IDs do not agree with the requested name order.
    for (uid, path, mode, cat, ts) in [
        (10200, b, MODE_QUERY, provider, t),
        (10200, a, MODE_QUERY, provider, t),
        (10100, a, MODE_QUERY, provider, t),
        (10100, a, MODE_READ, provider, t),
        (10100, a, MODE_QUERY, provider, t + 3600),
        (10100, a, MODE_QUERY, provider, t + 7200),
        (10100, a, MODE_QUERY, Category::Personal, t + 10800),
        (10300, a, MODE_QUERY, provider, t + 12000),
        (
            10100,
            "content://other/images",
            MODE_QUERY,
            provider,
            t + 13000,
        ),
    ] {
        w.record(uid, "com.a", cat, path.into(), mode, true, ts, 5);
    }
    w.record(
        10100,
        "com.z",
        provider,
        a.into(),
        MODE_QUERY,
        false,
        100,
        23,
    );
    w.flush(&Counters::default(), t + 14000).unwrap();
}

#[test]
fn search_pages_preserve_ties_totals_and_filters_across_sparse_hours() {
    let dir = std::env::temp_dir().join(format!("bbd-search-pages-{}", std::process::id()));
    let db = dir.join("bb.db");
    let mut w = Writer::open(&db).unwrap();
    let t = 19_000 * 3600;
    record_search_history(&mut w, t);
    let r = Reader::open(&db).unwrap();
    let query = |limit, offset| {
        files(
            &r,
            &[10100, 10200, 10400, 10500, 10600, 10700, 10800, 10900],
            &[Category::Provider],
            None,
            Some("content://images/"),
            Some("IMAGES"),
            0,
            limit,
            offset,
        )
        .unwrap()
    };
    let expected = query(300, 0);
    assert_eq!(expected.len(), 4);
    let first = &expected[0];
    assert_eq!(
        (first.uid, first.mode, first.ok, first.fail),
        (10100, MODE_QUERY, 3, 1)
    );
    assert_eq!(
        (first.pkg.as_str(), first.first_ts, first.last_ts),
        ("com.z", 100, t + 7200)
    );
    for variables in [100, 8] {
        r.connection()
            .set_limit(Limit::SQLITE_LIMIT_VARIABLE_NUMBER, variables)
            .unwrap();
        for (limit, offset) in [(0, 0), (1, 0), (1, 1), (3, 1), (20, 0), (5, 4), (1, 8)] {
            let page = query(limit, offset);
            let slice: Vec<_> = expected
                .iter()
                .skip(offset as usize)
                .take(limit as usize)
                .collect();
            assert_eq!(
                serde_json::to_value(page).unwrap(),
                serde_json::to_value(slice).unwrap()
            );
        }
    }
    drop((r, w));
    std::fs::remove_dir_all(dir).unwrap();
}

const CONTACTS: &str = "content://com.android.contacts/contacts";
const READ_CLIPBOARD: &str = "binder:android.content.IClipboard/getPrimaryClip";
const WRITE_CLIPBOARD: &str = "binder:android.content.IClipboard/setPrimaryClip";
const OWN_FILE: &str = "/storage/emulated/0/DCIM/own.jpg";
const PICKED_FILE: &str = "/storage/emulated/0/Download/picked.pdf";
const PICKED: Mode = MODE_READ | crate::record::MODE_VIA_PROVIDER;
const SET: Mode = MODE_CALL | crate::record::MODE_WRITE;

/// What an app did, some of it before its isolation was in force at 1000.
/// Contacts are asked for once before and once after. No item keeps from the
/// app what it finds out by running a program.
#[rustfmt::skip]
const RECORDS: [(Category, &str, Mode, bool, i64); 11] = [
    (Category::Service, READ_CLIPBOARD, MODE_CALL, true, 1500),
    (Category::Permission, "appop:android:camera", MODE_READ, false, 1500),
    (Category::Personal, CONTACTS, MODE_QUERY, true, 900),
    (Category::Personal, CONTACTS, MODE_QUERY, true, 1600),
    (Category::Storage, OWN_FILE, MODE_READ, true, 1500),
    (Category::Storage, PICKED_FILE, PICKED, true, 1500),
    (Category::Service, WRITE_CLIPBOARD, SET, true, 5000),
    (Category::Provider, "content://media/external/images", MODE_QUERY, true, 1500),
    (Category::Provider, "content://media/external/video", MODE_QUERY, false, 1500),
    (Category::Provider, "content://com.example.tree/tree", MODE_QUERY, true, 1500),
    (Category::Command, "exec:pm list packages", MODE_EXEC, true, 1500),
];

/// [`RECORDS`] of an isolated app, and the same of one that is not.
fn isolated_reader(name: &str) -> (std::path::PathBuf, Reader) {
    let dir = std::env::temp_dir().join(format!("bbd-test-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    for uid in [10100, 10200] {
        for (cat, path, mode, ok, at) in RECORDS {
            writer.record(uid, "com.a", cat, path.into(), mode, ok, at, 0);
        }
    }
    writer.flush(&Counters::default(), 5000).unwrap();
    let held = [
        "clipboard",
        "camera",
        "contacts",
        "storage",
        "files",
        "installed_apps",
    ];
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![crate::store::HeldSpan {
            uid: 10100,
            items: held.iter().map(ToString::to_string).collect(),
            started: 1000,
            ended: None,
        }]);
    (dir, reader)
}

#[test]
fn apps_tell_what_isolation_withheld_from_what_was_obtained() {
    let (dir, reader) = isolated_reader("withheld-apps");
    let rows = apps(&reader, 0).unwrap();
    let isolated = rows.iter().find(|app| app.uid == 10100).unwrap();
    assert_eq!(isolated.withheld, [topic::CAMERA, topic::CLIPBOARD]);
    assert!(isolated.obtained.contains(&topic::CONTACTS));
    assert!(!isolated.obtained.contains(&topic::CLIPBOARD));
    assert_eq!((isolated.files_read, isolated.files_withheld), (1, 1));
    assert_eq!(isolated.folders, ["Download"]);
    let other = rows.iter().find(|app| app.uid == 10200).unwrap();
    assert!(other.withheld.is_empty() && other.obtained.contains(&topic::CLIPBOARD));
    assert_eq!((other.files_read, other.files_withheld), (2, 0));
    assert_eq!(
        (isolated.collections_read, isolated.collections_withheld),
        (1, 2)
    );
    assert_eq!((other.collections_read, other.collections_withheld), (2, 0));
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn an_answer_with_data_counts_as_obtained_whatever_was_in_force() {
    let dir = std::env::temp_dir().join(format!("bbd-test-answered-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    for (cat, path, mode, items) in [
        (Category::Permission, "appop:android:camera", MODE_READ, 0),
        (Category::Personal, CONTACTS, MODE_QUERY, 12),
        (
            Category::Provider,
            "content://media/external/images",
            MODE_QUERY,
            3,
        ),
    ] {
        writer.record(10100, "com.a", cat, path.into(), mode, true, 1500, items);
    }
    writer.flush(&Counters::default(), 1500).unwrap();
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![crate::store::HeldSpan {
            uid: 10100,
            items: ["camera", "contacts", "storage"].map(String::from).into(),
            started: 1000,
            ended: Some(2000),
        }]);
    let app = &apps(&reader, 0).unwrap()[0];
    assert_eq!(app.obtained, [topic::CAMERA, topic::CONTACTS]);
    assert!(app.withheld.is_empty());
    assert_eq!((app.collections_read, app.collections_withheld), (1, 0));
    let rows = files(&reader, &[10100], &[], None, None, None, 0, 10, 0).unwrap();
    assert!(
        rows.iter()
            .all(|row| !row.withheld && row.obtained_ts.is_none())
    );
    let page = timeline(&reader, 0, 6000, 100).unwrap();
    assert!(page.entries.iter().all(|row| !row.withheld));
    let query = AppTimelineQuery {
        uid: 10100,
        since: 0,
        until: 6000,
        cursor: None,
        limit: 100,
        include_activity: false,
    };
    let page = app_timeline(&reader, query).unwrap();
    assert!(page.entries.len() == 3 && page.entries.iter().all(|row| !row.withheld));
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn part_of_an_hour_in_which_a_query_returned_something_counts_as_obtained() {
    let dir = std::env::temp_dir().join(format!("bbd-test-part-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    let images = "content://media/external/images";
    let video = "content://media/external/video";
    let picked = "content://media/picker/0/item";
    for (path, mode, at, items) in [
        (images, MODE_QUERY, 1200, 1),
        (images, MODE_QUERY, 2000, 800),
        (video, MODE_QUERY, 1200, 0),
        (video, MODE_QUERY, 2000, 0),
        (picked, PICKED, 2000, 0),
    ] {
        writer.record(
            10100,
            "com.a",
            Category::Provider,
            path.into(),
            mode,
            true,
            at,
            items,
        );
    }
    writer.flush(&Counters::default(), 3000).unwrap();
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![crate::store::HeldSpan {
            uid: 10100,
            items: ["storage".to_owned()].into(),
            started: 1000,
            ended: Some(3000),
        }]);
    for since in [0, 1500] {
        let app = &apps(&reader, since).unwrap()[0];
        assert_eq!((app.collections_read, app.collections_withheld), (2, 1));
        let rows = files(&reader, &[10100], &[], None, None, None, since, 10, 0).unwrap();
        let mut found: Vec<_> = rows
            .iter()
            .map(|row| (row.path.as_str(), row.items, row.withheld))
            .collect();
        found.sort_unstable();
        // How much was returned is not known for part of the hour.
        let most = if since == 0 { 800 } else { 0 };
        assert_eq!(
            found,
            [(images, most, false), (video, 0, true), (picked, 0, false)]
        );
        let query = AppTimelineQuery {
            uid: 10100,
            since,
            until: 6000,
            cursor: None,
            limit: 100,
            include_activity: false,
        };
        for row in app_timeline(&reader, query).unwrap().entries {
            assert_eq!(row.withheld, row.sample_path.as_deref() == Some(video));
        }
    }
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn files_tell_when_something_was_last_obtained_and_last_withheld() {
    let dir = std::env::temp_dir().join(format!("bbd-test-last-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    let clipboard = "binder:android.content.IClipboard/getPrimaryClip";
    let location = "binder:android.location.ILocationManager/getLastLocation";
    let camera = "appop:android:camera";
    for (cat, path, mode, ok, at) in [
        // In the hour in which the isolation came into force.
        (Category::Service, clipboard, MODE_CALL, true, 1000),
        (Category::Service, clipboard, MODE_CALL, true, 1800),
        (Category::Service, clipboard, MODE_CALL, true, 2500),
        // Withheld, and obtained again after the isolation ended.
        (Category::Service, location, MODE_CALL, true, 2500),
        (Category::Service, location, MODE_CALL, true, 9000),
        // Refused since, by the system.
        (Category::Permission, camera, MODE_READ, true, 1000),
        (Category::Permission, camera, MODE_READ, false, 9000),
    ] {
        writer.record(10100, "com.a", cat, path.into(), mode, ok, at, 0);
    }
    writer.flush(&Counters::default(), 9000).unwrap();
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![crate::store::HeldSpan {
            uid: 10100,
            items: ["clipboard", "location"].map(String::from).into(),
            started: 2000,
            ended: Some(4000),
        }]);
    let rows = files(&reader, &[10100], &[], None, None, None, 0, 10, 0).unwrap();
    let last = |path: &str| {
        let row = rows.iter().find(|row| row.path == path).unwrap();
        (row.withheld, row.obtained_ts, row.withheld_ts)
    };
    assert_eq!(last(clipboard), (false, Some(1000), Some(2500)));
    assert_eq!(last(location), (false, None, None));
    assert_eq!(last(camera), (false, Some(1000), None));

    // The history tells of each time on its own, whichever paths it is of.
    for paths in [&[clipboard][..], &[clipboard, location]] {
        let paths: Vec<_> = paths.iter().map(|path| (*path).to_owned()).collect();
        let withheld: Vec<_> = history(&reader, 10100, &paths, 0, None)
            .unwrap()
            .into_iter()
            .map(|row| (row.ts, row.withheld))
            .filter(|&(ts, _)| ts < 9000)
            .collect();
        assert_eq!(withheld[0], (2500, true));
        assert_eq!(
            withheld[withheld.len() - 2..],
            [(1800, false), (1000, false)]
        );
    }
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn files_and_timelines_mark_the_requests_that_got_nothing() {
    let (dir, reader) = isolated_reader("withheld-rows");
    let marked = |uid| -> Vec<String> {
        let rows = files(&reader, &[uid], &[], None, None, None, 0, 100, 0).unwrap();
        let mut paths: Vec<_> = rows
            .into_iter()
            .filter(|row| row.withheld)
            .map(|row| row.path)
            .collect();
        paths.sort();
        paths
    };
    assert_eq!(
        marked(10100),
        [
            "/storage/emulated/0/DCIM/own.jpg",
            "appop:android:camera",
            "binder:android.content.IClipboard/getPrimaryClip",
            "content://media/external/images",
            "content://media/external/video",
        ]
    );
    assert!(marked(10200).is_empty());
    let contacts = |uid| {
        let rows = files(&reader, &[uid], &[], None, None, None, 0, 100, 0).unwrap();
        let row = rows
            .into_iter()
            .find(|row| row.topic == Some(topic::CONTACTS))
            .unwrap();
        (row.withheld, row.obtained_ts, row.last_ts)
    };
    // Got before the isolation, and asked for again after.
    assert_eq!(contacts(10100), (false, Some(900), 1600));
    assert_eq!(contacts(10200), (false, None, 1600));

    let page = timeline(&reader, 0, 6000, 100).unwrap();
    let mut topics: Vec<_> = page
        .entries
        .iter()
        .filter(|row| row.withheld)
        .map(|row| (row.uid, row.hour_ts, row.topic))
        .collect();
    topics.sort();
    assert_eq!(
        topics,
        [
            (10100, 0, Some(topic::CAMERA)),
            (10100, 0, Some(topic::CLIPBOARD))
        ]
    );

    let query = AppTimelineQuery {
        uid: 10100,
        since: 0,
        until: 6000,
        cursor: None,
        limit: 100,
        include_activity: false,
    };
    let mut entries: Vec<_> = app_timeline(&reader, query)
        .unwrap()
        .entries
        .into_iter()
        .filter(|row| row.withheld)
        .map(|row| (row.topic, row.first_ts))
        .collect();
    entries.sort();
    // The two times it asked for contacts are entries of their own.
    assert_eq!(
        entries,
        [
            // The media library's collections.
            (None, 1500),
            (None, 1500),
            (Some(topic::CAMERA), 1500),
            (Some(topic::CLIPBOARD), 1500),
            (Some(topic::CONTACTS), 1600),
        ]
    );
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

/// Successful accesses of one app, some of whose items were in force since
/// `started`.
fn reader_with(
    name: &str,
    records: &[(Category, &str, Mode, i64)],
    items: &[&str],
    started: i64,
) -> (std::path::PathBuf, Reader) {
    let dir = std::env::temp_dir().join(format!("bbd-test-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    for &(cat, path, mode, at) in records {
        writer.record(10100, "com.a", cat, path.into(), mode, true, at, 0);
    }
    writer.flush(&Counters::default(), 9000).unwrap();
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![crate::store::HeldSpan {
            uid: 10100,
            items: items.iter().map(ToString::to_string).collect(),
            started,
            ended: None,
        }]);
    (dir, reader)
}

/// The entries of the app's own timeline as the paths they name and whether
/// they were withheld.
fn told_apart(reader: &Reader) -> Vec<(Vec<String>, bool)> {
    let query = AppTimelineQuery {
        uid: 10100,
        since: 0,
        until: 9000,
        cursor: None,
        limit: 100,
        include_activity: false,
    };
    let mut entries: Vec<_> = app_timeline(reader, query)
        .unwrap()
        .entries
        .into_iter()
        .map(|row| {
            let subjects = row.subjects.unwrap_or_default();
            let mut paths: Vec<_> = subjects.into_iter().map(|subject| subject.path).collect();
            paths.sort();
            (paths, row.withheld)
        })
        .collect();
    entries.sort();
    entries
}

#[test]
fn a_file_found_before_isolation_and_opened_during_it_is_not_obtained() {
    let photo = "/storage/emulated/0/DCIM/photo.jpg";
    let other = "/storage/emulated/0/Download/list.txt";
    let found = (Category::Storage, photo, MODE_PROBE, 1000);
    let opened = (Category::Storage, photo, MODE_READ, 2000);
    let (dir, reader) = reader_with("found-first", &[found, opened], &["files"], 1500);
    let app = &apps(&reader, 0).unwrap()[0];
    assert_eq!((app.files_read, app.files_withheld), (0, 1));
    let row = &timeline(&reader, 0, 9000, 100).unwrap().entries[0];
    assert_eq!((row.files_read, row.withheld), (1, true));
    assert_eq!(row.folder.as_deref(), Some("DCIM"));
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();

    // So close together that the app's timeline has one entry for both.
    let at_once = [
        (Category::Storage, photo, MODE_PROBE, 1450),
        (Category::Storage, photo, MODE_READ, 1550),
    ];
    let (dir, reader) = reader_with("found-just-before", &at_once, &["files"], 1500);
    assert_eq!(told_apart(&reader), [(vec![photo.to_owned()], true)]);
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();

    // Another file was opened before.
    let read = (Category::Storage, other, MODE_READ, 1000);
    let (dir, reader) = reader_with("read-first", &[found, opened, read], &["files"], 1500);
    let app = &apps(&reader, 0).unwrap()[0];
    assert_eq!((app.files_read, app.files_withheld), (1, 1));
    let row = &timeline(&reader, 0, 9000, 100).unwrap().entries[0];
    assert_eq!((row.files_read, row.withheld), (1, false));
    assert_eq!(row.folder.as_deref(), Some("Download"));
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn an_app_that_an_isolated_one_may_see_is_not_withheld() {
    let friend = "binder:android.content.pm.IPackageManager/getPackageInfo#com.friend";
    // The daemon had yet to hear that it was installed.
    let new_friend = "binder:android.content.pm.IPackageManager/getPackageInfo#!com.newfriend";
    let stranger = "binder:android.content.pm.IPackageManager/getPackageInfo#com.stranger";
    let list = "binder:android.content.pm.IPackageManager/getInstalledPackages";
    let records =
        [friend, new_friend, stranger, list].map(|path| (Category::Service, path, MODE_CALL, 2000));
    let items = [
        "installed_apps",
        "visible:com.friend",
        "visible:com.newfriend",
    ];
    let (dir, reader) = reader_with("visible", &records, &items, 1000);
    let rows = files(&reader, &[10100], &[], None, None, None, 0, 10, 0).unwrap();
    let mut obtained: Vec<_> = rows
        .iter()
        .filter(|row| !row.withheld)
        .map(|row| row.path.as_str())
        .collect();
    obtained.sort_unstable();
    assert_eq!(obtained, [new_friend, friend]);
    assert!(apps(&reader, 0).unwrap()[0].withheld.is_empty());
    assert_eq!(
        told_apart(&reader),
        [
            (vec![list.to_owned(), stranger.to_owned()], true),
            (vec![new_friend.to_owned()], false),
            (vec![friend.to_owned()], false),
        ]
    );
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_clipboard_write_is_told_apart_from_the_read_that_was_withheld() {
    let records = [
        (Category::Service, READ_CLIPBOARD, MODE_CALL, 2000),
        (Category::Service, WRITE_CLIPBOARD, SET, 2010),
    ];
    let (dir, reader) = reader_with("clipboard-both", &records, &["clipboard"], 1000);
    let entries = told_apart(&reader);
    assert_eq!(
        entries,
        [
            (vec![READ_CLIPBOARD.to_owned()], true),
            (vec![WRITE_CLIPBOARD.to_owned()], false),
        ]
    );
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_photo_opened_during_isolation_does_not_hide_the_contacts_read_before() {
    let records = [
        (Category::Personal, CONTACTS, MODE_QUERY, 1000),
        (Category::Personal, CONTACTS, MODE_READ, 2000),
    ];
    let (dir, reader) = reader_with("contact-photo", &records, &["contacts"], 1500);
    let app = &apps(&reader, 0).unwrap()[0];
    assert_eq!(
        (&app.obtained[..], app.withheld.len()),
        (&[topic::CONTACTS][..], 0)
    );
    drop(reader);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn a_refusal_counts_as_withheld_only_if_all_came_during_isolation() {
    let dir = std::env::temp_dir().join(format!("bbd-test-refusals-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    let (cat, camera) = (Category::Permission, "appop:android:camera");
    for (uid, at) in [(10100, 1000), (10100, 6000), (10200, 6000)] {
        writer.record(uid, "com.a", cat, camera.into(), MODE_READ, false, at, 0);
    }
    writer.flush(&Counters::default(), 9000).unwrap();
    let span = |uid| crate::store::HeldSpan {
        uid,
        items: ["camera".to_owned()].into(),
        started: 5000,
        ended: None,
    };
    let reader = Reader::open(&db)
        .unwrap()
        .with_held(vec![span(10100), span(10200)]);
    for (uid, withheld) in [(10100, false), (10200, true)] {
        let rows = files(&reader, &[uid], &[], None, None, None, 0, 10, 0).unwrap();
        assert_eq!((rows.len(), rows[0].withheld), (1, withheld));
        let apps = apps(&reader, 0).unwrap();
        let app = apps.iter().find(|app| app.uid == uid).unwrap();
        assert_eq!((app.withheld.len() == 1, app.obtained.len()), (withheld, 0));
    }
    drop((reader, writer));
    std::fs::remove_dir_all(dir).unwrap();
}
