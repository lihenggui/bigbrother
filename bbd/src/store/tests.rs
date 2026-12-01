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

use std::{sync::Barrier, thread};

use crate::record::{Category, MODE_READ};

use super::{Counters, Reader, SandboxEntry, SandboxReader, SandboxStore, Writer};

pub(super) fn sandbox_entry_for(uid: u32) -> SandboxEntry {
    SandboxEntry {
        uid,
        package: "com.a".into(),
        enabled: true,
        android_id: "0123456789abcdef".into(),
        saved_ops: "android:camera=default".into(),
        install_id: "test".into(),
        saved_permissions: "android.permission.ACCESS_FINE_LOCATION=granted+user_set".into(),
        created: 1000,
        settings: String::new(),
    }
}

const FLUSHES_PER_WRITER: i64 = 30;
const ACCESS: &str = "/proc/cpuinfo";

#[test]
fn wal_keeps_flushes_and_sandbox_writes_consistent_while_a_reader_holds_a_snapshot() {
    let dir = std::env::temp_dir().join(format!("bbd-test-wal-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let sandbox = SandboxStore::open(&db).unwrap();
    sandbox.put_sandbox(&sandbox_entry_for(10100)).unwrap();
    let writers = [Writer::open(&db).unwrap(), Writer::open(&db).unwrap()];
    let reader = Reader::open(&db).unwrap();
    let sb_reader = SandboxReader::open(&db).unwrap();
    let snapshot = reader.connection().unchecked_transaction().unwrap();
    let sandbox_snapshot = sb_reader.connection().unchecked_transaction().unwrap();
    assert_eq!(reader.stats().unwrap().rows, 0);
    assert_eq!(sb_reader.sandbox_entries().unwrap()[0].created, 1000);
    let start = Barrier::new(4);
    thread::scope(|scope| {
        for mut writer in writers {
            let start = &start;
            scope.spawn(move || {
                start.wait();
                for at in 1..=FLUSHES_PER_WRITER {
                    writer.record(
                        10100,
                        "com.a",
                        Category::System,
                        ACCESS.into(),
                        MODE_READ,
                        true,
                        at,
                        0,
                    );
                    writer.flush(&Counters::default(), at).unwrap();
                }
            });
        }
        let start = &start;
        scope.spawn(move || {
            start.wait();
            for _ in 0..FLUSHES_PER_WRITER {
                sandbox
                    .write_sandbox(|tx| {
                        let created: i64 = tx.query_row(
                            "SELECT created FROM sandbox WHERE uid = 10100",
                            [],
                            |row| row.get(0),
                        )?;
                        tx.execute(
                            "UPDATE sandbox SET created = ?1 WHERE uid = 10100",
                            [created + 1],
                        )?;
                        Ok(())
                    })
                    .unwrap();
            }
        });
        start.wait();
        assert!(reader.history(10100, ACCESS, 0).unwrap().is_empty());
    });
    assert_eq!(reader.stats().unwrap().rows, 0);
    assert_eq!(sb_reader.sandbox_entries().unwrap()[0].created, 1000);
    snapshot.commit().unwrap();
    sandbox_snapshot.commit().unwrap();
    assert_eq!(reader.stats().unwrap().rows, 1);
    let history = reader.history(10100, ACCESS, 0).unwrap();
    assert_eq!(history.len(), FLUSHES_PER_WRITER as usize);
    assert!(history.iter().all(|row| row.ok == 2 && row.fail == 0));
    assert_eq!(
        sb_reader.sandbox_entries().unwrap()[0].created,
        1000 + FLUSHES_PER_WRITER
    );
    drop((reader, sb_reader));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn pinned_telemetry_wal_does_not_block_sandbox_writes_or_checkpoints() {
    let dir = std::env::temp_dir().join(format!("bbd-test-split-iso-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let mut writer = Writer::open(&db).unwrap();
    let sandbox = SandboxStore::open(&db).unwrap();
    writer.record(
        10100,
        "com.a",
        Category::System,
        ACCESS.into(),
        MODE_READ,
        true,
        100,
        0,
    );
    writer.flush(&Counters::default(), 100).unwrap();

    // Pin the telemetry WAL with an active read snapshot on `bb.db`.
    let reader = Reader::open(&db).unwrap();
    let sb_reader = SandboxReader::open(&db).unwrap();
    let pinned_telemetry = reader.connection().unchecked_transaction().unwrap();
    assert_eq!(reader.stats().unwrap().rows, 1);

    // Sandbox writes and WAL truncation on `sandbox.db` proceed unblocked.
    sandbox.put_sandbox(&sandbox_entry_for(10100)).unwrap();
    let busy: i64 = sandbox
        .conn
        .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| r.get(0))
        .unwrap();
    assert_eq!(
        busy, 0,
        "pinned telemetry reader must not block sandbox.db checkpoint"
    );
    assert_eq!(sb_reader.sandbox_entries().unwrap().len(), 1);

    pinned_telemetry.commit().unwrap();
    drop((reader, sb_reader, sandbox, writer));
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn sandbox_and_telemetry_stores_survive_each_others_corruption() {
    let dir = std::env::temp_dir().join(format!("bbd-test-fault-iso-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let db = dir.join("bb.db");
    let sb_path = super::sandbox_path(&db);

    let mut writer = Writer::open(&db).unwrap();
    let sandbox = SandboxStore::open(&db).unwrap();
    sandbox.put_sandbox(&sandbox_entry_for(10100)).unwrap();
    writer.record(
        10100,
        "com.a",
        Category::System,
        ACCESS.into(),
        MODE_READ,
        true,
        100,
        0,
    );
    writer.flush(&Counters::default(), 100).unwrap();
    drop((writer, sandbox));

    // Corrupting `bb.db` must not block live `SandboxStore` or offline `SandboxReader`.
    let saved_bb = std::fs::read(&db).unwrap();
    std::fs::write(&db, b"not a sqlite database").unwrap();
    let sb_live = SandboxStore::open(&db).unwrap();
    assert_eq!(sb_live.sandbox_entries().unwrap().len(), 1);
    sb_live.put_sandbox(&sandbox_entry_for(10200)).unwrap();
    let sb_read = SandboxReader::open(&db).unwrap();
    assert_eq!(sb_read.sandbox_entries().unwrap().len(), 2);
    drop((sb_live, sb_read));

    // Restore `bb.db` and corrupt `sandbox.db`: telemetry `Reader` and `Writer` still work.
    std::fs::write(&db, saved_bb).unwrap();
    std::fs::write(&sb_path, b"not a sqlite database").unwrap();
    let tel_read = Reader::open(&db).unwrap();
    assert_eq!(tel_read.stats().unwrap().rows, 1);
    drop(tel_read);
    let tel_write = Writer::open(&db).unwrap();
    assert_eq!(tel_write.meta("last_flush").unwrap(), Some(100));
    drop(tel_write);
    std::fs::remove_dir_all(dir).unwrap();
}

#[test]
fn distinct_db_names_in_one_directory_use_separate_sandbox_files() {
    let dir = std::env::temp_dir().join(format!("bbd-test-db-names-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let default_db = dir.join("bb.db");
    let custom_a = dir.join("alpha.db");
    let custom_a_no_ext = dir.join("alpha");
    let custom_b = dir.join("beta.db");
    assert_eq!(super::sandbox_path(&default_db), dir.join("sandbox.db"));
    assert_eq!(
        super::sandbox_path(&custom_a),
        dir.join("alpha.db.sandbox.db")
    );
    assert_eq!(
        super::sandbox_path(&custom_a_no_ext),
        dir.join("alpha.sandbox.db")
    );
    assert_eq!(
        super::sandbox_path(&custom_b),
        dir.join("beta.db.sandbox.db")
    );

    let sb_a = SandboxStore::open(&custom_a).unwrap();
    let sb_b = SandboxStore::open(&custom_b).unwrap();
    let sb_no_ext = SandboxStore::open(&custom_a_no_ext).unwrap();
    sb_a.put_sandbox(&sandbox_entry_for(10100)).unwrap();
    assert_eq!(sb_a.sandbox_entries().unwrap().len(), 1);
    assert!(sb_b.sandbox_entries().unwrap().is_empty());
    assert!(sb_no_ext.sandbox_entries().unwrap().is_empty());
    drop((sb_a, sb_b, sb_no_ext));
    std::fs::remove_dir_all(dir).unwrap();
}
