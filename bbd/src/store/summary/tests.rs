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
    record::{Category, MODE_ISOLATED, MODE_PROBE, MODE_READ, MODE_WRITE},
    report,
    store::{Counters, Writer},
};
use std::fs;

struct Fixture {
    path: PathBuf,
    writer: Writer,
    reader: Reader,
}

impl Fixture {
    fn new(name: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("bbd-summary-{name}-{}", std::process::id()));
        let path = dir.join("data?#%.db");
        let writer = Writer::open(&path).unwrap();
        let reader = Reader::open(&path).unwrap();
        Self {
            path,
            writer,
            reader,
        }
    }

    fn start(&mut self) {
        self.writer.start_app_summary().unwrap();
        self.writer.wait_for_summary();
        self.assert_current();
    }

    fn flush(&mut self, now: i64) {
        self.writer.flush(&Counters::default(), now).unwrap();
        self.writer.wait_for_summary();
        self.assert_current();
    }

    fn reject_rebuild(&self) {
        let cache = Connection::open(cache_path(&self.path)).unwrap();
        cache
            .execute_batch(
                "CREATE TRIGGER no_rebuild BEFORE DELETE ON summary
                         BEGIN SELECT RAISE(ABORT, 'unexpected rebuild'); END;",
            )
            .unwrap();
    }

    fn assert_current(&self) {
        assert_eq!(self.reader.cached_apps(|_| Ok(true)), Some(true));
        let cached = report::apps(&self.reader, 0).unwrap();
        // A caller already holding a snapshot takes the direct path.
        let tx = self.reader.connection().unchecked_transaction().unwrap();
        let direct = report::apps(&self.reader, 0).unwrap();
        assert_eq!(
            serde_json::to_value(&cached).unwrap(),
            serde_json::to_value(&direct).unwrap()
        );
        tx.commit().unwrap();
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        fs::remove_dir_all(self.path.parent().unwrap()).unwrap();
    }
}

const PHOTO: &str = "/storage/emulated/0/DCIM/a.jpg";

#[test]
fn rebuilds_existing_records_then_increments_only_the_committed_changes() {
    let mut f = Fixture::new("delta");
    f.writer.record(
        10100,
        "com.z",
        Category::Storage,
        PHOTO.into(),
        MODE_READ,
        false,
        100,
        0,
    );
    f.writer.flush(&Counters::default(), 100).unwrap();
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    f.start();
    assert!(!f.reader.meta().unwrap().contains_key(revision::KEY));
    // A delta must not delete and reinsert every group.
    f.reject_rebuild();
    // The hourly conflict keeps the first package and category.
    f.writer.record(
        10100,
        "com.zz",
        Category::System,
        PHOTO.into(),
        MODE_READ,
        true,
        110,
        0,
    );
    f.writer.record(
        10100,
        "com.a",
        Category::Storage,
        PHOTO.into(),
        MODE_PROBE,
        true,
        4000,
        0,
    );
    f.writer.record(
        10100,
        "com.a",
        Category::Storage,
        PHOTO.into(),
        MODE_WRITE | MODE_ISOLATED,
        true,
        4000,
        0,
    );
    f.writer.record(
        10200,
        "com.b",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        4000,
        0,
    );
    f.flush(4000);
    let apps = report::apps(&f.reader, 0).unwrap();
    assert_eq!(
        (
            apps[0].storage,
            apps[0].ok,
            apps[0].fail,
            apps[0].files_read
        ),
        (1, 3, 1, 1)
    );
    assert_eq!(apps[0].pkg, "com.z");
    let recent = report::apps(&f.reader, 2000).unwrap();
    assert_eq!((recent[0].ok, recent[0].fail), (2, 0));
    assert_eq!(recent[0].pkg, "com.a");
}

#[test]
fn rolled_back_flush_does_not_advance_the_cache_or_apply_a_retry_twice() {
    let mut f = Fixture::new("retry");
    f.start();
    let before = revision::read(&f.writer.conn).unwrap();
    f.writer
        .conn
        .execute_batch(
            "CREATE TRIGGER reject_event BEFORE INSERT ON usage_bucket
        BEGIN SELECT RAISE(ABORT,'fail after aggregation'); END;",
        )
        .unwrap();
    f.writer.record(
        10100,
        "com.a",
        Category::Storage,
        PHOTO.into(),
        MODE_READ,
        true,
        110,
        0,
    );
    assert!(f.writer.flush(&Counters::default(), 110).is_err());
    f.writer.wait_for_summary();
    assert_eq!(revision::read(&f.writer.conn).unwrap(), before);
    f.assert_current();
    f.writer
        .conn
        .execute_batch("DROP TRIGGER reject_event")
        .unwrap();
    f.flush(120);
    assert_ne!(revision::read(&f.writer.conn).unwrap(), before);
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
}

