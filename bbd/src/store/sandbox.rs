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

//! Control-plane store (`sandbox.db`) for Jail configuration, saved grants,
//! AppOps undo journals, retired installs, and network rules.

use std::{
    collections::{BTreeMap, BTreeSet},
    path::{Path, PathBuf},
    sync::mpsc,
};

use rusqlite::{Connection, OptionalExtension as _, Transaction, TransactionBehavior, params};

use super::{
    budget::{self, FREE_RESERVE, checkpoint_truncate, has_free_space, incremental_vacuum},
    sandbox_schema::{
        has_appops_undo, open_sandbox_connection, open_sandbox_reader_connection, sandbox_path,
        table_exists,
    },
};

const NAME_ADDRESS_PRUNE_BATCH: i64 = 1000;
const NAME_ADDRESS_PRUNE_STEPS: usize = 8;
const SANDBOX_WAL_CHECKPOINT_THRESHOLD: u64 = 1024 * 1024;
const SANDBOX_VACUUM_PAGES: u32 = 256;

/// Durable control-plane writer backed exclusively by `sandbox.db`
/// (`synchronous = FULL`, WAL, `auto_vacuum = INCREMENTAL`, no telemetry cap).
pub struct SandboxStore {
    pub(super) conn: Connection,
    path: PathBuf,
    pub(super) telemetry_db: PathBuf,
    /// Notifies the telemetry writer to drop buffered `net_dest` rows and
    /// drain `net_clear_pending` for cleared or retired UIDs.
    net_cleared: Option<mpsc::Sender<super::net::Clear>>,
}

/// Read-only control-plane reader backed by `sandbox.db` (or a legacy pre-v16
/// `bb.db` before upgrade has split it).
pub struct SandboxReader {
    conn: Connection,
}

impl SandboxStore {
    /// Open `sandbox.db` for durable writes, atomically splitting a legacy
    /// v12–v15 `bb.db` first when present.
    pub fn open(telemetry_db: &Path) -> anyhow::Result<Self> {
        let conn = open_sandbox_connection(telemetry_db)?;
        Ok(Self {
            conn,
            path: sandbox_path(telemetry_db),
            telemetry_db: telemetry_db.to_owned(),
            net_cleared: None,
        })
    }

    /// Connect the telemetry channel so `request_net_clear` and
    /// `retire_sandbox` notify the recording loop to drop buffered rows and
    /// delete `net_dest` in `bb.db`.
    pub fn tell_net_cleared(&mut self, cleared: mpsc::Sender<super::net::Clear>) {
        self.net_cleared = Some(cleared);
    }

    /// Run an atomic, durable (`synchronous = FULL`) transaction on `sandbox.db`.
    pub(super) fn write_sandbox(
        &self,
        write: impl FnOnce(&Transaction<'_>) -> anyhow::Result<()>,
    ) -> anyhow::Result<()> {
        let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate)?;
        write(&tx)?;
        tx.commit()?;
        Ok(())
    }

    /// Write a sandbox entry over whatever was stored for its uid.
    pub fn put_sandbox(&self, entry: &SandboxEntry) -> anyhow::Result<()> {
        self.write_sandbox(|tx| Self::write_sandbox_entry(tx, entry))
    }

    /// Take an old installation out and discard the network control state tied
    /// to its UID atomically in `sandbox.db`, recording a durable
    /// `net_clear_pending` tombstone so stale `net_dest` rows in `bb.db` are
    /// hidden immediately and deleted as soon as telemetry is writable.
    pub fn retire_sandbox(&self, entry: &SandboxEntry) -> anyhow::Result<()> {
        let mut retired = entry.clone();
        retired.enabled = false;
        let now = crate::clock::now();
        self.write_sandbox(|tx| {
            Self::write_sandbox_entry(tx, &retired)?;
            Self::forget_held(tx, entry.uid)?;
            Self::forget_requests(tx, entry.uid)?;
            tx.execute("DELETE FROM net_rule WHERE uid = ?1", params![entry.uid])?;
            tx.execute(
                "DELETE FROM net_recording WHERE uid = ?1",
                params![entry.uid],
            )?;
            Self::record_net_clear_pending(tx, entry.uid, now)?;
            Ok(())
        })?;
        self.dispatch_net_clear(entry.uid, now, true);
        Ok(())
    }

