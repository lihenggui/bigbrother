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
    assert!(!f.reader.meta().unwrap().contains_key(REVISION));
    // A delta must not delete and reinsert every group.
    let cache = Connection::open(cache_path(&f.path)).unwrap();
    cache
        .execute_batch(
            "CREATE TRIGGER no_rebuild BEFORE DELETE ON summary
                         BEGIN SELECT RAISE(ABORT, 'unexpected rebuild'); END;",
        )
        .unwrap();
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
    let before = revision(&f.writer.conn).unwrap();
    f.writer
        .conn
        .execute_batch(
            "CREATE TRIGGER reject_event BEFORE INSERT ON event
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
    assert_eq!(revision(&f.writer.conn).unwrap(), before);
    f.assert_current();
    f.writer
        .conn
        .execute_batch("DROP TRIGGER reject_event")
        .unwrap();
    f.flush(120);
    assert_ne!(revision(&f.writer.conn).unwrap(), before);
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
