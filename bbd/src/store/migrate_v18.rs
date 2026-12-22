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

//! Crash-safe schema v16/v17 → v18 telemetry migration.
//!
//! For on-disk databases, builds the compacted v18 database in a sibling
//! staging file (`auto_vacuum = INCREMENTAL`, secondary indexes created after
//! bulk load), fsyncs it, checkpoints the source out of WAL mode so no stale
//! WAL frames can ever replay onto the replacement, and atomically renames the
//! staging file into place.

use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::ErrorKind,
    os::unix::fs::OpenOptionsExt as _,
    path::{Path, PathBuf},
};

use anyhow::Context as _;
use rusqlite::{Connection, OpenFlags, OptionalExtension as _, Transaction, params};

use crate::{
    clock::HOUR,
    record::{Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
};

use super::{
    budget::{
        ACCESS_ROW_CHARGE, DETAIL_ROW_OVERHEAD, TIER_BULK_PROBE, TIER_SENSITIVE, TIER_STANDARD,
        has_free_space, v18_migration_scratch_bytes,
    },
    detail::{DetailObs, encode},
    revision,
    sandbox_schema::{sync_parent_dir, table_exists, with_init_lock},
    schema::{SCHEMA_VERSION, SPLIT_SCHEMA, V18_INDEXES, V18_TABLES, supported_version},
};

fn staging_path(db: &Path) -> PathBuf {
    let mut name = db.as_os_str().to_owned();
    name.push(".v18.tmp");
    PathBuf::from(name)
}

fn remove_if_present(path: &Path) -> anyhow::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(()),
        result => result.with_context(|| format!("removing {}", path.display())),
    }
}

fn cleanup_sqlite_files(path: &Path) -> anyhow::Result<()> {
    remove_if_present(path)?;
    for suffix in ["-journal", "-wal", "-shm"] {
        let mut sidecar = path.as_os_str().to_owned();
        sidecar.push(suffix);
        remove_if_present(Path::new(&sidecar))?;
    }
    Ok(())
}

/// Migrate an on-disk v16/v17 `bb.db` to v18 atomically via a staging file.
/// No-op for absent, empty, `:memory:`, or already-v18 databases.
pub(super) fn migrate_on_disk_if_needed(db: &Path) -> anyhow::Result<()> {
    if db == Path::new(":memory:") || !db.try_exists()? {
        return Ok(());
    }
    let sb = super::sandbox_schema::sandbox_path(db);
    with_init_lock(&sb, || migrate_on_disk_locked(db))
}

fn migrate_on_disk_locked(db: &Path) -> anyhow::Result<()> {
    let src = Connection::open(db).with_context(|| format!("opening {}", db.display()))?;
    let Some(version) = supported_version(&src)? else {
        return Ok(());
    };
    if version == SCHEMA_VERSION {
        return Ok(());
    }
    anyhow::ensure!(
        version >= SPLIT_SCHEMA,
        "database schema {version} must split before migrating to {SCHEMA_VERSION}"
    );
    let needed = v18_migration_scratch_bytes(&src, db)?;
    anyhow::ensure!(
        has_free_space(db, needed)?,
        "not enough free space to upgrade database schema from {version} to {SCHEMA_VERSION} (need at least {} MiB free)",
        needed.div_ceil(1024 * 1024)
    );
    // Flush any WAL frames and verify source switched cleanly to DELETE mode
    // before copying so the staging attach sees a complete snapshot and no
    // active WAL remains when we atomically rename the replacement into place.
    let mode: String = src.pragma_update_and_check(None, "journal_mode", "DELETE", |r| r.get(0))?;
    anyhow::ensure!(
        mode.eq_ignore_ascii_case("delete"),
        "cannot migrate {} while another connection holds WAL mode (journal_mode={mode})",
        db.display()
    );
    let has_screen = table_exists(&src, "screen_session")?;
    drop(src);
    for suffix in ["-wal", "-journal"] {
        let mut sidecar = db.as_os_str().to_owned();
        sidecar.push(suffix);
        anyhow::ensure!(
            !Path::new(&sidecar).try_exists()?,
            "cannot migrate {} while {} is still present",
            db.display(),
            Path::new(&sidecar).display()
        );
    }

    let staging = staging_path(db);
    cleanup_sqlite_files(&staging)?;
    let build_result = build_staging_db(db, &staging, has_screen);
    if let Err(err) = build_result {
        let _ = cleanup_sqlite_files(&staging);
        return Err(err);
    }
    fs::rename(&staging, db)
        .with_context(|| format!("replacing {} with migrated database", db.display()))?;
    sync_parent_dir(db)?;
    Ok(())
}

