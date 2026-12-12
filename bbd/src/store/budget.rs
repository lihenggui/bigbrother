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

//! Storage budget, WAL checkpointing, retention and FIFO eviction.
//!
//! Telemetry is bounded independently of the sandbox recovery state. When the
//! database approaches its byte budget, the oldest telemetry is evicted in
//! small indexed batches (per-second events before hourly aggregates, then
//! strict timestamp FIFO across tables) instead of dropping new records.

use std::{io::ErrorKind, path::Path, time::Duration};

use rusqlite::{Connection, OptionalExtension as _, Transaction, TransactionBehavior, params};

use crate::clock::{DAY, HOUR};

/// Maximum telemetry footprint before FIFO eviction reclaims older records.
pub(super) const DB_BYTES: u64 = 256 * 1024 * 1024;
/// Target telemetry footprint after eviction, leaving hysteresis headroom.
pub(super) const DB_LOW_WATERMARK: u64 = 208 * 1024 * 1024;
/// Free space preserved on the filesystem for sandbox recovery and Android.
pub const FREE_RESERVE: u64 = 64 * 1024 * 1024;

/// Extra safety cushion checked by the installer before stopping the old daemon.
pub(super) const INSTALLER_SCRATCH_MARGIN: u64 = 32 * 1024 * 1024;

const BATCH_HEADROOM: u64 = 8 * 1024 * 1024;
pub(super) const DEFAULT_BUSY_TIMEOUT: Duration = Duration::from_secs(5);
const CHECKPOINT_BUSY_TIMEOUT: Duration = Duration::from_millis(100);
const INCREMENTAL_VACUUM_PAGES: u32 = 4096;
const EVICT_BATCH_ROWS: i64 = 5_000;
const FLUSH_EVICT_STEPS: usize = 4;
const MAINTENANCE_EVICT_STEPS: usize = 32;

/// Why telemetry recording is paused, stored in `meta.storage_paused`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PauseReason {
    /// Filesystem free space dropped below `FREE_RESERVE`.
    LowStorage = 1,
    /// Telemetry budget could not be reclaimed (e.g. a pinned WAL or oversized batch).
    StorageBusy = 2,
}

impl PauseReason {
    pub fn from_meta(value: i64) -> Option<Self> {
        match value {
            1 => Some(Self::LowStorage),
            2 => Some(Self::StorageBusy),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::LowStorage => "low_storage",
            Self::StorageBusy => "storage_busy",
        }
    }
}

/// Outcome of a `wal_checkpoint(TRUNCATE)` call.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Checkpoint {
    Done,
    Busy,
    Error,
}

impl Checkpoint {
    pub(super) fn is_blocked(self) -> bool {
        !matches!(self, Self::Done)
    }
}

/// Outcome of checking and reclaiming room before a telemetry flush.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Room {
    Ready,
    Paused(PauseReason),
}

/// Parameters governing how much telemetry the database may hold.
#[derive(Clone, Copy, Debug)]
pub(super) struct Budget {
    pub(super) recording_pages: u32,
    pub(super) budget_bytes: u64,
    pub(super) low_watermark: u64,
}

impl Budget {
    fn headroom(self) -> u64 {
        BATCH_HEADROOM.min(self.budget_bytes / 4)
    }

    pub(super) fn needs_reclaim(self, conn: &Connection, path: &Path) -> anyhow::Result<bool> {
        let stats = page_stats(conn)?;
        let wal = wal_bytes(path);
        let headroom = self.headroom();
        if stats
            .used_bytes()
            .saturating_add(wal)
            .saturating_add(headroom)
            > self.budget_bytes
        {
            return Ok(true);
        }
        // When `page_count` is already at or above `recording_pages`, SQLite
        // clamps `max_page_count` to `page_count`, so the next batch can only
        // allocate from the freelist.
        Ok(stats.pages >= u64::from(self.recording_pages) && stats.free_bytes() < headroom)
    }

