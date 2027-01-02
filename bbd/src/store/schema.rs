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

use std::path::Path;

use rusqlite::{Connection, TransactionBehavior};

use super::budget::{FREE_RESERVE, checkpoint_truncate, file_bytes, has_free_space};

/// Schema version stored in `bb.db`'s `user_version`. Bump it when the layout changes.
pub(super) const SCHEMA_VERSION: i32 = 20;
pub(super) const V19_SCHEMA: i32 = 19;
pub(super) const V18_SCHEMA: i32 = 18;
/// The first schema without the control plane, which `sandbox.db` holds
/// from it on; later ones are reached from it by adding to it.
pub(super) const SPLIT_SCHEMA: i32 = 16;
pub(super) const V030_SCHEMA: i32 = 12;
pub(super) const LEGACY_LAST_UNIFIED_SCHEMA: i32 = 15;

/// The telemetry schema at `SCHEMA_VERSION`, created in a new `bb.db`.
/// Control-plane tables live in the companion `sandbox.db` (see `sandbox_schema`).
///
/// `access` answers "what did this app touch" cheaply, an hour at a time;
/// single-second rows set `implicit = 1` so their exact timestamp and counts
/// live inline on `access`, while multi-second rows store a packed observation
/// history in `detail`. Paths and package names are interned in `path` and
/// `package`. `usage_bucket` tracks per-UID tiered byte charges transactionally
/// for fair eviction.
///
/// A `sensor_session` row is one period during which an app had a sensor on:
/// one sensor on one connection of one process, at one rate (see `sensors`).
///
/// A `screen_session` row is one period of what an app did with the screen:
/// a capture, a virtual display, reading through an accessibility service,
/// or the permission to capture without asking (see `screen`).
///
/// A `net_dest` row is one hour in which an app connected to a port of an
/// address, under the name it had looked up for the address ('' where it
/// had looked none up). `sent` and `recv` are the bytes of the connections
/// that ended in the hour and were counted, `counted` how many those were:
/// not every connection is. `refused` are the attempts the sandbox refused.
pub(super) const TABLES: &str = "
CREATE TABLE package (
    id   INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE
);
CREATE TABLE path (
    id   INTEGER PRIMARY KEY,
    path TEXT NOT NULL UNIQUE
);
CREATE TABLE access (
    hour     INTEGER NOT NULL,   -- unix time / 3600
    uid      INTEGER NOT NULL,
    pkg_id   INTEGER NOT NULL,   -- references package(id)
    cat      INTEGER NOT NULL,   -- Category::code() (0..=9)
    path_id  INTEGER NOT NULL,   -- references path(id)
    mode     INTEGER NOT NULL,   -- MODE_* bits
    ok       INTEGER NOT NULL,   -- opens that succeeded
    fail     INTEGER NOT NULL,   -- opens that failed (denied, missing...)
    first_ts INTEGER NOT NULL,
    last_ts  INTEGER NOT NULL,
    items    INTEGER NOT NULL,   -- most entries one provider query returned
    implicit INTEGER NOT NULL DEFAULT 0 CHECK (implicit IN (0, 1)),
    PRIMARY KEY (hour, uid, path_id, mode)
) WITHOUT ROWID;
-- Ordinary rowid table (not WITHOUT ROWID) so variable-size `data` blobs
-- stay out of interior index pages while `(hour, uid, path_id, mode)` remains unique.
CREATE TABLE detail (
    hour    INTEGER NOT NULL,
    uid     INTEGER NOT NULL,
    path_id INTEGER NOT NULL,
    mode    INTEGER NOT NULL,
    data    BLOB    NOT NULL,
    PRIMARY KEY (hour, uid, path_id, mode),
    FOREIGN KEY (hour, uid, path_id, mode)
        REFERENCES access (hour, uid, path_id, mode) ON DELETE CASCADE
);
-- By hour first, as `access` is: a flush changes one hour, whose rows are
-- then together on a few pages.
CREATE TABLE usage_bucket (
    hour         INTEGER NOT NULL,
    uid          INTEGER NOT NULL,
    tier         INTEGER NOT NULL, -- 0=bulk_probe, 1=standard, 2=sensitive
    row_count    INTEGER NOT NULL,
    detail_bytes INTEGER NOT NULL,
    charge_bytes INTEGER NOT NULL,
    PRIMARY KEY (hour, uid, tier)
) WITHOUT ROWID;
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
CREATE TABLE screen_session (
    uid      INTEGER NOT NULL,
    kind     TEXT    NOT NULL,   -- ScreenKind::as_str()
    key      INTEGER NOT NULL,   -- the display's id for a display, else 0
    start_ts INTEGER NOT NULL,
    end_ts   INTEGER,            -- NULL while it goes on
    PRIMARY KEY (uid, kind, key, start_ts)
) WITHOUT ROWID;
CREATE TABLE net_dest (
    uid      INTEGER NOT NULL,
    hour     INTEGER NOT NULL,   -- unix time / 3600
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
CREATE TABLE clipboard_probe (
    hour     INTEGER NOT NULL,
    uid      INTEGER NOT NULL,
    kind     INTEGER NOT NULL,
    count    INTEGER NOT NULL,
    first_ts INTEGER NOT NULL,
    last_ts  INTEGER NOT NULL,
    PRIMARY KEY (hour, uid, kind)
) WITHOUT ROWID;
";

pub(super) const INDEXES: &str = "
CREATE INDEX access_last ON access (last_ts);
CREATE INDEX access_path ON access (path_id, uid, hour, mode);
CREATE INDEX usage_bucket_uid_hour ON usage_bucket (uid, hour);
CREATE INDEX usage_bucket_tier_hour ON usage_bucket (tier, hour, uid);
CREATE INDEX sensor_session_end ON sensor_session (end_ts);
CREATE INDEX screen_session_end ON screen_session (end_ts);
CREATE INDEX net_dest_last ON net_dest (last_ts, hour);
";

pub(super) const MAINTENANCE_INDEXES: &str = "
CREATE INDEX IF NOT EXISTS net_dest_hour ON net_dest (hour);
";

/// Normalize `access` to reference `path(id)` instead of duplicating path text
/// across its clustered primary key and secondary indexes, drop the redundant
/// `event_path` index / FK, and drop legacy control-plane tables that have
/// already been atomically copied and fsynced into `sandbox.db`.
pub(super) const MIGRATE_TELEMETRY_V16: &str = "
INSERT OR IGNORE INTO path (path) SELECT DISTINCT path FROM access;
CREATE TABLE access_new (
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
INSERT INTO access_new
    (hour, uid, pkg, cat, path_id, mode, ok, fail, first_ts, last_ts, items)
SELECT a.hour, a.uid, a.pkg, a.cat, p.id, a.mode, a.ok, a.fail, a.first_ts, a.last_ts, a.items
FROM access a
JOIN path p ON p.path = a.path;
DROP TABLE access;
ALTER TABLE access_new RENAME TO access;
CREATE INDEX access_uid_last ON access (uid, last_ts);
CREATE INDEX access_last ON access (last_ts);

CREATE TABLE event_new (
    uid     INTEGER NOT NULL,
    path_id INTEGER NOT NULL,
    mode    INTEGER NOT NULL,
    ts      INTEGER NOT NULL,
    ok      INTEGER NOT NULL,
    fail    INTEGER NOT NULL,
    PRIMARY KEY (uid, path_id, mode, ts)
) WITHOUT ROWID;
INSERT INTO event_new SELECT uid, path_id, mode, ts, ok, fail FROM event;
DROP TABLE event;
ALTER TABLE event_new RENAME TO event;
CREATE INDEX event_ts ON event (ts);

DROP TRIGGER IF EXISTS retain_replaced_install;
DROP TABLE IF EXISTS net_name_address;
DROP TABLE IF EXISTS net_rule;
DROP TABLE IF EXISTS net_recording;
DROP TABLE IF EXISTS sandbox_appops_undo;
DROP TABLE IF EXISTS sandbox_known;
DROP TABLE IF EXISTS sandbox_packages;
DROP TABLE IF EXISTS sandbox_global;
DROP TABLE IF EXISTS sandbox_retired;
DROP TABLE IF EXISTS sandbox;
DELETE FROM meta
 WHERE key = 'sandbox_auto'
    OR key GLOB 'sandbox_session:*'
    OR key GLOB 'sandbox_auto_added:*';
";

pub(super) fn has_tables(conn: &Connection) -> rusqlite::Result<bool> {
    conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'table')",
        [],
        |r| r.get(0),
    )
}