fn build_staging_db(src_path: &Path, staging_path: &Path, has_screen: bool) -> anyhow::Result<()> {
    // Create the staging file exclusively with owner-only permissions before
    // opening with SQLITE_OPEN_NOFOLLOW so symlinks cannot be followed.
    OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(staging_path)
        .with_context(|| format!("creating {}", staging_path.display()))?;
    let mut dst = Connection::open_with_flags(
        staging_path,
        OpenFlags::default() | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )
    .with_context(|| format!("opening {}", staging_path.display()))?;
    dst.pragma_update(None, "auto_vacuum", "INCREMENTAL")?;
    dst.pragma_update(None, "journal_mode", "DELETE")?;
    dst.pragma_update(None, "synchronous", "OFF")?;
    dst.pragma_update(None, "foreign_keys", false)?;

    let src_str = src_path
        .to_str()
        .ok_or_else(|| anyhow::anyhow!("non-utf8 telemetry database path"))?;
    let escaped = src_str
        .replace('%', "%25")
        .replace('?', "%3F")
        .replace('#', "%23");
    dst.execute(
        "ATTACH DATABASE ?1 AS src",
        [format!("file:{escaped}?mode=ro")],
    )?;

    let tx = dst.transaction()?;
    tx.execute_batch(V18_TABLES)?;
    copy_aux_tables(&tx, has_screen)?;
    // Defensively invalidate any summary cache revision alongside FORMAT bump.
    tx.execute("DELETE FROM meta WHERE key = ?1", [revision::KEY])?;
    migrate_access_and_events(&tx)?;
    populate_usage_buckets(&tx)?;
    tx.execute_batch(V18_INDEXES)?;
    tx.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    tx.commit()?;

    dst.execute("DETACH DATABASE src", [])?;
    drop(dst);
    File::open(staging_path)
        .with_context(|| format!("opening {} for fsync", staging_path.display()))?
        .sync_all()
        .with_context(|| format!("syncing {}", staging_path.display()))?;
    Ok(())
}

fn copy_aux_tables(tx: &Transaction<'_>, has_screen: bool) -> anyhow::Result<()> {
    tx.execute_batch(
        "INSERT INTO meta (key, value) SELECT key, value FROM src.meta;
         INSERT INTO path (id, path) SELECT id, path FROM src.path;
         INSERT INTO sensor_session
             (uid, pid, proc_start, connection, handle, sensor, continuous, period_ns, start_ts, end_ts)
         SELECT uid, pid, proc_start, connection, handle, sensor, continuous, period_ns, start_ts, end_ts
         FROM src.sensor_session;
         INSERT INTO net_dest
             (uid, hour, host, addr, port, conn, refused, sent, recv, counted, first_ts, last_ts)
         SELECT uid, hour, host, addr, port, conn, refused, sent, recv, counted, first_ts, last_ts
         FROM src.net_dest;",
    )?;
    if has_screen {
        tx.execute_batch(
            "INSERT INTO screen_session (uid, kind, key, start_ts, end_ts)
             SELECT uid, kind, key, start_ts, end_ts FROM src.screen_session;",
        )?;
    }
    Ok(())
}

fn migrate_access_and_events(tx: &Transaction<'_>) -> anyhow::Result<()> {
    let pkg_ids = copy_packages(tx)?;
    copy_access_rows(tx, &pkg_ids)?;
    pack_events_into_details(tx)?;
    Ok(())
}