#[test]
fn deletion_recomputes_the_maximum_and_the_last_successful_open() {
    let mut f = Fixture::new("delete");
    let t = 4 * 86400;
    f.writer.record(
        10100,
        "com.z",
        Category::Storage,
        PHOTO.into(),
        MODE_READ,
        true,
        100,
        0,
    );
    f.writer.record(
        10100,
        "com.a",
        Category::Storage,
        PHOTO.into(),
        MODE_READ,
        false,
        t,
        0,
    );
    f.writer.record(
        10100,
        "com.a",
        Category::System,
        "/proc/cpuinfo".into(),
        MODE_READ,
        true,
        t,
        0,
    );
    f.writer.flush(&Counters::default(), t).unwrap();
    f.start();
    assert_eq!(f.writer.prune(1, t).unwrap(), 1);
    f.writer.wait_for_summary();
    f.assert_current();
    let apps = report::apps(&f.reader, 0).unwrap();
    assert_eq!((apps[0].files_read, apps[0].pkg.as_str()), (0, "com.a"));
    assert_eq!(f.writer.forget_system_paths(|_| false).unwrap(), 1);
    f.writer.wait_for_summary();
    f.assert_current();
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].system, 0);
}

fn put_photo(w: &mut Writer, ts: i64) {
    w.record(
        10100,
        "com.a",
        Category::Storage,
        PHOTO.into(),
        MODE_READ,
        true,
        ts,
        0,
    );
    w.flush(&Counters::default(), ts).unwrap();
}

#[test]
fn a_missed_commit_and_a_replayed_delta_never_double_count() {
    let mut f = Fixture::new("gap");
    f.start();
    let mut second = Writer::open(&f.path).unwrap();
    let previous = revision::read(&second.conn).unwrap().unwrap();
    put_photo(&mut second, 101);
    let current = revision::read(&second.conn).unwrap().unwrap();
    assert_ne!(previous, current);
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
    let delta = Delta {
        previous,
        current,
        rows: vec![(0, 10100, 1, MODE_READ, 1, 0)],
    };
    put_photo(&mut second, 102);
    assert_eq!(
        refresh(&f.path, Some(&delta), CACHE_BYTES).unwrap(),
        Refresh::Rebuilt
    );
    assert_eq!(
        refresh(&f.path, Some(&delta), CACHE_BYTES).unwrap(),
        Refresh::Current
    );
    f.assert_current();
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 2);
}

#[test]
fn fifo_invalidates_only_when_an_hourly_record_is_evicted() {
    let mut f = Fixture::new("fifo");
    // Two seconds in hour 0 create a packed `detail` blob so the first eviction
    // strips detail without touching `access` or invalidating the summary cache.
    put_photo(&mut f.writer, 100);
    put_photo(&mut f.writer, 101);
    f.start();
    let evict = || crate::store::budget::evict_one_batch(&f.writer.conn, 10000).unwrap();
    assert_eq!(evict(), (1, false));
    f.assert_current();
    assert_eq!(evict(), (1, true));
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    assert!(report::apps(&f.reader, 0).unwrap().is_empty());
    assert_eq!(
        refresh(&f.path, None, CACHE_BYTES).unwrap(),
        Refresh::Rebuilt
    );
    f.assert_current();
}

