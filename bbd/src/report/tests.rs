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
            let (sql, uids) = files_query(conn, uids, since, false, None).unwrap();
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
    let (sql, uids) = files_query(conn, &[10100, 10200], 0, true, None).unwrap();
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
