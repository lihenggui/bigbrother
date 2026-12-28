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

use std::{
    collections::HashSet,
    io::ErrorKind,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
};

use rusqlite::StatementStatus;

use super::{
    activity::full_hours_sql,
    expand::{EXPAND_HOUR_SQL, MAX_HOUR_EVENT_ROWS, MAX_HOUR_KEYS},
    overflow::{CLIPPED_OVERFLOW_SQL, OVERFLOW_FIRST_SQL, OVERFLOW_TIE_SQL, WHOLE_PREFIX_SQL},
    rows::MAX_SUBJECTS,
    *,
};
use crate::{
    record::{Category, MODE_CALL, MODE_DIR, MODE_ISOLATED, MODE_PROBE, MODE_QUERY, MODE_READ},
    store::{Counters, Writer, detail},
    topic,
};

fn evict_detail_where(conn: &Connection, pred: impl Fn(i64) -> bool) {
    let detail_rows: Vec<(i64, u32, i64, Mode, Vec<u8>)> = conn
        .prepare("SELECT hour, uid, path_id, mode, data FROM detail")
        .unwrap()
        .query_map([], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        })
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap();
    for (hour, uid, path_id, mode, blob) in detail_rows {
        let kept: Vec<_> = detail::decode(hour, &blob)
            .unwrap()
            .into_iter()
            .filter(|o| !pred(o.ts))
            .collect();
        if kept.is_empty() {
            conn.execute(
                "DELETE FROM detail WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
                params![hour, uid, path_id, mode],
            )
            .unwrap();
        } else {
            let new_blob = detail::encode(hour, &kept).unwrap();
            conn.execute(
                "UPDATE detail SET data = ?5
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
                params![hour, uid, path_id, mode, new_blob],
            )
            .unwrap();
        }
    }
    let singletons: Vec<(i64, u32, i64, Mode, i64)> = conn
        .prepare("SELECT hour, uid, path_id, mode, first_ts FROM access WHERE implicit = 1")
        .unwrap()
        .query_map([], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        })
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap();
    for (hour, uid, path_id, mode, ts) in singletons {
        if pred(ts) {
            conn.execute(
                "UPDATE access SET implicit = 0
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
                params![hour, uid, path_id, mode],
            )
            .unwrap();
        }
    }
}

static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

struct TempDb {
    dir: PathBuf,
    db: PathBuf,
}

impl TempDb {
    fn new(name: &str) -> Self {
        let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir =
            std::env::temp_dir().join(format!("bbd-apptl-{name}-{}-{seq}", std::process::id()));
        remove_dir_if_exists(&dir);
        let db = dir.join("bb.db");
        Self { dir, db }
    }

    fn path(&self) -> &Path {
        &self.db
    }
}

impl Drop for TempDb {
    fn drop(&mut self) {
        remove_dir_if_exists(&self.dir);
    }
}

fn remove_dir_if_exists(dir: &Path) {
    if let Err(err) = std::fs::remove_dir_all(dir)
        && err.kind() != ErrorKind::NotFound
    {
        panic!("remove_dir_all({}): {err}", dir.display());
    }
}

fn query(uid: u32, since: i64, until: i64, limit: u16) -> AppTimelineQuery<'static> {
    AppTimelineQuery {
        uid,
        since,
        until,
        cursor: None,
        limit,
        include_activity: false,
    }
}

fn collect_all_pages(
    reader: &Reader,
    uid: u32,
    since: i64,
    until: i64,
    limit: u16,
    max_bytes: usize,
) -> Vec<AppTimelineRow> {
    let mut all = Vec::new();
    let mut cursor: Option<String> = None;
    let mut pages = 0usize;
    loop {
        pages += 1;
        assert!(pages < 600, "pagination did not terminate");
        let page = app_timeline_internal(
            reader,
            AppTimelineQuery {
                uid,
                since,
                until,
                cursor: cursor.as_deref(),
                limit,
                include_activity: false,
            },
            max_bytes,
            || {},
        )
        .unwrap();
        assert!(!page.stale_cursor);
        assert_eq!((page.since, page.until), (since, until));
        assert!(page.entries.len() <= usize::from(limit));
        if cursor.is_some() {
            assert_ne!(page.next_cursor, cursor, "cursor must make progress");
        }
        all.extend(page.entries);
        match page.next_cursor {
            Some(next) => cursor = Some(next),
            None => break,
        }
    }
    all
}

fn assert_plan_no_temp_sort(conn: &Connection, sql: &str, args: &[i64], expected_index: &str) {
    let mut stmt = conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}")).unwrap();
    let steps: Vec<String> = stmt
        .query_map(rusqlite::params_from_iter(args.iter()), |row| row.get(3))
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap();
    assert!(
        steps.iter().any(|s| s.contains(expected_index)),
        "expected {expected_index} in {steps:?}"
    );
    assert!(
        steps.iter().all(|s| !s.contains("USE TEMP B-TREE")),
        "unexpected temp B-tree sort in {steps:?}"
    );
}

#[test]
fn query_plans_seek_the_hours_of_an_app_without_temp_sorts() {
    let tmp = TempDb::new("plans");
    let mut w = Writer::open(tmp.path()).unwrap();
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        HOUR + 10,
        0,
    );
    w.flush(&Counters::default(), HOUR + 20).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let conn = r.connection();
    assert_plan_no_temp_sort(
        conn,
        EXPAND_HOUR_SQL,
        &[1, 10100, 0, 2 * HOUR],
        "USING PRIMARY KEY (hour=? AND uid=?)",
    );
    assert_plan_no_temp_sort(
        conn,
        OVERFLOW_FIRST_SQL,
        &[10100, HOUR, 2 * HOUR, 1],
        "USING COVERING INDEX access_last (last_ts>? AND last_ts<?)",
    );
    assert_plan_no_temp_sort(
        conn,
        OVERFLOW_TIE_SQL,
        &[10100, HOUR + 10, 1, 10, 1],
        "USING COVERING INDEX access_last (last_ts=? AND (hour,uid,path_id,mode)<(?,?,?,?))",
    );
    assert_plan_no_temp_sort(
        conn,
        WHOLE_PREFIX_SQL,
        &[10100, HOUR + 10, 2 * HOUR, 1, 10, 1],
        "USING COVERING INDEX access_last ((last_ts,hour,uid,path_id,mode)>(?,?,?,?,?) AND last_ts<?)",
    );
    assert_plan_no_temp_sort(
        conn,
        CLIPPED_OVERFLOW_SQL,
        &[1, 10100, HOUR, 2 * HOUR],
        "USING PRIMARY KEY (hour=? AND uid=?)",
    );
    assert_plan_no_temp_sort(
        conn,
        &full_hours_sql(),
        &[10100, 0, 2],
        "USING PRIMARY KEY (hour=? AND uid=?)",
    );
}

fn seed_gap_and_root_files(w: &mut Writer, h: i64, clip_read: &str, clip_write: &str) {
    for (path, ts) in [
        (clip_read, h + 10),
        (clip_write, h + 70),
        (clip_read, h + 129),
        (clip_read, h + 190),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Service,
            path.into(),
            MODE_CALL,
            true,
            ts,
            0,
        );
    }
    for (path, mode, ts) in [
        ("/storage/emulated/0/a.txt", MODE_READ, h + 200),
        ("/storage/emulated/0/b.txt", MODE_READ, h + 205),
        ("/storage/emulated/0/Download", MODE_DIR, h + 206),
        ("/storage/emulated/0/DCIM/1.jpg", MODE_READ, h + 207),
        ("/storage/emulated/0/DCIM/2.jpg", MODE_PROBE, h + 208),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            path.into(),
            mode,
            true,
            ts,
            0,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ | MODE_ISOLATED,
        true,
        h + 210,
        0,
    );
    w.flush(&Counters::default(), h + 300).unwrap();
}