    /// Durably mark `uid`'s network history as cleared up to `now`, notify the
    /// telemetry writer to drop buffered rows, and delete persisted `net_dest`
    /// rows when `bb.db` is writable.
    pub fn request_net_clear(&self, uid: u32, now: i64) -> anyhow::Result<usize> {
        self.write_sandbox(|tx| Self::record_net_clear_pending(tx, uid, now))?;
        Ok(self.dispatch_net_clear(uid, now, false))
    }

    fn record_net_clear_pending(
        tx: &Transaction<'_>,
        uid: u32,
        before_ts: i64,
    ) -> anyhow::Result<()> {
        tx.execute(
            "INSERT INTO net_clear_pending (uid, before_ts) VALUES (?1, ?2)
             ON CONFLICT (uid) DO UPDATE SET before_ts = max(before_ts, excluded.before_ts)",
            params![uid, before_ts],
        )?;
        Ok(())
    }

    fn dispatch_net_clear(&self, uid: u32, before_ts: i64, retired: bool) -> usize {
        let cutoff = (!retired).then_some(before_ts);
        let mut deleted = 0usize;
        if let Some(cleared) = &self.net_cleared {
            // Notify the recording loop to drop buffered rows and drain pending clears.
            let _ = cleared.send((uid, cutoff));
        }
        if self.telemetry_db != Path::new(":memory:")
            && self.telemetry_db.exists()
            && let Ok(conn) = Connection::open(&self.telemetry_db)
            && let Ok(n) = super::net::delete_net(&conn, uid, cutoff)
        {
            deleted = n;
            // Only clear the tombstone here when no separate recording loop holds
            // in-memory buffered rows for `uid` that have not been dropped yet.
            if self.net_cleared.is_none() {
                let _ = self.complete_net_clear(uid, before_ts);
            }
        }
        deleted
    }

    /// Pending UID network-history deletions awaiting telemetry cleanup.
    pub fn pending_net_clears(&self) -> anyhow::Result<Vec<(u32, i64)>> {
        let mut stmt = self
            .conn
            .prepare("SELECT uid, before_ts FROM net_clear_pending ORDER BY uid")?;
        let rows = stmt.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?;
        Ok(rows.collect::<Result<_, _>>()?)
    }