#[test]
fn a_full_cache_cannot_evict_or_pause_recording() {
    let mut f = Fixture::new("full");
    // Use a smaller limit to exercise the actual SQLite page cap.
    f.writer.set_meta(revision::KEY, 1).unwrap();
    let limit = 32 * 1024;
    refresh(&f.path, None, limit).unwrap();
    for i in 0..3000 {
        f.writer.record(
            10100,
            "com.a",
            Category::Storage,
            format!("{PHOTO}{i}"),
            MODE_READ,
            true,
            100,
            0,
        );
    }
    f.writer.flush(&Counters::default(), 100).unwrap();
    let err = refresh(&f.path, None, limit).unwrap_err();
    assert_eq!(
        err.downcast_ref::<rusqlite::Error>()
            .unwrap()
            .sqlite_error_code(),
        Some(rusqlite::ErrorCode::DiskFull)
    );
    assert!(fs::metadata(cache_path(&f.path)).unwrap().len() <= limit);
    worker::update(&f.path, None, limit, 0);
    assert!(!cache_path(&f.path).exists());
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].storage, 3000);
    put_photo(&mut f.writer, 120);
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].storage, 3001);
    assert_ne!(f.writer.meta("storage_paused").unwrap(), Some(1));
    assert_eq!(
        refresh(&f.path, None, CACHE_BYTES).unwrap(),
        Refresh::Rebuilt
    );
    f.assert_current();
}

#[test]
fn readers_pin_the_path_dictionary_across_a_concurrent_commit() {
    let mut f = Fixture::new("snapshot");
    put_photo(&mut f.writer, 100);
    f.start();
    let mut next = Writer::open(&f.path).unwrap();
    let count = f.reader.cached_apps(|rows| {
        put_photo(&mut next, 101);
        let old: i64 =
            f.reader
                .connection()
                .query_row("SELECT sum(ok) FROM access", [], |row| row.get(0))?;
        let cached: i64 = rows.next()?.unwrap().get(5)?;
        Ok((old, cached))
    });
    assert_eq!(count, Some((1, 1)));
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 2);
}

#[test]
fn an_idle_flush_never_advances_the_revision_or_rewrites_the_cache() {
    let mut f = Fixture::new("idle");
    put_photo(&mut f.writer, 100);
    f.start();
    let c = Connection::open(cache_path(&f.path)).unwrap();
    let before = c
        .pragma_query_value(None, "data_version", |r| r.get::<_, i64>(0))
        .unwrap();
    let token = revision::read(&f.writer.conn).unwrap();
    f.writer.flush(&Counters::default(), 200).unwrap();
    f.writer.flush_for_query(&Counters::default(), 210).unwrap();
    f.writer.wait_for_summary();
    assert_eq!(revision::read(&f.writer.conn).unwrap(), token);
    assert_eq!(
        c.pragma_query_value(None, "data_version", |r| r.get::<_, i64>(0))
            .unwrap(),
        before
    );
}

#[test]
fn a_missing_or_damaged_summary_does_not_hide_the_originals() {
    let mut f = Fixture::new("corrupt");
    put_photo(&mut f.writer, 100);
    f.start();
    let path = cache_path(&f.path);
    fs::write(&path, b"not a database").unwrap();
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
    put_photo(&mut f.writer, 101);
    f.writer.wait_for_summary();
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 2);
    assert_eq!(f.reader.stats().unwrap().rows, 1);
}

#[test]
fn incompatible_or_incomplete_cache_files_are_replaced() {
    let mut f = Fixture::new("format");
    put_photo(&mut f.writer, 100);
    f.start();
    let path = cache_path(&f.path);
    for damage in [
        "PRAGMA user_version=123",
        "PRAGMA user_version=0",
        "DROP TABLE summary",
        "DROP TABLE meta",
        "ALTER TABLE summary RENAME TO old; CREATE TABLE summary AS SELECT * FROM old",
        "PRAGMA journal_mode=WAL",
    ] {
        Connection::open(&path)
            .unwrap()
            .execute_batch(damage)
            .unwrap();
        assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
        assert_eq!(
            refresh(&f.path, None, CACHE_BYTES).unwrap(),
            Refresh::Rebuilt
        );
        f.assert_current();
    }
    fs::OpenOptions::new()
        .write(true)
        .open(&path)
        .unwrap()
        .set_len(128 * 1024)
        .unwrap();
    assert_eq!(refresh(&f.path, None, 64 * 1024).unwrap(), Refresh::Rebuilt);
    assert!(path.metadata().unwrap().len() <= 64 * 1024);
    f.assert_current();
}