#[test]
fn coalesces_at_exact_60s_gap_and_groups_root_files_safely() {
    let tmp = TempDb::new("gap");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = 1_000_000 * HOUR;
    let clip_read = "binder:android.content.IClipboard/getPrimaryClip";
    let clip_write = "binder:android.content.IClipboard/setPrimaryClip";
    seed_gap_and_root_files(&mut w, h, clip_read, clip_write);

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, 0, h + HOUR, 100)).unwrap();
    assert_eq!(page.next_cursor, None);
    let summary: Vec<_> = page
        .entries
        .iter()
        .map(|e| {
            (
                e.first_ts - h,
                e.last_ts - h,
                e.topic.or(e.folder.as_deref()),
                e.modes & MODE_ISOLATED != 0,
                e.paths,
                e.files_read,
            )
        })
        .collect();
    assert_eq!(
        summary,
        [
            (210, 210, Some(topic::CPU_MODEL), true, 1, 0),
            (200, 208, Some("DCIM"), false, 5, 3),
            (190, 190, Some(topic::CLIPBOARD), false, 1, 0),
            (10, 129, Some(topic::CLIPBOARD), false, 2, 0),
        ]
    );
    let ids: HashSet<&str> = page.entries.iter().map(|e| e.id.as_str()).collect();
    assert_eq!(ids.len(), page.entries.len());
    assert!(
        page.entries
            .iter()
            .all(|e| e.granularity == Granularity::Burst)
    );
    let storage = &page.entries[1];
    assert_eq!(
        storage.sample_path.as_deref(),
        Some("/storage/emulated/0/DCIM/1.jpg")
    );
    assert_eq!(storage.folders, Some(vec!["DCIM".into()]));
    assert_eq!(storage.folder_count, Some(1));
    // Opened files come strictly before looked-for paths in storage subjects.
    let storage_paths: Vec<&str> = storage
        .subjects
        .as_deref()
        .unwrap()
        .iter()
        .map(|s| s.path.as_str())
        .collect();
    assert_eq!(
        storage_paths,
        [
            "/storage/emulated/0/DCIM/1.jpg",
            "/storage/emulated/0/a.txt",
            "/storage/emulated/0/b.txt",
            "/storage/emulated/0/DCIM/2.jpg",
            "/storage/emulated/0/Download",
        ]
    );
    assert_eq!(page.entries[0].sample_path, None);
    assert_eq!(
        page.entries[3].subjects,
        Some(vec![
            SubjectCount {
                path: clip_read.into(),
                ok: 2,
                fail: 0
            },
            SubjectCount {
                path: clip_write.into(),
                ok: 1,
                fail: 0
            },
        ])
    );
}

fn apply_eviction_and_legacy_row(db: &Path, h: i64) {
    let conn = Connection::open(db).unwrap();
    // Evict detail for the oldest 10 DCIM rows in hour h, plus hour h+1's ts = h + HOUR + 10.
    conn.execute(
        "DELETE FROM detail
         WHERE (hour, uid, path_id, mode) IN (
             SELECT hour, uid, path_id, mode FROM detail
             WHERE hour = ?1
             ORDER BY path_id, mode
             LIMIT 10
         )",
        [h / HOUR],
    )
    .unwrap();
    evict_detail_where(&conn, |ts| ts == h + HOUR + 10);
    conn.execute(
        "INSERT INTO path (path) VALUES ('/storage/emulated/0/Music/legacy.mp3')",
        [],
    )
    .unwrap();
    let legacy_id: i64 = conn
        .query_row(
            "SELECT id FROM path WHERE path = '/storage/emulated/0/Music/legacy.mp3'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    let pkg_id: i64 = conn
        .query_row(
            "SELECT id FROM package WHERE name = 'com.example.a'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    conn.execute(
        "INSERT INTO access
             (hour, uid, pkg_id, cat, path_id, mode, ok, fail, first_ts, last_ts, items, implicit)
         VALUES (?1, 10100, ?2, ?3, ?4, ?5, 2, 0, ?6, ?7, 0, 0)",
        params![
            h / HOUR,
            pkg_id,
            i64::from(Category::Storage.code()),
            legacy_id,
            MODE_READ,
            h + 120,
            h + 150
        ],
    )
    .unwrap();
}

fn seed_eviction_and_legacy_fixture(db: &Path, h: i64) {
    let mut w = Writer::open(db).unwrap();
    for i in 0..12 {
        let path = format!("/storage/emulated/0/DCIM/img_{i:02}.jpg");
        for ts in [h + 100, h + 200] {
            w.record(
                10100,
                "com.example.a",
                Category::Storage,
                path.clone(),
                MODE_READ,
                true,
                ts,
                0,
            );
        }
    }
    w.record(
        10200,
        "com.example.b",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        h + 100,
        0,
    );
    for (ts, ok) in [(h + HOUR + 10, true), (h + HOUR + 500, false)] {
        w.record(
            10100,
            "com.example.a",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + HOUR + 600).unwrap();
    drop(w);
    apply_eviction_and_legacy_row(db, h);
    let mut w = Writer::open(db).unwrap();
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/version".into(),
        MODE_READ,
        true,
        h + 50,
        0,
    );
    w.flush(&Counters::default(), h + HOUR + 700).unwrap();
}

#[test]
fn preserves_all_observations_under_partial_eviction_multi_uid_late_arrivals_and_legacy_rows() {
    let tmp = TempDb::new("evict");
    let h = 1_000_000 * HOUR;
    seed_eviction_and_legacy_fixture(tmp.path(), h);

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, 0, h + 2 * HOUR, 100)).unwrap();

    let mac = page
        .entries
        .iter()
        .find(|e| e.topic == Some(topic::MAC_ADDRESS))
        .unwrap();
    assert_eq!(mac.granularity, Granularity::Hour);
    assert_eq!(mac.hour_ts, Some(h + HOUR));
    assert_eq!((mac.ok, mac.fail), (1, 1));

    let storage = page
        .entries
        .iter()
        .find(|e| e.cat == Category::Storage.as_str())
        .unwrap();
    assert_eq!(storage.granularity, Granularity::Hour);
    assert_eq!(
        (storage.paths, storage.files_read, storage.ok),
        (13, 13, 26)
    );
    assert_eq!(storage.folder.as_deref(), Some("DCIM"));
    assert_eq!(storage.folders, Some(vec!["DCIM".into(), "Music".into()]));
    assert_eq!(storage.folder_count, Some(2));

    let kernel = page
        .entries
        .iter()
        .find(|e| e.topic == Some(topic::KERNEL_VERSION))
        .unwrap();
    assert_eq!(kernel.granularity, Granularity::Burst);
    assert_eq!(
        (kernel.first_ts, kernel.last_ts, kernel.ok),
        (h + 50, h + 50, 1)
    );
}