    /// Remove a pending network-history deletion once telemetry has cleared
    /// rows up to at least `before_ts`.
    pub fn complete_net_clear(&self, uid: u32, before_ts: i64) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute(
                "DELETE FROM net_clear_pending WHERE uid = ?1 AND before_ts <= ?2",
                params![uid, before_ts],
            )?;
            Ok(())
        })
    }

    /// Bounded control-plane maintenance: prune expired learned name addresses,
    /// reclaim freelist pages, and truncate the `sandbox.db` WAL when idle.
    pub fn maintain(&self, now: i64) -> anyhow::Result<usize> {
        if !has_free_space(&self.path, FREE_RESERVE)? {
            checkpoint_truncate(&self.conn);
            return Ok(0);
        }
        let mut removed = 0usize;
        for _ in 0..NAME_ADDRESS_PRUNE_STEPS {
            let batch = {
                let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate)?;
                let deleted = tx.execute(
                    "DELETE FROM net_name_address
                     WHERE (uid, target, install_id, address) IN (
                         SELECT uid, target, install_id, address
                         FROM net_name_address
                         WHERE expires <= ?1
                         ORDER BY expires
                         LIMIT ?2
                     )",
                    params![now, NAME_ADDRESS_PRUNE_BATCH],
                )?;
                tx.commit()?;
                deleted
            };
            removed += batch;
            if (batch as i64) < NAME_ADDRESS_PRUNE_BATCH {
                break;
            }
            if checkpoint_truncate(&self.conn).is_blocked() {
                return Ok(removed);
            }
        }
        let needs_checkpoint =
            removed > 0 || budget::wal_bytes(&self.path) >= SANDBOX_WAL_CHECKPOINT_THRESHOLD;
        if needs_checkpoint && !checkpoint_truncate(&self.conn).is_blocked() && removed > 0 {
            incremental_vacuum(&self.conn, SANDBOX_VACUUM_PAGES);
            checkpoint_truncate(&self.conn);
        }
        Ok(removed)
    }

    fn write_sandbox_entry(tx: &Transaction<'_>, entry: &SandboxEntry) -> anyhow::Result<()> {
        tx.execute(
            "INSERT INTO sandbox (uid, package, enabled, android_id, saved_ops, saved_permissions,
                                  created, settings, install_id)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT (uid) DO UPDATE SET
                 package = excluded.package, enabled = excluded.enabled,
                 android_id = excluded.android_id, saved_ops = excluded.saved_ops,
                 saved_permissions = excluded.saved_permissions,
                 created = excluded.created, settings = excluded.settings, install_id = excluded.install_id",
            params![
                entry.uid, entry.package, entry.enabled, entry.android_id, entry.saved_ops,
                entry.saved_permissions, entry.created, entry.settings, entry.install_id,
            ],
        )?;
        if !entry.enabled {
            Self::clear_sandbox_session(tx, entry.uid)?;
            Self::clear_sandbox_auto_added(tx, entry.uid)?;
        }
        Ok(())
    }

    fn write_sandbox_session(tx: &Transaction<'_>, uid: u32, started: i64) -> anyhow::Result<()> {
        tx.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![sandbox_session_key(uid), started],
        )?;
        Ok(())
    }

    fn clear_sandbox_session(tx: &Transaction<'_>, uid: u32) -> anyhow::Result<()> {
        tx.execute(
            "DELETE FROM meta WHERE key = ?1",
            params![sandbox_session_key(uid)],
        )?;
        Ok(())
    }

    fn write_sandbox_auto_added(
        tx: &Transaction<'_>,
        uid: u32,
        started: i64,
    ) -> anyhow::Result<()> {
        tx.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![sandbox_auto_added_key(uid), started],
        )?;
        Ok(())
    }

    fn clear_sandbox_auto_added(tx: &Transaction<'_>, uid: u32) -> anyhow::Result<()> {
        tx.execute(
            "DELETE FROM meta WHERE key = ?1",
            params![sandbox_auto_added_key(uid)],
        )?;
        Ok(())
    }

    pub fn stage_appops(&self, undo: &AppOpsUndo) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute(
                "INSERT INTO sandbox_appops_undo (uid, package, install_id, preimage) VALUES (?1, ?2, ?3, ?4)",
                params![undo.uid, undo.package, undo.install_id, undo.preimage],
            )?;
            Ok(())
        })
    }

    pub fn appops_undo(&self) -> anyhow::Result<Vec<AppOpsUndo>> {
        appops_undo(&self.conn)
    }

    pub fn note_appops_recovery_attempt(&self, uid: u32) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute(
                "UPDATE sandbox_appops_undo SET attempts = attempts + 1 WHERE uid = ?1",
                [uid],
            )?;
            Ok(())
        })
    }

    pub fn retry_appops_recovery(&self, uid: u32) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute(
                "UPDATE sandbox_appops_undo SET attempts = 0 WHERE uid = ?1",
                [uid],
            )?;
            Ok(())
        })
    }

    pub fn clear_appops_undo(&self, uid: u32) -> anyhow::Result<()> {
        self.write_sandbox(|tx| Self::delete_appops_undo(tx, uid))
    }

    fn delete_appops_undo(tx: &Transaction<'_>, uid: u32) -> anyhow::Result<()> {
        tx.execute("DELETE FROM sandbox_appops_undo WHERE uid = ?1", [uid])?;
        Ok(())
    }

    /// Commit an enabled sandbox entry together with its Jail session start,
    /// package aliases, and whether auto-isolation placed it in Jail.
    pub fn commit_sandbox_enable(
        &self,
        entry: &SandboxEntry,
        started: i64,
        packages: &[String],
        auto_isolated: bool,
    ) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            Self::write_sandbox_entry(tx, entry)?;
            Self::write_sandbox_session(tx, entry.uid, started)?;
            if auto_isolated {
                Self::write_sandbox_auto_added(tx, entry.uid, started)?;
            } else {
                Self::clear_sandbox_auto_added(tx, entry.uid)?;
            }
            Self::write_sandbox_packages(tx, entry.uid, packages)?;
            Self::delete_appops_undo(tx, entry.uid)?;
            Ok(())
        })
    }

    /// Timestamps at which auto-isolation placed currently-marked UIDs in Jail.
    pub fn sandbox_auto_isolated_times(&self) -> anyhow::Result<BTreeMap<u32, i64>> {
        let mut stmt = self
            .conn
            .prepare("SELECT key, value FROM meta WHERE key GLOB 'sandbox_auto_added:*'")?;
        let mut times = BTreeMap::new();
        let rows = stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))?;
        for row in rows {
            let (key, value) = row?;
            if let Some(uid) = key
                .strip_prefix(SANDBOX_AUTO_ADDED_PREFIX)
                .and_then(|rest| rest.parse::<u32>().ok())
            {
                times.insert(uid, value);
            }
        }
        Ok(times)
    }

    /// The committed settings and recovery records cross the commit point together.
    pub fn commit_sandbox(
        &self,
        entries: &[&SandboxEntry],
        global: Option<&[(&str, &str)]>,
    ) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            for entry in entries {
                Self::write_sandbox_entry(tx, entry)?;
                Self::delete_appops_undo(tx, entry.uid)?;
            }
            if let Some(pairs) = global {
                Self::write_sandbox_global(tx, pairs)?;
            }
            Ok(())
        })
    }

    /// The packages that ran under `uid` when its entry was last looked at.
    pub fn sandbox_packages(&self, uid: u32) -> anyhow::Result<BTreeSet<String>> {
        sandbox_packages(&self.conn, uid)
    }

    /// Replace the packages that run under `uid`.
    pub fn put_sandbox_packages(&self, uid: u32, packages: &[String]) -> anyhow::Result<()> {
        self.write_sandbox(|tx| Self::write_sandbox_packages(tx, uid, packages))
    }

    fn write_sandbox_packages(
        tx: &Transaction<'_>,
        uid: u32,
        packages: &[String],
    ) -> anyhow::Result<()> {
        tx.execute("DELETE FROM sandbox_packages WHERE uid = ?1", params![uid])?;
        for package in packages {
            tx.execute(
                "INSERT OR IGNORE INTO sandbox_packages (uid, package) VALUES (?1, ?2)",
                params![uid, package],
            )?;
        }
        Ok(())
    }

    /// The entry for `uid`, enabled or not.
    pub fn sandbox_entry(&self, uid: u32) -> anyhow::Result<Option<SandboxEntry>> {
        Ok(self
            .conn
            .query_row(
                &format!("{SANDBOX_SELECT} WHERE uid = ?1"),
                params![uid],
                sandbox_entry,
            )
            .optional()?)
    }

    /// Every entry, enabled or not, by uid.
    pub fn sandbox_entries(&self) -> anyhow::Result<Vec<SandboxEntry>> {
        sandbox_entries(&self.conn)
    }

    /// The global settings of the sandbox, as `item=mode,...`.
    pub fn sandbox_global(&self) -> anyhow::Result<String> {
        sandbox_global(&self.conn)
    }

    /// Replace the global settings of the sandbox with `pairs` of item and mode.
    #[cfg(test)]
    pub fn put_sandbox_global(&self, pairs: &[(&str, &str)]) -> anyhow::Result<()> {
        self.write_sandbox(|tx| Self::write_sandbox_global(tx, pairs))
    }

    fn write_sandbox_global(tx: &Transaction<'_>, pairs: &[(&str, &str)]) -> anyhow::Result<()> {
        tx.execute("DELETE FROM sandbox_global", [])?;
        for (item, mode) in pairs {
            tx.execute(
                "INSERT INTO sandbox_global (item, mode) VALUES (?1, ?2)",
                params![item, mode],
            )?;
        }
        Ok(())
    }

    /// Whether newly installed apps are isolated, and what is known of the
    /// installed ones, read together from one consistent snapshot.
    pub fn sandbox_auto(&self) -> anyhow::Result<(bool, Vec<KnownApp>)> {
        let tx = self.conn.unchecked_transaction()?;
        let on = tx
            .query_row(
                "SELECT value FROM meta WHERE key = ?1",
                params![SANDBOX_AUTO],
                |r| r.get::<_, i64>(0),
            )
            .optional()?
            .is_some_and(|on| on != 0);
        let known = {
            let mut stmt = tx.prepare(
                "SELECT app_id, user, package, library FROM sandbox_known
                 ORDER BY app_id, user, package",
            )?;
            let rows = stmt.query_map([], |r| {
                Ok(KnownApp {
                    app_id: r.get(0)?,
                    user: u32::try_from(r.get::<_, i64>(1)?).ok(),
                    package: r.get(2)?,
                    kind: match r.get::<_, i64>(3)? {
                        0 => KnownKind::App,
                        1 => KnownKind::Library,
                        2 => KnownKind::Failed,
                        3 => KnownKind::MissingProfile,
                        _ => return Err(rusqlite::Error::InvalidQuery),
                    },
                })
            })?;
            rows.collect::<Result<Vec<_>, _>>()?
        };
        tx.commit()?;
        Ok((on, known))
    }

    /// Replace both auto-isolation state and known apps atomically.
    pub fn put_sandbox_auto(&self, on: bool, known: &[KnownApp]) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute(
                "INSERT INTO meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT (key) DO UPDATE SET value = excluded.value",
                params![SANDBOX_AUTO, on],
            )?;
            tx.execute("DELETE FROM sandbox_known", [])?;
            let mut insert = tx.prepare(
                "INSERT INTO sandbox_known (app_id, user, package, library)
                 VALUES (?1, ?2, ?3, ?4)",
            )?;
            for app in known {
                insert.execute(params![
                    app.app_id,
                    app.user.map_or(-1, i64::from),
                    app.package,
                    app.kind as i64
                ])?;
            }
            Ok(())
        })
    }
}