#[test]
fn low_space_releases_only_the_summary_and_its_journals() {
    let mut f = Fixture::new("space");
    put_photo(&mut f.writer, 100);
    f.start();
    let path = cache_path(&f.path);
    let sidecars = ["-journal", "-wal", "-shm"].map(|suffix| {
        path.with_file_name(format!(
            "{}{}",
            path.file_name().unwrap().to_str().unwrap(),
            suffix
        ))
    });
    for file in &sidecars {
        fs::write(file, b"obsolete").unwrap();
    }
    worker::update(&f.path, None, CACHE_BYTES, u64::MAX - 2 * CACHE_BYTES);
    assert!(!path.exists());
    assert!(sidecars.iter().all(|file| !file.exists()));
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
    put_photo(&mut f.writer, 101);
    f.writer.wait_for_summary();
    f.assert_current();
}

#[test]
fn a_burst_of_ten_thousand_probes_stays_incremental() {
    let mut f = Fixture::new("burst");
    put_photo(&mut f.writer, 10);
    f.start();
    f.reject_rebuild();
    for i in 0..10_000 {
        f.writer.record(
            10100,
            "com.a",
            Category::Storage,
            format!("{PHOTO}{i}"),
            MODE_PROBE,
            true,
            100,
            0,
        );
    }
    f.writer.flush_for_query(&Counters::default(), 100).unwrap();
    f.writer.wait_for_summary();
    f.assert_current();
    let app = &report::apps(&f.reader, 0).unwrap()[0];
    assert_eq!((app.storage, app.files_read, app.ok), (10_001, 1, 10_001));
    assert_eq!(app.files_found, 10_000);
}

#[test]
fn interrupted_discard_cannot_publish_a_partial_database() {
    let mut f = Fixture::new("interrupted");
    put_photo(&mut f.writer, 100);
    f.start();
    let path = cache_path(&f.path);
    let journal = path.with_file_name("data?#%.db.summary-journal");
    // Make deleting the journal fail even when the test runs as root.
    fs::create_dir(&journal).unwrap();
    assert!(discard(&path).is_err());
    assert!(!path.exists());
    assert!(refresh(&f.path, None, CACHE_BYTES).is_err());
    assert!(!path.exists());
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
    fs::remove_dir(&journal).unwrap();
    fs::write(&journal, b"left by an interrupted discard").unwrap();
    assert_eq!(
        refresh(&f.path, None, CACHE_BYTES).unwrap(),
        Refresh::Rebuilt
    );
    assert!(!journal.exists());
    f.assert_current();
}

#[test]
fn recovers_a_truncated_cache_even_if_its_header_and_revision_survive() {
    let mut f = Fixture::new("truncate");
    put_photo(&mut f.writer, 100);
    f.start();
    let path = cache_path(&f.path);
    let size = path.metadata().unwrap().len();
    fs::OpenOptions::new()
        .write(true)
        .open(&path)
        .unwrap()
        .set_len(size - 1)
        .unwrap();
    assert!(f.reader.cached_apps(|_| Ok(true)).is_none());
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].ok, 1);
    worker::update(&f.path, None, CACHE_BYTES, 0);
    if !path.exists() {
        worker::update(&f.path, None, CACHE_BYTES, 0);
    }
    f.assert_current();
    assert_eq!(path.metadata().unwrap().len(), size);
}

#[test]
fn a_request_then_a_refusal_then_a_confirmed_access_update_the_obtained_topics() {
    use crate::{record::MODE_CALL, topic::CLIPBOARD};
    let mut f = Fixture::new("obtained");
    f.writer.record(
        10100,
        "com.a",
        Category::Service,
        "binder:android.content.IClipboard/getPrimaryClip".into(),
        MODE_CALL,
        true,
        100,
        0,
    );
    f.writer.flush(&Counters::default(), 100).unwrap();
    f.start();
    assert_eq!(report::apps(&f.reader, 0).unwrap()[0].obtained, [CLIPBOARD]);
    f.reject_rebuild();
    for (ts, ok) in [(110, false), (120, true)] {
        f.writer.record(
            10100,
            "com.a",
            Category::Permission,
            "appop:android:read_clipboard".into(),
            MODE_READ,
            ok,
            ts,
            0,
        );
        f.flush(ts);
        let app = &report::apps(&f.reader, 0).unwrap()[0];
        assert_eq!(app.topics, [CLIPBOARD]);
        assert_eq!(app.obtained.contains(&CLIPBOARD), ok);
    }
}