pub(super) fn version_of(conn: &Connection) -> rusqlite::Result<i32> {
    conn.pragma_query_value(None, "user_version", |r| r.get(0))
}

pub(super) fn has_schema(conn: &Connection) -> anyhow::Result<bool> {
    Ok(supported_version(conn)?.is_some())
}

/// Check the schema required by a query before preparing its SQL.
pub(super) fn require_schema(conn: &Connection, minimum: i32) -> anyhow::Result<()> {
    let version = version_of(conn)?;
    anyhow::ensure!(
        version >= minimum,
        "database schema {version} requires migration to {minimum} before querying records"
    );
    Ok(())
}

pub(super) fn supported_version(conn: &Connection) -> anyhow::Result<Option<i32>> {
    let version = version_of(conn)?;
    if version == 0 && !has_tables(conn)? {
        return Ok(None);
    }
    anyhow::ensure!(
        matches!(version, V030_SCHEMA..=SCHEMA_VERSION),
        "unsupported database schema {version} (expected {SCHEMA_VERSION}); use the previous module to uninstall before installing this build"
    );
    Ok(Some(version))
}

/// Initialize an empty telemetry database to `SCHEMA_VERSION`. Existing
/// v12–v18 databases must migrate first via `sandbox_schema::migrate_if_legacy`
/// and `migrate_v18::migrate_on_disk_if_needed`.
pub(super) fn create_telemetry_schema(conn: &mut Connection) -> anyhow::Result<()> {
    if version_of(conn)? == SCHEMA_VERSION {
        return Ok(());
    }
    if version_of(conn)? == 0 && !has_tables(conn)? {
        conn.pragma_update(None, "auto_vacuum", "INCREMENTAL")?;
    }
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    match supported_version(&tx)? {
        Some(SCHEMA_VERSION) => Ok(()),
        None => {
            tx.execute_batch(TABLES)?;
            tx.execute_batch(INDEXES)?;
            tx.pragma_update(None, "user_version", SCHEMA_VERSION)?;
            tx.commit()?;
            Ok(())
        }
        Some(version) => anyhow::bail!(
            "database schema {version} requires migration to {SCHEMA_VERSION} before opening telemetry"
        ),
    }
}