impl SandboxReader {
    /// Exclude concurrent policy commits while publishing a completed file. The
    /// connection has no write methods exposed and closes without any changes.
    pub(crate) fn with_stable_settings<T>(
        db: &Path,
        publish: impl FnOnce(&Self) -> anyhow::Result<T>,
    ) -> anyhow::Result<T> {
        let conn = Connection::open_with_flags(
            sandbox_path(db),
            rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE,
        )?;
        conn.execute_batch("BEGIN IMMEDIATE; PRAGMA query_only=ON")?;
        publish(&Self { conn })
    }

    /// Open the control-plane database read-only (`sandbox.db`, or an
    /// authoritative legacy v12–v15 `bb.db` prior to upgrade).
    pub fn open(telemetry_db: &Path) -> anyhow::Result<Self> {
        let conn = open_sandbox_reader_connection(telemetry_db)?;
        Ok(Self { conn })
    }

    pub(crate) fn connection(&self) -> &Connection {
        &self.conn
    }

    pub fn appops_undo(&self) -> anyhow::Result<Vec<AppOpsUndo>> {
        appops_undo(&self.conn)
    }

    /// Every sandbox entry, enabled or not, by uid.
    pub fn sandbox_entries(&self) -> anyhow::Result<Vec<SandboxEntry>> {
        sandbox_entries(&self.conn)
    }