fn seed_clipped_and_provider_fixture(db: &Path, h: i64) {
    let mut w = Writer::open(db).unwrap();
    for (ts, items) in [
        (h + HOUR + 10, 1),
        (h + HOUR + 200, 800),
        (h + HOUR + 400, 3),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Provider,
            "content://media/external/images/media".into(),
            MODE_QUERY,
            true,
            ts,
            items,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::Provider,
        "content://media/external/video/media".into(),
        MODE_QUERY,
        true,
        h + HOUR + 500,
        42,
    );
    for (ts, ok) in [(h + 100, true), (h + 2000, false)] {
        w.record(
            10100,
            "com.example.a",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
    }
    for ts in [h + 2 * HOUR + 200, h + 2 * HOUR + 900] {
        w.record(
            10100,
            "com.example.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + 3 * HOUR).unwrap();
    drop(w);
    evict_detail_where(&Connection::open(db).unwrap(), |ts| {
        ts < h + HOUR || ts >= h + 2 * HOUR
    });
}

#[test]
fn enforces_mid_hour_since_and_until_and_attributes_items_honestly() {
    let tmp = TempDb::new("clip");
    let h = 1_000_000 * HOUR;
    seed_clipped_and_provider_fixture(tmp.path(), h);

    let r = Reader::open(tmp.path()).unwrap();
    let since = h + 1800;
    let until = h + 2 * HOUR + 500;
    let page = app_timeline(&r, query(10100, since, until, 100)).unwrap();

    let cpu = page
        .entries
        .iter()
        .find(|e| e.topic == Some(topic::CPU_MODEL))
        .unwrap();
    assert_eq!(cpu.granularity, Granularity::Hour);
    assert_eq!(
        (cpu.first_ts, cpu.last_ts, cpu.ok),
        (h + 2 * HOUR + 200, h + 2 * HOUR + 200, 1)
    );
    assert!(
        page.entries
            .iter()
            .all(|e| e.topic != Some(topic::MAC_ADDRESS))
    );

    let images: Vec<_> = page
        .entries
        .iter()
        .filter(|e| e.sample_path.as_deref() == Some("content://media/external/images/media"))
        .collect();
    assert_eq!(images.len(), 3);
    assert!(images.iter().all(|e| e.items.is_none()));

    let video = page
        .entries
        .iter()
        .find(|e| e.sample_path.as_deref() == Some("content://media/external/video/media"))
        .unwrap();
    assert_eq!(video.items, Some(42));

    let all = collect_all_pages(&r, 10100, since, until, 2, MAX_RESPONSE_BYTES);
    assert_eq!(all, page.entries);
}

#[test]
fn preserves_proven_clipped_endpoint_and_degrades_partial_eviction_to_hourly() {
    let tmp = TempDb::new("clipped-evict");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // Uniform-success key at 3610, 3690, 3910; evict 3610 and query [3600, 3800).
    for ts in [h + 10, h + 90, h + 310] {
        w.record(
            10100,
            "com.example.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();
    drop(w);

    evict_detail_where(&Connection::open(tmp.path()).unwrap(), |ts| ts == h + 10);

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: h,
            until: h + 200,
            cursor: None,
            limit: 10,
            include_activity: true,
        },
    )
    .unwrap();
    assert_eq!(page.entries.len(), 1);
    let row = &page.entries[0];
    assert_eq!(row.granularity, Granularity::Hour);
    assert_eq!(row.hour_ts, Some(h));
    assert_eq!(
        (row.first_ts, row.last_ts, row.ok, row.fail),
        (h + 10, h + 90, 2, 0)
    );
    assert_eq!(
        page.activity,
        Some(vec![ActivityBucket {
            hour_ts: h,
            ok: 2,
            fail: 0
        }])
    );
}

#[test]
fn attributes_items_accurately_for_mixed_clipped_and_multi_burst_keys() {
    let tmp = TempDb::new("items-mix");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // Contacts collection (clipped by until=h+300, hourly max 200) shares burst
    // with Contact data collection (whole, max 3) under topic "contacts".
    for (path, ts, items) in [
        ("content://com.android.contacts/contacts", h + 220, 200),
        ("content://com.android.contacts/contacts", h + 350, 200),
        ("content://com.android.contacts/data", h + 222, 3),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Provider,
            path.into(),
            MODE_QUERY,
            true,
            ts,
            items,
        );
    }
    // Single-burst query with items=42 alongside an unrelated open op (items=0)
    // spanning two bursts in the same provider topic ("calendar").
    w.record(
        10100,
        "com.example.a",
        Category::Provider,
        "content://com.android.calendar/events".into(),
        MODE_QUERY,
        true,
        h + 10,
        42,
    );
    for ts in [h + 12, h + 150] {
        w.record(
            10100,
            "com.example.a",
            Category::Provider,
            "content://com.android.calendar/events".into(),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, h, h + 300, 100)).unwrap();

    let contacts = page
        .entries
        .iter()
        .find(|e| e.topic == Some(topic::CONTACTS))
        .unwrap();
    assert_eq!(contacts.granularity, Granularity::Burst);
    assert_eq!(contacts.items, None);

    let cal_early = page
        .entries
        .iter()
        .find(|e| e.topic == Some(topic::CALENDAR) && e.first_ts == h + 10)
        .unwrap();
    assert_eq!(cal_early.items, Some(42));
}

#[test]
fn pages_deterministically_and_ignores_post_until_writes_for_ordinary_cursors() {
    let tmp = TempDb::new("cursor");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = 1_000_000 * HOUR;
    for offset in [10, 100, 200, 300] {
        w.record(
            10100,
            "com.example.a",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            true,
            h + offset,
            0,
        );
    }
    w.flush(&Counters::default(), h + 350).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let until = h + 350;
    let full = app_timeline(&r, query(10100, 0, until, 100)).unwrap();
    assert_eq!(full.entries.len(), 4);
    assert_eq!(
        collect_all_pages(&r, 10100, 0, until, 1, MAX_RESPONSE_BYTES),
        full.entries
    );
    assert_eq!(collect_all_pages(&r, 10100, 0, until, 100, 1), full.entries);

    let p1 = app_timeline(&r, query(10100, 0, until, 2)).unwrap();
    let mid_cursor = p1.next_cursor.clone().unwrap();
    assert!(mid_cursor.contains(":o:"));

    // Post-`until` write to the same key must NOT invalidate the frozen cursor.
    w.record(
        10100,
        "com.example.a",
        Category::Device,
        "/sys/class/net/wlan0/address".into(),
        MODE_READ,
        true,
        until + 50,
        0,
    );
    w.flush(&Counters::default(), until + 60).unwrap();

    let p2 = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: 0,
            until,
            cursor: Some(&mid_cursor),
            limit: 10,
            include_activity: false,
        },
    )
    .unwrap();
    assert!(!p2.stale_cursor);
    assert_eq!(p2.entries, full.entries[2..]);

    // A genuine in-range arrival inside `[since, until)` invalidates the cursor.
    w.record(
        10100,
        "com.example.a",
        Category::Device,
        "/sys/class/net/wlan0/address".into(),
        MODE_READ,
        true,
        h + 250,
        0,
    );
    w.flush(&Counters::default(), until + 70).unwrap();
    let stale = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: 0,
            until,
            cursor: Some(&mid_cursor),
            limit: 10,
            include_activity: false,
        },
    )
    .unwrap();
    assert!(stale.stale_cursor);
    assert!(stale.entries.is_empty());
    assert_eq!(stale.next_cursor, None);
}

fn query_with_cursor<'a>(
    uid: u32,
    since: i64,
    until: i64,
    cursor: &'a str,
    limit: u16,
) -> AppTimelineQuery<'a> {
    AppTimelineQuery {
        uid,
        since,
        until,
        cursor: Some(cursor),
        limit,
        include_activity: false,
    }
}

#[test]
fn rejects_malformed_out_of_range_and_exhausted_cursors_without_panicking() {
    let tmp = TempDb::new("bad-cursor");
    let mut w = Writer::open(tmp.path()).unwrap();
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        HOUR + 10,
        0,
    );
    w.flush(&Counters::default(), HOUR + 20).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    assert!(app_timeline(&r, query(10100, 0, i64::MAX, 10)).is_err());

    let bad_tokens = [
        "v1:10200:0:7200:1:h",
        "v1:10100:0:7200:2:h",
        "v1:10100:3600:7200:0:h",
        "v1:10100:0:7200:99999999999999999:h",
        "v1:10100:0:7200:1:o:0:0000000000000000",
        "v1:10100:0:7200:1:o:1:000000000000000A",
        "v1:10100:+0:7200:1:h",
        "v1:10100:0:7200:1:k:-1:1:1:0000000000000000:1:0000000000000000:0000000000000000",
        "v1:10100:0:7200:1:k:3610:0:1:0000000000000000:1:0000000000000000:0000000000000000",
        "v1:10100:0:7200:1:k:3610:-5:1:0000000000000000:1:0000000000000000:0000000000000000",
        "v1:10100:0:7200:1:k:3610:1:1:0000000000000000:0:0000000000000000:0000000000000000",
        "v1:10100:0:7200:1:k:7200:1:1:0000000000000000:1:0000000000000000:0000000000000000",
    ];
    for tok in bad_tokens {
        assert!(
            app_timeline(&r, query_with_cursor(10100, 0, 7200, tok, 10)).is_err(),
            "expected error for {tok}"
        );
    }

    let fp = match expand::expand_hour(r.connection(), 10100, 1, 0, 2 * HOUR, &InForce::default())
        .unwrap()
    {
        expand::ExpandOutcome::Normal { fingerprint, .. } => fingerprint,
        expand::ExpandOutcome::Oversized => panic!("expected normal hour"),
    };
    let exhausted = format!("v1:10100:0:{}:1:o:1:{fp:016x}", 2 * HOUR);
    let res = app_timeline(&r, query_with_cursor(10100, 0, 2 * HOUR, &exhausted, 10)).unwrap();
    assert!(res.stale_cursor && res.entries.is_empty());

    let bogus_k = format!(
        "v1:10100:0:{}:1:k:{}:1:1:0000000000000000:1:0000000000000000:0000000000000000",
        2 * HOUR,
        HOUR + 10
    );
    let res_k = app_timeline(&r, query_with_cursor(10100, 0, 2 * HOUR, &bogus_k, 10)).unwrap();
    assert!(res_k.stale_cursor);
}

