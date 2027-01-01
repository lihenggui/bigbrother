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

//! Independent control-plane database (`sandbox.db`) for Jail state, recovery
//! journals, and atomic upgrade from unified pre-v16 databases.

use std::{
    fs::{File, OpenOptions},
    os::{fd::AsRawFd as _, unix::fs::OpenOptionsExt as _},
    path::{Path, PathBuf},
};

use anyhow::Context as _;
use rusqlite::{Connection, OpenFlags, Transaction, TransactionBehavior, params};

use super::{
    budget::{
        INSTALLER_SCRATCH_MARGIN, file_bytes, has_free_space, migration_scratch_bytes,
        v18_migration_scratch_bytes,
    },
    schema::{
        LEGACY_LAST_UNIFIED_SCHEMA, MAINTENANCE_INDEXES, MIGRATE_TELEMETRY_V16, SCHEMA_VERSION,
        SPLIT_SCHEMA, V18_SCHEMA, V030_SCHEMA, has_tables, maybe_compact_auto_vacuum,
        supported_version, version_of,
    },
};

/// Schema version stored in `sandbox.db`'s `user_version`.
pub(super) const SANDBOX_SCHEMA_VERSION: i32 = 2;
const V1_SANDBOX_SCHEMA: i32 = 1;

const LEGACY_APPOPS_UNDO_VERSION: i32 = 13;
const LEGACY_NAME_ADDRESSES_VERSION: i32 = 14;

/// Exact predicate selecting control-plane `meta` keys (`GLOB` treats `_` literally).
const SANDBOX_META_WHERE: &str = "key = 'sandbox_auto' \
    OR key GLOB 'sandbox_session:*' \
    OR key GLOB 'sandbox_auto_added:*'";

const REQUIRED_SANDBOX_TABLES: &[&str] = &[
    "meta",
    "sandbox",
    "sandbox_retired",
    "sandbox_global",
    "sandbox_packages",
    "sandbox_known",
    "sandbox_appops_undo",
    "net_rule",
    "net_recording",
    "net_name_address",
    "net_clear_pending",
];

const LEGACY_BASE_TABLES: &[&str] = &[
    "meta",
    "sandbox",
    "sandbox_retired",
    "sandbox_global",
    "sandbox_packages",
    "sandbox_known",
    "net_rule",
    "net_recording",
];

const SANDBOX_SCHEMA: &str = "
CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
CREATE TABLE sandbox (
    uid        INTEGER PRIMARY KEY,   -- user * 100000 + app id
    package    TEXT    NOT NULL,      -- the package the user named, for display only
    enabled    INTEGER NOT NULL,
    android_id TEXT    NOT NULL,      -- 16 hex digits, drawn on the first enable
    saved_ops  TEXT    NOT NULL,      -- the uid's app-op modes before it was enabled,
                                      -- 'op=mode[/grant],...', restored when it is disabled
    saved_permissions TEXT NOT NULL,  -- the runtime permissions the sandbox may have
                                      -- taken, each with its state before, or 'default'
                                      -- where that is not known: 'permission=state,...'
    created    INTEGER NOT NULL,
    settings   TEXT    NOT NULL,      -- 'item=mode,...'
    install_id TEXT    NOT NULL
) WITHOUT ROWID;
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
CREATE TABLE sandbox_global (
    item TEXT PRIMARY KEY,
    mode TEXT NOT NULL
) WITHOUT ROWID;
CREATE TABLE sandbox_packages (
    uid     INTEGER NOT NULL,
    package TEXT    NOT NULL,
    PRIMARY KEY (uid, package)
) WITHOUT ROWID;
CREATE TABLE sandbox_known (
    app_id  INTEGER NOT NULL,
    user    INTEGER NOT NULL,   -- the Android user; -1 for every user
    package TEXT    NOT NULL,   -- known while one of its packages is installed
    library INTEGER NOT NULL,   -- 0: app, 1: library, 2: failed, 3: missing profile
    PRIMARY KEY (app_id, user, package)
) WITHOUT ROWID;
CREATE TABLE sandbox_appops_undo (
    uid INTEGER PRIMARY KEY,
    package TEXT NOT NULL,
    install_id TEXT NOT NULL,
    preimage TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0
);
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
CREATE TABLE net_name_address (
    uid        INTEGER NOT NULL,
    target     TEXT    NOT NULL,
    install_id TEXT    NOT NULL,
    address    TEXT    NOT NULL,
    expires    INTEGER NOT NULL,
    PRIMARY KEY (uid, target, install_id, address),
    FOREIGN KEY (uid, target) REFERENCES net_rule(uid, target) ON DELETE CASCADE
) WITHOUT ROWID;
CREATE INDEX net_name_address_expires ON net_name_address (expires);
CREATE TABLE net_clear_pending (
    uid       INTEGER PRIMARY KEY,
    before_ts INTEGER NOT NULL
) WITHOUT ROWID;
";