    fn can_fit_batch(self, conn: &Connection, path: &Path) -> anyhow::Result<bool> {
        let stats = page_stats(conn)?;
        let wal = wal_bytes(path);
        Ok(stats.used_bytes().saturating_add(wal) < self.budget_bytes)
    }

    fn has_insufficient_freelist_under_cap(self, conn: &Connection) -> anyhow::Result<bool> {
        let stats = page_stats(conn)?;
        Ok(stats.pages >= u64::from(self.recording_pages) && stats.free_bytes() < self.headroom())
    }

    fn reclaim_target(self, conn: &Connection) -> anyhow::Result<u64> {
        let stats = page_stats(conn)?;
        let used = stats.used_bytes();
        if stats.pages >= u64::from(self.recording_pages) {
            Ok(used
                .saturating_sub(self.headroom().max(4096))
                .min(self.low_watermark))
        } else {
            Ok(self.low_watermark)
        }
    }
}

#[derive(Clone, Copy, Debug)]
struct PageStats {
    page_size: u64,
    pages: u64,
    free_pages: u64,
}

impl PageStats {
    fn used_bytes(self) -> u64 {
        self.pages
            .saturating_sub(self.free_pages)
            .saturating_mul(self.page_size)
    }

    fn free_bytes(self) -> u64 {
        self.free_pages.saturating_mul(self.page_size)
    }

    fn file_bytes(self) -> u64 {
        self.pages.saturating_mul(self.page_size)
    }
}

fn page_stats(conn: &Connection) -> anyhow::Result<PageStats> {
    let page_size: u64 =
        conn.pragma_query_value(None, "page_size", |r| r.get::<_, u32>(0).map(u64::from))?;
    let pages: u64 =
        conn.pragma_query_value(None, "page_count", |r| r.get::<_, u32>(0).map(u64::from))?;
    let free_pages: u64 = conn.pragma_query_value(None, "freelist_count", |r| {
        r.get::<_, u32>(0).map(u64::from)
    })?;
    Ok(PageStats {
        page_size,
        pages,
        free_pages,
    })
}

/// Whether the filesystem holding `path` has at least `min_bytes` available.
pub fn has_free_space(path: &Path, min_bytes: u64) -> anyhow::Result<bool> {
    if path == Path::new(":memory:") {
        return Ok(true);
    }
    let probe = if path.exists() {
        path
    } else {
        path.parent().unwrap_or(path)
    };
    let cpath = std::ffi::CString::new(probe.as_os_str().as_encoded_bytes())?;
    let mut space = std::mem::MaybeUninit::uninit();
    if unsafe { libc::statvfs(cpath.as_ptr(), space.as_mut_ptr()) } != 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    let space = unsafe { space.assume_init() };
    Ok((space.f_bavail as u128) * (space.f_frsize as u128) >= u128::from(min_bytes))
}

/// Active (non-freelist) bytes currently allocated in the database file.
pub(super) fn used_bytes(conn: &Connection) -> anyhow::Result<u64> {
    Ok(page_stats(conn)?.used_bytes())
}

/// Total file bytes currently allocated to the database (including freelist).
pub(super) fn file_bytes(conn: &Connection) -> anyhow::Result<u64> {
    Ok(page_stats(conn)?.file_bytes())
}

/// Conservative scratch space required before migrating a pre-v16 database in
/// place (rebuilding `access` and `event` plus WAL and sandbox reserve).
pub(super) fn migration_scratch_bytes(conn: &Connection, path: &Path) -> anyhow::Result<u64> {
    let stats = page_stats(conn)?;
    Ok(stats
        .file_bytes()
        .saturating_add(stats.used_bytes())
        .saturating_add(wal_bytes(path))
        .saturating_add(FREE_RESERVE))
}