#[test]
fn degrades_oversized_hours_to_keyset_overflow_and_continues_to_older_hours() {
    let tmp = TempDb::new("overflow");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = 1_000_000 * HOUR;

    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        h + 50,
        0,
    );
    let total_dense = MAX_HOUR_KEYS + 15;
    for i in 0..total_dense {
        let ts = if i % 2 == 0 {
            h + HOUR + 100
        } else {
            h + HOUR + 200
        };
        w.record(
            10100,
            "com.example.a",
            Category::Provider,
            format!("content://media/external/file/{i:05}"),
            MODE_QUERY,
            true,
            ts,
            5,
        );
    }
    w.flush(&Counters::default(), h + 2 * HOUR).unwrap();
    drop(w);

    let r = Reader::open(tmp.path()).unwrap();
    let all = collect_all_pages(&r, 10100, 0, h + 2 * HOUR, 250, MAX_RESPONSE_BYTES);
    assert_eq!(all.len(), total_dense + 1);
    assert!(
        all[..total_dense]
            .iter()
            .all(|e| e.granularity == Granularity::Hour && e.hour_ts == Some(h + HOUR))
    );
    let distinct_ids: HashSet<&str> = all.iter().map(|e| e.id.as_str()).collect();
    assert_eq!(distinct_ids.len(), all.len());
    let last = all.last().unwrap();
    assert_eq!(last.granularity, Granularity::Burst);
    assert_eq!(last.topic, Some(topic::CPU_MODEL));
}

fn seed_upper_clipped_overflow(w: &mut Writer, h: i64, b_count: usize) {
    for ts in [h + 10, h + 590] {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            "/storage/emulated/0/Download/key_a.bin".into(),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    for i in 0..b_count {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/key_b_{i:04}.bin"),
            MODE_READ,
            true,
            h + 300,
            0,
        );
    }
    w.flush(&Counters::default(), h + 600).unwrap();
}

#[test]
fn oversized_upper_clipped_hour_orders_by_effective_ts_and_survives_post_until_writes() {
    let tmp = TempDb::new("clipped-overflow");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    let until = h + 400;
    let b_count = MAX_HOUR_KEYS;
    seed_upper_clipped_overflow(&mut w, h, b_count);

    let r = Reader::open(tmp.path()).unwrap();
    let baseline = collect_all_pages(&r, 10100, h, until, 300, MAX_RESPONSE_BYTES);
    assert_eq!(baseline.len(), b_count + 1);
    for pair in baseline.windows(2) {
        assert!(pair[0].last_ts >= pair[1].last_ts);
    }
    assert_eq!(
        baseline.last().unwrap().sample_path.as_deref(),
        Some("/storage/emulated/0/Download/key_a.bin")
    );
    assert_eq!(baseline.last().unwrap().last_ts, h + 10);

    // Append post-`until` writes to unconsumed keys between EVERY page.
    let mut cursor: Option<String> = None;
    let mut live_collected = Vec::new();
    let mut step = 0usize;
    loop {
        let q = match cursor.as_deref() {
            Some(c) => query_with_cursor(10100, h, until, c, 300),
            None => query(10100, h, until, 300),
        };
        let page = app_timeline(&r, q).unwrap();
        assert!(!page.stale_cursor);
        live_collected.extend(page.entries);
        let Some(next) = page.next_cursor else {
            break;
        };
        cursor = Some(next);
        let target = (step * 250 + 50).min(b_count - 1);
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/key_b_{target:04}.bin"),
            MODE_READ,
            true,
            h + 600 + step as i64,
            0,
        );
        w.flush(&Counters::default(), h + 700 + step as i64)
            .unwrap();
        step += 1;
    }
    assert_eq!(live_collected, baseline);
}

#[test]
fn sparse_timestamp_tie_falls_back_cleanly_without_losing_rows() {
    let tmp = TempDb::new("sparse-tie");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // Two keys tied at the top timestamp separated by >512 non-tie PK rows.
    let total = MAX_HOUR_KEYS + 10;
    for i in 0..total {
        let ts = if i == 5 || i == total - 1 {
            h + 3000
        } else {
            h + 100 + (i as i64 % 500)
        };
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/sp_{i:04}.bin"),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + 3500).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, 2 * HOUR, 1)).unwrap();
    assert_eq!(p1.entries[0].last_ts, h + 3000);
    let p2 = app_timeline(
        &r,
        query_with_cursor(10100, h, 2 * HOUR, p1.next_cursor.as_deref().unwrap(), 1),
    )
    .unwrap();
    assert_eq!(p2.entries[0].last_ts, h + 3000);
    assert_ne!(p1.entries[0].id, p2.entries[0].id);

    let all = collect_all_pages(&r, 10100, h, 2 * HOUR, 300, MAX_RESPONSE_BYTES);
    assert_eq!(all.len(), total);
}

#[test]
fn equal_second_classified_overflow_rows_have_distinct_ids() {
    let tmp = TempDb::new("overflow-ids");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    for path in [
        "binder:android.content.IClipboard/getPrimaryClip",
        "binder:android.content.IClipboard/setPrimaryClip",
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Service,
            path.into(),
            MODE_CALL,
            true,
            h + 500,
            0,
        );
    }
    for i in 0..MAX_HOUR_KEYS {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/f_{i:04}.txt"),
            MODE_READ,
            true,
            h + 100,
            0,
        );
    }
    w.flush(&Counters::default(), h + 600).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, h, 2 * HOUR, 2)).unwrap();
    assert_eq!(page.entries.len(), 2);
    assert_eq!(page.entries[0].topic, Some(topic::CLIPBOARD));
    assert_eq!(page.entries[1].topic, Some(topic::CLIPBOARD));
    assert_eq!(page.entries[0].sample_path, None);
    assert_eq!(page.entries[1].sample_path, None);
    assert_eq!(page.entries[0].last_ts, page.entries[1].last_ts);
    assert_ne!(page.entries[0].id, page.entries[1].id);
}

#[test]
fn event_row_overflow_triggers_below_key_cap_and_detects_anchor_eviction() {
    let tmp = TempDb::new("event-overflow");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // 10 keys * 1,700 seconds = 17,000 joined rows (> MAX_HOUR_EVENT_ROWS=16,384)
    // while key_count = 10 << MAX_HOUR_KEYS=4,096.
    let per_key = (MAX_HOUR_EVENT_ROWS / 10) + 100;
    for k in 0..10 {
        let path = format!("/storage/emulated/0/Download/stream_{k}.bin");
        for s in 0..per_key {
            w.record(
                10100,
                "com.example.a",
                Category::Storage,
                path.clone(),
                MODE_READ,
                true,
                h + s as i64,
                0,
            );
        }
    }
    w.flush(&Counters::default(), h + 3500).unwrap();
    drop(w);

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, 2 * HOUR, 4)).unwrap();
    assert_eq!(p1.entries.len(), 4);
    assert!(
        p1.entries
            .iter()
            .all(|e| e.granularity == Granularity::Hour)
    );
    let k_cursor = p1.next_cursor.clone().unwrap();
    assert!(k_cursor.contains(":k:"));

    // Full pagination collects all 10 keys cleanly.
    let all = collect_all_pages(&r, 10100, h, 2 * HOUR, 4, MAX_RESPONSE_BYTES);
    assert_eq!(all.len(), 10);

    // Delete detail blobs so the hour shrinks below MAX_HOUR_EVENT_ROWS -> stale_cursor!
    let conn = Connection::open(tmp.path()).unwrap();
    conn.execute("DELETE FROM detail", []).unwrap();
    let shrunk = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: h,
            until: 2 * HOUR,
            cursor: Some(&k_cursor),
            limit: 4,
            include_activity: false,
        },
    )
    .unwrap();
    assert!(shrunk.stale_cursor);
    assert!(shrunk.entries.is_empty());
}