/// Companion control-plane database path for `telemetry_db`.
///
/// The standard `bb.db` maps to `sandbox.db` in the same directory. Every
/// other filename `<name>` maps injectively to `<name>.sandbox.db` so distinct
/// databases in one directory (such as `foo` and `foo.db`) never collide.
pub fn sandbox_path(telemetry_db: &Path) -> PathBuf {
    if telemetry_db == Path::new(":memory:") {
        return PathBuf::from(":memory:");
    }
    let Some(name) = telemetry_db.file_name().and_then(|n| n.to_str()) else {
        return telemetry_db.with_file_name("sandbox.db");
    };
    if name == "bb.db" {
        return telemetry_db.with_file_name("sandbox.db");
    }
    telemetry_db.with_file_name(format!("{name}.sandbox.db"))
}

fn companion_sidecar(sb: &Path, suffix: &str) -> PathBuf {
    let name = sb
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("sandbox.db");
    sb.with_file_name(format!(".{name}.{suffix}"))
}

pub(super) fn table_exists(conn: &Connection, table: &str) -> rusqlite::Result<bool> {
    conn.query_row(
        "SELECT EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?1)",
        [table],
        |r| r.get(0),
    )
}

pub(super) fn has_appops_undo(conn: &Connection) -> anyhow::Result<bool> {
    Ok(table_exists(conn, "sandbox_appops_undo")?)
}

#[derive(Debug, PartialEq, Eq)]
enum SandboxFileState {
    AbsentOrEmpty,
    Valid,
    Invalid(String),
}

fn validate_sandbox_schema(conn: &Connection) -> anyhow::Result<()> {
    let version = version_of(conn)?;
    anyhow::ensure!(
        (V1_SANDBOX_SCHEMA..=SANDBOX_SCHEMA_VERSION).contains(&version),
        "unsupported sandbox database schema {version} (expected {SANDBOX_SCHEMA_VERSION})"
    );
    for table in REQUIRED_SANDBOX_TABLES {
        anyhow::ensure!(
            table_exists(conn, table)?,
            "sandbox database is missing required table {table}"
        );
    }
    Ok(())
}