    /// Archived installations whose UID was later reused by another install.
    pub fn sandbox_retired_entries(&self) -> anyhow::Result<Vec<SandboxEntry>> {
        sandbox_retired_entries(&self.conn)
    }

    /// The packages that ran under `uid` when its entry was last looked at.
    pub fn sandbox_packages(&self, uid: u32) -> anyhow::Result<BTreeSet<String>> {
        sandbox_packages(&self.conn, uid)
    }

    /// When `uid` entered its current Jail session, if recorded.
    pub fn sandbox_session(&self, uid: u32) -> anyhow::Result<Option<i64>> {
        self.conn
            .query_row(
                "SELECT value FROM meta WHERE key = ?1",
                params![sandbox_session_key(uid)],
                |r| r.get(0),
            )
            .optional()
            .map_err(Into::into)
    }

    /// The global settings of the sandbox, as `item=mode,...`.
    pub fn sandbox_global(&self) -> anyhow::Result<String> {
        sandbox_global(&self.conn)
    }

    /// Cutoff timestamp up to which `uid`'s network telemetry has been retired
    /// or cleared and is awaiting deletion from `bb.db`.
    pub fn net_clear_pending_before(&self, uid: u32) -> anyhow::Result<Option<i64>> {
        if !table_exists(&self.conn, "net_clear_pending")? {
            return Ok(None);
        }
        self.conn
            .query_row(
                "SELECT before_ts FROM net_clear_pending WHERE uid = ?1",
                params![uid],
                |r| r.get(0),
            )
            .optional()
            .map_err(Into::into)
    }
}