#[test]
fn overflow_detects_anchor_eviction_while_hour_stays_oversized() {
    let tmp = TempDb::new("anchor-evict");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    for i in 0..(MAX_HOUR_KEYS + 10) {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/a_{i:04}.bin"),
            MODE_READ,
            true,
            h + (i as i64 % 500),
            0,
        );
    }
    w.flush(&Counters::default(), h + 600).unwrap();
    drop(w);

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, 2 * HOUR, 2)).unwrap();
    let k_cursor = p1.next_cursor.clone().unwrap();
    let parts: Vec<&str> = k_cursor.split(':').collect();
    let anchor_path_id: i64 = parts[7].parse().unwrap();

    // Remove just the anchor row; hour still has MAX_HOUR_KEYS + 9 rows.
    Connection::open(tmp.path())
        .unwrap()
        .execute("DELETE FROM access WHERE path_id = ?1", [anchor_path_id])
        .unwrap();

    let stale = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: h,
            until: 2 * HOUR,
            cursor: Some(&k_cursor),
            limit: 2,
            include_activity: false,
        },
    )
    .unwrap();
    assert!(stale.stale_cursor);
}

#[test]
fn oversized_clipped_hour_with_only_unreportable_evidence_advances_cleanly() {
    let tmp = TempDb::new("unreportable-clipped");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // Older hour 0 has one reportable row.
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        100,
        0,
    );
    // Hour 1 has MAX_HOUR_KEYS + 5 mixed-outcome rows spanning until=h+200.
    for i in 0..(MAX_HOUR_KEYS + 5) {
        let p = format!("/storage/emulated/0/Download/mix_{i:04}.bin");
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            p.clone(),
            MODE_READ,
            true,
            h + 10,
            0,
        );
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            p,
            MODE_READ,
            false,
            h + 300,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();
    drop(w);

    // Evict all detail in hour 1 -> every row in hour 1 is mixed-outcome clipped
    // with zero surviving detail => unreportable!
    Connection::open(tmp.path())
        .unwrap()
        .execute("DELETE FROM detail WHERE hour >= ?1", [h / HOUR])
        .unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, 0, h + 200, 10)).unwrap();
    assert_eq!(page.entries.len(), 1);
    assert_eq!(page.entries[0].topic, Some(topic::CPU_MODEL));
    assert_eq!(page.next_cursor, None);
}

fn seed_large_tie_with_gap(db: &Path, h: i64) {
    let mut w = Writer::open(db).unwrap();
    // Flush each group separately so path IDs are deterministically partitioned:
    // tie=1..=10_000 (h+100), gap=10_001..=10_600 (h+50), tail=10_601..=10_610 (h+100).
    for (prefix, count, ts) in [
        ("tie", 10_000, h + 100),
        ("gap", 600, h + 50),
        ("tail", 10, h + 100),
    ] {
        for i in 0..count {
            w.record(
                10100,
                "com.example.a",
                Category::Storage,
                format!("/storage/emulated/0/Download/{prefix}_{i:05}.bin"),
                MODE_READ,
                true,
                ts,
                0,
            );
        }
        w.flush(&Counters::default(), h + 200).unwrap();
    }
}

#[test]
fn large_and_sparse_timestamp_ties_keep_vm_steps_bounded_for_deep_continuation() {
    let tmp = TempDb::new("tie-vm");
    let h = HOUR;
    seed_large_tie_with_gap(tmp.path(), h);

    let r = Reader::open(tmp.path()).unwrap();
    let conn = r.connection();

    // Full pagination across the 10,610-key tie + gap loses zero records.
    let all = collect_all_pages(&r, 10100, h, 2 * HOUR, 300, MAX_RESPONSE_BYTES);
    assert_eq!(all.len(), 10_610);

    let mut first = conn.prepare(OVERFLOW_FIRST_SQL).unwrap();
    {
        let mut rows = first.query(params![10100, h, 2 * HOUR, 1]).unwrap();
        for _ in 0..3 {
            assert!(rows.next().unwrap().is_some());
        }
    }
    assert!(first.get_status(StatementStatus::VmStep) < 500);

    // Start at path_id=10_601 (the lowest ID above the 600-row gap) so the next
    // three rows [10_000, 9_999, 9_998] actually cross the gap, and also check
    // deep inside the 10,000-key tie.
    for (cursor_path_id, expected_ids) in [
        (10_601i64, [10_000i64, 9_999, 9_998]),
        (500i64, [499i64, 498, 497]),
    ] {
        let mut tie = conn.prepare(OVERFLOW_TIE_SQL).unwrap();
        let got: Vec<i64> = tie
            .query_map(params![10100, h + 100, 1, cursor_path_id, MODE_READ], |r| {
                r.get(2)
            })
            .unwrap()
            .take(3)
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert_eq!(got, expected_ids);
        let steps = tie.get_status(StatementStatus::VmStep);
        assert!(
            steps < 500,
            "tie tuple seek at path_id={cursor_path_id} took {steps} VM steps"
        );
    }

    // Prefix verification for 1 consumed key at the top of a 10,000-key tie
    // must NOT scan the remaining unread ties.
    let mut prefix = conn.prepare(WHOLE_PREFIX_SQL).unwrap();
    let count = prefix
        .query_map(
            params![10100, h + 100, 2 * HOUR, 1, 10_610i64, MODE_READ],
            |r| r.get::<_, i64>(0),
        )
        .unwrap()
        .count();
    assert_eq!(count, 1);
    let prefix_steps = prefix.get_status(StatementStatus::VmStep);
    assert!(
        prefix_steps < 500,
        "prefix verification for 1 consumed key on 10k tie took {prefix_steps} VM steps"
    );
}

#[test]
fn whole_overflow_detects_changed_counts_and_items_on_consumed_key() {
    let tmp = TempDb::new("prefix-mutations");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    w.record(
        10100,
        "com.example.a",
        Category::Provider,
        "content://media/external/images/media".into(),
        MODE_QUERY,
        true,
        h + 350,
        3,
    );
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/anchor_b.bin".into(),
        MODE_READ,
        true,
        h + 320,
        0,
    );
    for i in 0..(MAX_HOUR_KEYS - 1) {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/c_rest_{i:04}.bin"),
            MODE_READ,
            true,
            h + 10,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, 2 * HOUR, 2)).unwrap();
    let cursor = p1.next_cursor.unwrap();

    // Append observation to already-consumed A at same last_ts (ok: 1->2, items: 3->42).
    w.record(
        10100,
        "com.example.a",
        Category::Provider,
        "content://media/external/images/media".into(),
        MODE_QUERY,
        true,
        h + 350,
        42,
    );
    w.flush(&Counters::default(), h + 410).unwrap();
    let p2 = app_timeline(&r, query_with_cursor(10100, h, 2 * HOUR, &cursor, 2)).unwrap();
    assert!(p2.stale_cursor);
}

#[test]
fn whole_overflow_detects_equal_sum_path_id_replacement_in_consumed_prefix() {
    let tmp = TempDb::new("prefix-swap");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    // Flush IDs 1..=5 individually so path IDs are deterministically 1..=5:
    // IDs 1 & 4 at h+350, anchor ID 5 at h+320, IDs 2 & 3 + rest at h+100.
    for i in 1..=(MAX_HOUR_KEYS + 5) {
        let ts = match i {
            1 | 4 => h + 350,
            5 => h + 320,
            _ => h + 100,
        };
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/d_{i:04}.bin"),
            MODE_READ,
            true,
            ts,
            0,
        );
        if i <= 5 {
            w.flush(&Counters::default(), h + 400).unwrap();
        }
    }
    w.flush(&Counters::default(), h + 400).unwrap();
    drop(w);

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, 2 * HOUR, 3)).unwrap();
    let cursor = p1.next_cursor.unwrap();
    // Anchor must be ID 5 (remains untouched by the mutation below).
    assert_eq!(cursor.split(':').nth(7), Some("5"));

    // Replace consumed {4, 1} with {3, 2} at h+350 (sum 4+1 == 3+2 == 5); anchor 5 intact.
    let conn = Connection::open(tmp.path()).unwrap();
    conn.execute("DELETE FROM access WHERE path_id IN (1, 4)", [])
        .unwrap();
    conn.execute(
        "UPDATE access SET last_ts = ?1, first_ts = ?1 WHERE path_id IN (2, 3)",
        [h + 350],
    )
    .unwrap();

    let p2 = app_timeline(&r, query_with_cursor(10100, h, 2 * HOUR, &cursor, 3)).unwrap();
    assert!(p2.stale_cursor);
}