fn classify_sandbox_file(sb: &Path) -> anyhow::Result<SandboxFileState> {
    if sb == Path::new(":memory:") || !sb.try_exists()? {
        return Ok(SandboxFileState::AbsentOrEmpty);
    }
    let conn = Connection::open_with_flags(sb, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .with_context(|| format!("opening {}", sb.display()))?;
    let version = version_of(&conn)?;
    if version == 0 && !has_tables(&conn)? {
        return Ok(SandboxFileState::AbsentOrEmpty);
    }
    match validate_sandbox_schema(&conn) {
        Ok(()) => Ok(SandboxFileState::Valid),
        Err(e) => Ok(SandboxFileState::Invalid(e.to_string())),
    }
}

fn validate_legacy_tables(conn: &Connection, version: i32) -> anyhow::Result<()> {
    for table in LEGACY_BASE_TABLES {
        anyhow::ensure!(
            table_exists(conn, table)?,
            "legacy database schema {version} is missing required table {table}"
        );
    }
    if version >= LEGACY_APPOPS_UNDO_VERSION {
        anyhow::ensure!(
            table_exists(conn, "sandbox_appops_undo")?,
            "legacy database schema {version} is missing required table sandbox_appops_undo"
        );
    }
    if version >= LEGACY_NAME_ADDRESSES_VERSION {
        anyhow::ensure!(
            table_exists(conn, "net_name_address")?,
            "legacy database schema {version} is missing required table net_name_address"
        );
    }
    Ok(())
}

/// Open and fsync the directory containing `path`, using `.` for bare basenames.
pub(super) fn sync_parent_dir(path: &Path) -> anyhow::Result<()> {
    let dir = match path.parent() {
        Some(p) if !p.as_os_str().is_empty() => p,
        _ => Path::new("."),
    };
    File::open(dir)
        .with_context(|| format!("opening directory {}", dir.display()))?
        .sync_all()
        .with_context(|| format!("syncing directory {}", dir.display()))
}

fn ensure_parent_dir(path: &Path) -> anyhow::Result<()> {
    let Some(dir) = path.parent() else {
        return Ok(());
    };
    if dir.as_os_str().is_empty() || dir.try_exists()? {
        return Ok(());
    }
    std::fs::create_dir_all(dir).with_context(|| format!("creating {}", dir.display()))?;
    sync_parent_dir(dir)
}

pub(super) fn with_init_lock<T>(
    sb: &Path,
    action: impl FnOnce() -> anyhow::Result<T>,
) -> anyhow::Result<T> {
    ensure_parent_dir(sb)?;
    let lock_path = companion_sidecar(sb, "init.lock");
    let lock_file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(false)
        .mode(0o600)
        .open(&lock_path)
        .with_context(|| format!("opening {}", lock_path.display()))?;
    if unsafe { libc::flock(lock_file.as_raw_fd(), libc::LOCK_EX) } != 0 {
        return Err(std::io::Error::last_os_error()).context("locking sandbox.db init");
    }
    let result = action();
    let _ = unsafe { libc::flock(lock_file.as_raw_fd(), libc::LOCK_UN) };
    result
}

/// Check both `sandbox.db` and `bb.db` before the installer replaces its daemon.
pub fn check_module_database(telemetry_db: &Path) -> anyhow::Result<()> {
    check_module_database_with_space(telemetry_db, has_free_space)
}

fn check_module_database_with_space(
    telemetry_db: &Path,
    has_space: impl FnOnce(&Path, u64) -> anyhow::Result<bool>,
) -> anyhow::Result<()> {
    let sb = sandbox_path(telemetry_db);
    let sb_state = classify_sandbox_file(&sb)?;
    if let SandboxFileState::Invalid(msg) = sb_state {
        anyhow::bail!("{msg}");
    }
    if telemetry_db == Path::new(":memory:") || !telemetry_db.try_exists()? {
        return Ok(());
    }
    let conn = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .with_context(|| format!("opening {}", telemetry_db.display()))?;
    let Some(version) = supported_version(&conn)? else {
        return Ok(());
    };
    if version == SCHEMA_VERSION {
        return Ok(());
    }
    let needed = if version == V18_SCHEMA {
        // Upgraded in place: the log holds a new `usage_bucket` and its
        // indexes, some 45 bytes a row.
        let rows: u32 = conn.query_row("SELECT count(*) FROM usage_bucket", [], |r| r.get(0))?;
        INSTALLER_SCRATCH_MARGIN.saturating_add(u64::from(rows) * 64)
    } else if version >= SPLIT_SCHEMA {
        v18_migration_scratch_bytes(&conn, telemetry_db)?.saturating_add(INSTALLER_SCRATCH_MARGIN)
    } else {
        validate_legacy_tables(&conn, version)?;
        migration_scratch_bytes(&conn, telemetry_db)?.saturating_add(INSTALLER_SCRATCH_MARGIN)
    };
    anyhow::ensure!(
        has_space(telemetry_db, needed)?,
        "not enough free space to upgrade database schema from {version} to {SCHEMA_VERSION} (need at least {} MiB free)",
        needed.div_ceil(1024 * 1024)
    );
    Ok(())
}

/// Atomically split a legacy unified v12–v15 `bb.db` into `sandbox.db` + v16
/// `bb.db` under an exclusive init lock and a single `BEGIN IMMEDIATE`
/// transaction on `bb.db`.
///
/// While `bb.db` remains at v12–v15, it is the sole authoritative source: if a
/// prior attempt crashed before `bb.db` committed v16, this recopies cleanly
/// from `bb.db`, fsyncs both `sandbox.db` and its parent directory, and only
/// then commits the v16 cutover on `bb.db`.
pub(super) fn migrate_if_legacy(telemetry_db: &Path) -> anyhow::Result<()> {
    if telemetry_db == Path::new(":memory:") || !telemetry_db.try_exists()? {
        return Ok(());
    }
    let sb = sandbox_path(telemetry_db);
    with_init_lock(&sb, || migrate_locked(telemetry_db, &sb))
}

fn migrate_locked(telemetry_db: &Path, sb: &Path) -> anyhow::Result<()> {
    let mut conn = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_WRITE)
        .with_context(|| format!("opening {}", telemetry_db.display()))?;
    let upgraded = {
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        match supported_version(&tx)? {
            None => return Ok(()),
            Some(version) if version >= SPLIT_SCHEMA => return Ok(()),
            Some(version) => {
                if let SandboxFileState::Invalid(msg) = classify_sandbox_file(sb)? {
                    anyhow::bail!("{msg}");
                }
                validate_legacy_tables(&tx, version)?;
                let needed = migration_scratch_bytes(&tx, telemetry_db)?;
                anyhow::ensure!(
                    has_free_space(telemetry_db, needed)?,
                    "not enough free space to upgrade database schema from {version} to {SCHEMA_VERSION} (need at least {} MiB free)",
                    needed.div_ceil(1024 * 1024)
                );
                // Stage, fsync, rename, and fsync the parent dir BEFORE
                // dropping any legacy table from `bb.db`.
                stage_and_publish_sandbox(sb, Some((&tx, version)))?;
                tx.execute_batch(MIGRATE_TELEMETRY_V16)?;
                tx.execute_batch(MAINTENANCE_INDEXES)?;
                // Subsequent telemetry upgrades run via `migrate_v18`.
                tx.pragma_update(None, "user_version", SPLIT_SCHEMA)?;
                tx.commit()?;
                true
            }
        }
    };
    const SYNC_VACUUM_MAX_BYTES: u64 = 16 * 1024 * 1024;
    if upgraded && file_bytes(&conn).unwrap_or(u64::MAX) <= SYNC_VACUUM_MAX_BYTES {
        maybe_compact_auto_vacuum(&conn, telemetry_db);
    }
    Ok(())
}