/// Size of the companion `-wal` file in bytes, or 0 when absent.
pub(super) fn wal_bytes(path: &Path) -> u64 {
    if path == Path::new(":memory:") {
        return 0;
    }
    let mut wal = path.as_os_str().to_owned();
    wal.push("-wal");
    match std::fs::metadata(&wal) {
        Ok(meta) => meta.len(),
        Err(e) if e.kind() == ErrorKind::NotFound => 0,
        Err(e) => {
            eprintln!("bbd: could not stat WAL file: {e}");
            0
        }
    }
}

/// Best-effort WAL checkpoint and truncation with a short lock-wait timeout so
/// a concurrent reader pinning the WAL does not stall the daemon main loop.
pub(super) fn checkpoint_truncate(conn: &Connection) -> Checkpoint {
    // Temporarily shorten busy_timeout so a pinned WAL returns `busy=1` promptly.
    let _ = conn.busy_timeout(CHECKPOINT_BUSY_TIMEOUT);
    let result = conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| {
        let busy: i64 = r.get(0)?;
        Ok(if busy != 0 {
            Checkpoint::Busy
        } else {
            Checkpoint::Done
        })
    });
    // Restore the connection's standard busy timeout for normal writes.
    let _ = conn.busy_timeout(DEFAULT_BUSY_TIMEOUT);
    match result {
        Ok(cp) => cp,
        Err(e) => {
            eprintln!("bbd: wal_checkpoint(TRUNCATE) failed: {e}");
            Checkpoint::Error
        }
    }
}

/// Drain `PRAGMA incremental_vacuum(max_pages)` so SQLite actually reclaims up
/// to `max_pages` freelist pages (each step yields one row per freed page).
pub(super) fn incremental_vacuum(conn: &Connection, max_pages: u32) -> u32 {
    let free: u32 = conn
        .pragma_query_value(None, "freelist_count", |r| r.get(0))
        .unwrap_or(0);
    if free == 0 || max_pages == 0 {
        return 0;
    }
    let sql = format!("PRAGMA incremental_vacuum({max_pages})");
    let mut stmt = match conn.prepare(&sql) {
        Ok(stmt) => stmt,
        Err(e) => {
            eprintln!("bbd: incremental_vacuum prepare failed: {e}");
            return 0;
        }
    };
    let mut rows = match stmt.query([]) {
        Ok(rows) => rows,
        Err(e) => {
            eprintln!("bbd: incremental_vacuum failed: {e}");
            return 0;
        }
    };
    let mut reclaimed = 0u32;
    loop {
        match rows.next() {
            Ok(Some(_)) => reclaimed = reclaimed.saturating_add(1),
            Ok(None) => break,
            Err(e) => {
                eprintln!("bbd: incremental_vacuum step failed: {e}");
                break;
            }
        }
    }
    reclaimed
}

/// Drop paths that neither `access` nor `event` refers to any more.
pub(super) fn delete_unused_paths(tx: &Transaction<'_>) -> anyhow::Result<()> {
    tx.execute(
        "DELETE FROM path
         WHERE id NOT IN (
             SELECT path_id FROM access
             UNION
             SELECT path_id FROM event
         )",
        [],
    )?;
    Ok(())
}

/// Delete telemetry older than `retention_days` in bounded transactions so
/// large expired backlogs never exhaust the 64 MiB filesystem reserve or hold
/// the write lock indefinitely. Returns the number of `access` rows removed.
pub(super) fn prune_expired(
    conn: &Connection,
    path: &Path,
    retention_days: u32,
    now: i64,
) -> anyhow::Result<usize> {
    if !has_free_space(path, FREE_RESERVE)? {
        checkpoint_truncate(conn);
        return Ok(0);
    }
    if checkpoint_truncate(conn).is_blocked() {
        return Ok(0);
    }
    let cutoff = now.saturating_sub(i64::from(retention_days) * DAY);
    let mut total_access = 0usize;
    let mut total_removed = 0usize;
    let mut blocked = false;
    for _ in 0..MAINTENANCE_EVICT_STEPS {
        if !has_free_space(path, FREE_RESERVE)? {
            blocked = true;
            break;
        }
        let (removed, access_removed) = prune_expired_step(conn, cutoff)?;
        total_access += access_removed;
        total_removed += removed;
        if removed == 0 {
            break;
        }
        if checkpoint_truncate(conn).is_blocked() {
            blocked = true;
            break;
        }
    }
    if total_access > 0 && !blocked && has_free_space(path, FREE_RESERVE)? {
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        delete_unused_paths(&tx)?;
        tx.commit()?;
        blocked = checkpoint_truncate(conn).is_blocked();
    }
    if total_removed > 0 && !blocked && has_free_space(path, FREE_RESERVE)? {
        incremental_vacuum(conn, INCREMENTAL_VACUUM_PAGES);
        checkpoint_truncate(conn);
    }
    Ok(total_access)
}

