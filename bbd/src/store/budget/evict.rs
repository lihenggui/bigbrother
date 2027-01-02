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

//! Fair, tiered telemetry eviction under byte-budget pressure.
//!
//! Bulk probes go entirely before any other record loses the exact times of
//! its accesses, and sensitive records lose theirs last. Order of reclamation
//! for records older than the last hour, the heaviest UID of a tier first:
//! 1. `TIER_BULK_PROBE`: packed `detail` blobs, then hourly `access` rows.
//! 2. `TIER_STANDARD` `detail` blobs.
//! 3. While `TIER_SENSITIVE` exceeds its reserve, trim the `detail` blobs and
//!    then the rows of the heaviest sensitive UID; otherwise evict
//!    `TIER_STANDARD` rows and auxiliary tables (`sensor_session`,
//!    `screen_session`, `net_dest`) in timestamp order.
//! 4. `TIER_SENSITIVE` `detail` blobs.
//! 5. Last-resort fallback: strip remaining `< 1h` `detail` blobs, then strict
//!    timestamp FIFO across any remaining telemetry so recording never stalls.

use std::collections::HashMap;

use rusqlite::{Connection, OptionalExtension as _, Transaction, TransactionBehavior, params};

use crate::{clock::HOUR, record::Mode};

use super::{
    AccessVictim, BucketDelta, DETAIL_ROW_OVERHEAD, EVICT_BATCH_ROWS, SENSITIVE_RESERVE_BYTES,
    TIER_BULK_PROBE, TIER_SENSITIVE, TIER_STANDARD, apply_bucket_deltas, delete_access_rows,
    tier_of_code,
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum TelemetryTable {
    Access,
    Sensor,
    Screen,
    Net,
}

/// Evict one bounded batch (`EVICT_BATCH_ROWS`) according to the tiered fairness
/// policy. Returns `(rows_deleted, deleted_from_access)`.
pub(super) fn evict_one_batch_with_budget(
    conn: &Connection,
    now: i64,
    budget_bytes: u64,
) -> anyhow::Result<(usize, bool)> {
    let recent_floor = now.saturating_sub(HOUR);
    let recent_hour = recent_floor.div_euclid(HOUR);
    if let Some(removed) = evict_clipboard_probe_batch(conn, recent_hour)? {
        return Ok((removed, false));
    }
    if let Some(removed) = evict_detail_batch(conn, TIER_BULK_PROBE, recent_hour)? {
        return Ok((removed, false));
    }
    if let Some(removed) = evict_tier_access_batch(conn, TIER_BULK_PROBE, recent_hour)? {
        return Ok((removed, true));
    }
    if let Some(removed) = evict_detail_batch(conn, TIER_STANDARD, recent_hour)? {
        return Ok((removed, false));
    }
    let sensitive_reserve = (budget_bytes / 8).min(SENSITIVE_RESERVE_BYTES) as i64;
    if sensitive_charge(conn)? > sensitive_reserve {
        // The history of a record is worth less than the record.
        if let Some(removed) = evict_detail_batch(conn, TIER_SENSITIVE, recent_hour)? {
            return Ok((removed, false));
        }
        if let Some(removed) = evict_tier_access_batch(conn, TIER_SENSITIVE, recent_hour)? {
            return Ok((removed, true));
        }
    }
    if let Some(outcome) = evict_standard_or_aux(conn, recent_hour, recent_floor)? {
        return Ok(outcome);
    }
    if let Some(removed) = evict_detail_batch(conn, TIER_SENSITIVE, recent_hour)? {
        return Ok((removed, false));
    }
    for tier in [TIER_BULK_PROBE, TIER_STANDARD, TIER_SENSITIVE] {
        if let Some(removed) = evict_detail_batch(conn, tier, i64::MAX)? {
            return Ok((removed, false));
        }
    }
    if let Some(removed) = evict_clipboard_probe_batch(conn, i64::MAX)? {
        return Ok((removed, false));
    }
    evict_fifo_fallback(conn)
}

/// Evict clipboard metadata probes before any ordinary record loses data.
fn evict_clipboard_probe_batch(
    conn: &Connection,
    before_hour: i64,
) -> anyhow::Result<Option<usize>> {
    let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
    let removed = tx.execute(
        "DELETE FROM clipboard_probe
         WHERE (hour, uid, kind) IN (
             SELECT hour, uid, kind
             FROM clipboard_probe
             WHERE hour < ?1
             ORDER BY hour, uid, kind
             LIMIT ?2
         )",
        params![before_hour, EVICT_BATCH_ROWS],
    )?;
    tx.commit()?;
    Ok((removed > 0).then_some(removed))
}

/// Strip one batch of a tier's `detail` blobs from hours before `before_hour`.
fn evict_detail_batch(
    conn: &Connection,
    tier: u8,
    before_hour: i64,
) -> anyhow::Result<Option<usize>> {
    loop {
        let Some(uid) = heaviest_detail_uid(conn, tier, before_hour)? else {
            return Ok(None);
        };
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        let removed = delete_detail_for_uid(&tx, uid, tier, before_hour)?;
        tx.commit()?;
        if removed > 0 {
            return Ok(Some(removed));
        }
    }
}

fn heaviest_detail_uid(
    conn: &Connection,
    tier: u8,
    before_hour: i64,
) -> anyhow::Result<Option<u32>> {
    Ok(conn
        .query_row(
            "SELECT uid
             FROM usage_bucket
             WHERE tier = ?1 AND hour < ?2 AND detail_bytes > 0
             GROUP BY uid
             ORDER BY sum(detail_bytes) DESC, min(hour) ASC, uid ASC
             LIMIT 1",
            params![i64::from(tier), before_hour],
            |r| r.get(0),
        )
        .optional()?)
}

fn delete_detail_for_uid(
    tx: &Transaction<'_>,
    uid: u32,
    tier: u8,
    before_hour: i64,
) -> rusqlite::Result<usize> {
    let hours = detail_hours_for_uid(tx, uid, tier, before_hour)?;
    let mut del_detail = tx.prepare_cached(
        "DELETE FROM detail
         WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
    )?;
    let mut scan_hour = tx.prepare_cached(
        "SELECT d.path_id, d.mode, length(d.data), a.cat
         FROM detail d
         JOIN access a
           ON a.hour = d.hour AND a.uid = d.uid
          AND a.path_id = d.path_id AND a.mode = d.mode
         WHERE d.hour = ?1 AND d.uid = ?2",
    )?;
    let mut deltas: HashMap<(u32, u8, i64), BucketDelta> = HashMap::new();
    let mut removed = 0usize;
    for hour in hours {
        let remaining = (EVICT_BATCH_ROWS as usize).saturating_sub(removed);
        if remaining == 0 {
            break;
        }
        let mut victims: Vec<(i64, Mode, i64)> = Vec::new();
        let mut rows = scan_hour.query(params![hour, uid])?;
        while let Some(row) = rows.next()? {
            let path_id: i64 = row.get(0)?;
            let mode: Mode = row.get(1)?;
            let len: i64 = row.get(2)?;
            let cat: u8 = row.get(3)?;
            if tier_of_code(cat, mode) == tier {
                victims.push((path_id, mode, len + DETAIL_ROW_OVERHEAD));
                if victims.len() >= remaining {
                    break;
                }
            }
        }
        drop(rows);
        if victims.is_empty() {
            // Reconcile stale detail_bytes so an out-of-band delete cannot spin.
            reconcile_empty_detail_bucket(tx, uid, tier, hour)?;
            continue;
        }
        let mut hour_bytes = 0i64;
        for (path_id, mode, charge) in victims {
            let changed = del_detail.execute(params![hour, uid, path_id, mode])?;
            if changed > 0 {
                removed += changed;
                hour_bytes += charge;
            }
        }
        let entry = deltas.entry((uid, tier, hour)).or_default();
        entry.detail_bytes -= hour_bytes;
        entry.charge_bytes -= hour_bytes;
    }
    apply_bucket_deltas(tx, &deltas)?;
    Ok(removed)
}

fn detail_hours_for_uid(
    tx: &Transaction<'_>,
    uid: u32,
    tier: u8,
    before_hour: i64,
) -> rusqlite::Result<Vec<i64>> {
    let mut stmt = tx.prepare_cached(
        "SELECT hour
         FROM usage_bucket INDEXED BY usage_bucket_uid_hour
         WHERE uid = ?1 AND tier = ?2 AND hour < ?3 AND detail_bytes > 0
         ORDER BY hour ASC",
    )?;
    let rows = stmt.query_map(params![uid, i64::from(tier), before_hour], |r| r.get(0))?;
    rows.collect()
}

fn reconcile_empty_detail_bucket(
    tx: &Transaction<'_>,
    uid: u32,
    tier: u8,
    hour: i64,
) -> rusqlite::Result<()> {
    tx.execute(
        "UPDATE usage_bucket
         SET charge_bytes = max(0, charge_bytes - detail_bytes),
             detail_bytes = 0
         WHERE uid = ?1 AND tier = ?2 AND hour = ?3",
        params![uid, i64::from(tier), hour],
    )?;
    tx.execute(
        "DELETE FROM usage_bucket
         WHERE uid = ?1 AND tier = ?2 AND hour = ?3
           AND row_count <= 0 AND detail_bytes <= 0",
        params![uid, i64::from(tier), hour],
    )?;
    Ok(())
}

fn evict_tier_access_batch(
    conn: &Connection,
    tier: u8,
    before_hour: i64,
) -> anyhow::Result<Option<usize>> {
    loop {
        let Some(uid) = heaviest_tier_uid(conn, tier, before_hour)? else {
            return Ok(None);
        };
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        let removed = delete_access_for_uid_tier(&tx, uid, tier, before_hour)?;
        tx.commit()?;
        if removed > 0 {
            return Ok(Some(removed));
        }
    }
}

fn heaviest_tier_uid(conn: &Connection, tier: u8, before_hour: i64) -> anyhow::Result<Option<u32>> {
    Ok(conn
        .query_row(
            "SELECT uid
             FROM usage_bucket
             WHERE tier = ?1 AND hour < ?2 AND row_count > 0
             GROUP BY uid
             ORDER BY sum(charge_bytes) DESC, min(hour) ASC, uid ASC
             LIMIT 1",
            params![i64::from(tier), before_hour],
            |r| r.get(0),
        )
        .optional()?)
}

fn delete_access_for_uid_tier(
    tx: &Transaction<'_>,
    uid: u32,
    tier: u8,
    before_hour: i64,
) -> rusqlite::Result<usize> {
    let mut hour_stmt = tx.prepare_cached(
        "SELECT hour
         FROM usage_bucket INDEXED BY usage_bucket_uid_hour
         WHERE uid = ?1 AND tier = ?2 AND hour < ?3 AND row_count > 0
         ORDER BY hour ASC",
    )?;
    let hours: Vec<i64> = hour_stmt
        .query_map(params![uid, i64::from(tier), before_hour], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    let mut scan_hour = tx.prepare_cached(
        "SELECT a.path_id, a.mode, a.cat,
                CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?1 END
         FROM access a
         LEFT JOIN detail d
           ON d.hour = a.hour AND d.uid = a.uid
          AND d.path_id = a.path_id AND d.mode = a.mode
         WHERE a.hour = ?2 AND a.uid = ?3",
    )?;
    let mut victims: Vec<AccessVictim> = Vec::new();
    for hour in hours {
        let remaining = (EVICT_BATCH_ROWS as usize).saturating_sub(victims.len());
        if remaining == 0 {
            break;
        }
        let start_len = victims.len();
        let mut rows = scan_hour.query(params![DETAIL_ROW_OVERHEAD, hour, uid])?;
        while let Some(row) = rows.next()? {
            let path_id: i64 = row.get(0)?;
            let mode: Mode = row.get(1)?;
            let cat: u8 = row.get(2)?;
            let detail_charge: i64 = row.get(3)?;
            if tier_of_code(cat, mode) == tier {
                victims.push(AccessVictim {
                    hour,
                    uid,
                    path_id,
                    mode,
                    tier,
                    detail_charge,
                });
                if victims.len() - start_len >= remaining {
                    break;
                }
            }
        }
        drop(rows);
        if victims.len() == start_len {
            tx.execute(
                "DELETE FROM usage_bucket WHERE uid = ?1 AND tier = ?2 AND hour = ?3",
                params![uid, i64::from(tier), hour],
            )?;
        }
    }
    delete_access_rows(tx, &victims)
}

fn sensitive_charge(conn: &Connection) -> anyhow::Result<i64> {
    Ok(conn.query_row(
        "SELECT coalesce(sum(charge_bytes), 0) FROM usage_bucket WHERE tier = ?1",
        params![i64::from(TIER_SENSITIVE)],
        |r| r.get(0),
    )?)
}

fn evict_standard_or_aux(
    conn: &Connection,
    before_hour: i64,
    before_ts: i64,
) -> anyhow::Result<Option<(usize, bool)>> {
    let std_hour: Option<i64> = conn
        .query_row(
            "SELECT min(hour) FROM usage_bucket WHERE tier = ?1 AND hour < ?2 AND row_count > 0",
            params![i64::from(TIER_STANDARD), before_hour],
            |r| r.get(0),
        )
        .optional()?
        .flatten();
    let oldest_std = std_hour.map(|h| h.saturating_mul(HOUR));
    let aux = oldest_aux_table(conn, before_ts)?;
    match (oldest_std, aux) {
        (Some(std_ts), Some((table, aux_ts, aux_ceiling))) => {
            if aux_ts <= std_ts {
                let ceiling = aux_ceiling.min(std_ts);
                let removed = delete_aux_batch_tx(conn, table, ceiling)?;
                return Ok((removed > 0).then_some((removed, false)));
            }
            if let Some(removed) = evict_tier_access_batch(conn, TIER_STANDARD, before_hour)? {
                return Ok(Some((removed, true)));
            }
            // Stale standard bucket was reconciled empty; evict aux with its unclamped ceiling.
            let removed = delete_aux_batch_tx(conn, table, aux_ceiling)?;
            Ok((removed > 0).then_some((removed, false)))
        }
        (Some(_), None) => {
            Ok(evict_tier_access_batch(conn, TIER_STANDARD, before_hour)?.map(|n| (n, true)))
        }
        (None, Some((table, _, aux_ceiling))) => {
            let removed = delete_aux_batch_tx(conn, table, aux_ceiling)?;
            Ok((removed > 0).then_some((removed, false)))
        }
        (None, None) => Ok(None),
    }
}

fn oldest_aux_table(
    conn: &Connection,
    before_ts: i64,
) -> anyhow::Result<Option<(TelemetryTable, i64, i64)>> {
    let entries: Vec<_> = aux_table_mins(conn)?
        .into_iter()
        .filter(|(ts, _, _)| *ts < before_ts)
        .collect();
    let Some(&(min_ts, _, chosen)) = entries.iter().min_by_key(|(ts, prio, _)| (*ts, *prio)) else {
        return Ok(None);
    };
    let ceiling = entries
        .iter()
        .filter(|(_, _, t)| *t != chosen)
        .map(|(ts, _, _)| *ts)
        .chain(std::iter::once(before_ts.saturating_sub(1)))
        .min()
        .unwrap_or(i64::MAX);
    Ok(Some((chosen, min_ts, ceiling)))
}

fn aux_table_mins(conn: &Connection) -> anyhow::Result<Vec<(i64, u8, TelemetryTable)>> {
    let oldest_session = min_i64(
        conn,
        "SELECT min(end_ts) FROM sensor_session WHERE end_ts IS NOT NULL",
    )?;
    let oldest_screen = min_i64(
        conn,
        "SELECT min(end_ts) FROM screen_session WHERE end_ts IS NOT NULL",
    )?;
    let oldest_net = min_i64(conn, "SELECT min(last_ts) FROM net_dest")?;
    Ok([
        oldest_session.map(|ts| (ts, 1u8, TelemetryTable::Sensor)),
        oldest_screen.map(|ts| (ts, 2u8, TelemetryTable::Screen)),
        oldest_net.map(|ts| (ts, 3u8, TelemetryTable::Net)),
    ]
    .into_iter()
    .flatten()
    .collect())
}

fn evict_fifo_fallback(conn: &Connection) -> anyhow::Result<(usize, bool)> {
    let oldest_access = min_i64(conn, "SELECT min(last_ts) FROM access")?;
    let mut entries = aux_table_mins(conn)?;
    if let Some(ts) = oldest_access {
        entries.push((ts, 0, TelemetryTable::Access));
    }
    let Some(&(_, _, chosen)) = entries.iter().min_by_key(|(ts, prio, _)| (*ts, *prio)) else {
        return Ok((0, false));
    };
    let ceiling = entries
        .iter()
        .filter(|(_, _, t)| *t != chosen)
        .map(|(ts, _, _)| *ts)
        .min()
        .unwrap_or(i64::MAX);
    if chosen == TelemetryTable::Access {
        let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
        let victims = select_fifo_access_victims(&tx, ceiling)?;
        let removed = delete_access_rows(&tx, &victims)?;
        tx.commit()?;
        return Ok((removed, true));
    }
    let removed = delete_aux_batch_tx(conn, chosen, ceiling)?;
    Ok((removed, false))
}

fn select_fifo_access_victims(
    tx: &Transaction<'_>,
    ceiling: i64,
) -> rusqlite::Result<Vec<AccessVictim>> {
    let mut stmt = tx.prepare_cached(
        "SELECT a.hour, a.uid, a.path_id, a.mode, a.cat,
                CASE WHEN d.data IS NULL THEN 0 ELSE length(d.data) + ?1 END
         FROM access a
         LEFT JOIN detail d
           ON d.hour = a.hour AND d.uid = a.uid
          AND d.path_id = a.path_id AND d.mode = a.mode
         WHERE a.last_ts <= ?2
         ORDER BY a.last_ts, a.hour, a.uid, a.path_id, a.mode
         LIMIT ?3",
    )?;
    let rows = stmt.query_map(
        params![DETAIL_ROW_OVERHEAD, ceiling, EVICT_BATCH_ROWS],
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

fn delete_aux_batch_tx(
    conn: &Connection,
    table: TelemetryTable,
    ceiling: i64,
) -> anyhow::Result<usize> {
    let tx = Transaction::new_unchecked(conn, TransactionBehavior::Immediate)?;
    let removed = match table {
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
        )?,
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
        )?,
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
        )?,
        TelemetryTable::Access => 0,
    };
    tx.commit()?;
    Ok(removed)
}

fn min_i64(conn: &Connection, sql: &str) -> anyhow::Result<Option<i64>> {
    let value: Option<Option<i64>> = conn.query_row(sql, [], |r| r.get(0)).optional()?;
    Ok(value.flatten())
}