/// Added to a `sandbox.db` that lacks it: nothing else refers to it, and a
/// report without it takes nothing for withheld.
const HELD_TABLE: &str = "
CREATE TABLE IF NOT EXISTS sandbox_held (
    uid     INTEGER NOT NULL,
    items   TEXT    NOT NULL,   -- 'item,...'
    started INTEGER NOT NULL,
    seen    INTEGER NOT NULL,   -- when last found in force
    open    INTEGER NOT NULL    -- 1 while in force
);
CREATE TABLE IF NOT EXISTS sandbox_request (
    uid     INTEGER NOT NULL,
    item    TEXT    NOT NULL,
    last_ts INTEGER NOT NULL,
    PRIMARY KEY (uid, item)
) WITHOUT ROWID;";

/// Open `sandbox.db` for durable control-plane writes (`synchronous = FULL`, WAL).
/// If `bb.db` is an unmigrated v12–v15 database, atomically splits it first.
/// Once `sandbox.db` exists and is valid, opens it without requiring `bb.db`.
pub(super) fn open_sandbox_connection(telemetry_db: &Path) -> anyhow::Result<Connection> {
    if telemetry_db == Path::new(":memory:") {
        let mut conn = Connection::open_in_memory()?;
        conn.pragma_update(None, "foreign_keys", true)?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute_batch(SANDBOX_SCHEMA)?;
        tx.execute_batch(HELD_TABLE)?;
        tx.pragma_update(None, "user_version", SANDBOX_SCHEMA_VERSION)?;
        tx.commit()?;
        return Ok(conn);
    }
    let sb = sandbox_path(telemetry_db);
    with_init_lock(&sb, || ensure_sandbox_ready(telemetry_db, &sb))?;
    let mut conn = Connection::open(&sb).with_context(|| format!("opening {}", sb.display()))?;
    validate_sandbox_schema(&conn)?;
    conn.pragma_update(None, "foreign_keys", true)?;
    conn.pragma_update(None, "journal_mode", "WAL")?;
    conn.pragma_update(None, "synchronous", "FULL")?;
    conn.pragma_update(None, "journal_size_limit", 1024 * 1024)?;
    if version_of(&conn)? < SANDBOX_SCHEMA_VERSION {
        migrate_sandbox_v1_to_v2(&mut conn)?;
    }
    conn.execute_batch(HELD_TABLE)
        .context("adding when items were in force")?;
    Ok(conn)
}