#[derive(Clone, Debug)]
pub struct AppOpsUndo {
    pub uid: u32,
    pub package: String,
    pub install_id: String,
    pub preimage: String,
    pub attempts: u32,
}

fn appops_undo(conn: &Connection) -> anyhow::Result<Vec<AppOpsUndo>> {
    if !has_appops_undo(conn)? {
        return Ok(Vec::new());
    }
    let mut stmt = conn.prepare(
        "SELECT uid, package, install_id, preimage, attempts FROM sandbox_appops_undo ORDER BY uid",
    )?;
    let rows = stmt.query_map([], |row| {
        Ok(AppOpsUndo {
            uid: row.get(0)?,
            package: row.get(1)?,
            install_id: row.get(2)?,
            preimage: row.get(3)?,
            attempts: row.get(4)?,
        })
    })?;
    Ok(rows.collect::<Result<_, _>>()?)
}

/// One app in the sandbox: a `sandbox` row.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SandboxEntry {
    pub install_id: String,
    pub uid: u32,
    pub package: String,
    pub enabled: bool,
    pub android_id: String,
    pub saved_ops: String,
    /// The runtime permissions the sandbox may have taken from the app,
    /// with the state each had before (see `sandbox::appops`).
    pub saved_permissions: String,
    pub created: i64,
    /// The items the app has a mode of its own for, as `item=mode,...`.
    pub settings: String,
}

const SANDBOX_SELECT: &str = "SELECT uid, package, enabled, android_id, saved_ops, \
     saved_permissions, created, settings, install_id FROM sandbox";

fn sandbox_entry(r: &rusqlite::Row<'_>) -> rusqlite::Result<SandboxEntry> {
    Ok(SandboxEntry {
        uid: r.get(0)?,
        package: r.get(1)?,
        enabled: r.get(2)?,
        android_id: r.get(3)?,
        saved_ops: r.get(4)?,
        saved_permissions: r.get(5)?,
        created: r.get(6)?,
        settings: r.get(7)?,
        install_id: r.get(8)?,
    })
}

fn sandbox_entries(conn: &Connection) -> anyhow::Result<Vec<SandboxEntry>> {
    let mut stmt = conn.prepare(&format!("{SANDBOX_SELECT} ORDER BY uid"))?;
    let rows = stmt.query_map([], sandbox_entry)?;
    Ok(rows.collect::<Result<_, _>>()?)
}

fn sandbox_retired_entries(conn: &Connection) -> anyhow::Result<Vec<SandboxEntry>> {
    if !table_exists(conn, "sandbox_retired")? {
        return Ok(Vec::new());
    }
    let mut stmt = conn.prepare(
        "SELECT uid, package, 0, android_id, saved_ops, saved_permissions, created, settings, install_id
         FROM sandbox_retired ORDER BY uid, created DESC",
    )?;
    let rows = stmt.query_map([], sandbox_entry)?;
    Ok(rows.collect::<Result<_, _>>()?)
}