fn prune_expired_step(conn: &Connection, cutoff: i64) -> anyhow::Result<(usize, usize)> {
    let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
    let events_removed = tx.execute(
        "DELETE FROM event
         WHERE (uid, path_id, mode, ts) IN (
             SELECT uid, path_id, mode, ts
             FROM event
             WHERE ts < ?1
             ORDER BY ts, uid, path_id, mode
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    let sessions_removed = tx.execute(
        "DELETE FROM sensor_session
         WHERE (uid, pid, connection, handle, start_ts) IN (
             SELECT uid, pid, connection, handle, start_ts
             FROM sensor_session
             WHERE end_ts < ?1
             ORDER BY end_ts, uid, pid, connection, handle, start_ts
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    let screen_removed = tx.execute(
        "DELETE FROM screen_session
         WHERE (uid, kind, key, start_ts) IN (
             SELECT uid, kind, key, start_ts
             FROM screen_session
             WHERE end_ts < ?1
             ORDER BY end_ts, uid, kind, key, start_ts
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    let net_removed = tx.execute(
        "DELETE FROM net_dest
         WHERE (uid, hour, host, addr, port) IN (
             SELECT uid, hour, host, addr, port
             FROM net_dest
             WHERE hour < ?1
             ORDER BY hour, uid, host, addr, port
             LIMIT ?2
         )",
        params![cutoff.div_euclid(HOUR), EVICT_BATCH_ROWS],
    )?;
    let access_removed = tx.execute(
        "DELETE FROM access
         WHERE (hour, uid, path_id, mode) IN (
             SELECT hour, uid, path_id, mode
             FROM access
             WHERE last_ts < ?1
             ORDER BY last_ts, hour, uid, path_id, mode
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    if access_removed > 0 {
        super::revision::invalidate(&tx)?;
    }
    // On a single-pass small prune (or final step), clean orphaned paths inside
    // the same transaction so a rolled-back prune leaves paths intact too.
    let total = events_removed + sessions_removed + screen_removed + net_removed + access_removed;
    if access_removed > 0 && (access_removed as i64) < EVICT_BATCH_ROWS {
        delete_unused_paths(&tx)?;
    }
    tx.commit()?;
    Ok((total, access_removed))
}

/// Ensure there is room inside `budget` and at least `FREE_RESERVE` free on
/// disk before writing a telemetry batch.
///
/// Query flushes (`for_query == true`) perform at most a short WAL checkpoint
/// and never run destructive eviction so the 1-second `bbd.sock` flush budget
/// stays predictable.
pub(super) fn ensure_room(
    conn: &Connection,
    path: &Path,
    budget: Budget,
    now: i64,
    for_query: bool,
) -> anyhow::Result<Room> {
    // Physical disk check first: never append eviction or vacuum WAL frames
    // onto a filesystem already below FREE_RESERVE.
    if !has_free_space(path, FREE_RESERVE)? {
        checkpoint_truncate(conn);
        if !has_free_space(path, FREE_RESERVE)? {
            return Ok(Room::Paused(PauseReason::LowStorage));
        }
    }

    if budget.needs_reclaim(conn, path)? {
        let cp = checkpoint_truncate(conn);
        if cp.is_blocked() {
            return Ok(
                if budget.can_fit_batch(conn, path)?
                    && !budget.has_insufficient_freelist_under_cap(conn)?
                {
                    Room::Ready
                } else {
                    Room::Paused(PauseReason::StorageBusy)
                },
            );
        }
        if !for_query && budget.needs_reclaim(conn, path)? {
            let target = budget.reclaim_target(conn)?;
            let outcome = evict_bounded(conn, path, target, now, FLUSH_EVICT_STEPS)?;
            if outcome.evicted > 0 && !outcome.blocked && has_free_space(path, FREE_RESERVE)? {
                incremental_vacuum(conn, INCREMENTAL_VACUUM_PAGES);
                checkpoint_truncate(conn);
            }
        }
    }

    if !has_free_space(path, FREE_RESERVE)? {
        return Ok(Room::Paused(PauseReason::LowStorage));
    }
    if budget.can_fit_batch(conn, path)? {
        Ok(Room::Ready)
    } else {
        Ok(Room::Paused(PauseReason::StorageBusy))
    }
}

/// Reclaim telemetry pages after a `write_batch` hit `SQLITE_FULL` under
/// `recording_pages`. Returns the number of telemetry rows evicted.
pub(super) fn reclaim_after_full(
    conn: &Connection,
    path: &Path,
    budget: Budget,
    now: i64,
) -> anyhow::Result<usize> {
    if !has_free_space(path, FREE_RESERVE)? {
        return Ok(0);
    }
    if checkpoint_truncate(conn).is_blocked() {
        return Ok(0);
    }
    let target = used_bytes(conn)?
        .saturating_sub(budget.headroom().max(4096))
        .min(budget.low_watermark);
    let outcome = evict_bounded(conn, path, target, now, FLUSH_EVICT_STEPS)?;
    if outcome.evicted > 0 && !outcome.blocked && has_free_space(path, FREE_RESERVE)? {
        incremental_vacuum(conn, INCREMENTAL_VACUUM_PAGES);
        checkpoint_truncate(conn);
    }
    Ok(outcome.evicted)
}

/// Proactive budget maintenance for startup and periodic background ticks.
pub(super) fn reclaim_if_over_budget(
    conn: &Connection,
    path: &Path,
    budget: Budget,
    now: i64,
) -> anyhow::Result<usize> {
    if !has_free_space(path, FREE_RESERVE)? {
        return Ok(0);
    }
    if !budget.needs_reclaim(conn, path)? {
        return Ok(0);
    }
    if checkpoint_truncate(conn).is_blocked() {
        return Ok(0);
    }
    if !budget.needs_reclaim(conn, path)? {
        return Ok(0);
    }
    let target = budget.reclaim_target(conn)?;
    let outcome = evict_bounded(conn, path, target, now, MAINTENANCE_EVICT_STEPS)?;
    if outcome.evicted > 0 && !outcome.blocked && has_free_space(path, FREE_RESERVE)? {
        incremental_vacuum(conn, INCREMENTAL_VACUUM_PAGES);
        checkpoint_truncate(conn);
    }
    Ok(outcome.evicted)
}

/// Inspect current room without evicting, to report accurate startup status.
pub(super) fn probe_pause_reason(
    conn: &Connection,
    path: &Path,
    budget: Budget,
) -> anyhow::Result<Option<PauseReason>> {
    if !has_free_space(path, FREE_RESERVE)? {
        return Ok(Some(PauseReason::LowStorage));
    }
    if !budget.can_fit_batch(conn, path)? {
        return Ok(Some(PauseReason::StorageBusy));
    }
    Ok(None)
}

struct EvictOutcome {
    evicted: usize,
    blocked: bool,
}

/// Evict the oldest telemetry in small row-limited transactions until active
/// pages fall to or below `target_bytes`, or `max_steps` is reached.
/// Per-second `event` rows are evicted before hourly aggregates; orphan path
/// cleanup runs only when `access` rows were removed and WAL is not pinned.
fn evict_bounded(
    conn: &Connection,
    path: &Path,
    target_bytes: u64,
    now: i64,
    max_steps: usize,
) -> anyhow::Result<EvictOutcome> {
    let mut total = 0;
    let mut removed_access = false;
    let mut blocked = false;
    for _ in 0..max_steps {
        if used_bytes(conn)? <= target_bytes {
            break;
        }
        if !has_free_space(path, FREE_RESERVE)? {
            blocked = true;
            break;
        }
        let (deleted, touched_access) = evict_one_batch(conn, now)?;
        if deleted == 0 {
            break;
        }
        total += deleted;
        removed_access |= touched_access;
        // Stop immediately if a concurrent reader pins the WAL mid-eviction.
        if checkpoint_truncate(conn).is_blocked() {
            blocked = true;
            break;
        }
        // Only sweep orphaned paths after a partial access batch clears a tier.
        if removed_access
            && (deleted as i64) < EVICT_BATCH_ROWS
            && has_free_space(path, FREE_RESERVE)?
        {
            let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
            delete_unused_paths(&tx)?;
            tx.commit()?;
            removed_access = false;
            if checkpoint_truncate(conn).is_blocked() {
                blocked = true;
                break;
            }
        }
    }
    if removed_access && !blocked && has_free_space(path, FREE_RESERVE)? {
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        delete_unused_paths(&tx)?;
        tx.commit()?;
        blocked = checkpoint_truncate(conn).is_blocked();
    }
    Ok(EvictOutcome {
        evicted: total,
        blocked,
    })
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum TelemetryTable {
    Event,
    Access,
    Sensor,
    Screen,
    Net,
}

/// Evict one bounded batch (`EVICT_BATCH_ROWS`) from the oldest eligible tier.
/// Returns `(rows_deleted, deleted_from_access)`.
pub(super) fn evict_one_batch(conn: &Connection, now: i64) -> anyhow::Result<(usize, bool)> {
    // Tier 1: trim per-second `event` history older than the last hour first
    // (comparing against `now`, not `max(ts)`, so a future clock outlier cannot
    // cause recent valid events to be wiped). Deleting `event` rows alone does
    // not orphan paths still referenced by `access`.
    let recent_floor = now.saturating_sub(HOUR);
    if let Some(min_event_ts) = min_i64(conn, "SELECT min(ts) FROM event")?
        && min_event_ts < recent_floor
    {
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        let removed = tx.execute(
            "DELETE FROM event
             WHERE (uid, path_id, mode, ts) IN (
                 SELECT uid, path_id, mode, ts
                 FROM event
                 WHERE ts < ?1
                 ORDER BY ts, uid, path_id, mode
                 LIMIT ?2
             )",
            params![recent_floor, EVICT_BATCH_ROWS],
        )?;
        tx.commit()?;
        if removed > 0 {
            return Ok((removed, false));
        }
    }
    let Some((table, ceiling)) = oldest_telemetry_table(conn)? else {
        return Ok((0, false));
    };
    let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
    let removed = delete_oldest_batch(&tx, table, ceiling)?;
    if removed > 0 && table == TelemetryTable::Access {
        super::revision::invalidate(&tx)?;
    }
    tx.commit()?;
    Ok((removed, table == TelemetryTable::Access))
}

/// Pick whichever telemetry table holds the oldest timestamp, returning both
/// the table and the minimum timestamp of all *other* tables (`ceiling`) so
/// the batch cannot leapfrog older rows in another table.
fn oldest_telemetry_table(conn: &Connection) -> anyhow::Result<Option<(TelemetryTable, i64)>> {
    let oldest_event = min_i64(conn, "SELECT min(ts) FROM event")?;
    let oldest_access = min_i64(conn, "SELECT min(last_ts) FROM access")?;
    let oldest_session = min_i64(
        conn,
        "SELECT min(end_ts) FROM sensor_session WHERE end_ts IS NOT NULL",
    )?;
    let oldest_screen = min_i64(
        conn,
        "SELECT min(end_ts) FROM screen_session WHERE end_ts IS NOT NULL",
    )?;
    let oldest_net = min_i64(conn, "SELECT min(last_ts) FROM net_dest")?;
    let entries: Vec<(i64, u8, TelemetryTable)> = [
        oldest_event.map(|ts| (ts, 0u8, TelemetryTable::Event)),
        oldest_access.map(|ts| (ts, 1u8, TelemetryTable::Access)),
        oldest_session.map(|ts| (ts, 2u8, TelemetryTable::Sensor)),
        oldest_screen.map(|ts| (ts, 3u8, TelemetryTable::Screen)),
        oldest_net.map(|ts| (ts, 4u8, TelemetryTable::Net)),
    ]
    .into_iter()
    .flatten()
    .collect();
    let Some(&(_, _, chosen)) = entries.iter().min_by_key(|(ts, prio, _)| (*ts, *prio)) else {
        return Ok(None);
    };
    let ceiling = entries
        .iter()
        .filter(|(_, _, t)| *t != chosen)
        .map(|(ts, _, _)| *ts)
        .min()
        .unwrap_or(i64::MAX);
    Ok(Some((chosen, ceiling)))
}

fn delete_oldest_batch(
    tx: &Transaction<'_>,
    table: TelemetryTable,
    ceiling: i64,
) -> rusqlite::Result<usize> {
    match table {
        TelemetryTable::Event => tx.execute(
            "DELETE FROM event
             WHERE (uid, path_id, mode, ts) IN (
                 SELECT uid, path_id, mode, ts
                 FROM event
                 WHERE ts <= ?1
                 ORDER BY ts, uid, path_id, mode
                 LIMIT ?2
             )",
            params![ceiling, EVICT_BATCH_ROWS],
        ),
        TelemetryTable::Access => tx.execute(
            "DELETE FROM access
             WHERE (hour, uid, path_id, mode) IN (
                 SELECT hour, uid, path_id, mode
                 FROM access
                 WHERE last_ts <= ?1
                 ORDER BY last_ts, hour, uid, path_id, mode
                 LIMIT ?2
             )",
            params![ceiling, EVICT_BATCH_ROWS],
        ),
        TelemetryTable::Sensor => tx.execute(
            "DELETE FROM sensor_session
             WHERE (uid, pid, connection, handle, start_ts) IN (
                 SELECT uid, pid, connection, handle, start_ts
                 FROM sensor_session
                 WHERE end_ts IS NOT NULL AND end_ts <= ?1
                 ORDER BY end_ts, uid, pid, connection, handle, start_ts
                 LIMIT ?2
             )",
            params![ceiling, EVICT_BATCH_ROWS],
        ),
        TelemetryTable::Screen => tx.execute(
            "DELETE FROM screen_session
             WHERE (uid, kind, key, start_ts) IN (
                 SELECT uid, kind, key, start_ts
                 FROM screen_session
                 WHERE end_ts IS NOT NULL AND end_ts <= ?1
                 ORDER BY end_ts, uid, kind, key, start_ts
                 LIMIT ?2
             )",
            params![ceiling, EVICT_BATCH_ROWS],
        ),
        TelemetryTable::Net => tx.execute(
            "DELETE FROM net_dest
             WHERE (uid, hour, host, addr, port) IN (
                 SELECT uid, hour, host, addr, port
                 FROM net_dest
                 WHERE last_ts <= ?1
                 ORDER BY last_ts, hour, uid, host, addr, port
                 LIMIT ?2
             )",
            params![ceiling, EVICT_BATCH_ROWS],
        ),
    }
}

fn min_i64(conn: &Connection, sql: &str) -> anyhow::Result<Option<i64>> {
    let value: Option<Option<i64>> = conn.query_row(sql, [], |r| r.get(0)).optional()?;
    Ok(value.flatten())
}