/// Strip stale `android:write_contacts` entries left in `saved_ops` by v1
/// releases on enabled `contacts=selected:` rows so the first startup captures
/// Android's live `write_contacts` mode before enforcing it.
fn migrate_sandbox_v1_to_v2(conn: &mut Connection) -> anyhow::Result<()> {
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    if version_of(&tx)? < SANDBOX_SCHEMA_VERSION {
        let global_contacts: Option<String> = tx
            .query_row(
                "SELECT mode FROM sandbox_global WHERE item = 'contacts'",
                [],
                |row| row.get(0),
            )
            .ok();
        let rows: Vec<(u32, String, String)> = {
            let mut stmt =
                tx.prepare("SELECT uid, settings, saved_ops FROM sandbox WHERE enabled = 1")?;
            stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
                .collect::<rusqlite::Result<_>>()?
        };
        for (uid, settings, saved_ops) in rows {
            if effective_contacts_is_selected(&settings, global_contacts.as_deref()) {
                let cleaned = strip_saved_op(&saved_ops, "android:write_contacts");
                if cleaned != saved_ops {
                    tx.execute(
                        "UPDATE sandbox SET saved_ops = ?1 WHERE uid = ?2",
                        rusqlite::params![cleaned, uid],
                    )?;
                }
            }
        }
        tx.pragma_update(None, "user_version", SANDBOX_SCHEMA_VERSION)?;
    }
    tx.commit()?;
    Ok(())
}

fn effective_contacts_is_selected(settings: &str, global_contacts: Option<&str>) -> bool {
    let own = settings
        .split(',')
        .filter_map(|pair| pair.split_once('='))
        .find_map(|(item, mode)| (item == "contacts").then_some(mode));
    own.or(global_contacts)
        .is_some_and(|mode| mode.starts_with("selected:"))
}

fn strip_saved_op(saved_ops: &str, target: &str) -> String {
    saved_ops
        .split(',')
        .filter(|pair| !pair.is_empty() && pair.split_once('=').is_none_or(|(k, _)| k != target))
        .collect::<Vec<_>>()
        .join(",")
}

fn ensure_sandbox_ready(telemetry_db: &Path, sb: &Path) -> anyhow::Result<()> {
    match classify_sandbox_file(sb)? {
        SandboxFileState::Invalid(msg) => anyhow::bail!("{msg}"),
        SandboxFileState::Valid => {
            // If a prior migration crashed after rename but before `bb.db`
            // committed v16, finish the authoritative split now. If `bb.db`
            // is missing or unreadable, keep serving the valid `sandbox.db`.
            if is_writable_legacy_unified(telemetry_db) {
                migrate_locked(telemetry_db, sb)?;
            }
            Ok(())
        }
        SandboxFileState::AbsentOrEmpty => {
            if telemetry_db.try_exists()? {
                migrate_locked(telemetry_db, sb)?;
                if classify_sandbox_file(sb)? == SandboxFileState::Valid {
                    return Ok(());
                }
            }
            stage_and_publish_sandbox(sb, None)
        }
    }
}