fn seed_late_arrival_overflow(w: &mut Writer, h: i64) {
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/key_a.bin".into(),
        MODE_READ,
        true,
        h + 300,
        0,
    );
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/key_b.bin".into(),
        MODE_READ,
        true,
        h + 200,
        0,
    );
    for i in 0..(MAX_HOUR_KEYS - 1) {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/rest_{i:04}.bin"),
            MODE_READ,
            true,
            h + 10,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();
}

#[test]
fn overflow_detects_late_arrival_moving_unread_key_ahead_of_anchor() {
    let h = HOUR;
    for until in [2 * HOUR, h + 400] {
        let tmp = TempDb::new("late-arrival-overflow");
        let mut w = Writer::open(tmp.path()).unwrap();
        seed_late_arrival_overflow(&mut w, h);

        let r = Reader::open(tmp.path()).unwrap();
        let p1 = app_timeline(&r, query(10100, h, until, 1)).unwrap();
        assert_eq!(
            p1.entries[0].sample_path.as_deref(),
            Some("/storage/emulated/0/Download/key_a.bin")
        );
        let cursor = p1.next_cursor.unwrap();

        // Late arrival moves key_b from h+200 to h+350, ahead of unchanged anchor key_a.
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            "/storage/emulated/0/Download/key_b.bin".into(),
            MODE_READ,
            true,
            h + 350,
            0,
        );
        w.flush(&Counters::default(), h + 450).unwrap();

        let p2 = app_timeline(&r, query_with_cursor(10100, h, until, &cursor, 1)).unwrap();
        assert!(p2.stale_cursor, "until={until} failed to flag stale cursor");
        assert!(p2.entries.is_empty());
    }
}

#[test]
fn clipped_overflow_detects_evicted_key_moving_behind_anchor_after_post_until_write() {
    let tmp = TempDb::new("evicted-dup-overflow");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    let until = h + 400;
    for ts in [h + 300, h + 350] {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            "/storage/emulated/0/Download/ev_a.bin".into(),
            MODE_READ,
            true,
            ts,
            0,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/ev_b.bin".into(),
        MODE_READ,
        true,
        h + 320,
        0,
    );
    for i in 0..(MAX_HOUR_KEYS - 1) {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/ev_rest_{i:04}.bin"),
            MODE_READ,
            true,
            h + 10,
            0,
        );
    }
    w.flush(&Counters::default(), h + 400).unwrap();
    drop(w);

    // Evict all packed detail; hourly aggregates remain.
    Connection::open(tmp.path())
        .unwrap()
        .execute("DELETE FROM detail", [])
        .unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, until, 2)).unwrap();
    assert_eq!(p1.entries[0].last_ts, h + 350);
    assert_eq!(p1.entries[1].last_ts, h + 320);
    let cursor = p1.next_cursor.unwrap();

    // Post-`until` write to evicted ev_a turns it clipped -> proven endpoint 3900 < 3920.
    let mut w = Writer::open(tmp.path()).unwrap();
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/ev_a.bin".into(),
        MODE_READ,
        true,
        h + 500,
        0,
    );
    w.flush(&Counters::default(), h + 550).unwrap();

    let p2 = app_timeline(&r, query_with_cursor(10100, h, until, &cursor, 2)).unwrap();
    assert!(p2.stale_cursor);
    assert!(p2.entries.is_empty());
}

#[test]
fn post_until_write_does_not_push_ordinary_hour_past_event_expansion_threshold() {
    let tmp = TempDb::new("threshold-post-until");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    let until = h + 2400;
    // Exactly MAX_HOUR_EVENT_ROWS (16,384) in-range event rows: 8 keys * 2,048 seconds.
    let per_key = MAX_HOUR_EVENT_ROWS / 8;
    for k in 0..8 {
        let path = format!("/sys/custom/metric_{k}");
        for s in 0..per_key {
            w.record(
                10100,
                "com.example.a",
                Category::System,
                path.clone(),
                MODE_READ,
                true,
                h + s as i64,
                0,
            );
        }
    }
    w.flush(&Counters::default(), until).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, h, until, 2)).unwrap();
    assert!(
        p1.entries
            .iter()
            .all(|e| e.granularity == Granularity::Burst)
    );
    let cursor = p1.next_cursor.unwrap();
    assert!(cursor.contains(":o:"));

    // Append post-`until` event: total events > 16,384, but in-range events remain 16,384.
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/sys/custom/metric_0".into(),
        MODE_READ,
        true,
        until + 10,
        0,
    );
    w.flush(&Counters::default(), until + 20).unwrap();

    let p2 = app_timeline(&r, query_with_cursor(10100, h, until, &cursor, 10)).unwrap();
    assert!(!p2.stale_cursor);
    assert_eq!(p2.entries.len(), 6);
    assert!(
        p2.entries
            .iter()
            .all(|e| e.granularity == Granularity::Burst)
    );
}

#[test]
fn doubly_clipped_unreportable_key_does_not_cross_key_or_event_caps() {
    let tmp = TempDb::new("doubly-clipped-cap");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    let since = h + 100;
    let until = h + 2400;
    for i in 0..MAX_HOUR_KEYS {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/k_{i:04}.bin"),
            MODE_READ,
            true,
            since + 10,
            0,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/outside.bin".into(),
        MODE_READ,
        true,
        h + 50,
        0,
    );
    w.flush(&Counters::default(), until).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, since, until, 1)).unwrap();
    assert_eq!(p1.entries[0].granularity, Granularity::Burst);

    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Download/outside.bin".into(),
        MODE_READ,
        true,
        until,
        0,
    );
    w.flush(&Counters::default(), until + 10).unwrap();

    let p2 = app_timeline(&r, query(10100, since, until, 1)).unwrap();
    assert_eq!(p2.entries[0].granularity, Granularity::Burst);
    assert_eq!(p2.entries, p1.entries);
}

#[test]
fn doubly_clipped_unreportable_key_does_not_cross_event_cap_on_continuation() {
    let tmp = TempDb::new("doubly-clipped-event-cap");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    let since = h + 100;
    let until = h + 2400;
    // Exactly MAX_HOUR_EVENT_ROWS (16,384) in-range event rows: 8 keys * 2,048 seconds.
    let per_key = MAX_HOUR_EVENT_ROWS / 8;
    for k in 0..8 {
        let path = format!("/sys/custom/ev_{k}");
        for s in 0..per_key {
            w.record(
                10100,
                "com.example.a",
                Category::System,
                path.clone(),
                MODE_READ,
                true,
                since + s as i64,
                0,
            );
        }
    }
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/sys/custom/outside".into(),
        MODE_READ,
        true,
        h + 50,
        0,
    );
    w.flush(&Counters::default(), until).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let p1 = app_timeline(&r, query(10100, since, until, 2)).unwrap();
    let cursor = p1.next_cursor.unwrap();
    assert!(cursor.contains(":o:"));

    // Appending at `until` makes Outside/x.bin doubly clipped with 0 in-range events.
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/sys/custom/outside".into(),
        MODE_READ,
        true,
        until,
        0,
    );
    w.flush(&Counters::default(), until + 10).unwrap();

    let p2 = app_timeline(&r, query_with_cursor(10100, since, until, &cursor, 10)).unwrap();
    assert!(!p2.stale_cursor);
    assert_eq!(p2.entries.len(), 6);
    assert!(
        p2.entries
            .iter()
            .all(|e| e.granularity == Granularity::Burst)
    );
}

