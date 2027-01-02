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
    collections::{HashMap, hash_map::Entry},
    io::ErrorKind,
    path::{Path, PathBuf},
};

use anyhow::Context as _;
use rusqlite::{
    Connection, OptionalExtension as _, Statement, Transaction, TransactionBehavior, params,
};
use smallvec::SmallVec;

use crate::record::{Category, Mode, ScreenSession, SensorSession};

use super::{
    budget::{self, Budget, DB_BYTES, DB_LOW_WATERMARK, FREE_RESERVE, PauseReason, Room},
    clipboard_probe, migrate_v18, net,
    sandbox_schema::migrate_if_legacy,
    schema::{create_telemetry_schema, maybe_compact_auto_vacuum},
    screen,
};

mod access;

#[derive(Hash, PartialEq, Eq)]
struct Key {
    hour: i64,
    uid: u32,
    path: usize,
    mode: Mode,
}

struct Agg {
    pkg: String,
    cat: Category,
    ok: u32,
    fail: u32,
    // Nonempty and in timestamp order, including out-of-order arrivals.
    seconds: SmallVec<Second, 1>,
    items: u32,
}

/// Share the UID, path and mode with the hourly row. A one-second
/// observation fits inline and needs no further allocation.
#[derive(Default)]
struct Second {
    ts: i64,
    ok: u32,
    fail: u32,
}

impl Agg {
    fn add(&mut self, ts: i64, ok: bool, items: u32, slot: Result<usize, usize>) {
        let index = slot.unwrap_or_else(|i| {
            self.seconds.insert(
                i,
                Second {
                    ts,
                    ..Second::default()
                },
            );
            i
        });
        let second = &mut self.seconds[index];
        self.items = self.items.max(items);
        let (hour, event) = if ok {
            (&mut self.ok, &mut second.ok)
        } else {
            (&mut self.fail, &mut second.fail)
        };
        *hour = hour.saturating_add(1);
        *event = event.saturating_add(1);
    }
}

/// Counters persisted in `meta` so `bbd stats` can report on a running daemon.
#[derive(Clone, Default, PartialEq)]
pub struct Counters {
    /// Events received from the kernel.
    pub seen: u64,
    /// Events that matched a category and were recorded.
    pub kept: u64,
    /// Events whose absolute path could not be determined.
    pub unresolved: u64,
    /// Events the kernel side lost because the ring buffer was full.
    pub dropped: u64,
    /// Calls whose return the kernel skipped, and so their records.
    pub missed_returns: u64,
    /// Refused DNS lookups the resolver could not queue for recording.
    pub dns_lookups_dropped: u64,
}

// Bound telemetry independently of the state required to undo sandbox changes.
const BUFFER_BYTES: usize = 4 * 1024 * 1024;
const RETAINED_CLOSES_CAP: usize = 4096;

#[derive(Default)]
struct Drops {
    buffer: u64,
    storage: u64,
}

pub struct Writer {
    recording_pages: u32,
    budget_bytes: u64,
    low_watermark_bytes: u64,
    pause_reason: Option<PauseReason>,
    pause_persisted: bool,
    #[cfg(test)]
    full_retries: u32,
    buffered_bytes: usize,
    access_bytes: usize,
    defer_pressure: bool,
    stats_dirty: bool,
    dropped: Drops,
    pub(super) conn: Connection,
    /// Where the telemetry database is, to locate its WAL and companion files.
    path: PathBuf,
    /// One owned copy of each buffered path, shared by both kinds of record.
    paths: HashMap<String, usize>,
    pending: HashMap<Key, Agg>,
    /// Sensor sessions started, changed or ended, not yet written.
    sessions: Vec<SensorSession>,
    /// Periods of what apps did with the screen, not yet written.
    screen: screen::Pending,
    /// Clipboard metadata probes, not yet written.
    pub(super) clipboard_probes: clipboard_probe::Pending,
    /// What sandboxed apps connected to, not yet written (see `net`).
    pub(super) net: net::Pending,
    pub(super) net_cutoffs: HashMap<u32, i64>,
    pub(super) net_deletes: HashMap<u32, Option<i64>>,
    /// The counters last written.
    written: Option<Counters>,
}

impl Writer {
    /// Open the telemetry database (`bb.db`), atomically splitting a legacy
    /// v12–v15 unified database into `sandbox.db` + v16 `bb.db` first so
    /// saved grants are preserved before any telemetry migration runs.
    pub fn open(path: &Path) -> anyhow::Result<Self> {
        if let Some(dir) = path.parent()
            && !dir.as_os_str().is_empty()
        {
            std::fs::create_dir_all(dir).with_context(|| format!("creating {}", dir.display()))?;
        }
        migrate_if_legacy(path)?;
        migrate_v18::migrate_on_disk_if_needed(path)?;
        let mut conn =
            Connection::open(path).with_context(|| format!("opening {}", path.display()))?;
        conn.pragma_update(None, "foreign_keys", true)?;
        create_telemetry_schema(&mut conn)?;
        remove_app_summary(&conn, path);
        // WAL lets `bbd` query commands read while the daemon writes.
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        conn.pragma_update(None, "journal_size_limit", 8 * 1024 * 1024)?;
        let page_size: u32 = conn.pragma_query_value(None, "page_size", |r| r.get(0))?;
        let recording_pages = (DB_BYTES / u64::from(page_size)) as u32;
        conn.pragma_update(None, "max_page_count", recording_pages)?;
        Ok(Self {
            conn,
            path: path.to_owned(),
            recording_pages,
            budget_bytes: DB_BYTES,
            low_watermark_bytes: DB_LOW_WATERMARK,
            pause_reason: None,
            pause_persisted: false,
            #[cfg(test)]
            full_retries: 0,
            buffered_bytes: 0,
            access_bytes: 0,
            defer_pressure: false,
            stats_dirty: false,
            dropped: Drops::default(),
            paths: HashMap::new(),
            pending: HashMap::new(),
            sessions: Vec::new(),
            screen: screen::Pending::default(),
            clipboard_probes: clipboard_probe::Pending::default(),
            net: HashMap::new(),
            net_deletes: HashMap::new(),
            net_cutoffs: HashMap::new(),
            written: None,
        })
    }

    #[cfg(test)]
    fn set_recording_pages(&mut self, pages: u32) {
        self.recording_pages = pages;
        self.conn
            .pragma_update(None, "max_page_count", pages)
            .unwrap();
    }

    #[cfg(test)]
    pub(super) fn set_budget(&mut self, bytes: u64, low_watermark: u64) {
        self.budget_bytes = bytes;
        self.low_watermark_bytes = low_watermark;
    }

    /// Write a sensor session with the next flush, over what was written of
    /// it before. Close updates (`end_ts.is_some()`) are admitted even when the
    /// sample buffer is full (up to `RETAINED_CLOSES_CAP`) so persisted open
    /// sessions are not left stuck open under pressure.
    pub fn sensor_session(&mut self, session: SensorSession) {
        let cost = session.sensor.len() + 128;
        let reserve = session.end_ts.is_some() && self.sessions.len() < RETAINED_CLOSES_CAP;
        if self.reserve_sample_with_allowance(cost, reserve) {
            self.sessions.push(session);
        }
    }

    /// Write a period of what an app did with the screen with the next
    /// flush. State changes have a reserve beyond the sample budget, like
    /// sensor closes, so they can be written after a pause.
    pub fn screen_session(&mut self, session: ScreenSession) {
        let reserve = self
            .screen
            .can_use_reserve(session.kind, RETAINED_CLOSES_CAP);
        if self.screen.buffered(&session)
            || self.reserve_sample_with_allowance(screen::COST, reserve)
        {
            self.screen.buffer(session);
        }
    }

