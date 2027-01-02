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

//! Storage budget, WAL checkpointing, retention and fair tiered eviction.
//!
//! Telemetry is bounded independently of the sandbox recovery state. When the
//! database approaches its byte budget, older bulk probes from the heaviest
//! apps are evicted in small indexed batches before standard and sensitive
//! telemetry, instead of dropping new records.

mod evict;

use std::{collections::HashMap, io::ErrorKind, path::Path, time::Duration};

use rusqlite::{Connection, Transaction, TransactionBehavior, params};

use crate::{
    clock::DAY,
    record::{Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
};

/// Maximum telemetry footprint before eviction reclaims older records.
pub(super) const DB_BYTES: u64 = 256 * 1024 * 1024;
/// Target telemetry footprint after eviction, leaving hysteresis headroom.
pub(super) const DB_LOW_WATERMARK: u64 = 208 * 1024 * 1024;
/// Free space preserved on the filesystem for sandbox recovery and Android.
pub const FREE_RESERVE: u64 = 64 * 1024 * 1024;
/// Budget reserved for sensitive telemetry (`TIER_SENSITIVE`) under pressure.
pub(super) const SENSITIVE_RESERVE_BYTES: u64 = 32 * 1024 * 1024;

/// Extra safety cushion checked by the installer before stopping the old daemon.
pub(super) const INSTALLER_SCRATCH_MARGIN: u64 = 32 * 1024 * 1024;

/// Eviction priority tiers tracked in `usage_bucket.tier`.
pub(super) const TIER_BULK_PROBE: u8 = 0;
pub(super) const TIER_STANDARD: u8 = 1;
pub(super) const TIER_SENSITIVE: u8 = 2;

/// Approximate B-tree charge per `access` row (including secondary index entries).
pub(super) const ACCESS_ROW_CHARGE: i64 = 82;
/// Approximate B-tree overhead per `detail` row (rowid table + autoindex) in
/// addition to `length(data)`.
pub(super) const DETAIL_ROW_OVERHEAD: i64 = 56;

const BATCH_HEADROOM: u64 = 8 * 1024 * 1024;
pub(super) const DEFAULT_BUSY_TIMEOUT: Duration = Duration::from_secs(5);
const CHECKPOINT_BUSY_TIMEOUT: Duration = Duration::from_millis(100);
const INCREMENTAL_VACUUM_PAGES: u32 = 4096;
pub(super) const EVICT_BATCH_ROWS: i64 = 5_000;
const FLUSH_EVICT_STEPS: usize = 4;
const MAINTENANCE_EVICT_STEPS: usize = 32;

/// Map a telemetry category and access mode bitmask to its eviction tier.
pub(super) const fn tier_of(cat: Category, mode: Mode) -> u8 {
    if matches!(cat, Category::Storage) && (mode & NOT_FILE_OPEN) != 0 && (mode & FILE_OPEN) == 0 {
        TIER_BULK_PROBE
    } else if matches!(
        cat,
        Category::Device
            | Category::Command
            | Category::Personal
            | Category::Service
            | Category::Permission
    ) {
        TIER_SENSITIVE
    } else {
        TIER_STANDARD
    }
}

pub(super) const fn tier_of_code(cat_code: u8, mode: Mode) -> u8 {
    match Category::from_code(cat_code) {
        Some(cat) => tier_of(cat, mode),
        None => TIER_STANDARD,
    }
}

/// Incremental change to an `(hour, uid, tier)` row in `usage_bucket`.
#[derive(Clone, Copy, Debug, Default)]
pub(super) struct BucketDelta {
    pub(super) rows: i64,
    pub(super) detail_bytes: i64,
    pub(super) charge_bytes: i64,
}

/// One `access` row selected for deletion, with its precomputed tier and detail charge.
pub(super) struct AccessVictim {
    pub(super) hour: i64,
    pub(super) uid: u32,
    pub(super) path_id: i64,
    pub(super) mode: Mode,
    pub(super) tier: u8,
    pub(super) detail_charge: i64,
}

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

/// Conservative scratch space required before migrating a pre-v16 database
/// through the v16 split and subsequent v18 staging replacement.
pub(super) fn migration_scratch_bytes(conn: &Connection, path: &Path) -> anyhow::Result<u64> {
    let stats = page_stats(conn)?;
    let v18_staging = stats.used_bytes().saturating_mul(5) / 4;
    Ok(stats
        .file_bytes()
        .max(stats.used_bytes())
        .saturating_add(v18_staging)
        .saturating_add(wal_bytes(path))
        .saturating_add(FREE_RESERVE))
}

/// Conservative scratch space required to stage a v18 replacement file beside
/// a v16/v17 telemetry database.
pub(super) fn v18_migration_scratch_bytes(conn: &Connection, path: &Path) -> anyhow::Result<u64> {
    let used = used_bytes(conn)?;
    Ok((used.saturating_mul(5) / 4)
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

/// Apply accumulated deltas to `usage_bucket`, pruning rows that hit zero.
pub(super) fn apply_bucket_deltas(
    tx: &Transaction<'_>,
    deltas: &HashMap<(u32, u8, i64), BucketDelta>,
) -> rusqlite::Result<()> {
    if deltas.is_empty() {
        return Ok(());
    }
    let mut ordered: Vec<_> = deltas.iter().collect();
    ordered.sort_unstable_by_key(|&(&(uid, tier, hour), _)| (hour, uid, tier));
    let mut upsert = tx.prepare_cached(
        "INSERT INTO usage_bucket (uid, tier, hour, row_count, detail_bytes, charge_bytes)
         VALUES (?1, ?2, ?3, max(0, ?4), max(0, ?5), max(0, ?6))
         ON CONFLICT (hour, uid, tier) DO UPDATE SET
             row_count = max(0, row_count + ?4),
             detail_bytes = max(0, detail_bytes + ?5),
             charge_bytes = max(0, charge_bytes + ?6)",
    )?;
    let mut prune = tx.prepare_cached(
        "DELETE FROM usage_bucket
         WHERE uid = ?1 AND tier = ?2 AND hour = ?3
           AND row_count <= 0 AND detail_bytes <= 0",
    )?;
    for (&(uid, tier, hour), delta) in ordered {
        if delta.rows == 0 && delta.detail_bytes == 0 && delta.charge_bytes == 0 {
            continue;
        }
        upsert.execute(params![
            uid,
            i64::from(tier),
            hour,
            delta.rows,
            delta.detail_bytes,
            delta.charge_bytes
        ])?;
        if delta.rows < 0 || delta.detail_bytes < 0 || delta.charge_bytes < 0 {
            prune.execute(params![uid, i64::from(tier), hour])?;
        }
    }
    Ok(())
}

/// Drop candidate paths that no `access` row references any more, probing the
/// `access_path` covering index in O(batch) instead of scanning `access`.
pub(super) fn delete_unused_paths_for(
    tx: &Transaction<'_>,
    path_ids: &[i64],
) -> rusqlite::Result<()> {
    if path_ids.is_empty() {
        return Ok(());
    }
    let mut unique = path_ids.to_vec();
    unique.sort_unstable();
    unique.dedup();
    let mut stmt = tx.prepare_cached(
        "DELETE FROM path
         WHERE id = ?1
           AND NOT EXISTS (SELECT 1 FROM access WHERE path_id = ?1 LIMIT 1)",
    )?;
    for id in unique {
        stmt.execute(params![id])?;
    }
    Ok(())
}

/// Delete a selected batch of `access` rows (and any associated `detail` rows
/// explicitly so cleanup never depends solely on `PRAGMA foreign_keys = ON`),
/// update `usage_bucket`, and prune newly orphaned paths.
pub(super) fn delete_access_rows(
    tx: &Transaction<'_>,
    victims: &[AccessVictim],
) -> rusqlite::Result<usize> {
    if victims.is_empty() {
        return Ok(0);
    }
    let mut del_detail = tx.prepare_cached(
        "DELETE FROM detail
         WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
    )?;
    let mut del_access = tx.prepare_cached(
        "DELETE FROM access
         WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
    )?;
    let mut deltas: HashMap<(u32, u8, i64), BucketDelta> = HashMap::new();
    let mut path_ids = Vec::with_capacity(victims.len());
    let mut removed = 0usize;
    for v in victims {
        if v.detail_charge > 0 {
            del_detail.execute(params![v.hour, v.uid, v.path_id, v.mode])?;
        }
        let changed = del_access.execute(params![v.hour, v.uid, v.path_id, v.mode])?;
        if changed > 0 {
            removed += changed;
            path_ids.push(v.path_id);
            let entry = deltas.entry((v.uid, v.tier, v.hour)).or_default();
            entry.rows -= 1;
            entry.detail_bytes -= v.detail_charge;
            entry.charge_bytes -= ACCESS_ROW_CHARGE + v.detail_charge;
        }
    }
    if removed > 0 {
        apply_bucket_deltas(tx, &deltas)?;
        delete_unused_paths_for(tx, &path_ids)?;
    }
    Ok(removed)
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
        tx.execute(
            "DELETE FROM package
             WHERE id NOT IN (SELECT DISTINCT pkg_id FROM access)",
            [],
        )?;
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
             WHERE last_ts < ?1
             ORDER BY last_ts, hour, uid, host, addr, port
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    let probes_removed = tx.execute(
        "DELETE FROM clipboard_probe
         WHERE (hour, uid, kind) IN (
             SELECT hour, uid, kind
             FROM clipboard_probe
             WHERE last_ts < ?1
             ORDER BY hour, uid, kind
             LIMIT ?2
         )",
        params![cutoff, EVICT_BATCH_ROWS],
    )?;
    let victims = select_expired_access(&tx, cutoff)?;
    let access_removed = delete_access_rows(&tx, &victims)?;
    tx.commit()?;
    let total = sessions_removed + screen_removed + net_removed + probes_removed + access_removed;
    Ok((total, access_removed))
}

fn select_expired_access(tx: &Transaction<'_>, cutoff: i64) -> rusqlite::Result<Vec<AccessVictim>> {
    let mut stmt = tx.prepare_cached(
        "SELECT a.hour, a.uid, a.path_id, a.mode, a.cat,
                CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?1 END
         FROM access a
         LEFT JOIN detail d
           ON d.hour = a.hour AND d.uid = a.uid
          AND d.path_id = a.path_id AND d.mode = a.mode
         WHERE a.last_ts < ?2
         ORDER BY a.last_ts, a.hour, a.uid, a.path_id, a.mode
         LIMIT ?3",
    )?;
    let rows = stmt.query_map(
        params![DETAIL_ROW_OVERHEAD, cutoff, EVICT_BATCH_ROWS],
        |r| {
            let mode: Mode = r.get(3)?;
            let cat: u8 = r.get(4)?;
            Ok(AccessVictim {
                hour: r.get(0)?,
                uid: r.get(1)?,
                path_id: r.get(2)?,
                mode,
                tier: tier_of_code(cat, mode),
                detail_charge: r.get(5)?,
            })
        },
    )?;
    rows.collect()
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
            let outcome = evict_bounded(
                conn,
                path,
                target,
                now,
                budget.budget_bytes,
                FLUSH_EVICT_STEPS,
            )?;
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
    let outcome = evict_bounded(
        conn,
        path,
        target,
        now,
        budget.budget_bytes,
        FLUSH_EVICT_STEPS,
    )?;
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
    let outcome = evict_bounded(
        conn,
        path,
        target,
        now,
        budget.budget_bytes,
        MAINTENANCE_EVICT_STEPS,
    )?;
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

/// Evict telemetry in small row-limited transactions until active pages fall
/// to or below `target_bytes`, or `max_steps` is reached.
fn evict_bounded(
    conn: &Connection,
    path: &Path,
    target_bytes: u64,
    now: i64,
    budget_bytes: u64,
    max_steps: usize,
) -> anyhow::Result<EvictOutcome> {
    let mut total = 0;
    let mut blocked = false;
    for _ in 0..max_steps {
        if used_bytes(conn)? <= target_bytes {
            break;
        }
        if !has_free_space(path, FREE_RESERVE)? {
            blocked = true;
            break;
        }
        let (deleted, _) = evict::evict_one_batch_with_budget(conn, now, budget_bytes)?;
        if deleted == 0 {
            break;
        }
        total += deleted;
        // Stop immediately if a concurrent reader pins the WAL mid-eviction.
        if checkpoint_truncate(conn).is_blocked() {
            blocked = true;
            break;
        }
    }
    Ok(EvictOutcome {
        evicted: total,
        blocked,
    })
}

/// Evict one bounded batch using the default database budget.
#[cfg(test)]
pub(super) fn evict_one_batch(conn: &Connection, now: i64) -> anyhow::Result<(usize, bool)> {
    evict::evict_one_batch_with_budget(conn, now, DB_BYTES)
}

/// Evict one bounded batch with an explicit budget (for sensitive-reserve tests).
#[cfg(test)]
pub(super) fn evict_one_batch_with_budget(
    conn: &Connection,
    now: i64,
    budget_bytes: u64,
) -> anyhow::Result<(usize, bool)> {
    evict::evict_one_batch_with_budget(conn, now, budget_bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        clock::HOUR,
        record::{MODE_CALL, MODE_PROBE, MODE_READ},
        store::{Counters, Reader, Writer},
    };

    fn assert_usage_buckets_consistent(conn: &Connection) {
        // Reports find the records of an app through its buckets.
        let rows_by_hour = |sql: &str| -> Vec<(i64, u32, i64)> {
            conn.prepare(sql)
                .unwrap()
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
                .unwrap()
                .collect::<rusqlite::Result<_>>()
                .unwrap()
        };
        assert_eq!(
            rows_by_hour("SELECT hour, uid, sum(row_count) FROM usage_bucket GROUP BY hour, uid"),
            rows_by_hour("SELECT hour, uid, count(*) FROM access GROUP BY hour, uid")
        );
        let (acc_rows, det_bytes): (i64, i64) = conn
            .query_row(
                "SELECT (SELECT count(*) FROM access),
                        (SELECT coalesce(sum(length(data) + ?1), 0) FROM detail)",
                [DETAIL_ROW_OVERHEAD],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        let (b_rows, b_det, b_charge): (i64, i64, i64) = conn
            .query_row(
                "SELECT coalesce(sum(row_count), 0),
                        coalesce(sum(detail_bytes), 0),
                        coalesce(sum(charge_bytes), 0)
                 FROM usage_bucket",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!(
            (b_rows, b_det, b_charge),
            (
                acc_rows,
                det_bytes,
                acc_rows * ACCESS_ROW_CHARGE + det_bytes
            )
        );
    }

    fn seed_fair_eviction_fixture(w: &mut Writer, h1: i64, now: i64) {
        // Noisy UID 10100 spams 20 bulk-probe paths across 2 timestamps (creating detail blobs).
        for i in 0..20 {
            let p = format!("/storage/emulated/0/Android/data/probe_{i:02}");
            for ts in [h1 + 10, h1 + 20] {
                w.record(
                    10100,
                    "com.noisy",
                    Category::Storage,
                    p.clone(),
                    MODE_PROBE,
                    false,
                    ts,
                    0,
                );
            }
        }
        // Quiet UID 10200 has 2 bulk-probe rows, 2 standard storage reads, and 2 sensitive permission rows.
        for i in 0..2 {
            let p = format!("/storage/emulated/0/DCIM/quiet_probe_{i}");
            w.record(
                10200,
                "com.quiet",
                Category::Storage,
                p,
                MODE_PROBE,
                false,
                h1 + 10,
                0,
            );
            let r = format!("/storage/emulated/0/DCIM/photo_{i}.jpg");
            w.record(
                10200,
                "com.quiet",
                Category::Storage,
                r,
                MODE_READ,
                true,
                h1 + 10,
                0,
            );
            let s = format!("appop:android:camera_{i}");
            w.record(
                10200,
                "com.quiet",
                Category::Permission,
                s,
                MODE_CALL,
                true,
                h1 + 10,
                0,
            );
        }
        w.flush(&Counters::default(), now).unwrap();
    }

    #[test]
    fn fair_eviction_drains_heaviest_bulk_probe_uid_and_protects_sensitive_reserve() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let now = 5 * HOUR;
        seed_fair_eviction_fixture(&mut w, HOUR, now);
        assert_usage_buckets_consistent(&w.conn);
        let count_uid = |uid: u32| -> i64 {
            w.conn
                .query_row("SELECT count(*) FROM access WHERE uid = ?1", [uid], |r| {
                    r.get(0)
                })
                .unwrap()
        };

        // Step 1: Strips noisy UID 10100's old bulk-probe detail blobs first (20 blobs).
        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (20, false));
        assert_usage_buckets_consistent(&w.conn);
        assert_eq!(count_uid(10200), 6);

        // Step 2: Evicts heaviest bulk-probe UID (10100) access rows before quiet UID 10200.
        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (20, true));
        assert_usage_buckets_consistent(&w.conn);
        assert_eq!((count_uid(10100), count_uid(10200)), (0, 6));

        // Step 3: Evicts remaining quiet bulk-probe rows (2), still protecting standard & sensitive.
        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (2, true));
        assert_usage_buckets_consistent(&w.conn);

        // Step 4: Evicts standard rows (2) while sensitive rows (2) stay protected under reserve.
        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (2, true));
        assert_usage_buckets_consistent(&w.conn);
        let sensitive_left: i64 = w
            .conn
            .query_row(
                "SELECT count(*) FROM access WHERE cat = ?1",
                [i64::from(Category::Permission.code())],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(sensitive_left, 2);
    }

    #[test]
    fn sensitive_excess_over_reserve_trims_heaviest_sensitive_uid_before_standard() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let h1 = HOUR;
        let now = 5 * HOUR;
        // UID 10100 logs 20 sensitive commands; UID 10200 logs 2 standard reads + 1 sensitive command.
        for i in 0..20 {
            w.record(
                10100,
                "com.spam",
                Category::Command,
                format!("exec:cmd_{i:02}"),
                MODE_CALL,
                true,
                h1 + 10,
                0,
            );
        }
        for i in 0..2 {
            w.record(
                10200,
                "com.quiet",
                Category::Storage,
                format!("/storage/emulated/0/DCIM/std_{i}.jpg"),
                MODE_READ,
                true,
                h1 + 10,
                0,
            );
        }
        w.record(
            10200,
            "com.quiet",
            Category::Permission,
            "appop:android:camera".into(),
            MODE_CALL,
            true,
            h1 + 10,
            0,
        );
        w.flush(&Counters::default(), now).unwrap();

        // Tiny budget (8 KiB -> reserve = 1 KiB < 21 * 104 B = 2184 B sensitive charge).
        // Eviction must trim the heaviest sensitive UID (10100) before touching UID 10200's standard reads.
        assert_eq!(
            evict_one_batch_with_budget(&w.conn, now, 8 * 1024).unwrap(),
            (20, true)
        );
        assert_usage_buckets_consistent(&w.conn);
        let kept_10200: i64 = w
            .conn
            .query_row("SELECT count(*) FROM access WHERE uid = 10200", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(kept_10200, 3);
    }

    /// One record of each tier, each with two seconds and so a detail blob.
    fn record_each_tier(w: &mut Writer, hour: i64, name: &str) {
        let probe = format!("/storage/emulated/0/DCIM/probe_{name}");
        let read = format!("/storage/emulated/0/DCIM/read_{name}");
        let op = format!("appop:{name}");
        for (cat, path, mode) in [
            (Category::Storage, probe, MODE_PROBE),
            (Category::Storage, read, MODE_READ),
            (Category::Permission, op, MODE_CALL),
        ] {
            for ts in [hour * HOUR + 10, hour * HOUR + 20] {
                w.record(10100, "com.a", cat, path.clone(), mode, true, ts, 0);
            }
        }
    }

    /// The rows and detail blobs left of each tier.
    fn left_by_tier(conn: &Connection) -> [(i64, i64); 3] {
        let mut left = [(0, 0); 3];
        let mut stmt = conn
            .prepare(
                "SELECT a.cat, a.mode, count(*), count(d.data) FROM access a
                 LEFT JOIN detail d USING (hour, uid, path_id, mode)
                 GROUP BY a.cat, a.mode",
            )
            .unwrap();
        let mut rows = stmt.query([]).unwrap();
        while let Some(row) = rows.next().unwrap() {
            let tier = tier_of_code(row.get(0).unwrap(), row.get(1).unwrap());
            let tier = &mut left[usize::from(tier)];
            tier.0 += row.get::<_, i64>(2).unwrap();
            tier.1 += row.get::<_, i64>(3).unwrap();
        }
        left
    }

    #[test]
    fn bulk_probes_go_before_any_exact_time_and_sensitive_times_go_last() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let now = 5 * HOUR;
        record_each_tier(&mut w, 1, "a");
        w.flush(&Counters::default(), now).unwrap();
        for left in [
            [(1, 0), (1, 1), (1, 1)],
            [(0, 0), (1, 1), (1, 1)],
            [(0, 0), (1, 0), (1, 1)],
            [(0, 0), (0, 0), (1, 1)],
            [(0, 0), (0, 0), (1, 0)],
            [(0, 0), (0, 0), (0, 0)],
        ] {
            assert_eq!(evict_one_batch(&w.conn, now).unwrap().0, 1);
            assert_eq!(left_by_tier(&w.conn), left);
            assert_usage_buckets_consistent(&w.conn);
        }
        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (0, false));
    }

    #[test]
    fn sensitive_excess_gives_up_its_times_before_its_records() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        for i in 0..7 {
            for ts in [HOUR + 10, HOUR + 20] {
                let op = format!("appop:{i}");
                w.record(
                    10100,
                    "com.a",
                    Category::Permission,
                    op,
                    MODE_CALL,
                    true,
                    ts,
                    0,
                );
            }
        }
        w.flush(&Counters::default(), 5 * HOUR).unwrap();
        // A reserve of 1 KiB holds the seven rows, but not their history.
        let evicted = evict_one_batch_with_budget(&w.conn, 5 * HOUR, 8 * 1024).unwrap();
        assert_eq!(evicted, (7, false));
        assert_eq!(left_by_tier(&w.conn), [(0, 0), (0, 0), (7, 0)]);
        assert_usage_buckets_consistent(&w.conn);
    }

    #[test]
    fn repeated_sweeps_push_out_older_sweeps_and_no_exact_times() {
        let dir = std::env::temp_dir().join(format!("bbd-sweeps-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let mut w = Writer::open(&dir.join("bb.db")).unwrap();
        w.set_budget(2 * 1024 * 1024, 1536 * 1024);
        for hour in 1..=20 {
            record_each_tier(&mut w, hour, "a");
            for i in 0..2000 {
                let path = format!("/storage/emulated/0/Android/data/{hour}/{i}");
                let ts = hour * HOUR + 30;
                w.record(
                    10200,
                    "com.sweep",
                    Category::Storage,
                    path,
                    MODE_PROBE,
                    true,
                    ts,
                    0,
                );
            }
            assert!(!w.flush(&Counters::default(), hour * HOUR + 60).unwrap());
        }
        let [bulk, standard, sensitive] = left_by_tier(&w.conn);
        assert!((2000..30_000).contains(&bulk.0), "{bulk:?}");
        assert_eq!((standard, sensitive), ((20, 20), (20, 20)));
        assert_usage_buckets_consistent(&w.conn);
        drop(w);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn orphan_cleanup_net_dest_and_history_use_v18_indexes() {
        let dir = std::env::temp_dir().join(format!("bbd-v18-plans-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        let r = Reader::open(&db).unwrap();
        let explain = |conn: &Connection, sql: &str| -> String {
            conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
                .unwrap()
                .query_map([], |row| row.get::<_, String>(3))
                .unwrap()
                .collect::<rusqlite::Result<Vec<_>>>()
                .unwrap()
                .join("\n")
        };

        let orphan_plan = explain(
            &w.conn,
            "DELETE FROM path WHERE id = 1 AND NOT EXISTS (SELECT 1 FROM access WHERE path_id = 1 LIMIT 1)",
        );
        assert!(
            orphan_plan.contains("COVERING INDEX access_path"),
            "{orphan_plan}"
        );
        assert!(!orphan_plan.contains("SCAN access"), "{orphan_plan}");

        let net_plan = explain(
            &w.conn,
            "SELECT uid, hour, host, addr, port FROM net_dest WHERE last_ts < 100 ORDER BY last_ts, hour, uid, host, addr, port LIMIT 5000",
        );
        assert!(net_plan.contains("INDEX net_dest_last"), "{net_plan}");

        let history_plan = explain(
            r.connection(),
            "SELECT a.hour, a.mode, a.ok, a.fail, a.first_ts, a.implicit, d.data
             FROM access a
             LEFT JOIN detail d
               ON d.hour = a.hour AND d.uid = a.uid AND d.path_id = a.path_id AND d.mode = a.mode
             WHERE a.path_id = 1 AND a.uid = 10100 AND a.hour >= 0
             ORDER BY a.hour DESC, a.mode DESC",
        );
        assert!(history_plan.contains("INDEX access_path"), "{history_plan}");
        assert!(!history_plan.contains("TEMP B-TREE"), "{history_plan}");

        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn stale_standard_bucket_falls_back_to_old_aux_before_recent_detail() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let now = 5 * HOUR + 100;
        // Recent multi-second detail in current hour (5) must NOT be stripped
        // when an older net_dest row exists in hour 2.
        for ts in [5 * HOUR + 10, 5 * HOUR + 20] {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                "/recent".into(),
                MODE_READ,
                true,
                ts,
                0,
            );
        }
        w.flush(&Counters::default(), now).unwrap();
        // Plant a stale standard usage_bucket at hour 1 (no actual access rows)
        // and an old net_dest row at hour 2.
        w.conn
            .execute_batch(&format!(
                "INSERT INTO usage_bucket VALUES (1, 10100, {TIER_STANDARD}, 5, 0, 520);
                 INSERT INTO net_dest VALUES (10100, 2, 'old.test', '203.0.113.9', 443, 1, 0, 0, 0, 0, {}, {});",
                2 * HOUR + 10,
                2 * HOUR + 10
            ))
            .unwrap();

        assert_eq!(evict_one_batch(&w.conn, now).unwrap(), (1, false));
        let net_left: i64 = w
            .conn
            .query_row("SELECT count(*) FROM net_dest", [], |r| r.get(0))
            .unwrap();
        let detail_left: i64 = w
            .conn
            .query_row("SELECT count(*) FROM detail", [], |r| r.get(0))
            .unwrap();
        assert_eq!((net_left, detail_left), (0, 1));
        // The bucket without rows went on the way.
        assert_usage_buckets_consistent(&w.conn);
    }
}