fn seed_clipped_byte_cap_fixture(db: &Path, h: i64) {
    let mut w = Writer::open(db).unwrap();
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        2 * h + 10,
        0,
    );
    for i in 0..MAX_HOUR_KEYS {
        let p = format!("/storage/emulated/0/Download/unrep_{i:04}.bin");
        for (ok, ts) in [(true, h + 10), (false, h + 200)] {
            w.record(
                10100,
                "com.example.a",
                Category::Storage,
                p.clone(),
                MODE_READ,
                ok,
                ts,
                0,
            );
        }
    }
    for i in 0..3 {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Download/rep_{i}.bin"),
            MODE_READ,
            true,
            h + 250 + i * 10,
            0,
        );
    }
    w.flush(&Counters::default(), 2 * h + 100).unwrap();
    drop(w);
    evict_detail_where(&Connection::open(db).unwrap(), |ts| ts < h + 240);
}

#[test]
fn clipped_overflow_handles_byte_cap_at_start_middle_and_exact_end() {
    let tmp = TempDb::new("clipped-byte-cap");
    let h = HOUR;
    seed_clipped_byte_cap_fixture(tmp.path(), h);

    let r = Reader::open(tmp.path()).unwrap();
    let since = h + 100;
    let until = 2 * h + 100;
    let full = app_timeline(&r, query(10100, since, until, 10)).unwrap();
    assert_eq!(full.entries.len(), 4);

    let overhead = response_overhead_bytes(10100, since, until, None).unwrap();

    // 1. Leave positive budget after hour 2's entry so hour 2 advances into
    //    clipped hour 1, then fails `try_push()` on the first clipped candidate.
    let cap_start = overhead + json_byte_len(&full.entries[0]).unwrap() + 10;
    let p_start =
        app_timeline_internal(&r, query(10100, since, until, 10), cap_start, || {}).unwrap();
    assert_eq!(p_start.entries, full.entries[0..1]);
    assert!(p_start.next_cursor.as_deref().unwrap().ends_with(":1:h"));

    // 2. Leave positive budget after first clipped entry so `try_push()` fails
    //    on the second clipped candidate -> ResumeAfter(entry 1).
    let cap_mid = overhead + json_byte_len(&full.entries[1]).unwrap() + 10;
    let p_mid = app_timeline_internal(
        &r,
        query_with_cursor(
            10100,
            since,
            until,
            p_start.next_cursor.as_deref().unwrap(),
            10,
        ),
        cap_mid,
        || {},
    )
    .unwrap();
    assert_eq!(p_mid.entries, full.entries[1..2]);
    assert!(p_mid.next_cursor.as_deref().unwrap().contains(":k:"));

    // 3. Exact fit on the two remaining clipped candidates -> FinishedHour.
    let cap_end = overhead
        + json_byte_len(&full.entries[2]).unwrap()
        + 1
        + json_byte_len(&full.entries[3]).unwrap();
    let p_end = app_timeline_internal(
        &r,
        query_with_cursor(
            10100,
            since,
            until,
            p_mid.next_cursor.as_deref().unwrap(),
            10,
        ),
        cap_end,
        || {},
    )
    .unwrap();
    assert_eq!(p_end.entries, full.entries[2..4]);
    assert_eq!(p_end.next_cursor, None);
}

#[test]
fn byte_budget_bounds_complete_utf8_json_with_escaping_activity_and_cursor() {
    let tmp = TempDb::new("byte-budget");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    for i in 0..15 {
        w.record(
            10100,
            "com.example.a",
            Category::System,
            format!("/sys/custom/dir_{i}/\"quoted\\文件_{i}\".txt"),
            MODE_READ,
            true,
            h + (i as i64) * 100,
            0,
        );
    }
    w.flush(&Counters::default(), h + 2000).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let cap = 1500usize;
    let page = app_timeline_internal(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: 0,
            until: 2 * HOUR,
            cursor: None,
            limit: 100,
            include_activity: true,
        },
        cap,
        || {},
    )
    .unwrap();
    assert!(page.entries.len() > 1);
    assert!(page.next_cursor.is_some());
    assert!(page.activity.is_some());
    let actual_bytes = serde_json::to_string(&page).unwrap().len();
    assert!(
        actual_bytes <= cap,
        "serialized response ({actual_bytes} B) exceeded cap ({cap} B)"
    );
}

#[test]
fn marks_subject_truncation_only_past_64_and_preserves_64bit_counters() {
    let tmp = TempDb::new("subjects-cap");
    let h = HOUR;
    let mut w = Writer::open(tmp.path()).unwrap();
    for i in 0..MAX_SUBJECTS {
        w.record(
            10100,
            "com.example.a",
            Category::Service,
            format!("binder:android.gui.SensorEventConnection/enableDisable@sensor_{i:02}"),
            MODE_CALL,
            true,
            h + 10,
            0,
        );
    }
    w.flush(&Counters::default(), h + 20).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let exact64 = app_timeline(&r, query(10100, h, 2 * HOUR, 10)).unwrap();
    assert_eq!(exact64.entries[0].paths, 64);
    assert_eq!(exact64.entries[0].subjects.as_ref().unwrap().len(), 64);
    assert!(!exact64.entries[0].subjects_truncated);

    // Add 65th subject -> truncated = true, paths = 65, subjects.len() = 64.
    w.record(
        10100,
        "com.example.a",
        Category::Service,
        "binder:android.gui.SensorEventConnection/enableDisable@sensor_64".into(),
        MODE_CALL,
        true,
        h + 10,
        0,
    );
    w.flush(&Counters::default(), h + 30).unwrap();
    let over64 = app_timeline(&r, query(10100, h, 2 * HOUR, 10)).unwrap();
    assert_eq!(over64.entries[0].paths, 65);
    assert_eq!(over64.entries[0].subjects.as_ref().unwrap().len(), 64);
    assert!(over64.entries[0].subjects_truncated);

    // Counters above i32::MAX survive cleanly on both entry and subject.
    let big: i64 = i64::from(i32::MAX) + 1;
    let conn = Connection::open(tmp.path()).unwrap();
    conn.execute("UPDATE access SET ok = ?1 WHERE uid = 10100", [big])
        .unwrap();
    let huge = app_timeline(&r, query(10100, h, 2 * HOUR, 10)).unwrap();
    assert!(huge.entries[0].ok >= big);
    assert_eq!(huge.entries[0].subjects.as_ref().unwrap()[0].ok, big);
}

#[test]
fn concurrent_writer_commit_does_not_split_snapshot_between_activity_and_entries() {
    let tmp = TempDb::new("snapshot");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = HOUR;
    w.record(
        10100,
        "com.example.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        h + 10,
        0,
    );
    w.flush(&Counters::default(), h + 20).unwrap();

    // Commit a new row from Writer inside `app_timeline_internal` right between
    // `read_activity` and `ctx.run`: production's single read snapshot must keep
    // activity and entries consistent.
    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline_internal(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since: 0,
            until: 2 * HOUR,
            cursor: None,
            limit: 100,
            include_activity: true,
        },
        MAX_RESPONSE_BYTES,
        || {
            w.record(
                10100,
                "com.example.a",
                Category::System,
                "/proc/version".into(),
                MODE_READ,
                true,
                h + 100,
                0,
            );
            w.flush(&Counters::default(), h + 120).unwrap();
        },
    )
    .unwrap();
    let entry_ok: i64 = page.entries.iter().map(|e| e.ok).sum();
    let act_ok: i64 = page.activity.as_ref().unwrap().iter().map(|b| b.ok).sum();
    assert_eq!((act_ok, entry_ok), (1, 1));
}