/// Enable incremental auto-vacuum and reclaim pages freed by migration when
/// disk space permits (SQLite VACUUM may require up to 2x original file size).
/// Non-fatal if disk is tight or another reader holds a lock; retried on later
/// startups until `auto_vacuum = INCREMENTAL` is active.
pub(super) fn maybe_compact_auto_vacuum(conn: &Connection, path: &Path) {
    let auto_vacuum: i64 = conn
        .pragma_query_value(None, "auto_vacuum", |r| r.get(0))
        .unwrap_or(0);
    if auto_vacuum == 2 {
        return;
    }
    let needed = file_bytes(conn)
        .unwrap_or(0)
        .saturating_mul(2)
        .saturating_add(FREE_RESERVE);
    if !has_free_space(path, needed).unwrap_or(false) {
        return;
    }
    if checkpoint_truncate(conn).is_blocked() {
        return;
    }
    if let Err(e) = conn.pragma_update(None, "auto_vacuum", "INCREMENTAL") {
        eprintln!("bbd: could not enable incremental auto_vacuum: {e}");
        return;
    }
    if let Err(e) = conn.execute_batch("VACUUM") {
        eprintln!("bbd: could not compact database after migration: {e}");
        return;
    }
    checkpoint_truncate(conn);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        report,
        store::{
            Reader, SandboxReader, SandboxStore, Writer, check_module_database,
            sandbox::sandbox_global,
            sandbox_schema::{SANDBOX_SCHEMA_VERSION, sandbox_path, table_exists},
        },
    };

    const APPOPS_UNDO_VERSION: i32 = 13;
    const NAME_ADDRESSES_VERSION: i32 = 14;
    const MAINTENANCE_INDEXES_VERSION: i32 = 15;

    const LEGACY_APPOPS_UNDO_SCHEMA: &str = "
    CREATE TABLE sandbox_appops_undo (
        uid INTEGER PRIMARY KEY,
        package TEXT NOT NULL,
        install_id TEXT NOT NULL,
        preimage TEXT NOT NULL,
        attempts INTEGER NOT NULL DEFAULT 0
    );
    ";

    const LEGACY_RETIRED_SANDBOX: &str = "
    CREATE TABLE sandbox_retired AS
        SELECT uid, package, enabled, android_id, saved_ops, saved_permissions, created, settings, install_id
        FROM sandbox WHERE 0;
    CREATE UNIQUE INDEX retired_install ON sandbox_retired(uid, package, install_id, android_id);
    CREATE TRIGGER retain_replaced_install BEFORE UPDATE OF install_id ON sandbox
    WHEN OLD.install_id != NEW.install_id
    BEGIN
        INSERT OR REPLACE INTO sandbox_retired
        VALUES(OLD.uid, OLD.package, OLD.enabled, OLD.android_id, OLD.saved_ops,
               OLD.saved_permissions, OLD.created, OLD.settings, OLD.install_id);
    END;
    ";

    const LEGACY_SANDBOX_AUTO_SCHEMA: &str = "
    CREATE TABLE sandbox_packages (
        uid     INTEGER NOT NULL,
        package TEXT    NOT NULL,
        PRIMARY KEY (uid, package)
    ) WITHOUT ROWID;
    CREATE TABLE sandbox_known (
        app_id  INTEGER NOT NULL,
        user    INTEGER NOT NULL,
        package TEXT    NOT NULL,
        library INTEGER NOT NULL,
        PRIMARY KEY (app_id, user, package)
    ) WITHOUT ROWID;
    ";

    const LEGACY_NET_SCHEMA: &str = "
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
    CREATE TABLE net_rule (
        uid     INTEGER NOT NULL,
        target  TEXT    NOT NULL,
        created INTEGER NOT NULL,
        manual  INTEGER NOT NULL,
        PRIMARY KEY (uid, target)
    ) WITHOUT ROWID;
    CREATE TABLE net_recording (
        uid   INTEGER PRIMARY KEY,
        since INTEGER NOT NULL
    ) WITHOUT ROWID;
    ";

    const LEGACY_NAME_ADDRESSES: &str = "
    CREATE TABLE net_name_address (
        uid        INTEGER NOT NULL,
        target     TEXT    NOT NULL,
        install_id TEXT    NOT NULL,
        address    TEXT    NOT NULL,
        expires    INTEGER NOT NULL,
        PRIMARY KEY (uid, target, install_id, address),
        FOREIGN KEY (uid, target) REFERENCES net_rule(uid, target) ON DELETE CASCADE
    ) WITHOUT ROWID;
    ";

    const LEGACY_ACCESS_AND_EVENT: &str = "
    CREATE TABLE access (
        hour     INTEGER NOT NULL,
        uid      INTEGER NOT NULL,
        pkg      TEXT    NOT NULL,
        cat      TEXT    NOT NULL,
        path     TEXT    NOT NULL,
        mode     INTEGER NOT NULL,
        ok       INTEGER NOT NULL,
        fail     INTEGER NOT NULL,
        first_ts INTEGER NOT NULL,
        last_ts  INTEGER NOT NULL,
        items    INTEGER NOT NULL,
        PRIMARY KEY (hour, uid, path, mode)
    ) WITHOUT ROWID;
    CREATE INDEX access_uid_last ON access (uid, last_ts);
    CREATE INDEX access_last ON access (last_ts);
    CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
    CREATE TABLE path (
        id   INTEGER PRIMARY KEY,
        path TEXT NOT NULL UNIQUE
    );
    CREATE TABLE event (
        uid     INTEGER NOT NULL,
        path_id INTEGER NOT NULL REFERENCES path (id),
        mode    INTEGER NOT NULL,
        ts      INTEGER NOT NULL,
        ok      INTEGER NOT NULL,
        fail    INTEGER NOT NULL,
        PRIMARY KEY (uid, path_id, mode, ts)
    ) WITHOUT ROWID;
    CREATE INDEX event_ts ON event (ts);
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
    CREATE TABLE sandbox (
        uid        INTEGER PRIMARY KEY,
        package    TEXT    NOT NULL,
        enabled    INTEGER NOT NULL,
        android_id TEXT    NOT NULL,
        saved_ops  TEXT    NOT NULL,
        saved_permissions TEXT NOT NULL,
        created    INTEGER NOT NULL,
        settings   TEXT    NOT NULL,
        install_id TEXT    NOT NULL
    ) WITHOUT ROWID;
    CREATE TABLE sandbox_global (
        item TEXT PRIMARY KEY,
        mode TEXT NOT NULL
    ) WITHOUT ROWID;
    ";

    fn assert_maintenance_indexes(conn: &Connection) {
        let net_cols: Vec<String> = conn
            .prepare("SELECT name FROM pragma_index_info('net_dest_last') ORDER BY seqno")
            .unwrap()
            .query_map([], |row| row.get(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert_eq!(net_cols, ["last_ts", "hour"]);
        let access_path_cols: Vec<String> = conn
            .prepare("SELECT name FROM pragma_index_info('access_path') ORDER BY seqno")
            .unwrap()
            .query_map([], |row| row.get(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert_eq!(access_path_cols, ["path_id", "uid", "hour", "mode"]);
        for expected in ["package", "detail", "usage_bucket", "screen_session"] {
            assert!(
                table_exists(conn, expected).unwrap(),
                "v18 table {expected} should exist"
            );
        }
        assert!(!table_exists(conn, "event").unwrap());
        let event_path_exists: bool = conn
            .query_row(
                "SELECT EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'event_path')",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(!event_path_exists);
        for legacy in [
            "sandbox",
            "sandbox_retired",
            "sandbox_global",
            "sandbox_packages",
            "sandbox_known",
            "sandbox_appops_undo",
            "net_rule",
            "net_recording",
            "net_name_address",
        ] {
            assert!(
                !table_exists(conn, legacy).unwrap(),
                "legacy control-plane table {legacy} should be removed from telemetry bb.db"
            );
        }
        let auto_vacuum: i64 = conn
            .pragma_query_value(None, "auto_vacuum", |row| row.get(0))
            .unwrap();
        assert_eq!(auto_vacuum, 2);
    }

    fn assert_appops_undo(undo: Vec<crate::store::sandbox::AppOpsUndo>, version: i32) {
        assert_eq!(undo.len(), usize::from(version >= APPOPS_UNDO_VERSION));
        if let Some(row) = undo.first() {
            assert_eq!(row.uid, 10100);
            assert_eq!(row.package, "com.example.app");
            assert_eq!(row.install_id, "installation");
            assert_eq!(row.preimage, "android:camera=default");
            assert_eq!(row.attempts, 2);
        }
    }

    fn seed_previous_schema(conn: &Connection, version: i32) {
        for batch in [
            LEGACY_ACCESS_AND_EVENT,
            LEGACY_RETIRED_SANDBOX,
            LEGACY_SANDBOX_AUTO_SCHEMA,
            LEGACY_NET_SCHEMA,
        ] {
            conn.execute_batch(batch).unwrap();
        }
        conn.execute_batch(
            "INSERT INTO sandbox VALUES
               (10100, 'com.example.app', 1, 'aabbccdd11223344', 'android:camera=0',
                'CAMERA=granted', 123, 'network=on', 'installation');
             INSERT INTO sandbox_global VALUES ('location', 'coarse');
             INSERT INTO sandbox_packages VALUES (10100, 'com.example.app');
             INSERT INTO sandbox_retired VALUES
               (10100, 'com.example.app', 0, '11223344aabbccdd', 'android:camera=1',
                'CAMERA=default', 44, 'network=off', 'older-installation');
             INSERT INTO sandbox_known VALUES (10100, -1, 'com.example.app', 0);
             INSERT INTO sensor_session VALUES
               (10100, 42, 1, 2, 3, 'android.sensor.accelerometer', 1, 100, 122, 123);
             INSERT INTO meta VALUES
               ('events_kept', 1),
               ('sandboxXsession:fake', 99),
               ('sandbox_auto', 1),
               ('sandbox_session:10100', 123),
               ('sandbox_auto_added:10100', 123);
             INSERT INTO net_rule VALUES (10100, 'domain:example.test', 123, 1);
             INSERT INTO net_recording VALUES (10100, 123);
             INSERT INTO net_dest VALUES
               (10100, 0, 'example.test', '203.0.113.7', 443, 1, 0, 0, 0, 0, 123, 123);
             INSERT INTO access VALUES
               (0, 10100, 'com.example.app', 'storage', '/fixture', 1, 1, 0, 123, 123, 0),
               (0, 10100, 'com.example.app', 'storage', '/access-only', 1, 2, 0, 124, 124, 0);
             INSERT INTO path VALUES (1, '/fixture');
             INSERT INTO event VALUES (10100, 1, 1, 123, 1, 0);",
        )
        .unwrap();
        if version >= APPOPS_UNDO_VERSION {
            conn.execute_batch(LEGACY_APPOPS_UNDO_SCHEMA).unwrap();
            conn.execute_batch(
                "INSERT INTO sandbox_appops_undo VALUES
                   (10100, 'com.example.app', 'installation', 'android:camera=default', 2);",
            )
            .unwrap();
        }
        if version >= NAME_ADDRESSES_VERSION {
            conn.execute_batch(LEGACY_NAME_ADDRESSES).unwrap();
            conn.execute_batch(
                "INSERT INTO net_name_address VALUES
                   (10100, 'domain:example.test', 'installation', '203.0.113.7', 456);",
            )
            .unwrap();
        }
        if version >= MAINTENANCE_INDEXES_VERSION {
            conn.execute_batch(
                "CREATE INDEX IF NOT EXISTS event_path ON event (path_id);
                 CREATE INDEX IF NOT EXISTS net_dest_hour ON net_dest (hour);",
            )
            .unwrap();
        }
        conn.pragma_update(None, "user_version", version).unwrap();
    }

    fn upgrade_preserves_data(version: i32) {
        let dir =
            std::env::temp_dir().join(format!("bbd-test-upgrade-{version}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("sandbox-file");
        std::fs::write(&file, b"app data").unwrap();
        let db = dir.join("bb.db");
        let conn = Connection::open(&db).unwrap();
        seed_previous_schema(&conn, version);

        check_module_database(&db).unwrap();
        let before = Reader::open(&db).unwrap();
        let before_sb = SandboxReader::open(&db).unwrap();
        assert_appops_undo(before_sb.appops_undo().unwrap(), version);
        let entries = before_sb.sandbox_entries().unwrap();
        let rules = before_sb.net_rules(10100).unwrap();
        let net = before.net_rows(10100, 0, 3600).unwrap();
        let sessions = before.sensor_sessions(10100, 0).unwrap();
        assert_legacy_reports_require_migration(&before);
        assert_eq!(version_of(&conn).unwrap(), version);
        drop((before, before_sb, conn));

        let writer = Writer::open(&db).unwrap();
        let sb_store = SandboxStore::open(&db).unwrap();
        let conn = Connection::open(&db).unwrap();
        assert_eq!(version_of(&conn).unwrap(), SCHEMA_VERSION);
        assert!(sandbox_path(&db).exists());
        assert_maintenance_indexes(&conn);
        assert_eq!(sb_store.sandbox_entries().unwrap(), entries);
        assert_eq!(sb_store.sandbox_global().unwrap(), "location=coarse");
        assert_eq!(
            sb_store.sandbox_packages(10100).unwrap(),
            ["com.example.app".to_owned()].into()
        );
        assert!(sb_store.sandbox_auto().unwrap().0);
        assert_eq!(
            sb_store.sandbox_auto_isolated_times().unwrap().get(&10100),
            Some(&123)
        );
        assert_eq!(sb_store.net_rules().unwrap(), rules);
        assert_eq!(sb_store.net_recording().unwrap()[&10100], 123);
        assert_eq!(writer.meta("events_kept").unwrap(), Some(1));
        assert_eq!(
            writer.meta("sandboxXsession:fake").unwrap(),
            Some(99),
            "exact GLOB matching must not treat '_' as a wildcard"
        );
        assert_eq!(writer.meta("sandbox_auto").unwrap(), None);
        assert_appops_undo(sb_store.appops_undo().unwrap(), version);
        assert_learned_addresses(&sb_store, version);
        let sb_conn = Connection::open(sandbox_path(&db)).unwrap();
        assert_eq!(version_of(&sb_conn).unwrap(), SANDBOX_SCHEMA_VERSION);
        assert_retired_and_known_entries(&sb_conn);

        let after = Reader::open(&db).unwrap();
        let after_sb = SandboxReader::open(&db).unwrap();
        assert_appops_undo(after_sb.appops_undo().unwrap(), version);
        assert_eq!(after_sb.sandbox_session(10100).unwrap(), Some(123));
        assert_eq!(after.net_rows(10100, 0, 3600).unwrap(), net);
        assert_eq!(after.sensor_sessions(10100, 0).unwrap(), sessions);
        assert_eq!(after.stats().unwrap().rows, 2);
        let files = report::files(&after, &[10100], &[], None, None, None, 0, 10, 0).unwrap();
        assert_eq!(files.len(), 2);
        assert_eq!(files[0].path, "/access-only");
        assert_eq!(files[1].path, "/fixture");
        let fixture_history = after.history(10100, "/fixture", 0).unwrap();
        assert_eq!(fixture_history.len(), 1);
        assert_eq!(
            (
                fixture_history[0].ts,
                fixture_history[0].mode,
                fixture_history[0].ok,
                fixture_history[0].fail
            ),
            (123, 1, 1, 0)
        );
        // Legacy access row without a matching event row must remain without detail.
        assert!(after.history(10100, "/access-only", 0).unwrap().is_empty());
        assert_eq!(std::fs::read(file).unwrap(), b"app data");
        drop((after, after_sb, sb_store, writer, conn, sb_conn));

        // Offline recovery must keep working even if telemetry `bb.db` is gone.
        assert_offline_recovery_without_telemetry(&db, &entries, &rules, version);
        std::fs::remove_dir_all(dir).unwrap();
    }

    fn assert_legacy_reports_require_migration(reader: &Reader) {
        let expected = format!("requires migration to {SCHEMA_VERSION}");
        assert!(
            reader
                .screen_sessions(10100, 0)
                .unwrap_err()
                .to_string()
                .contains(&expected)
        );
        assert!(
            report::apps(reader, 0)
                .err()
                .expect("legacy schema cannot run v18 reports")
                .to_string()
                .contains(&expected)
        );
        assert!(
            reader
                .history(10100, "/fixture", 0)
                .err()
                .expect("legacy schema cannot run v18 history")
                .to_string()
                .contains(&expected)
        );
    }

    fn assert_offline_recovery_without_telemetry(
        db: &Path,
        entries: &[crate::store::SandboxEntry],
        rules: &[crate::store::net::NetRule],
        version: i32,
    ) {
        std::fs::remove_file(db).unwrap();
        let offline = SandboxReader::open(db).unwrap();
        assert_eq!(offline.sandbox_entries().unwrap(), entries);
        assert_eq!(offline.sandbox_global().unwrap(), "location=coarse");
        assert_eq!(offline.net_rules(10100).unwrap(), rules);
        assert_appops_undo(offline.appops_undo().unwrap(), version);
    }

    fn assert_learned_addresses(store: &SandboxStore, version: i32) {
        let addresses = store.name_addresses(123).unwrap();
        if version < NAME_ADDRESSES_VERSION {
            assert!(addresses.is_empty());
        } else {
            let [address] = addresses.as_slice() else {
                panic!("expected one learned address")
            };
            assert_eq!(address.uid, 10100);
            assert_eq!(address.target, "domain:example.test");
            assert_eq!(address.install_id, "installation");
            assert_eq!(address.address, "203.0.113.7");
            assert_eq!(address.expires, 456);
        }
    }

    fn assert_retired_and_known_entries(conn: &Connection) {
        let retired: (String, String, String, String, String) = conn
            .query_row(
                "SELECT android_id, saved_ops, saved_permissions, settings, install_id
                 FROM sandbox_retired WHERE uid = 10100",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .unwrap();
        assert_eq!(
            retired,
            (
                "11223344aabbccdd".into(),
                "android:camera=1".into(),
                "CAMERA=default".into(),
                "network=off".into(),
                "older-installation".into()
            )
        );
        let known: String = conn.query_row(
            "SELECT package FROM sandbox_known WHERE app_id = 10100 AND user = -1 AND library = 0",
            [], |r| r.get(0),
        ).unwrap();
        assert_eq!(known, "com.example.app");
    }

    #[test]
    fn migrates_v030_and_creates_an_empty_appops_journal() {
        upgrade_preserves_data(V030_SCHEMA);
    }

    #[test]
    fn migrates_the_helper_transaction_schema_and_keeps_its_undo_journal() {
        upgrade_preserves_data(APPOPS_UNDO_VERSION);
    }

    #[test]
    fn migrates_the_name_address_schema_and_keeps_its_saved_addresses() {
        upgrade_preserves_data(NAME_ADDRESSES_VERSION);
    }

    #[test]
    fn migrates_v060_schema_and_normalizes_access_paths() {
        upgrade_preserves_data(MAINTENANCE_INDEXES_VERSION);
    }

    #[test]
    fn an_incompatible_database_is_preserved() {
        let dir = std::env::temp_dir().join(format!("bbd-test-version-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let sb = sandbox_path(&db);
        check_module_database(&db).unwrap();
        assert!(!db.exists() && !sb.exists());
        Writer::open(&db).unwrap();
        SandboxStore::open(&db)
            .unwrap()
            .put_sandbox_global(&[("camera", "off")])
            .unwrap();
        assert!(Reader::open(&db).is_ok());
        assert!(SandboxReader::open(&db).is_ok());
        check_module_database(&db).unwrap();

        for version in [0, V030_SCHEMA - 1, SCHEMA_VERSION + 1] {
            Connection::open(&db)
                .unwrap()
                .pragma_update(None, "user_version", version)
                .unwrap();
            let message = format!("unsupported database schema {version}");
            assert!(
                check_module_database(&db)
                    .unwrap_err()
                    .to_string()
                    .contains(&message)
            );
            assert!(
                Writer::open(&db)
                    .err()
                    .unwrap()
                    .to_string()
                    .contains(&message)
            );
            assert!(
                Reader::open(&db)
                    .err()
                    .unwrap()
                    .to_string()
                    .contains(&message)
            );

            let conn = Connection::open(&db).unwrap();
            assert_eq!(version_of(&conn).unwrap(), version);
            let sb_conn = Connection::open(&sb).unwrap();
            assert_eq!(sandbox_global(&sb_conn).unwrap(), "camera=off");
        }
        Connection::open(&db)
            .unwrap()
            .pragma_update(None, "user_version", SCHEMA_VERSION)
            .unwrap();

        for version in [0, SANDBOX_SCHEMA_VERSION + 1] {
            Connection::open(&sb)
                .unwrap()
                .pragma_update(None, "user_version", version)
                .unwrap();
            let message = format!("unsupported sandbox database schema {version}");
            assert!(
                check_module_database(&db)
                    .unwrap_err()
                    .to_string()
                    .contains(&message)
            );
            assert!(
                SandboxStore::open(&db)
                    .err()
                    .unwrap()
                    .to_string()
                    .contains(&message)
            );
            assert!(
                SandboxReader::open(&db)
                    .err()
                    .unwrap()
                    .to_string()
                    .contains(&message)
            );
            let sb_conn = Connection::open(&sb).unwrap();
            assert_eq!(version_of(&sb_conn).unwrap(), version);
            assert_eq!(sandbox_global(&sb_conn).unwrap(), "camera=off");
        }
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn foreign_sandbox_file_with_matching_version_is_rejected() {
        let dir = std::env::temp_dir().join(format!("bbd-test-foreign-sb-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let sb = sandbox_path(&db);
        let foreign = Connection::open(&sb).unwrap();
        foreign
            .execute_batch("CREATE TABLE unrelated (id INTEGER PRIMARY KEY);")
            .unwrap();
        foreign
            .pragma_update(None, "user_version", SANDBOX_SCHEMA_VERSION)
            .unwrap();
        drop(foreign);

        assert!(
            check_module_database(&db)
                .unwrap_err()
                .to_string()
                .contains("missing required table")
        );
        assert!(
            SandboxStore::open(&db)
                .err()
                .unwrap()
                .to_string()
                .contains("missing required table")
        );
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn interrupted_migration_after_rename_recopies_authoritative_legacy_wal() {
        let dir = std::env::temp_dir().join(format!("bbd-test-crash-wal-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let sb = sandbox_path(&db);
        let conn = Connection::open(&db).unwrap();
        seed_previous_schema(&conn, MAINTENANCE_INDEXES_VERSION);
        // Put legacy DB in WAL mode with an uncheckpointed write and also
        // plant a stale `sandbox.db` simulating a crash after rename before
        // `bb.db` cutover, followed by another legacy commit.
        conn.pragma_update(None, "journal_mode", "WAL").unwrap();
        conn.pragma_update(None, "wal_autocheckpoint", 0).unwrap();
        let other_db = dir.join("other.db");
        let stale_sb = SandboxStore::open(&other_db).unwrap();
        drop(stale_sb);
        std::fs::rename(sandbox_path(&other_db), &sb).unwrap();
        conn.execute(
            "INSERT INTO sandbox_appops_undo VALUES
               (10200, 'com.example.wal', 'wal-install', 'android:camera=0', 0)",
            [],
        )
        .unwrap();
        drop(conn);

        // Offline reader must prefer authoritative legacy `bb.db` until cutover.
        let before = SandboxReader::open(&db).unwrap();
        assert_eq!(before.appops_undo().unwrap().len(), 2);
        drop(before);

        // Writer must recopy from authoritative `bb.db` (including WAL-only row)
        // rather than reusing the stale `sandbox.db`.
        let _writer = Writer::open(&db).unwrap();
        let store = SandboxStore::open(&db).unwrap();
        let undo = store.appops_undo().unwrap();
        assert_eq!(undo.len(), 2);
        assert!(
            undo.iter()
                .any(|u| u.uid == 10200 && u.package == "com.example.wal")
        );
        drop(store);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn migrates_sandbox_v1_to_v2_stripping_stale_write_contacts_on_selected_entries() {
        let dir = std::env::temp_dir().join(format!("bbd-test-sb-v1-v2-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let sb = sandbox_path(&db);

        // Seed a v1 sandbox.db with:
        // - uid 10100: enabled, contacts=selected (via global), stale write_contacts in saved_ops
        // - uid 10101: enabled, contacts=on (own override), valid write_contacts in saved_ops
        // - uid 10102: disabled, contacts=selected (via global), untouched
        let store = SandboxStore::open(&db).unwrap();
        store
            .put_sandbox_global(&[("contacts", "selected:1.0123456789abcdef0123456789abcdef")])
            .unwrap();
        let entry = |uid, enabled, settings: &str| crate::store::SandboxEntry {
            uid,
            package: format!("com.example.app{uid}"),
            install_id: format!("inst-{uid}"),
            enabled,
            android_id: "0123456789abcdef".into(),
            saved_ops: "android:camera=0,android:write_contacts=2/0,android:read_sms=1".into(),
            saved_permissions: String::new(),
            created: 100,
            settings: settings.into(),
        };
        store.put_sandbox(&entry(10100, true, "")).unwrap();
        store
            .put_sandbox(&entry(10101, true, "contacts=on"))
            .unwrap();
        store.put_sandbox(&entry(10102, false, "")).unwrap();
        drop(store);

        let conn = Connection::open(&sb).unwrap();
        conn.pragma_update(None, "user_version", 1).unwrap();
        drop(conn);

        // Read-only access works before migration; opening writer migrates v1 -> v2.
        assert_eq!(
            SandboxReader::open(&db)
                .unwrap()
                .sandbox_entries()
                .unwrap()
                .len(),
            3
        );
        let migrated = SandboxStore::open(&db).unwrap();
        assert_eq!(
            migrated.sandbox_entry(10100).unwrap().unwrap().saved_ops,
            "android:camera=0,android:read_sms=1"
        );
        assert_eq!(
            migrated.sandbox_entry(10101).unwrap().unwrap().saved_ops,
            "android:camera=0,android:write_contacts=2/0,android:read_sms=1"
        );
        assert_eq!(
            migrated.sandbox_entry(10102).unwrap().unwrap().saved_ops,
            "android:camera=0,android:write_contacts=2/0,android:read_sms=1"
        );
        drop(migrated);
        let conn = Connection::open(&sb).unwrap();
        assert_eq!(version_of(&conn).unwrap(), SANDBOX_SCHEMA_VERSION);
        drop(conn);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