fn copy_packages(tx: &Transaction<'_>) -> anyhow::Result<HashMap<String, i64>> {
    tx.execute(
        "INSERT INTO package (name) SELECT DISTINCT pkg FROM src.access ORDER BY pkg",
        [],
    )?;
    let mut stmt = tx.prepare("SELECT id, name FROM package")?;
    let mut map = HashMap::new();
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        map.insert(row.get::<_, String>(1)?, row.get::<_, i64>(0)?);
    }
    Ok(map)
}

fn copy_access_rows(tx: &Transaction<'_>, pkg_ids: &HashMap<String, i64>) -> anyhow::Result<()> {
    let mut read = tx.prepare(
        "SELECT hour, uid, pkg, cat, path_id, mode, ok, fail, first_ts, last_ts, items
         FROM src.access
         ORDER BY hour, uid, path_id, mode",
    )?;
    let mut insert = tx.prepare(
        "INSERT INTO access
             (hour, uid, pkg_id, cat, path_id, mode, ok, fail, first_ts, last_ts, items, implicit)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 0)
         ON CONFLICT (hour, uid, path_id, mode) DO UPDATE SET
             ok = ok + excluded.ok,
             fail = fail + excluded.fail,
             first_ts = min(first_ts, excluded.first_ts),
             last_ts = max(last_ts, excluded.last_ts),
             items = max(items, excluded.items)",
    )?;
    let mut rows = read.query([])?;
    while let Some(row) = rows.next()? {
        let pkg = row.get_ref(2)?.as_str()?;
        let pkg_id = pkg_ids
            .get(pkg)
            .copied()
            .ok_or_else(|| anyhow::anyhow!("missing interned package id during migration"))?;
        let cat_str = row.get_ref(3)?.as_str()?;
        let cat_code = Category::parse(cat_str).unwrap_or(Category::Storage).code();
        let raw_hour: i64 = row.get(0)?;
        let first_ts: i64 = row.get(8)?;
        let last_ts: i64 = row.get(9)?;
        // Legacy writers used truncating `ts / 3600`; normalize any negative-ts
        // row whose timestamps lie before `raw_hour * 3600` to Euclidean hour.
        let hour = if first_ts < 0 && last_ts < 0 {
            first_ts.div_euclid(HOUR)
        } else {
            raw_hour
        };
        insert.execute(params![
            hour,
            row.get::<_, u32>(1)?,
            pkg_id,
            i64::from(cat_code),
            row.get::<_, i64>(4)?,
            row.get::<_, Mode>(5)?,
            row.get::<_, i64>(6)?,
            row.get::<_, i64>(7)?,
            first_ts,
            last_ts,
            row.get::<_, i64>(10)?,
        ])?;
    }
    Ok(())
}

type GroupKey = (i64, u32, i64, Mode);

fn pack_events_into_details(tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read = tx.prepare(
        "SELECT uid, path_id, mode, ts, ok, fail
         FROM src.event
         ORDER BY uid, path_id, mode, ts",
    )?;
    let mut lookup_access = tx.prepare(
        "SELECT ok, fail, first_ts, last_ts
         FROM access
         WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
    )?;
    let mut mark_implicit = tx.prepare(
        "UPDATE access SET implicit = 1
         WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
    )?;
    let mut insert_detail = tx.prepare(
        "INSERT INTO detail (hour, uid, path_id, mode, data)
         VALUES (?1, ?2, ?3, ?4, ?5)",
    )?;

    let mut current: Option<(GroupKey, Vec<DetailObs>)> = None;
    let mut rows = read.query([])?;
    while let Some(row) = rows.next()? {
        let uid: u32 = row.get(0)?;
        let path_id: i64 = row.get(1)?;
        let mode: Mode = row.get(2)?;
        let ts: i64 = row.get(3)?;
        let ok: i64 = row.get(4)?;
        let fail: i64 = row.get(5)?;
        if ok < 0 || fail < 0 || (ok == 0 && fail == 0) {
            continue;
        }
        let hour = ts.div_euclid(HOUR);
        if hour.checked_mul(HOUR).is_none() {
            continue;
        }
        let key = (hour, uid, path_id, mode);
        let obs = DetailObs { ts, ok, fail };
        match &mut current {
            Some((cur_key, buf)) if *cur_key == key => buf.push(obs),
            _ => {
                if let Some((prev_key, buf)) = current.take() {
                    flush_event_group(
                        &mut lookup_access,
                        &mut mark_implicit,
                        &mut insert_detail,
                        prev_key,
                        &buf,
                    )?;
                }
                current = Some((key, vec![obs]));
            }
        }
    }
    if let Some((prev_key, buf)) = current {
        flush_event_group(
            &mut lookup_access,
            &mut mark_implicit,
            &mut insert_detail,
            prev_key,
            &buf,
        )?;
    }
    Ok(())
}