/// Open the control-plane database read-only. Prefers an unmigrated v12–v15
/// `bb.db` while it is still authoritative, otherwise opens `sandbox.db`
/// without requiring `bb.db` to exist or be readable.
pub(super) fn open_sandbox_reader_connection(telemetry_db: &Path) -> anyhow::Result<Connection> {
    let sb = sandbox_path(telemetry_db);
    let sb_state = classify_sandbox_file(&sb)?;
    if let SandboxFileState::Invalid(msg) = sb_state {
        anyhow::bail!("{msg}");
    }
    if is_readable_legacy_unified(telemetry_db) {
        let conn = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .with_context(|| format!("opening {}", telemetry_db.display()))?;
        let version = version_of(&conn)?;
        if matches!(version, V030_SCHEMA..=LEGACY_LAST_UNIFIED_SCHEMA) {
            return Ok(conn);
        }
    }
    if sb_state == SandboxFileState::Valid {
        let conn = Connection::open_with_flags(&sb, OpenFlags::SQLITE_OPEN_READ_ONLY)
            .with_context(|| format!("opening {}", sb.display()))?;
        validate_sandbox_schema(&conn)?;
        return Ok(conn);
    }
    // Neither an unmigrated unified DB nor a valid `sandbox.db` was ready:
    // inspect `telemetry_db` to produce an accurate diagnostic.
    let conn = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
        .with_context(|| {
            format!(
                "opening {} (has the daemon run yet?)",
                telemetry_db.display()
            )
        })?;
    match supported_version(&conn)? {
        None => anyhow::bail!(
            "{} has no records yet (has the daemon run yet?)",
            telemetry_db.display()
        ),
        Some(version) if version >= SPLIT_SCHEMA => {
            anyhow::bail!("sandbox database {} is missing", sb.display())
        }
        Some(_) => Ok(conn),
    }
}

fn is_writable_legacy_unified(telemetry_db: &Path) -> bool {
    let Ok(true) = telemetry_db.try_exists() else {
        return false;
    };
    let Ok(conn) = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_WRITE)
    else {
        return false;
    };
    matches!(
        version_of(&conn),
        Ok(V030_SCHEMA..=LEGACY_LAST_UNIFIED_SCHEMA)
    )
}

fn is_readable_legacy_unified(telemetry_db: &Path) -> bool {
    let Ok(true) = telemetry_db.try_exists() else {
        return false;
    };
    let Ok(conn) = Connection::open_with_flags(telemetry_db, OpenFlags::SQLITE_OPEN_READ_ONLY)
    else {
        return false;
    };
    matches!(
        version_of(&conn),
        Ok(V030_SCHEMA..=LEGACY_LAST_UNIFIED_SCHEMA)
    )
}

