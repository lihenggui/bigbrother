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

//! Full-range sparse hourly observation counts for `app_timeline --activity`.

use std::collections::BTreeMap;

use rusqlite::{Connection, Statement, params};

use super::{
    ActivityBucket,
    evidence::{KeyEvidence, KeyStats, SecondObs, evaluate_key},
    hour_bounds, hour_start,
};
use crate::{clock::HOUR, record::Mode};

/// Full-hour activity totals query using `access_uid_last` without `GROUP BY`
/// temporary sorting.
pub(super) const ACTIVITY_FULL_HOURS_SQL: &str = "
SELECT hour, ok, fail
FROM access INDEXED BY access_uid_last
WHERE uid = ?1
  AND last_ts >= ?2
  AND last_ts < ?3
ORDER BY last_ts DESC
";

pub(super) const SINGLE_KEY_EVENTS_SQL: &str = "
SELECT ts, ok, fail FROM event
WHERE uid = ?1 AND path_id = ?2 AND mode = ?3 AND ts >= ?4 AND ts < ?5
ORDER BY ts
";

pub(super) fn read_single_key_events(
    event_stmt: &mut Statement<'_>,
    uid: u32,
    path_id: i64,
    mode: Mode,
    lo: i64,
    hi: i64,
) -> rusqlite::Result<Vec<SecondObs>> {
    if lo >= hi {
        return Ok(Vec::new());
    }
    let rows = event_stmt.query_map(params![uid, path_id, mode, lo, hi], |r| {
        Ok(SecondObs {
            ts: r.get(0)?,
            ok: r.get(1)?,
            fail: r.get(2)?,
        })
    })?;
    rows.collect()
}

/// Compute sparse hourly `(ok, fail)` activity counts across the frozen
/// `[since, until)` range using the exact same boundary semantics as the
/// timeline itself.
pub(super) fn read_activity(
    conn: &Connection,
    uid: u32,
    since: i64,
    until: i64,
) -> anyhow::Result<Vec<ActivityBucket>> {
    let mut buckets: BTreeMap<i64, (i64, i64)> = BTreeMap::new();
    let since_hour = since / HOUR;
    let until_hour = (until - 1) / HOUR;

    let lower_clipped = since % HOUR != 0;
    let upper_clipped = until % HOUR != 0;
    let full_start_hour = if lower_clipped {
        since_hour + 1
    } else {
        since_hour
    };
    let full_end_hour = if upper_clipped {
        until_hour - 1
    } else {
        until_hour
    };

    if full_start_hour <= full_end_hour {
        let (min_ts, _) = hour_bounds(full_start_hour)?;
        let (_, max_ts) = hour_bounds(full_end_hour)?;
        let mut stmt = conn.prepare_cached(ACTIVITY_FULL_HOURS_SQL)?;
        let mut rows = stmt.query(params![uid, min_ts, max_ts])?;
        while let Some(row) = rows.next()? {
            let hour: i64 = row.get(0)?;
            let ok: i64 = row.get(1)?;
            let fail: i64 = row.get(2)?;
            let entry = buckets.entry(hour).or_default();
            entry.0 = entry.0.saturating_add(ok);
            entry.1 = entry.1.saturating_add(fail);
        }
    }

    if lower_clipped {
        sum_clipped_hour(conn, uid, since_hour, since, until, &mut buckets)?;
    }
    if upper_clipped && (!lower_clipped || until_hour != since_hour) {
        sum_clipped_hour(conn, uid, until_hour, since, until, &mut buckets)?;
    }

    Ok(buckets
        .into_iter()
        .filter(|(_, (ok, fail))| *ok > 0 || *fail > 0)
        .map(|(hour, (ok, fail))| ActivityBucket {
            hour_ts: hour_start(hour),
            ok,
            fail,
        })
        .collect())
}

fn sum_clipped_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
    buckets: &mut BTreeMap<i64, (i64, i64)>,
) -> anyhow::Result<()> {
    let mut access_stmt = conn.prepare_cached(
        "SELECT path_id, mode, ok, fail, first_ts, last_ts, items
         FROM access
         WHERE hour = ?1 AND uid = ?2 AND +last_ts >= ?3 AND first_ts < ?4",
    )?;
    let mut event_stmt = conn.prepare_cached(SINGLE_KEY_EVENTS_SQL)?;
    let mut rows = access_stmt.query(params![hour, uid, since, until])?;
    let mut sum_ok = 0i64;
    let mut sum_fail = 0i64;
    while let Some(row) = rows.next()? {
        let path_id: i64 = row.get(0)?;
        let mode: Mode = row.get(1)?;
        let ok: i64 = row.get(2)?;
        let fail: i64 = row.get(3)?;
        let first_ts: i64 = row.get(4)?;
        let last_ts: i64 = row.get(5)?;
        let items: i64 = row.get(6)?;
        if first_ts >= since && last_ts < until {
            sum_ok = sum_ok.saturating_add(ok);
            sum_fail = sum_fail.saturating_add(fail);
            continue;
        }
        let lo = first_ts.max(since);
        let hi = last_ts.saturating_add(1).min(until);
        let events = read_single_key_events(&mut event_stmt, uid, path_id, mode, lo, hi)?;
        let stats = KeyStats {
            first_ts,
            last_ts,
            ok,
            fail,
            items,
        };
        match evaluate_key(stats, events, since, until, false) {
            KeyEvidence::Exact { seconds, .. } => {
                for sec in seconds {
                    sum_ok = sum_ok.saturating_add(sec.ok);
                    sum_fail = sum_fail.saturating_add(sec.fail);
                }
            }
            KeyEvidence::Hourly { ok, fail, .. } => {
                sum_ok = sum_ok.saturating_add(ok);
                sum_fail = sum_fail.saturating_add(fail);
            }
            KeyEvidence::None => {}
        }
    }
    if sum_ok > 0 || sum_fail > 0 {
        let entry = buckets.entry(hour).or_default();
        entry.0 = entry.0.saturating_add(sum_ok);
        entry.1 = entry.1.saturating_add(sum_fail);
    }
    Ok(())
}