fn flush_event_group(
    lookup_access: &mut rusqlite::Statement<'_>,
    mark_implicit: &mut rusqlite::Statement<'_>,
    insert_detail: &mut rusqlite::Statement<'_>,
    (hour, uid, path_id, mode): GroupKey,
    obs: &[DetailObs],
) -> anyhow::Result<()> {
    let Some((acc_ok, acc_fail, first_ts, last_ts)): Option<(i64, i64, i64, i64)> = lookup_access
        .query_row(params![hour, uid, path_id, mode], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
        })
        .optional()?
    else {
        // Orphaned event row with no matching hourly access parent.
        return Ok(());
    };
    if obs.len() == 1
        && first_ts == last_ts
        && obs[0].ts == first_ts
        && obs[0].ok == acc_ok
        && obs[0].fail == acc_fail
    {
        mark_implicit.execute(params![hour, uid, path_id, mode])?;
    } else {
        let blob = encode(hour, obs)?;
        insert_detail.execute(params![hour, uid, path_id, mode, blob])?;
    }
    Ok(())
}

pub(super) fn populate_usage_buckets(tx: &Transaction<'_>) -> anyhow::Result<()> {
    tx.execute(
        "INSERT INTO usage_bucket (uid, tier, hour, row_count, detail_bytes, charge_bytes)
         SELECT a.uid,
                CASE
                    WHEN a.cat = ?1 AND (a.mode & ?2) != 0 AND (a.mode & ?3) = 0 THEN ?4
                    WHEN a.cat IN (?5, ?6, ?7, ?8, ?9) THEN ?10
                    ELSE ?11
                END AS tier,
                a.hour,
                count(*),
                coalesce(sum(CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?12 END), 0),
                count(*) * ?13 + coalesce(sum(CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?12 END), 0)
           FROM access a
           LEFT JOIN detail d
             ON d.hour = a.hour AND d.uid = a.uid AND d.path_id = a.path_id AND d.mode = a.mode
          GROUP BY a.uid, tier, a.hour",
        params![
            i64::from(Category::Storage.code()),
            i64::from(NOT_FILE_OPEN),
            i64::from(FILE_OPEN),
            i64::from(TIER_BULK_PROBE),
            i64::from(Category::Device.code()),
            i64::from(Category::Command.code()),
            i64::from(Category::Personal.code()),
            i64::from(Category::Service.code()),
            i64::from(Category::Permission.code()),
            i64::from(TIER_SENSITIVE),
            i64::from(TIER_STANDARD),
            DETAIL_ROW_OVERHEAD,
            ACCESS_ROW_CHARGE,
        ],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        report::{self, AppTimelineQuery},
        store::{Reader, Writer},
    };

    const V17_FIXTURE_SCHEMA: &str = "
        CREATE TABLE path (id INTEGER PRIMARY KEY, path TEXT NOT NULL UNIQUE);
        CREATE TABLE access (
            hour     INTEGER NOT NULL,
            uid      INTEGER NOT NULL,
            pkg      TEXT    NOT NULL,
            cat      TEXT    NOT NULL,
            path_id  INTEGER NOT NULL,
            mode     INTEGER NOT NULL,
            ok       INTEGER NOT NULL,
            fail     INTEGER NOT NULL,
            first_ts INTEGER NOT NULL,
            last_ts  INTEGER NOT NULL,
            items    INTEGER NOT NULL,
            PRIMARY KEY (hour, uid, path_id, mode)
        ) WITHOUT ROWID;
        CREATE INDEX access_uid_last ON access (uid, last_ts);
        CREATE INDEX access_last ON access (last_ts);
        CREATE TABLE event (
            uid     INTEGER NOT NULL,
            path_id INTEGER NOT NULL,
            mode    INTEGER NOT NULL,
            ts      INTEGER NOT NULL,
            ok      INTEGER NOT NULL,
            fail    INTEGER NOT NULL,
            PRIMARY KEY (uid, path_id, mode, ts)
        ) WITHOUT ROWID;
        CREATE INDEX event_ts ON event (ts);
        CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
        CREATE TABLE sensor_session (
            uid        INTEGER NOT NULL,
            pid        INTEGER NOT NULL,
            proc_start INTEGER NOT NULL,
            connection INTEGER NOT NULL,
            handle     INTEGER NOT NULL,
            sensor     TEXT    NOT NULL,
            continuous INTEGER NOT NULL,
            period_ns  INTEGER NOT NULL,
            start_ts   INTEGER NOT NULL,
            end_ts     INTEGER,
            PRIMARY KEY (uid, pid, connection, handle, start_ts)
        ) WITHOUT ROWID;
        CREATE INDEX sensor_session_end ON sensor_session (end_ts);
        CREATE TABLE screen_session (
            uid      INTEGER NOT NULL,
            kind     TEXT    NOT NULL,
            key      INTEGER NOT NULL,
            start_ts INTEGER NOT NULL,
            end_ts   INTEGER,
            PRIMARY KEY (uid, kind, key, start_ts)
        ) WITHOUT ROWID;
        CREATE INDEX screen_session_end ON screen_session (end_ts);
        CREATE TABLE net_dest (
            uid      INTEGER NOT NULL,
            hour     INTEGER NOT NULL,
            host     TEXT    NOT NULL,
            addr     TEXT    NOT NULL,
            port     INTEGER NOT NULL,
            conn     INTEGER NOT NULL,
            refused  INTEGER NOT NULL,
            sent     INTEGER NOT NULL,
            recv     INTEGER NOT NULL,
            counted  INTEGER NOT NULL,
            first_ts INTEGER NOT NULL,
            last_ts  INTEGER NOT NULL,
            PRIMARY KEY (uid, hour, host, addr, port)
        ) WITHOUT ROWID;
        CREATE INDEX net_dest_hour ON net_dest (hour);
    ";

    fn seed_v17_rich_db(db: &Path) {
        let conn = Connection::open(db).unwrap();
        conn.execute_batch(V17_FIXTURE_SCHEMA).unwrap();
        conn.execute_batch(
            "INSERT INTO path VALUES
                 (1, '/storage/emulated/0/DCIM/single.jpg'),
                 (2, '/storage/emulated/0/DCIM/burst.jpg'),
                 (3, '/storage/emulated/0/DCIM/evicted_single.jpg'),
                 (4, 'content://media/external/images/media'),
                 (5, 'binder:android.content.IClipboard/getPrimaryClip'),
                 (6, '/storage/emulated/0/Download/evicted_uniform.bin'),
                 (7, '/storage/emulated/0/Download/evicted_mixed.bin');
             -- Hour 1 (3600..7199) and Hour 2 (7200..10799).
             -- Intentionally insert 'com.z' before 'com.a' so pkg_id order opposes lexicographic max(pkg).
             INSERT INTO access VALUES
                 (1, 10100, 'com.z', 'storage',  1, 1, 2, 0, 3610, 3610, 0),
                 (1, 10100, 'com.a', 'storage',  2, 1, 3, 1, 3620, 4000, 0),
                 (1, 10100, 'com.a', 'storage',  3, 8, 1, 0, 3630, 3630, 0),
                 (1, 10100, 'com.a', 'provider', 4, 64, 1, 0, 3700, 3700, 42),
                 (1, 10200, 'com.b', 'service',  5, 1536, 2, 0, 3800, 3900, 0),
                 (1, 10100, 'com.a', 'storage',  6, 1, 4, 0, 3605, 4100, 0),
                 (1, 10100, 'com.a', 'storage',  7, 1, 2, 2, 3605, 4100, 0),
                 (2, 10100, 'com.a', 'storage',  1, 1, 1, 0, 7250, 7250, 0);
             INSERT INTO event VALUES
                 (10100, 1, 1, 3610, 2, 0),
                 (10100, 2, 1, 3620, 1, 0),
                 (10100, 2, 1, 3950, 2, 1),
                 (10100, 4, 64, 3700, 1, 0),
                 (10200, 5, 1536, 3800, 1, 0),
                 (10200, 5, 1536, 3900, 1, 0),
                 (10100, 1, 1, 7250, 1, 0);
             INSERT INTO meta VALUES ('events_kept', 15);
             INSERT INTO screen_session VALUES (10100, 'capture', 0, 3650, 3700);
             INSERT INTO net_dest VALUES (10100, 1, 'example.org', '203.0.113.5', 443, 2, 0, 100, 200, 1, 3610, 3900);
             PRAGMA user_version = 17;",
        )
        .unwrap();
    }

    fn assert_migrated_tables(conn: &Connection) {
        let implicit_flags: Vec<(i64, i64)> = conn
            .prepare("SELECT path_id, implicit FROM access WHERE hour = 1 ORDER BY path_id")
            .unwrap()
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert_eq!(
            implicit_flags,
            [(1, 1), (2, 0), (3, 0), (4, 1), (5, 0), (6, 0), (7, 0)]
        );
        let detail_paths: Vec<i64> = conn
            .prepare("SELECT path_id FROM detail ORDER BY path_id")
            .unwrap()
            .query_map([], |r| r.get(0))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert_eq!(detail_paths, [2, 5]);
        let bucket_totals: (i64, i64) = conn
            .query_row(
                "SELECT sum(row_count), sum(detail_bytes) FROM usage_bucket",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        let expected_detail_bytes: i64 = conn
            .query_row(
                "SELECT sum(length(data) + ?1) FROM detail",
                [DETAIL_ROW_OVERHEAD],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(bucket_totals, (8, expected_detail_bytes));
    }

    fn assert_migrated_reports(reader: &Reader) {
        let apps = report::apps(reader, 0).unwrap();
        assert_eq!(apps.len(), 2);
        let a10100 = apps.iter().find(|a| a.uid == 10100).unwrap();
        assert_eq!(a10100.pkg, "com.z");
        assert_eq!((a10100.storage, a10100.provider), (5, 1));

        let clipped_files =
            report::files(reader, &[10100], &[], None, None, None, 3900, 20, 0).unwrap();
        let summary: Vec<_> = clipped_files
            .iter()
            .map(|f| (f.path.as_str(), f.ok, f.fail, f.first_ts, f.last_ts))
            .collect();
        assert_eq!(
            summary,
            [
                ("/storage/emulated/0/DCIM/single.jpg", 1, 0, 7250, 7250),
                (
                    "/storage/emulated/0/Download/evicted_uniform.bin",
                    1,
                    0,
                    4100,
                    4100
                ),
                ("/storage/emulated/0/DCIM/burst.jpg", 2, 1, 3950, 3950),
            ]
        );
        assert_eq!(
            reader
                .history(10100, "/storage/emulated/0/DCIM/single.jpg", 0)
                .unwrap()
                .iter()
                .map(|h| (h.ts, h.ok, h.fail))
                .collect::<Vec<_>>(),
            [(7250, 1, 0), (3610, 2, 0)]
        );
        assert_eq!(
            reader
                .history(10100, "/storage/emulated/0/DCIM/burst.jpg", 0)
                .unwrap()
                .iter()
                .map(|h| (h.ts, h.ok, h.fail))
                .collect::<Vec<_>>(),
            [(3950, 2, 1), (3620, 1, 0)]
        );
        assert!(
            reader
                .history(10100, "/storage/emulated/0/DCIM/evicted_single.jpg", 0)
                .unwrap()
                .is_empty()
        );
        assert_eq!(
            reader
                .history_of(
                    10200,
                    &["binder:android.content.IClipboard/getPrimaryClip".into()],
                    0,
                    Some(true),
                )
                .unwrap()
                .len(),
            2
        );
        let tl = report::app_timeline(
            reader,
            AppTimelineQuery {
                uid: 10100,
                since: 3600,
                until: 7300,
                cursor: None,
                limit: 50,
                include_activity: true,
            },
        )
        .unwrap();
        assert!(!tl.entries.is_empty());
        assert_eq!(tl.activity.as_ref().unwrap().len(), 2);
        assert_eq!(reader.screen_sessions(10100, 0).unwrap().len(), 1);
        assert_eq!(reader.net_rows(10100, 3600, 7200).unwrap().len(), 1);
        assert_eq!(reader.stats().unwrap().rows, 8);
    }

    #[test]
    fn migrates_v17_rich_workload_preserving_every_report_and_usage_bucket() {
        let dir = std::env::temp_dir().join(format!("bbd-v18-rich-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        seed_v17_rich_db(&db);

        let _writer = Writer::open(&db).unwrap();
        let conn = Connection::open(&db).unwrap();
        assert_migrated_tables(&conn);
        let reader = Reader::open(&db).unwrap();
        assert_migrated_reports(&reader);

        drop((reader, conn, _writer));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn staging_migration_cleans_stale_tmp_and_leaves_source_intact_on_failure() {
        let dir = std::env::temp_dir().join(format!("bbd-v18-crash-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        seed_v17_rich_db(&db);

        let tmp = staging_path(&db);
        fs::write(&tmp, b"partial junk").unwrap();

        let src = Connection::open(&db).unwrap();
        src.execute("DROP TABLE event", []).unwrap();
        drop(src);

        assert!(migrate_on_disk_if_needed(&db).is_err());
        assert!(!tmp.exists());
        let after_fail = Connection::open(&db).unwrap();
        let version: i32 = after_fail
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .unwrap();
        assert_eq!(version, 17);
        after_fail
            .execute_batch(
                "CREATE TABLE event (
                     uid INTEGER NOT NULL, path_id INTEGER NOT NULL, mode INTEGER NOT NULL,
                     ts INTEGER NOT NULL, ok INTEGER NOT NULL, fail INTEGER NOT NULL,
                     PRIMARY KEY (uid, path_id, mode, ts)
                 ) WITHOUT ROWID;",
            )
            .unwrap();
        drop(after_fail);

        migrate_on_disk_if_needed(&db).unwrap();
        assert!(!tmp.exists());
        let after_ok = Connection::open(&db).unwrap();
        let version: i32 = after_ok
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .unwrap();
        assert_eq!(version, SCHEMA_VERSION);
        drop(after_ok);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn staging_migration_aborts_without_data_loss_when_reader_pins_wal() {
        let dir = std::env::temp_dir().join(format!("bbd-v18-wal-pin-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        seed_v17_rich_db(&db);
        let src = Connection::open(&db).unwrap();
        src.pragma_update(None, "journal_mode", "WAL").unwrap();
        src.pragma_update(None, "wal_autocheckpoint", 0).unwrap();
        src.execute("INSERT INTO meta VALUES ('wal_only_marker', 777)", [])
            .unwrap();
        // Hold a concurrent read snapshot so journal_mode cannot switch to DELETE.
        let mut reader = Connection::open(&db).unwrap();
        let snap = reader.transaction().unwrap();
        let _count: i64 = snap
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        drop(src);

        assert!(migrate_on_disk_if_needed(&db).is_err());
        // Release the reader; WAL-only write must still be intact and migration succeeds.
        drop(snap);
        drop(reader);

        migrate_on_disk_if_needed(&db).unwrap();
        let migrated = Connection::open(&db).unwrap();
        let marker: i64 = migrated
            .query_row(
                "SELECT value FROM meta WHERE key = 'wal_only_marker'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(marker, 777);
        drop(migrated);
        fs::remove_dir_all(dir).unwrap();
    }
}