fn stage_and_publish_sandbox(
    sb: &Path,
    legacy: Option<(&Transaction<'_>, i32)>,
) -> anyhow::Result<()> {
    let tmp = companion_sidecar(sb, "tmp");
    let tmp_journal = companion_sidecar(sb, "tmp-journal");
    // Remove leftover staging files from an interrupted attempt while holding the flock.
    let _ = std::fs::remove_file(&tmp);
    let _ = std::fs::remove_file(&tmp_journal);
    // Exclusive creation with 0600 prevents symlink following in custom dirs.
    OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(&tmp)
        .with_context(|| format!("creating {}", tmp.display()))?;

    let stage_res = populate_staged_sandbox(&tmp, legacy);
    if let Err(e) = stage_res {
        let _ = std::fs::remove_file(&tmp);
        let _ = std::fs::remove_file(&tmp_journal);
        return Err(e);
    }
    std::fs::rename(&tmp, sb)
        .with_context(|| format!("publishing {} -> {}", tmp.display(), sb.display()))?;
    // Propagate directory-sync errors: callers must never drop legacy tables
    // unless `sandbox.db`'s directory entry is durably synced.
    sync_parent_dir(sb)?;
    Ok(())
}

fn populate_staged_sandbox(
    tmp: &Path,
    legacy: Option<(&Transaction<'_>, i32)>,
) -> anyhow::Result<()> {
    {
        let mut conn =
            Connection::open(tmp).with_context(|| format!("opening {}", tmp.display()))?;
        conn.pragma_update(None, "foreign_keys", true)?;
        conn.pragma_update(None, "auto_vacuum", "INCREMENTAL")?;
        // Build in DELETE journal mode so the staged file is self-contained
        // with no sidecar WAL before atomic rename.
        conn.pragma_update(None, "journal_mode", "DELETE")?;
        conn.pragma_update(None, "synchronous", "FULL")?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute_batch(SANDBOX_SCHEMA)?;
        if let Some((src, version)) = legacy {
            copy_legacy_control_plane(src, version, &tx)?;
        }
        tx.pragma_update(None, "user_version", SANDBOX_SCHEMA_VERSION)?;
        tx.commit()?;
    }
    File::open(tmp)
        .with_context(|| format!("reopening {} for sync", tmp.display()))?
        .sync_all()
        .with_context(|| format!("syncing {}", tmp.display()))?;
    Ok(())
}

fn copy_legacy_control_plane(
    src: &Connection,
    version: i32,
    tx: &Transaction<'_>,
) -> anyhow::Result<()> {
    copy_sandbox_entries(src, tx)?;
    copy_sandbox_retired(src, tx)?;
    copy_sandbox_aux(src, tx)?;
    copy_sandbox_meta(src, tx)?;
    if version >= LEGACY_APPOPS_UNDO_VERSION {
        copy_appops_undo(src, tx)?;
    }
    copy_net_control(src, version, tx)?;
    Ok(())
}

fn copy_sandbox_entries(src: &Connection, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read = src.prepare(
        "SELECT uid, package, enabled, android_id, saved_ops, saved_permissions,
                created, settings, install_id
         FROM sandbox",
    )?;
    let mut write = tx.prepare(
        "INSERT INTO sandbox
             (uid, package, enabled, android_id, saved_ops, saved_permissions,
              created, settings, install_id)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
    )?;
    let mut rows = read.query([])?;
    while let Some(r) = rows.next()? {
        write.execute(params![
            r.get::<_, u32>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, bool>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, String>(4)?,
            r.get::<_, String>(5)?,
            r.get::<_, i64>(6)?,
            r.get::<_, String>(7)?,
            r.get::<_, String>(8)?,
        ])?;
    }
    Ok(())
}

fn copy_sandbox_retired(src: &Connection, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read = src.prepare(
        "SELECT uid, package, enabled, android_id, saved_ops, saved_permissions,
                created, settings, install_id
         FROM sandbox_retired",
    )?;
    let mut write = tx.prepare(
        "INSERT INTO sandbox_retired
             (uid, package, enabled, android_id, saved_ops, saved_permissions,
              created, settings, install_id)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
    )?;
    let mut rows = read.query([])?;
    while let Some(r) = rows.next()? {
        write.execute(params![
            r.get::<_, u32>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, bool>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, String>(4)?,
            r.get::<_, String>(5)?,
            r.get::<_, i64>(6)?,
            r.get::<_, String>(7)?,
            r.get::<_, String>(8)?,
        ])?;
    }
    Ok(())
}

fn copy_sandbox_aux(src: &Connection, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read_global = src.prepare("SELECT item, mode FROM sandbox_global")?;
    let mut write_global = tx.prepare("INSERT INTO sandbox_global (item, mode) VALUES (?1, ?2)")?;
    let mut rows = read_global.query([])?;
    while let Some(r) = rows.next()? {
        write_global.execute(params![r.get::<_, String>(0)?, r.get::<_, String>(1)?])?;
    }

    let mut read_pkg = src.prepare("SELECT uid, package FROM sandbox_packages")?;
    let mut write_pkg =
        tx.prepare("INSERT INTO sandbox_packages (uid, package) VALUES (?1, ?2)")?;
    let mut rows = read_pkg.query([])?;
    while let Some(r) = rows.next()? {
        write_pkg.execute(params![r.get::<_, u32>(0)?, r.get::<_, String>(1)?])?;
    }

    let mut read_known = src.prepare("SELECT app_id, user, package, library FROM sandbox_known")?;
    let mut write_known = tx.prepare(
        "INSERT INTO sandbox_known (app_id, user, package, library) VALUES (?1, ?2, ?3, ?4)",
    )?;
    let mut rows = read_known.query([])?;
    while let Some(r) = rows.next()? {
        write_known.execute(params![
            r.get::<_, u32>(0)?,
            r.get::<_, i32>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, i32>(3)?,
        ])?;
    }
    Ok(())
}

fn copy_sandbox_meta(src: &Connection, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let sql = format!("SELECT key, value FROM meta WHERE {SANDBOX_META_WHERE}");
    let mut read = src.prepare(&sql)?;
    let mut write = tx.prepare("INSERT INTO meta (key, value) VALUES (?1, ?2)")?;
    let mut rows = read.query([])?;
    while let Some(r) = rows.next()? {
        write.execute(params![r.get::<_, String>(0)?, r.get::<_, i64>(1)?])?;
    }
    Ok(())
}

fn copy_appops_undo(src: &Connection, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read = src
        .prepare("SELECT uid, package, install_id, preimage, attempts FROM sandbox_appops_undo")?;
    let mut write = tx.prepare(
        "INSERT INTO sandbox_appops_undo (uid, package, install_id, preimage, attempts)
         VALUES (?1, ?2, ?3, ?4, ?5)",
    )?;
    let mut rows = read.query([])?;
    while let Some(r) = rows.next()? {
        write.execute(params![
            r.get::<_, u32>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, i64>(4)?,
        ])?;
    }
    Ok(())
}

fn copy_net_control(src: &Connection, version: i32, tx: &Transaction<'_>) -> anyhow::Result<()> {
    let mut read_rule = src.prepare("SELECT uid, target, created, manual FROM net_rule")?;
    let mut write_rule =
        tx.prepare("INSERT INTO net_rule (uid, target, created, manual) VALUES (?1, ?2, ?3, ?4)")?;
    let mut rows = read_rule.query([])?;
    while let Some(r) = rows.next()? {
        write_rule.execute(params![
            r.get::<_, u32>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, i64>(2)?,
            r.get::<_, bool>(3)?,
        ])?;
    }

    let mut read_rec = src.prepare("SELECT uid, since FROM net_recording")?;
    let mut write_rec = tx.prepare("INSERT INTO net_recording (uid, since) VALUES (?1, ?2)")?;
    let mut rows = read_rec.query([])?;
    while let Some(r) = rows.next()? {
        write_rec.execute(params![r.get::<_, u32>(0)?, r.get::<_, i64>(1)?])?;
    }

    if version >= LEGACY_NAME_ADDRESSES_VERSION {
        let mut read_addr =
            src.prepare("SELECT uid, target, install_id, address, expires FROM net_name_address")?;
        let mut write_addr = tx.prepare(
            "INSERT INTO net_name_address (uid, target, install_id, address, expires)
             VALUES (?1, ?2, ?3, ?4, ?5)",
        )?;
        let mut rows = read_addr.query([])?;
        while let Some(r) = rows.next()? {
            write_addr.execute(params![
                r.get::<_, u32>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, i64>(4)?,
            ])?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::Writer;

    #[test]
    fn preflight_checks_upgrade_space_without_migrating() {
        let dir = std::env::temp_dir().join(format!("bbd-preflight-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        drop(Writer::open(&db).unwrap());
        let conn = Connection::open(&db).unwrap();
        conn.execute_batch("DROP TABLE screen_session; PRAGMA user_version = 16;")
            .unwrap();
        let expected_needed = v18_migration_scratch_bytes(&conn, &db)
            .unwrap()
            .saturating_add(INSTALLER_SCRATCH_MARGIN);
        let low_space = check_module_database_with_space(&db, |path, bytes| {
            assert_eq!(path, db);
            assert_eq!(bytes, expected_needed);
            Ok(false)
        })
        .unwrap_err();
        assert!(
            low_space
                .to_string()
                .contains("not enough free space to upgrade database schema from 16 to 19")
        );
        check_module_database_with_space(&db, |_, _| Ok(true)).unwrap();
        assert_eq!(version_of(&conn).unwrap(), SPLIT_SCHEMA);
        assert!(!table_exists(&conn, "screen_session").unwrap());
        // v18 is upgraded in place, without room for a second copy.
        conn.pragma_update(None, "user_version", V18_SCHEMA)
            .unwrap();
        check_module_database_with_space(&db, |_, bytes| Ok(bytes == INSTALLER_SCRATCH_MARGIN))
            .unwrap();
        drop(conn);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