fn sandbox_packages(conn: &Connection, uid: u32) -> anyhow::Result<BTreeSet<String>> {
    let mut stmt = conn.prepare("SELECT package FROM sandbox_packages WHERE uid = ?1")?;
    let rows = stmt.query_map(params![uid], |r| r.get(0))?;
    Ok(rows.collect::<Result<_, _>>()?)
}

#[cfg(test)]
pub(super) fn sandbox_global(conn: &Connection) -> anyhow::Result<String> {
    sandbox_global_inner(conn)
}

#[cfg(not(test))]
fn sandbox_global(conn: &Connection) -> anyhow::Result<String> {
    sandbox_global_inner(conn)
}

fn sandbox_global_inner(conn: &Connection) -> anyhow::Result<String> {
    let mut stmt = conn.prepare("SELECT item, mode FROM sandbox_global ORDER BY item")?;
    let pairs = stmt
        .query_map([], |r| {
            Ok(format!(
                "{}={}",
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?
            ))
        })?
        .collect::<Result<Vec<_>, _>>()?;
    Ok(pairs.join(","))
}

/// What the isolation of newly installed apps knows of one installed app
/// (see `sandbox::auto`): a `sandbox_known` row.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct KnownApp {
    pub app_id: u32,
    /// The Android user it was dealt with for; `None` for every user.
    pub user: Option<u32>,
    pub package: String,
    pub kind: KnownKind,
}

/// The values 0 and 1 are the app and library rows written by v0.3.0.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KnownKind {
    App = 0,
    Library = 1,
    Failed = 2,
    MissingProfile = 3,
}

/// The `meta` key that says whether newly installed apps are isolated.
const SANDBOX_AUTO: &str = "sandbox_auto";

/// The `meta` key holding when `uid` entered its current Jail session.
fn sandbox_session_key(uid: u32) -> String {
    format!("sandbox_session:{uid}")
}

/// The `meta` key prefix holding when auto-isolation put `uid` in Jail.
const SANDBOX_AUTO_ADDED_PREFIX: &str = "sandbox_auto_added:";