    fn drop_sample(&mut self) {
        self.dropped.buffer = self.dropped.buffer.saturating_add(1);
        self.stats_dirty = true;
    }

    pub(super) fn reserve_sample(&mut self, bytes: usize) -> bool {
        self.reserve_sample_with_allowance(bytes, false)
    }

    fn reserve_sample_with_allowance(&mut self, bytes: usize, allow_overflow: bool) -> bool {
        let buffered = self.buffered_bytes;
        if !allow_overflow && bytes > BUFFER_BYTES.saturating_sub(buffered) {
            self.drop_sample();
            return false;
        }
        self.buffered_bytes = buffered + bytes;
        true
    }

    pub(super) fn release_samples(&mut self, bytes: usize) {
        self.buffered_bytes = self.buffered_bytes.saturating_sub(bytes);
    }

    /// The sensor sessions not ended: those a previous run left open.
    pub fn open_sensor_sessions(&self) -> anyhow::Result<Vec<SensorSession>> {
        let mut stmt = self.conn.prepare(
            "SELECT uid, pid, proc_start, connection, handle, sensor, continuous, period_ns,
                    start_ts
             FROM sensor_session WHERE end_ts IS NULL",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(SensorSession {
                uid: r.get(0)?,
                pid: r.get(1)?,
                proc_start: r.get::<_, i64>(2)? as u64,
                connection: r.get(3)?,
                handle: r.get(4)?,
                sensor: r.get(5)?,
                continuous: r.get(6)?,
                period_ns: r.get(7)?,
                start_ts: r.get(8)?,
                end_ts: None,
            })
        })?;
        Ok(rows.collect::<Result<_, _>>()?)
    }

    /// A value from `meta`.
    pub fn meta(&self, key: &str) -> anyhow::Result<Option<i64>> {
        Ok(self
            .conn
            .query_row("SELECT value FROM meta WHERE key = ?1", params![key], |r| {
                r.get(0)
            })
            .optional()?)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record(
        &mut self,
        uid: u32,
        pkg: &str,
        cat: Category,
        path: String,
        mode: Mode,
        ok: bool,
        ts: i64,
        items: u32,
    ) {
        if path.len() > BUFFER_BYTES {
            self.drop_sample();
            return;
        }
        let hour = ts.div_euclid(crate::clock::HOUR);
        if hour.checked_mul(crate::clock::HOUR).is_none() {
            self.drop_sample();
            return;
        }
        let next_id = self.paths.len();
        let path = self.paths.entry(path);
        let (path_id, path_bytes) = match &path {
            Entry::Occupied(found) => (*found.get(), 0),
            Entry::Vacant(new) => (next_id, 64 + new.key().capacity()),
        };
        let aggregate = self.pending.entry(Key {
            hour,
            uid,
            path: path_id,
            mode,
        });
        // Sources can deliver the same second out of order. Search before
        // reserving so a full buffer can still count existing seconds.
        let (slot, cost) = match &aggregate {
            Entry::Vacant(_) => (Err(0), 256 + pkg.len()),
            Entry::Occupied(a) => {
                let slot = a.get().seconds.binary_search_by_key(&ts, |s| s.ts);
                // Allow for spare capacity when spilling the inline bucket,
                // and keep a bound on the work in a single transaction.
                (slot, if slot.is_ok() { 0 } else { 64 })
            }
        };
        let bytes = path_bytes + cost;
        let buffered = self.buffered_bytes;
        if bytes > BUFFER_BYTES.saturating_sub(buffered) {
            self.drop_sample();
            return;
        }
        self.buffered_bytes = buffered + bytes;
        self.access_bytes += bytes;
        path.or_insert(path_id);
        aggregate
            .or_insert_with(|| Agg {
                pkg: pkg.to_string(),
                cat,
                ok: 0,
                fail: 0,
                seconds: SmallVec::new(),
                items: 0,
            })
            .add(ts, ok, items, slot);
    }

    fn has_rows(&self) -> bool {
        self.stats_dirty
            || !self.pending.is_empty()
            || !self.sessions.is_empty()
            || !self.screen.is_empty()
            || !self.clipboard_probes.is_empty()
            || !self.net.is_empty()
            || !self.net_deletes.is_empty()
    }

    /// A pressure flush or a rejected sample can leave counters to persist
    /// even without buffered rows. Never write on an idle tick.
    pub fn flush(&mut self, counters: &Counters, now: i64) -> anyhow::Result<bool> {
        if !self.has_rows() {
            return Ok(false);
        }
        self.write(counters, now, false)
    }

    /// Flush for a query that is about to read: the counters are written
    /// too if they changed, or if recording was paused so recovery clears
    /// `storage_paused` even when counters stayed unchanged.
    pub fn flush_for_query(&mut self, counters: &Counters, now: i64) -> anyhow::Result<bool> {
        let needs_status_check = self.pause_reason.is_some() || !self.pause_persisted;
        if self.written.as_ref() == Some(counters) && !self.has_rows() && !needs_status_check {
            return Ok(false);
        }
        self.write(counters, now, true)
    }

    fn budget(&self) -> Budget {
        Budget {
            recording_pages: self.recording_pages,
            budget_bytes: self.budget_bytes,
            low_watermark: self.low_watermark_bytes,
        }
    }

    fn write(&mut self, counters: &Counters, now: i64, for_query: bool) -> anyhow::Result<bool> {
        if let Room::Paused(reason) =
            budget::ensure_room(&self.conn, &self.path, self.budget(), now, for_query)?
        {
            self.persist_pause_reason(Some(reason));
            return Ok(self.discard_batch_for_space());
        }
        let result = self.write_batch(counters, now);
        let result = match result {
            Err(err) if !for_query && is_sqlite_full(&err) => {
                // One bounded reclaim-and-retry on periodic flushes; query
                // flushes skip synchronous eviction to honor the 1s socket deadline.
                let evicted =
                    match budget::reclaim_after_full(&self.conn, &self.path, self.budget(), now) {
                        Ok(evicted) => evicted,
                        Err(reclaim_err) => {
                            eprintln!("bbd: could not reclaim after SQLITE_FULL: {reclaim_err:#}");
                            0
                        }
                    };
                if evicted > 0 {
                    #[cfg(test)]
                    {
                        self.full_retries += 1;
                    }
                    self.write_batch(counters, now)
                } else {
                    Err(err)
                }
            }
            other => other,
        };
        match result {
            Ok(()) => {
                self.pause_reason = None;
                self.pause_persisted = true;
                Ok(false)
            }
            Err(err) => {
                if is_sqlite_full(&err) {
                    self.persist_pause_reason(Some(PauseReason::StorageBusy));
                }
                Err(err)
            }
        }
    }

    fn persist_pause_reason(&mut self, reason: Option<PauseReason>) {
        if self.pause_reason == reason && self.pause_persisted {
            return;
        }
        self.pause_reason = reason;
        let code = reason.map_or(0, |r| r as i64);
        // Track whether persistence succeeded so a failed write is retried later.
        self.pause_persisted = self.set_meta("storage_paused", code).is_ok();
    }

    fn discard_batch_for_space(&mut self) -> bool {
        let mut dropped_events = self
            .pending
            .values()
            .flat_map(|a| &a.seconds)
            .map(|s| u64::from(s.ok) + u64::from(s.fail))
            .sum::<u64>();
        let mut retained_closes: Vec<SensorSession> = Vec::new();
        let mut retained_bytes = 0usize;
        // Keep close updates for sessions that may already be persisted with
        // `end_ts IS NULL`, so a storage pause does not leave them stuck open.
        // If a newer reopen (`end_ts == None`) arrives for the same key, drop
        // the superseded close so recovery cannot mark a live session as ended.
        for session in self.sessions.drain(..) {
            let key = (
                session.uid,
                session.pid,
                session.connection,
                session.handle,
                session.start_ts,
            );
            let existing = retained_closes
                .iter()
                .position(|s| (s.uid, s.pid, s.connection, s.handle, s.start_ts) == key);
            if session.end_ts.is_some() {
                if let Some(pos) = existing {
                    retained_bytes -= retained_closes[pos].sensor.len() + 128;
                    retained_bytes += session.sensor.len() + 128;
                    retained_closes[pos] = session;
                } else if retained_closes.len() < RETAINED_CLOSES_CAP {
                    retained_bytes += session.sensor.len() + 128;
                    retained_closes.push(session);
                } else {
                    dropped_events = dropped_events.saturating_add(1);
                }
            } else {
                if let Some(pos) = existing {
                    let removed = retained_closes.remove(pos);
                    retained_bytes -= removed.sensor.len() + 128;
                }
                dropped_events = dropped_events.saturating_add(1);
            }
        }
        let (screen_bytes, screen_dropped) = self.screen.discard_readings();
        dropped_events = dropped_events.saturating_add(screen_dropped);
        retained_bytes += screen_bytes;
        let had_rows = !self.pending.is_empty()
            || !self.net.is_empty()
            || !self.clipboard_probes.is_empty()
            || dropped_events > 0
            || !retained_closes.is_empty()
            || !self.screen.is_empty();
        // Each pending destination sample covers one recorded second.
        dropped_events = dropped_events.saturating_add(
            self.net
                .values()
                .map(|seconds| seconds.len() as u64)
                .sum::<u64>(),
        );
        dropped_events = dropped_events.saturating_add(self.clipboard_probes.len() as u64);
        self.dropped.storage = self.dropped.storage.saturating_add(dropped_events);
        self.stats_dirty |= dropped_events != 0;
        self.access_bytes = 0;
        self.pending.clear();
        self.paths.clear();
        self.clipboard_probes.clear();
        self.net.clear();
        self.sessions = retained_closes;
        self.buffered_bytes = retained_bytes;
        had_rows
    }

    fn write_batch(&mut self, counters: &Counters, now: i64) -> anyhow::Result<()> {
        let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate)?;
        self.write_access(&tx)?;
        {
            let mut session = tx.prepare_cached(
                "INSERT INTO sensor_session
                     (uid, pid, proc_start, connection, handle, sensor, continuous, period_ns,
                      start_ts, end_ts)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
                 ON CONFLICT (uid, pid, connection, handle, start_ts) DO UPDATE SET
                     sensor = excluded.sensor,
                     continuous = excluded.continuous,
                     period_ns = excluded.period_ns,
                     end_ts = excluded.end_ts",
            )?;
            write_sessions(&mut session, &self.sessions)?;

            let mut meta = tx.prepare_cached(
                "INSERT INTO meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            )?;
            write_meta(&mut meta, counters, &self.dropped, now)?;
        }
        Self::write_net(&self.net, &self.net_deletes, &tx)?;
        screen::write(&self.screen, &tx)?;
        clipboard_probe::write(&self.clipboard_probes, &tx)?;
        tx.commit()?;
        // Only now: if anything above failed, the rows stay buffered and
        // are written by the next flush.
        self.commit_access();
        self.stats_dirty = false;
        self.net_deletes.clear();
        self.written = Some(counters.clone());
        self.sessions.clear();
        self.screen.clear();
        self.clipboard_probes.clear();
        self.net.clear();
        self.buffered_bytes = 0;
        Ok(())
    }

    pub fn set_meta(&self, key: &str, value: i64) -> anyhow::Result<()> {
        self.conn.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    /// Best-effort telemetry metadata update from an independent subsystem
    /// (such as the sandbox thread) without coupling its lifecycle to `bb.db`.
    pub fn try_set_meta_at(path: &Path, key: &str, value: i64) -> anyhow::Result<()> {
        if path == Path::new(":memory:") || !path.try_exists()? {
            return Ok(());
        }
        let conn = Connection::open(path)?;
        conn.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    /// Delete telemetry rows older than `days`. Returns the number of `access` rows removed.
    pub fn prune(&self, days: u32, now: i64) -> anyhow::Result<usize> {
        budget::prune_expired(&self.conn, &self.path, days, now)
    }

    /// Evict oldest telemetry when the database is over its byte budget.
    pub fn reclaim_budget(&self, now: i64) -> anyhow::Result<usize> {
        budget::reclaim_if_over_budget(&self.conn, &self.path, self.budget(), now)
    }

    /// Retry enabling `auto_vacuum = INCREMENTAL` + `VACUUM` if a legacy
    /// database could not compact during an earlier upgrade.
    pub fn compact_if_legacy_vacuum(&self) {
        maybe_compact_auto_vacuum(&self.conn, &self.path);
    }

    /// Probe actual free space and budget at startup and persist the matching
    /// `storage_paused` status instead of blindly clearing it.
    pub fn refresh_storage_status(&mut self) -> anyhow::Result<()> {
        let reason = budget::probe_pause_reason(&self.conn, &self.path, self.budget())?;
        self.pause_reason = reason;
        let code = reason.map_or(0, |r| r as i64);
        match self.set_meta("storage_paused", code) {
            Ok(()) => {
                self.pause_persisted = true;
                Ok(())
            }
            Err(e) => {
                self.pause_persisted = false;
                Err(e)
            }
        }
    }

    /// Delete what was recorded of system paths that `recorded` no longer
    /// accepts: records made under a rule that has since been dropped, which
    /// would otherwise stay on every app's page until they age out. Returns
    /// the number of paths forgotten.
    pub fn forget_system_paths(&self, recorded: impl Fn(&str) -> bool) -> anyhow::Result<usize> {
        if !budget::has_free_space(&self.path, FREE_RESERVE)?
            || budget::checkpoint_truncate(&self.conn).is_blocked()
        {
            return Ok(0);
        }
        let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate)?;
        let dropped: Vec<i64> = tx
            .prepare(
                "SELECT DISTINCT path.id, path.path
                 FROM access
                 JOIN path ON path.id = access.path_id
                 WHERE access.cat IN (?1, ?2, ?3) AND path.path LIKE '/%'",
            )?
            .query_map(
                params![
                    i64::from(Category::Device.code()),
                    i64::from(Category::System.code()),
                    i64::from(Category::Process.code()),
                ],
                |row| Ok((row.get::<_, i64>(0)?, row.get::<_, String>(1)?)),
            )?
            .filter_map(|entry| match entry {
                Ok((id, path)) if !recorded(&path) => Some(Ok(id)),
                Ok(_) => None,
                Err(e) => Some(Err(e)),
            })
            .collect::<Result<_, _>>()?;
        if !dropped.is_empty() {
            let ids = serde_json::to_string(&dropped)?;
            let victims: Vec<budget::AccessVictim> = tx
                .prepare(
                    "SELECT a.hour, a.uid, a.path_id, a.mode, a.cat,
                            CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?1 END
                     FROM access a
                     LEFT JOIN detail d
                       ON d.hour = a.hour AND d.uid = a.uid
                      AND d.path_id = a.path_id AND d.mode = a.mode
                     WHERE a.path_id IN (SELECT value FROM json_each(?2))",
                )?
                .query_map(params![budget::DETAIL_ROW_OVERHEAD, ids], |r| {
                    let mode: Mode = r.get(3)?;
                    let cat: u8 = r.get(4)?;
                    Ok(budget::AccessVictim {
                        hour: r.get(0)?,
                        uid: r.get(1)?,
                        path_id: r.get(2)?,
                        mode,
                        tier: budget::tier_of_code(cat, mode),
                        detail_charge: r.get(5)?,
                    })
                })?
                .collect::<rusqlite::Result<_>>()?;
            budget::delete_access_rows(&tx, &victims)?;
        }
        tx.commit()?;
        Ok(dropped.len())
    }
}

/// Releases 0.6.3 to 0.7.7 kept totals of the app list in a second database.
/// The records do not depend on it, so what cannot be removed stays until
/// the next time.
fn remove_app_summary(conn: &Connection, path: &Path) {
    for suffix in [".summary", ".summary-journal"] {
        let mut file = path.as_os_str().to_owned();
        file.push(suffix);
        match std::fs::remove_file(&file) {
            Err(e) if e.kind() != ErrorKind::NotFound => {
                eprintln!("bbd: could not remove the old app summary: {e}");
            }
            _ => {}
        }
    }
    if let Err(e) = conn.execute("DELETE FROM meta WHERE key = 'access_revision'", []) {
        eprintln!("bbd: could not remove the old app summary's revision: {e}");
    }
}

fn is_sqlite_full(err: &anyhow::Error) -> bool {
    err.downcast_ref::<rusqlite::Error>()
        .is_some_and(|e| matches!(e.sqlite_error_code(), Some(rusqlite::ErrorCode::DiskFull)))
}

fn write_sessions(session: &mut Statement<'_>, sessions: &[SensorSession]) -> rusqlite::Result<()> {
    // In the order they changed: the last change of a session wins.
    for s in sessions {
        session.execute(params![
            s.uid,
            s.pid,
            s.proc_start as i64,
            s.connection,
            s.handle,
            s.sensor,
            s.continuous,
            s.period_ns,
            s.start_ts,
            s.end_ts
        ])?;
    }

    Ok(())
}

fn write_meta(
    meta: &mut Statement<'_>,
    counters: &Counters,
    dropped: &Drops,
    now: i64,
) -> rusqlite::Result<()> {
    for (key, value) in [
        ("events_seen", counters.seen as i64),
        ("events_kept", counters.kept as i64),
        ("events_unresolved", counters.unresolved as i64),
        (
            "events_dropped",
            counters
                .dropped
                .saturating_add(dropped.buffer)
                .saturating_add(dropped.storage) as i64,
        ),
        ("events_dropped_kernel", counters.dropped as i64),
        ("events_dropped_buffer", dropped.buffer as i64),
        ("events_dropped_storage", dropped.storage as i64),
        ("returns_missed", counters.missed_returns as i64),
        ("dns_lookups_dropped", counters.dns_lookups_dropped as i64),
        ("last_flush", now),
        ("storage_paused", 0),
    ] {
        meta.execute(params![key, value])?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::*,
        report,
        store::{Reader, SandboxStore, reader::HistoryRow, tests::sandbox_entry_for},
    };

    #[test]
    fn telemetry_over_budget_leaves_room_for_sandbox_recovery() {
        let dir = std::env::temp_dir().join(format!("bbd-buffer-limit-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let sb = SandboxStore::open(&db).unwrap();
        w.record(
            10100,
            "example",
            Category::Storage,
            "x".repeat(BUFFER_BYTES),
            MODE_READ,
            true,
            1,
            0,
        );
        assert!(w.pending.is_empty());
        assert_eq!(w.dropped.buffer, 1);
        sb.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        assert!(sb.sandbox_entry(10100).unwrap().is_some());
        drop((w, sb));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn opening_removes_the_app_summary_of_an_earlier_release() {
        let dir = std::env::temp_dir().join(format!("bbd-old-summary-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let files = [dir.join("bb.db.summary"), dir.join("bb.db.summary-journal")];
        // An upgrade cut short left the files without their revision.
        for revision in [Some(7), None] {
            let w = Writer::open(&db).unwrap();
            if let Some(revision) = revision {
                w.set_meta("access_revision", revision).unwrap();
            }
            drop(w);
            for file in &files {
                std::fs::write(file, "x").unwrap();
            }
            let w = Writer::open(&db).unwrap();
            assert_eq!(w.meta("access_revision").unwrap(), None);
            assert!(files.iter().all(|file| !file.exists()));
        }
        // One that cannot be removed does not keep the daemon from recording.
        std::fs::create_dir(&files[0]).unwrap();
        assert!(Writer::open(&db).is_ok());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn dropping_readings_for_space_keeps_capture_closes_and_grant_opens() {
        use crate::record::ScreenKind::{Capture, Grant, Reading};

        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        let mut capture = ScreenSession {
            uid: 10100,
            kind: Capture,
            key: 0,
            start_ts: 100,
            end_ts: None,
        };
        writer.screen_session(capture);
        writer.flush(&Counters::default(), 110).unwrap();
        for start in 0..(BUFFER_BYTES / screen::COST) as i64 {
            writer.screen_session(ScreenSession {
                kind: Reading,
                start_ts: start,
                end_ts: Some(start),
                ..capture
            });
        }
        assert_eq!(writer.buffered_bytes, BUFFER_BYTES);

        capture.end_ts = Some(120);
        writer.screen_session(capture);
        let grant = ScreenSession {
            kind: Grant,
            start_ts: 121,
            end_ts: None,
            ..capture
        };
        writer.screen_session(grant);
        assert!(writer.discard_batch_for_space());
        assert_eq!(writer.buffered_bytes, 2 * screen::COST);
        writer.flush(&Counters::default(), 130).unwrap();
        assert_eq!(writer.open_screen_sessions().unwrap(), [grant]);
        assert_eq!(
            writer
                .conn
                .query_row(
                    "SELECT end_ts FROM screen_session WHERE kind = 'capture'",
                    [],
                    |row| row.get::<_, i64>(0)
                )
                .unwrap(),
            120
        );
        assert!(writer.recent_screen_readings(0).unwrap().is_empty());
    }

    #[test]
    fn network_rows_share_the_telemetry_budget_and_existing_rows_still_update() {
        let dir = std::env::temp_dir().join(format!("bbd-net-limit-{}", std::process::id()));
        let mut writer = Writer::open(&dir.join("bb.db")).unwrap();
        let large = net::NetKey {
            uid: 10100,
            hour: 0,
            host: String::with_capacity(BUFFER_BYTES - 240),
            addr: "203.0.113.1".into(),
            port: 443,
        };
        let excess = net::NetKey {
            uid: 10200,
            host: "example.com".into(),
            ..large.clone()
        };
        let seen = net::NetSeen {
            conn: 1,
            ..Default::default()
        };
        let existing = large.clone();
        writer.net_record(large, seen, 2);
        assert!(writer.buffered_bytes >= BUFFER_BYTES - 240);
        assert!(writer.buffered_bytes <= BUFFER_BYTES);
        writer.net_record(excess.clone(), seen, 4);
        assert_eq!(writer.net.len(), 1);
        assert_eq!(writer.dropped.buffer, 1);
        writer.net_record(existing.clone(), seen, 5);
        assert_eq!(writer.net[&existing], vec![(2, seen), (5, seen)]);
        assert_eq!(writer.dropped.buffer, 1);
        writer.net_clear(existing.uid, None).unwrap();
        assert_eq!(writer.buffered_bytes, 0);
        writer.net_record(excess.clone(), seen, 6);
        assert!(writer.net.contains_key(&excess));
        drop(writer);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_full_telemetry_transaction_preserves_the_sandbox_write_allowance() {
        let dir = std::env::temp_dir().join(format!("bbd-recording-pages-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let sb = SandboxStore::open(&db).unwrap();
        let normal = w.recording_pages;
        let current_pages: u32 = w
            .conn
            .pragma_query_value(None, "page_count", |row| row.get(0))
            .unwrap();
        w.set_recording_pages(current_pages);
        w.record(
            10100,
            "example",
            Category::Storage,
            "a".repeat(64 * 1024),
            MODE_READ,
            true,
            1,
            0,
        );
        assert!(w.flush(&Counters::default(), 1).is_err());
        assert_eq!(w.pending.values().next().unwrap().seconds.len(), 1);
        sb.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        w.set_recording_pages(normal);
        w.flush(&Counters::default(), 2).unwrap();
        assert!(w.pending.is_empty());
        assert!(sb.sandbox_entry(10100).unwrap().is_some());
        drop((w, sb));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn aggregates_and_queries() {
        let dir = std::env::temp_dir().join(format!("bbd-test-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();

        let t = 1_000_000 * 3600; // start of an hour bucket
        let photo = "/storage/emulated/0/DCIM/a.jpg".to_string();
        record_accesses(&mut w, t, &photo);

        let r = Reader::open(&db).unwrap();
        check_access_reports(&r, t);
        check_access_history_and_stats(&r, t, &photo);

        assert_eq!(w.prune(1, t + 3 * 86_400).unwrap(), 4);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_failed_prune_leaves_detail_paths_and_network_rows_intact() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        for (path, ts) in [
            ("/expired", 100),
            ("/expired", 101),
            ("/kept", 7300),
            ("/kept", 7301),
        ] {
            writer.record(
                10100,
                "com.a",
                Category::Storage,
                path.into(),
                MODE_READ,
                true,
                ts,
                0,
            );
        }
        writer.flush(&Counters::default(), 7301).unwrap();
        writer
            .conn
            .execute_batch(
                "INSERT INTO net_dest VALUES
                 (10100, 0, '', '203.0.113.1', 443, 1, 0, 0, 0, 0, 100, 100);
             CREATE TRIGGER fail_prune BEFORE DELETE ON access
             BEGIN SELECT RAISE(ABORT, 'cannot delete access'); END;",
            )
            .unwrap();
        let remaining = |table| -> i64 {
            writer
                .conn
                .query_row(&format!("SELECT count(*) FROM {table}"), [], |row| {
                    row.get(0)
                })
                .unwrap()
        };

        assert!(writer.prune(0, 7200).is_err());
        assert_eq!(
            (
                remaining("detail"),
                remaining("path"),
                remaining("net_dest")
            ),
            (2, 2, 1)
        );
        writer.conn.execute("DROP TRIGGER fail_prune", []).unwrap();
        assert_eq!(writer.prune(0, 7200).unwrap(), 1);
        assert_eq!(
            (
                remaining("detail"),
                remaining("path"),
                remaining("net_dest")
            ),
            (1, 1, 0)
        );
    }

    #[test]
    fn forgets_system_paths_no_longer_recorded() {
        let dir = std::env::temp_dir().join(format!("bbd-test-forget-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 1_000_000 * 3600;
        let photo = "/storage/emulated/0/DCIM/a.jpg".to_string();
        record_accesses(&mut w, t, &photo);
        let boot_id = "/proc/sys/kernel/random/boot_id";
        w.record(
            10100,
            "com.a",
            Category::System,
            boot_id.into(),
            MODE_READ,
            true,
            t + 3,
            0,
        );
        w.flush(&Counters::default(), t + 10).unwrap();

        let forgotten = w
            .forget_system_paths(|path| path == "/proc/cpuinfo")
            .unwrap();

        assert_eq!(forgotten, 1);
        let r = Reader::open(&db).unwrap();
        assert!(r.history(10100, boot_id, 0).unwrap().is_empty());
        assert_eq!(r.history(10100, "/proc/cpuinfo", 0).unwrap().len(), 1);
        assert!(!r.history(10100, &photo, 0).unwrap().is_empty());
        std::fs::remove_dir_all(dir).unwrap();
    }

    fn record_accesses(w: &mut Writer, t: i64, photo: &str) {
        let st = Category::Storage;
        // The last access falls in the next hour and merges only at query time.
        for (ts, ok) in [(t, true), (t + 5, true), (t + 9, false), (t + 3600, true)] {
            w.record(10100, "com.a", st, photo.to_owned(), MODE_READ, ok, ts, 0);
        }
        w.record(
            10100,
            "com.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            true,
            t + 2,
            0,
        );
        w.record(
            10200,
            "com.b",
            st,
            "/storage/emulated/0/Download".into(),
            MODE_READ | MODE_DIR,
            true,
            t + 1,
            0,
        );
        w.flush(
            &Counters {
                seen: 9,
                kept: 5,
                unresolved: 1,
                dropped: 0,
                ..Counters::default()
            },
            t + 10,
        )
        .unwrap();
        // A second flush into an existing row must add, not replace.
        w.record(
            10100,
            "com.a",
            st,
            photo.to_owned(),
            MODE_READ,
            true,
            t + 20,
            0,
        );
        w.flush(
            &Counters {
                seen: 10,
                kept: 6,
                unresolved: 1,
                dropped: 2,
                missed_returns: 4,
                dns_lookups_dropped: 3,
            },
            t + 30,
        )
        .unwrap();
    }

    fn check_access_reports(r: &Reader, t: i64) {
        let apps = report::apps(r, 0).unwrap();
        assert_eq!(apps.len(), 2);
        assert_eq!(
            (apps[0].uid, apps[0].storage, apps[0].system),
            (10100, 1, 1)
        );
        assert_eq!((apps[0].device, apps[0].ok, apps[0].fail), (0, 5, 1));
        assert_eq!(
            (apps[0].folders.as_slice(), apps[0].folder_count),
            (&["DCIM".to_string()][..], 1)
        );
        // The photo was opened successfully; the Download folder was only listed.
        assert_eq!((apps[0].files_read, apps[1].files_read), (1, 0));
        assert_eq!(apps[1].folders, ["Download"]);
        assert_eq!(apps[0].topics, ["cpu_model"]);
        assert!(apps[1].topics.is_empty());

        assert_eq!(
            report::files(r, &[10100], &[], None, None, None, 0, 50, 0)
                .unwrap()
                .len(),
            2
        );
        let files = report::files(
            r,
            &[10100],
            &[Category::Storage],
            None,
            None,
            None,
            0,
            50,
            0,
        )
        .unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].cat, "storage");
        assert_eq!(files[0].topic, None);
        let system =
            report::files(r, &[10100], &[Category::System], None, None, None, 0, 50, 0).unwrap();
        assert_eq!(system[0].topic, Some("cpu_model"));
        assert_eq!((files[0].ok, files[0].fail), (4, 1));
        assert_eq!((files[0].first_ts, files[0].last_ts), (t, t + 3600));

        assert_eq!(
            report::files(
                r,
                &[],
                &[],
                None,
                Some("/storage/emulated/0/Download"),
                None,
                0,
                50,
                0
            )
            .unwrap()
            .len(),
            1
        );
        assert_eq!(
            report::files(r, &[], &[Category::System], None, None, None, 0, 50, 0)
                .unwrap()
                .len(),
            1
        );
        assert_eq!(
            report::files(r, &[], &[], None, None, None, t + 3600, 50, 0)
                .unwrap()
                .len(),
            1
        );
    }

    fn check_access_history_and_stats(r: &Reader, t: i64, photo: &str) {
        // Every access to the photo, most recent first.
        let history = r.history(10100, photo, 0).unwrap();
        assert_eq!(history[0].ts, t + 3600);
        assert_eq!(history.last().unwrap().ts, t);
        assert!(history.windows(2).all(|w| w[0].ts >= w[1].ts));
        let total = |f: fn(&HistoryRow) -> i64| history.iter().map(f).sum::<i64>();
        assert_eq!((total(|h| h.ok), total(|h| h.fail)), (4, 1));
        assert_eq!(r.history(10100, photo, t + 3600).unwrap().len(), 1);
        assert!(r.history(10200, photo, 0).unwrap().is_empty());

        let stats = r.stats().unwrap();
        let meta = r.meta().unwrap();
        assert_eq!((stats.rows, stats.apps), (4, 2));
        assert_eq!(meta["events_seen"], 10);
        assert_eq!(meta["events_dropped"], 2);
        assert_eq!(meta["dns_lookups_dropped"], 3);
        assert_eq!(meta["returns_missed"], 4);
    }

    #[test]
    fn a_failed_flush_keeps_the_rows_for_the_next_one() {
        let dir = std::env::temp_dir().join(format!("bbd-test-flush-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 3_000_000 * 3600;
        w.record(
            10100,
            "com.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            true,
            t,
            0,
        );

        // Make the write fail, as a full disk or a locked database would.
        w.conn
            .execute_batch("ALTER TABLE access RENAME TO access_gone")
            .unwrap();
        assert!(w.flush(&Counters::default(), t).is_err());
        w.conn
            .execute_batch("ALTER TABLE access_gone RENAME TO access")
            .unwrap();

        w.flush(&Counters::default(), t + 1).unwrap();
        let files = report::files(
            &Reader::open(&db).unwrap(),
            &[],
            &[],
            None,
            None,
            None,
            0,
            10,
            0,
        )
        .unwrap();
        assert_eq!((files.len(), files[0].ok), (1, 1));
        // And they are not written a second time.
        w.flush(&Counters::default(), t + 2).unwrap();
        let files = report::files(
            &Reader::open(&db).unwrap(),
            &[],
            &[],
            None,
            None,
            None,
            0,
            10,
            0,
        )
        .unwrap();
        assert_eq!(files[0].ok, 1);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn nothing_is_written_while_nothing_is_recorded() {
        let dir = std::env::temp_dir().join(format!("bbd-test-idle-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let last_flush = || {
            Reader::open(&db)
                .unwrap()
                .meta()
                .unwrap()
                .get("last_flush")
                .copied()
        };
        let t = 3_000_000 * 3600;
        w.flush(&Counters::default(), t).unwrap();
        assert_eq!(last_flush(), None);

        w.record(
            10100,
            "com.a",
            Category::System,
            "/proc/cpuinfo".into(),
            MODE_READ,
            true,
            t,
            0,
        );
        w.flush(&Counters::default(), t + 1).unwrap();
        assert_eq!(last_flush(), Some(t + 1));
        w.flush(&Counters::default(), t + 31).unwrap();
        assert_eq!(last_flush(), Some(t + 1));

        // A query writes only counters that changed.
        w.flush_for_query(&Counters::default(), t + 32).unwrap();
        assert_eq!(last_flush(), Some(t + 1));
        let counters = Counters {
            seen: 1,
            ..Counters::default()
        };
        w.flush_for_query(&counters, t + 34).unwrap();
        assert_eq!(last_flush(), Some(t + 34));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn accesses_in_the_same_second_share_an_event() {
        let dir = std::env::temp_dir().join(format!("bbd-test-events-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 4_000_000 * 3600;
        let file = "/storage/emulated/0/Download/a.pdf".to_string();
        for _ in 0..500 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                file.clone(),
                MODE_READ,
                true,
                t,
                0,
            );
        }
        w.record(
            10100,
            "com.a",
            Category::Storage,
            file.clone(),
            MODE_READ,
            false,
            t,
            0,
        );
        w.record(
            10100,
            "com.a",
            Category::Storage,
            file.clone(),
            MODE_PROBE,
            true,
            t,
            0,
        );
        w.flush(&Counters::default(), t).unwrap();
        // The same second again, in a later flush: counted, not duplicated.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            file.clone(),
            MODE_READ,
            true,
            t,
            0,
        );
        w.flush(&Counters::default(), t + 1).unwrap();

        let history = Reader::open(&db).unwrap().history(10100, &file, 0).unwrap();
        let rows: Vec<(Mode, i64, i64)> = history.iter().map(|h| (h.mode, h.ok, h.fail)).collect();
        assert_eq!(rows, [(MODE_READ, 501, 1), (MODE_PROBE, 1, 0)]);

        // Pruning removes old events and the paths nothing refers to any more.
        w.prune(1, t + 3 * 86_400).unwrap();
        let paths: i64 = w
            .conn
            .query_row("SELECT count(*) FROM path", [], |r| r.get(0))
            .unwrap();
        assert_eq!(paths, 0);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn provider_queries_keep_the_largest_result() {
        let dir = std::env::temp_dir().join(format!("bbd-test-items-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let uri = "content://media/external/images/media".to_string();
        let t = 2_000_000 * 3600;
        w.record(
            10100,
            "com.a",
            Category::Provider,
            uri.clone(),
            MODE_QUERY,
            true,
            t,
            40,
        );
        w.record(
            10100,
            "com.a",
            Category::Provider,
            uri.clone(),
            MODE_QUERY,
            true,
            t + 1,
            3214,
        );
        w.flush(&Counters::default(), t + 2).unwrap();
        w.record(
            10100,
            "com.a",
            Category::Provider,
            uri,
            MODE_QUERY,
            true,
            t + 3,
            12,
        );
        w.flush(&Counters::default(), t + 4).unwrap();

        let r = Reader::open(&db).unwrap();
        let files = report::files(
            &r,
            &[10100],
            &[Category::Provider],
            None,
            None,
            None,
            0,
            10,
            0,
        )
        .unwrap();
        assert_eq!((files.len(), files[0].ok, files[0].items), (1, 3, 3214));
        assert_eq!(report::apps(&r, 0).unwrap()[0].provider, 1);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn prune_keeps_both_hourly_access_and_events_within_retention_window() {
        let dir = std::env::temp_dir().join(format!("bbd-test-retention-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let now = 2_000_000 * 3600;
        let old_ts = now - 10 * 86_400;
        let expired_ts = now - 35 * 86_400;
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/day10.jpg".into(),
            MODE_READ,
            true,
            old_ts,
            0,
        );
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/day35.jpg".into(),
            MODE_READ,
            true,
            expired_ts,
            0,
        );
        w.flush(&Counters::default(), now).unwrap();

        assert_eq!(w.prune(30, now).unwrap(), 1);
        let r = Reader::open(&db).unwrap();
        let files = report::files(&r, &[10100], &[], None, None, None, 0, 10, 0).unwrap();
        assert_eq!(files.len(), 1);
        assert_eq!(files[0].path, "/storage/emulated/0/DCIM/day10.jpg");
        // Within the 30-day window, exact history is preserved when under budget.
        assert_eq!(
            r.history(10100, "/storage/emulated/0/DCIM/day10.jpg", 0)
                .unwrap()
                .len(),
            1
        );
        assert!(
            r.history(10100, "/storage/emulated/0/DCIM/day35.jpg", 0)
                .unwrap()
                .is_empty()
        );
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn incremental_vacuum_reclaims_multiple_freelist_pages() {
        let dir = std::env::temp_dir().join(format!("bbd-test-incvac-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        for i in 0..800_i64 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                format!("/storage/emulated/0/DCIM/vac{i:04}_{}.jpg", "v".repeat(96)),
                MODE_READ,
                true,
                t + i,
                0,
            );
        }
        w.flush(&Counters::default(), t + 1000).unwrap();
        budget::checkpoint_truncate(&w.conn);
        let pages_before: u32 = w
            .conn
            .pragma_query_value(None, "page_count", |r| r.get(0))
            .unwrap();
        assert!(pages_before > 80);

        w.conn.execute("DELETE FROM detail", []).unwrap();
        w.conn.execute("DELETE FROM access", []).unwrap();
        w.conn.execute("DELETE FROM path", []).unwrap();
        let free_before: u32 = w
            .conn
            .pragma_query_value(None, "freelist_count", |r| r.get(0))
            .unwrap();
        assert!(free_before > 50);

        let reclaimed = budget::incremental_vacuum(&w.conn, 4096);
        assert_eq!(reclaimed, free_before);
        let free_after: u32 = w
            .conn
            .pragma_query_value(None, "freelist_count", |r| r.get(0))
            .unwrap();
        let pages_after: u32 = w
            .conn
            .pragma_query_value(None, "page_count", |r| r.get(0))
            .unwrap();
        assert_eq!(free_after, 0);
        assert!(pages_after < pages_before - 50);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn sqlite_full_mid_batch_evicts_and_retries_successfully() {
        let dir = std::env::temp_dir().join(format!("bbd-test-fullretry-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let base = 2_000_000 * 3600;
        for i in 0..400_i64 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                format!("/storage/emulated/0/DCIM/old{i:04}_{}.jpg", "o".repeat(80)),
                MODE_READ,
                true,
                base + i,
                0,
            );
        }
        w.flush(&Counters::default(), base + 500).unwrap();
        budget::checkpoint_truncate(&w.conn);
        let pages: u32 = w
            .conn
            .pragma_query_value(None, "page_count", |r| r.get(0))
            .unwrap();
        // Allow 1 spare page so pre-write admission passes, then overflow
        // `recording_pages` mid-transaction to exercise the SQLITE_FULL retry.
        w.set_recording_pages(pages + 1);
        let newest_ts = base + 10 * 86_400;
        let newest_path = format!("/storage/emulated/0/DCIM/new_{}.jpg", "n".repeat(32 * 1024));
        w.record(
            10100,
            "com.a",
            Category::Storage,
            newest_path.clone(),
            MODE_READ,
            true,
            newest_ts,
            0,
        );
        assert!(!w.flush(&Counters::default(), newest_ts).unwrap());
        assert_eq!(w.full_retries, 1);
        assert_eq!(w.meta("storage_paused").unwrap(), Some(0));
        let r = Reader::open(&db).unwrap();
        assert_eq!(r.history(10100, &newest_path, 0).unwrap().len(), 1);
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn fallback_eviction_respects_strict_fifo_across_tables() {
        let dir = std::env::temp_dir().join(format!("bbd-test-fifo-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        // Record one standard access row at ts=1 and two net_dest rows at ts=0 and ts=99.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/p1".into(),
            MODE_READ,
            true,
            1,
            0,
        );
        w.flush(&Counters::default(), 100).unwrap();
        w.conn
            .execute_batch(
                "INSERT INTO net_dest VALUES
                 (10100, 0, 'a.test', '203.0.113.1', 443, 1, 0, 0, 0, 0, 0, 0),
                 (10100, 0, 'b.test', '203.0.113.2', 443, 1, 0, 0, 0, 0, 99, 99);",
            )
            .unwrap();

        // Standard-vs-aux eviction must delete net_dest(0) without leapfrogging
        // access(1) to delete net_dest(99).
        let (deleted, touched_access) = budget::evict_one_batch(&w.conn, 100).unwrap();
        assert_eq!((deleted, touched_access), (1, false));
        let remaining_net: Vec<i64> = w
            .conn
            .prepare("SELECT last_ts FROM net_dest ORDER BY last_ts")
            .unwrap()
            .query_map([], |r| r.get(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert_eq!(remaining_net, [99]);
        let access_count: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        assert_eq!(access_count, 1);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn storage_pause_drops_superseded_sensor_close_when_reopened_same_second() {
        let dir = std::env::temp_dir().join(format!("bbd-test-sreopen-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        let open = SensorSession {
            uid: 10100,
            pid: 42,
            proc_start: 1,
            connection: 2,
            handle: 3,
            sensor: "android.sensor.accelerometer".into(),
            continuous: true,
            period_ns: 100,
            start_ts: t,
            end_ts: None,
        };
        w.sensor_session(open.clone());
        w.flush(&Counters::default(), t).unwrap();

        // Pause: close arrives followed by a same-second reopen for the same key.
        w.budget_bytes = 4096;
        w.low_watermark_bytes = 0;
        let mut closed = open.clone();
        closed.end_ts = Some(t);
        w.sensor_session(closed);
        w.sensor_session(open);
        assert!(w.flush(&Counters::default(), t).unwrap());

        // Recovery must not mark the reopened live session as ended.
        w.budget_bytes = DB_BYTES;
        w.low_watermark_bytes = DB_LOW_WATERMARK;
        assert!(!w.flush(&Counters::default(), t + 1).unwrap());
        assert_eq!(w.open_sensor_sessions().unwrap().len(), 1);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn sensor_close_admitted_past_full_buffer_does_not_underflow_next_admission() {
        let dir = std::env::temp_dir().join(format!("bbd-test-closebuf-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        // Fill the 4 MiB sample buffer nearly to capacity so the close exceeds it.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "x".repeat(BUFFER_BYTES - 350),
            MODE_READ,
            true,
            t,
            0,
        );
        // Admit a close past BUFFER_BYTES, then try another record & open session.
        let closed = SensorSession {
            uid: 10100,
            pid: 42,
            proc_start: 1,
            connection: 2,
            handle: 3,
            sensor: "android.sensor.accelerometer".into(),
            continuous: true,
            period_ns: 100,
            start_ts: t,
            end_ts: Some(t + 1),
        };
        w.sensor_session(closed);
        assert!(w.buffered_bytes > BUFFER_BYTES);
        assert_eq!(w.dropped.buffer, 0);
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/after_close.jpg".into(),
            MODE_READ,
            true,
            t + 2,
            0,
        );
        w.sensor_session(SensorSession {
            uid: 10100,
            pid: 42,
            proc_start: 1,
            connection: 2,
            handle: 4,
            sensor: "android.sensor.gyroscope".into(),
            continuous: true,
            period_ns: 100,
            start_ts: t + 2,
            end_ts: None,
        });
        assert_eq!(w.dropped.buffer, 2);
        assert_eq!(w.sessions.len(), 1);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn pinned_wal_skips_destructive_eviction_and_allows_sandbox_writes() {
        let dir = std::env::temp_dir().join(format!("bbd-test-pinwal-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let sandbox = SandboxStore::open(&db).unwrap();
        sandbox.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        let base = 2_000_000 * 3600;
        for i in 0..200_i64 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                format!("/storage/emulated/0/DCIM/pin{i:04}_{}.jpg", "p".repeat(80)),
                MODE_READ,
                true,
                base + i,
                0,
            );
        }
        w.flush(&Counters::default(), base + 300).unwrap();

        // Hold an open read transaction to pin the WAL.
        let reader = Reader::open(&db).unwrap();
        let snap = reader.connection().unchecked_transaction().unwrap();
        let _ = reader.stats().unwrap();

        let used = budget::used_bytes(&w.conn).unwrap();
        w.budget_bytes = used - 4096;
        w.low_watermark_bytes = used / 2;
        let before_access: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/while_pinned.jpg".into(),
            MODE_READ,
            true,
            base + 400,
            0,
        );
        // Must pause cleanly rather than evicting onto the pinned WAL.
        assert!(w.flush(&Counters::default(), base + 400).unwrap());
        assert_eq!(
            w.meta("storage_paused").unwrap(),
            Some(PauseReason::StorageBusy as i64)
        );
        let after_access: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        assert_eq!(after_access, before_access);
        // Sandbox writes on a separate connection still succeed while paused.
        sandbox.put_sandbox(&sandbox_entry_for(10200)).unwrap();
        assert!(sandbox.sandbox_entry(10200).unwrap().is_some());

        // Release the pinned reader; eviction and recording now resume cleanly.
        snap.commit().unwrap();
        drop(reader);
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/after_unpin.jpg".into(),
            MODE_READ,
            true,
            base + 5 * 86_400,
            0,
        );
        assert!(!w.flush(&Counters::default(), base + 5 * 86_400).unwrap());
        assert_eq!(w.meta("storage_paused").unwrap(), Some(0));
        drop((sandbox, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn same_timestamp_burst_and_future_outlier_evict_safely() {
        let dir = std::env::temp_dir().join(format!("bbd-test-burst-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let now = 2_000_000 * 3600;
        // Mix of ts=0 burst, normal recent rows, and an i64::MAX outlier.
        for i in 0..100_i64 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                format!(
                    "/storage/emulated/0/DCIM/zero_{i:03}_{}.jpg",
                    "z".repeat(64)
                ),
                MODE_READ,
                true,
                0,
                0,
            );
        }
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/recent.jpg".into(),
            MODE_READ,
            true,
            now - 10,
            0,
        );
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/outlier.jpg".into(),
            MODE_READ,
            true,
            i64::MAX,
            0,
        );
        w.flush(&Counters::default(), now).unwrap();

        let used = budget::used_bytes(&w.conn).unwrap();
        let schema_floor = 110 * 1024;
        w.budget_bytes = used - 4096;
        w.low_watermark_bytes = (used - 12 * 1024).max(schema_floor);
        w.reclaim_budget(now).unwrap();

        // Recent valid event survived despite the i64::MAX outlier.
        let r = Reader::open(&db).unwrap();
        assert_eq!(
            r.history(10100, "/storage/emulated/0/DCIM/recent.jpg", 0)
                .unwrap()
                .len(),
            1
        );
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn storage_pause_retains_sensor_session_closes_until_recovery() {
        let dir = std::env::temp_dir().join(format!("bbd-test-sclose-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        let open = SensorSession {
            uid: 10100,
            pid: 42,
            proc_start: 1,
            connection: 2,
            handle: 3,
            sensor: "android.sensor.accelerometer".into(),
            continuous: true,
            period_ns: 100,
            start_ts: t,
            end_ts: None,
        };
        w.sensor_session(open.clone());
        w.flush(&Counters::default(), t).unwrap();
        assert_eq!(w.open_sensor_sessions().unwrap().len(), 1);

        // Force a storage pause while the session close arrives.
        w.budget_bytes = 4096;
        w.low_watermark_bytes = 0;
        let mut closed = open;
        closed.end_ts = Some(t + 10);
        w.sensor_session(closed);
        assert!(w.flush(&Counters::default(), t + 10).unwrap());

        // Restore space; the retained close commits on the next flush.
        w.budget_bytes = DB_BYTES;
        w.low_watermark_bytes = DB_LOW_WATERMARK;
        assert!(!w.flush(&Counters::default(), t + 20).unwrap());
        assert!(w.open_sensor_sessions().unwrap().is_empty());
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn query_flush_clears_storage_paused_even_when_counters_are_unchanged() {
        let dir = std::env::temp_dir().join(format!("bbd-test-qclear-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        let counters = Counters::default();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/init.jpg".into(),
            MODE_READ,
            true,
            t,
            0,
        );
        w.flush(&counters, t).unwrap();

        // Pause on budget, discarding a batch without changing `counters`.
        w.budget_bytes = 4096;
        w.low_watermark_bytes = 0;
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/drop.jpg".into(),
            MODE_READ,
            true,
            t + 1,
            0,
        );
        assert!(w.flush(&counters, t + 1).unwrap());
        assert_eq!(
            w.meta("storage_paused").unwrap(),
            Some(PauseReason::StorageBusy as i64)
        );

        // Recover space: a query flush with unchanged counters and no rows clears the pause.
        w.budget_bytes = DB_BYTES;
        w.low_watermark_bytes = DB_LOW_WATERMARK;
        assert!(!w.flush_for_query(&counters, t + 2).unwrap());
        assert_eq!(w.meta("storage_paused").unwrap(), Some(0));
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn budget_eviction_reclaims_oldest_events_before_access_and_keeps_recording() {
        let dir = std::env::temp_dir().join(format!("bbd-test-evict-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let sb = SandboxStore::open(&db).unwrap();
        sb.put_sandbox(&sandbox_entry_for(10100)).unwrap();
        let base = 2_000_000 * 3600;
        // Seed 5 days of records so active pages exceed a tight test budget.
        for day in 0..5_i64 {
            let ts = base + day * 86_400;
            for i in 0..200_i64 {
                w.record(
                    10100,
                    "com.a",
                    Category::Storage,
                    format!(
                        "/storage/emulated/0/DCIM/day{day}_{i:04}_{}.jpg",
                        "x".repeat(64)
                    ),
                    MODE_READ,
                    true,
                    ts + i,
                    0,
                );
            }
            w.flush(&Counters::default(), ts + 300).unwrap();
        }
        let before_bytes = budget::used_bytes(&w.conn).unwrap();
        assert!(before_bytes > 100 * 1024);

        // Set budget right below current footprint so the next flush triggers FIFO eviction.
        w.budget_bytes = before_bytes - 4096;
        w.low_watermark_bytes = before_bytes / 2;
        let newest_ts = base + 5 * 86_400;
        let newest_path = "/storage/emulated/0/DCIM/newest.jpg".to_string();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            newest_path.clone(),
            MODE_READ,
            true,
            newest_ts,
            0,
        );
        let dropped = w.flush(&Counters::default(), newest_ts).unwrap();
        assert!(!dropped);
        assert_eq!(w.meta("storage_paused").unwrap(), Some(0));

        // Newest record was written, sandbox entry survived, and footprint dropped.
        let r = Reader::open(&db).unwrap();
        assert_eq!(r.history(10100, &newest_path, 0).unwrap().len(), 1);
        assert_eq!(sb.sandbox_entries().unwrap().len(), 1);
        assert!(budget::used_bytes(&w.conn).unwrap() < before_bytes);
        drop((r, w, sb));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn wal_checkpoint_reclaims_budget_without_dropping_records() {
        let dir =
            std::env::temp_dir().join(format!("bbd-test-wal-checkpoint-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        for i in 0..50_i64 {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                format!("/storage/emulated/0/DCIM/w{i:04}_{}.jpg", "a".repeat(80)),
                MODE_READ,
                true,
                t + i,
                0,
            );
        }
        w.flush(&Counters::default(), t + 60).unwrap();
        let used = budget::used_bytes(&w.conn).unwrap();
        let wal = budget::wal_bytes(&db);
        assert!(wal > 0);
        // Set budget between `used` and `used + wal`: truncating the WAL alone must suffice.
        w.budget_bytes = used + wal / 2 + 4096;
        w.low_watermark_bytes = used;
        let before_access: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/after_wal.jpg".into(),
            MODE_READ,
            true,
            t + 100,
            0,
        );
        assert!(!w.flush(&Counters::default(), t + 100).unwrap());
        let after_access: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access", [], |r| r.get(0))
            .unwrap();
        assert_eq!(after_access, before_access + 1);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn unrecoverable_budget_sets_and_clears_storage_paused() {
        let dir = std::env::temp_dir().join(format!("bbd-test-paused-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 2_000_000 * 3600;
        // Budget smaller than SQLite's empty schema footprint forces a drop.
        w.budget_bytes = 4096;
        w.low_watermark_bytes = 0;
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/dropped.jpg".into(),
            MODE_READ,
            true,
            t,
            0,
        );
        assert!(w.flush(&Counters::default(), t).unwrap());
        assert_eq!(
            w.meta("storage_paused").unwrap(),
            Some(PauseReason::StorageBusy as i64)
        );

        w.budget_bytes = DB_BYTES;
        w.low_watermark_bytes = DB_LOW_WATERMARK;
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/DCIM/resumed.jpg".into(),
            MODE_READ,
            true,
            t + 1,
            0,
        );
        assert!(!w.flush(&Counters::default(), t + 1).unwrap());
        assert_eq!(w.meta("storage_paused").unwrap(), Some(0));
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