fn seed_activity_fixture(db: &Path, h: i64) {
    let mut w = Writer::open(db).unwrap();
    for (ts, ok) in [
        (h + 100, true),
        (h + 2000, true),
        (h + 2005, true),
        (h + 2010, false),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
    }
    for offset in [10, 200, 500] {
        w.record(
            10100,
            "com.example.a",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            true,
            h + HOUR + offset,
            0,
        );
    }
    for (ts, ok) in [(h + 2 * HOUR + 100, false), (h + 2 * HOUR + 900, true)] {
        w.record(
            10100,
            "com.example.a",
            Category::Device,
            "/sys/class/net/wlan0/address".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
    }
    w.flush(&Counters::default(), h + 3 * HOUR).unwrap();
}

#[test]
fn activity_strip_matches_timeline_totals_across_full_and_clipped_hours() {
    let tmp = TempDb::new("activity");
    let h = 1_000_000 * HOUR;
    seed_activity_fixture(tmp.path(), h);

    let r = Reader::open(tmp.path()).unwrap();
    let since = h + 1800;
    let until = h + 2 * HOUR + 500;
    let first = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10100,
            since,
            until,
            cursor: None,
            limit: 1,
            include_activity: true,
        },
    )
    .unwrap();
    assert_eq!(
        first.activity,
        Some(vec![
            ActivityBucket {
                hour_ts: h,
                ok: 2,
                fail: 1
            },
            ActivityBucket {
                hour_ts: h + HOUR,
                ok: 3,
                fail: 0
            },
            ActivityBucket {
                hour_ts: h + 2 * HOUR,
                ok: 0,
                fail: 1
            },
        ])
    );

    let all = collect_all_pages(&r, 10100, since, until, 1, MAX_RESPONSE_BYTES);
    let total_ok: i64 = all.iter().map(|e| e.ok).sum();
    let total_fail: i64 = all.iter().map(|e| e.fail).sum();
    let act_ok: i64 = first.activity.as_ref().unwrap().iter().map(|b| b.ok).sum();
    let act_fail: i64 = first
        .activity
        .as_ref()
        .unwrap()
        .iter()
        .map(|b| b.fail)
        .sum();
    assert_eq!((total_ok, total_fail), (act_ok, act_fail));
}

fn seed_protocol_fixture(db: &Path) {
    let mut w = Writer::open(db).unwrap();
    // Hour 0: one entry so next_cursor points to hour 0 and activity includes hour 0.
    w.record(
        10234,
        "com.example.app",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        100,
        0,
    );
    // Hour 1 (3600): provider burst with items=42, and evicted clipboard hour entry.
    w.record(
        10234,
        "com.example.app",
        Category::Provider,
        "content://media/external/images/media".into(),
        MODE_QUERY,
        true,
        3605,
        42,
    );
    for ts in [3612, 3620] {
        w.record(
            10234,
            "com.example.app",
            Category::Service,
            "binder:android.content.IClipboard/getPrimaryClip".into(),
            MODE_CALL | MODE_ISOLATED,
            true,
            ts,
            0,
        );
    }
    // Hour 2 (7200): DCIM burst of two files.
    w.record(
        10234,
        "com.example.app",
        Category::Storage,
        "/storage/emulated/0/DCIM/b.jpg".into(),
        MODE_READ,
        true,
        7210,
        0,
    );
    w.record(
        10234,
        "com.example.app",
        Category::Storage,
        "/storage/emulated/0/DCIM/a.jpg".into(),
        MODE_READ,
        true,
        7215,
        0,
    );
    w.flush(&Counters::default(), 7250).unwrap();
    drop(w);
    // Evict one clipboard observation so hour 1 clipboard degrades cleanly to Granularity::Hour.
    evict_detail_where(&Connection::open(db).unwrap(), |ts| ts == 3612);
}

#[test]
fn serialization_matches_shared_protocol_fixture() {
    let tmp = TempDb::new("protocol");
    seed_protocol_fixture(tmp.path());

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(
        &r,
        AppTimelineQuery {
            uid: 10234,
            since: 0,
            until: 7250,
            cursor: None,
            limit: 3,
            include_activity: true,
        },
    )
    .unwrap();
    let actual: serde_json::Value = serde_json::to_value(&page).unwrap();
    let expected: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../testdata/protocol/bbd/app-timeline.json"
    ))
    .unwrap();
    assert_eq!(actual, expected);
}

#[test]
fn coalesces_storage_bursts_across_folders_and_caps_preview_subjects() {
    let tmp = TempDb::new("storage-coalesce");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = 100 * HOUR;
    // 4 folders opened across 240s (< 300s storage merge gap) plus probed paths.
    for (path, mode, ts) in [
        ("/storage/emulated/0/DCIM/a.jpg", MODE_READ, h + 10),
        ("/storage/emulated/0/DCIM/b.jpg", MODE_READ, h + 12),
        ("/storage/emulated/0/DCIM/c.jpg", MODE_READ, h + 14),
        ("/storage/emulated/0/Pictures/p1.png", MODE_READ, h + 100),
        ("/storage/emulated/0/Pictures/p2.png", MODE_READ, h + 105),
        ("/storage/emulated/0/Download/d1.pdf", MODE_READ, h + 200),
        ("/storage/emulated/0/Documents/doc.txt", MODE_READ, h + 250),
    ] {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            path.into(),
            mode,
            true,
            ts,
            0,
        );
    }
    for i in 0..8 {
        w.record(
            10100,
            "com.example.a",
            Category::Storage,
            format!("/storage/emulated/0/Android/p{i}.dat"),
            MODE_PROBE,
            true,
            h + 260,
            0,
        );
    }
    // Separate burst more than 300s later.
    w.record(
        10100,
        "com.example.a",
        Category::Storage,
        "/storage/emulated/0/Movies/v.mp4".into(),
        MODE_READ,
        true,
        h + 600,
        0,
    );
    w.flush(&Counters::default(), h + 700).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, h, h + HOUR, 10)).unwrap();
    assert_eq!(page.entries.len(), 2);

    let newer = &page.entries[0];
    assert_eq!(newer.folders, Some(vec!["Movies".into()]));
    assert_eq!(newer.folder_count, Some(1));
    assert!(!newer.subjects_truncated);

    let older = &page.entries[1];
    assert_eq!((older.paths, older.files_read), (15, 7));
    assert_eq!(
        older.folders,
        Some(vec!["DCIM".into(), "Pictures".into(), "Documents".into()])
    );
    assert_eq!(older.folder_count, Some(4));
    assert!(older.subjects_truncated);
    let subs = older.subjects.as_deref().unwrap();
    assert_eq!(subs.len(), super::rows::MAX_PREVIEW_SUBJECTS);
    // First 7 subjects must be the 7 opened files, before probed Android paths.
    assert!(subs[..7].iter().all(|s| !s.path.contains("/Android/")));
    assert!(subs[7..].iter().all(|s| s.path.contains("/Android/")));
}

#[test]
fn emits_frequency_ranked_preview_subjects_for_commands_and_app_probes() {
    let tmp = TempDb::new("preview-topics");
    let mut w = Writer::open(tmp.path()).unwrap();
    let h = 100 * HOUR;
    for _ in 0..4 {
        w.record(
            10100,
            "com.example.a",
            Category::Command,
            "exec:env".into(),
            crate::record::MODE_EXEC,
            true,
            h + 10,
            0,
        );
    }
    w.record(
        10100,
        "com.example.a",
        Category::Command,
        "exec:id".into(),
        crate::record::MODE_EXEC,
        true,
        h + 11,
        0,
    );
    for i in 0..14 {
        w.record(
            10100,
            "com.example.a",
            Category::Service,
            format!(
                "binder:android.content.pm.IPackageManager/getPackageInfo#!com.example.p{i:02}"
            ),
            MODE_CALL,
            true,
            h + 20,
            0,
        );
    }
    w.flush(&Counters::default(), h + 40).unwrap();

    let r = Reader::open(tmp.path()).unwrap();
    let page = app_timeline(&r, query(10100, h, h + HOUR, 10)).unwrap();
    assert_eq!(page.entries.len(), 2);

    let probes = &page.entries[0];
    assert_eq!(probes.topic, Some(topic::APP_PROBE));
    assert!(probes.subjects_truncated);
    assert_eq!(
        probes.subjects.as_deref().unwrap().len(),
        super::rows::MAX_PREVIEW_SUBJECTS
    );

    let cmds = &page.entries[1];
    assert_eq!(cmds.topic, Some(topic::SHELL_COMMAND));
    assert!(!cmds.subjects_truncated);
    let cmd_subs = cmds.subjects.as_deref().unwrap();
    assert_eq!(cmd_subs[0].path, "exec:env");
    assert_eq!(cmd_subs[0].ok, 4);
    assert_eq!(cmd_subs[1].path, "exec:id");
}