fn sandbox_auto_added_key(uid: u32) -> String {
    format!("{SANDBOX_AUTO_ADDED_PREFIX}{uid}")
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use rusqlite::OpenFlags;

    use super::*;
    use crate::store::{Writer, tests::sandbox_entry_for};

    #[test]
    fn sandbox_commits_are_durable_while_a_reader_holds_an_old_snapshot() {
        let dir = std::env::temp_dir().join(format!("bbd-sandbox-sync-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let sb = sandbox_path(&db);
        let telemetry = Writer::open(&db).unwrap();
        let store = SandboxStore::open(&db).unwrap();
        store.conn.busy_timeout(Duration::ZERO).unwrap();
        store
            .conn
            .execute_batch(
                "PRAGMA wal_autocheckpoint = 0;
                 PRAGMA wal_checkpoint(TRUNCATE);
                 CREATE TEMP TABLE sync_mode (value INTEGER NOT NULL);
                 CREATE TEMP TRIGGER observe_sync BEFORE INSERT ON main.sandbox BEGIN
                     INSERT INTO sync_mode SELECT synchronous FROM pragma_synchronous;
                 END;",
            )
            .unwrap();
        let reader = Connection::open_with_flags(&sb, OpenFlags::SQLITE_OPEN_READ_ONLY).unwrap();
        reader.execute_batch("BEGIN").unwrap();
        let count = || {
            reader
                .query_row("SELECT count(*) FROM sandbox", [], |r| r.get::<_, u32>(0))
                .unwrap()
        };
        assert_eq!(count(), 0);
        store.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        let mode: u32 = store
            .conn
            .query_row("SELECT value FROM sync_mode", [], |r| r.get(0))
            .unwrap();
        assert_eq!(mode, 2, "the sandbox write must use synchronous=FULL");
        let mode: u32 = telemetry
            .conn
            .pragma_query_value(None, "synchronous", |r| r.get(0))
            .unwrap();
        assert_eq!(mode, 1, "telemetry keeps synchronous=NORMAL");
        assert_eq!(count(), 0);
        reader.execute_batch("ROLLBACK").unwrap();
        assert_eq!(count(), 1);
        drop((reader, store, telemetry));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_global_settings_are_written_over() {
        let dir = std::env::temp_dir().join(format!("bbd-test-global-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let w = SandboxStore::open(&dir.join("bb.db")).unwrap();
        assert_eq!(w.sandbox_global().unwrap(), "");
        w.put_sandbox_global(&[("camera", "off"), ("location", "coarse")])
            .unwrap();
        assert_eq!(w.sandbox_global().unwrap(), "camera=off,location=coarse");
        w.put_sandbox_global(&[("contacts", "off")]).unwrap();
        assert_eq!(w.sandbox_global().unwrap(), "contacts=off");
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn what_auto_isolation_knows_is_written_over_and_survives_reopening() {
        let dir = std::env::temp_dir().join(format!("bbd-test-known-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let w = SandboxStore::open(&db).unwrap();
        assert_eq!(w.sandbox_auto().unwrap(), (false, vec![]));
        let known = |app_id, user, package: &str| KnownApp {
            app_id,
            user,
            package: package.into(),
            kind: KnownKind::App,
        };
        let rows = [
            known(10100, None, "com.a"),
            known(10100, None, "com.b"),
            known(10230, Some(0), "com.new"),
            known(10230, Some(10), "com.new"),
            KnownApp {
                kind: KnownKind::Library,
                ..known(10240, None, "com.library_2")
            },
        ];
        w.put_sandbox_auto(true, &rows).unwrap();
        drop(w);
        let w = SandboxStore::open(&db).unwrap();
        assert_eq!(w.sandbox_auto().unwrap(), (true, rows.to_vec()));
        // Turned off, nothing is known.
        w.put_sandbox_auto(false, &[]).unwrap();
        assert_eq!(w.sandbox_auto().unwrap(), (false, vec![]));
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn replacing_an_installation_archives_its_previous_recovery_state() {
        let dir = std::env::temp_dir().join(format!("bbd-retired-install-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let w = SandboxStore::open(&dir.join("bb.db")).unwrap();
        let old = sandbox_entry_for(10100);
        let mut new = old.clone();
        new.install_id = "replacement".into();
        new.saved_permissions.clear();
        w.put_sandbox(&old).unwrap();
        w.put_sandbox(&new).unwrap();
        let kept: String = w
            .conn
            .query_row(
                "SELECT saved_permissions FROM sandbox_retired WHERE uid=?1 AND install_id=?2",
                params![old.uid, old.install_id],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(kept, old.saved_permissions);
        assert_eq!(w.sandbox_entries().unwrap(), [new]);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_sandbox_entry_is_written_over_and_survives_reopening() {
        let dir = std::env::temp_dir().join(format!("bbd-sandbox-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let w = SandboxStore::open(&db).unwrap();
        assert_eq!(w.sandbox_entry(10100).unwrap(), None);
        w.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        w.put_sandbox(&sandbox_entry_for(1_010_100)).unwrap();
        let disabled = SandboxEntry {
            enabled: false,
            ..sandbox_entry_for(10100)
        };
        w.put_sandbox(&disabled).unwrap();
        assert_eq!(w.sandbox_entry(10100).unwrap(), Some(disabled));
        w.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        assert_eq!(
            w.sandbox_entries().unwrap(),
            [sandbox_entry_for(10100), sandbox_entry_for(1_010_100)]
        );
        let pair = ["com.a".to_string(), "com.b".to_string()];
        w.put_sandbox_packages(1_010_100, &pair).unwrap();
        assert_eq!(
            w.sandbox_packages(1_010_100).unwrap(),
            pair.iter().cloned().collect()
        );
        w.put_sandbox_packages(1_010_100, &pair[1..]).unwrap();
        assert_eq!(w.sandbox_packages(1_010_100).unwrap().len(), 1);
        drop(w);
        assert_eq!(
            SandboxStore::open(&db)
                .unwrap()
                .sandbox_entry(10100)
                .unwrap(),
            Some(sandbox_entry_for(10100))
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
