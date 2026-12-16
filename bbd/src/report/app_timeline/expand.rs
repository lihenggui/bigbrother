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

//! Ordinary-hour expansion for `app_timeline`: read an hour's `access` rows
//! joined to in-range `event` rows via both primary keys, verify per-key
//! completeness, and coalesce bounded bursts within the hour.

use std::{borrow::Cow, collections::HashMap};

use rusqlite::{Connection, Statement, params};

use super::{
    AppTimelineRow, Granularity,
    evidence::{ItemsAttribution, KeyEvidence, KeyStats, SecondObs, evaluate_key},
    hour_start,
    rows::{
        DisplayKey, DisplayScope, PathCache, RowBuilder, RowObs, compare_rows, fingerprint_entries,
    },
};
use crate::record::{Category, MODE_ISOLATED, Mode};

/// Maximum gap (in seconds) between consecutive events of the same display
/// group within an hour that coalesce into a single burst entry.
pub(super) const EVENT_MERGE_GAP: i64 = 60;

/// Longer merge gap for shared-storage activity so browsing or scanning files
/// across folders stays grouped as one burst rather than splintering.
pub(super) const STORAGE_MERGE_GAP: i64 = 300;

/// Internal cap on expanded `(access LEFT JOIN in-range event)` rows for one
/// hour before switching the hour to bounded keyset overflow mode.
pub(super) const MAX_HOUR_EVENT_ROWS: usize = 16_384;

/// Internal cap on distinct `(path_id, mode)` aggregate keys in one hour
/// before switching the hour to bounded keyset overflow mode.
pub(super) const MAX_HOUR_KEYS: usize = 4_096;

/// Primary-key expansion query for one hour of one app. Joins only in-range
/// `event` rows and excludes doubly-clipped aggregates that have no surviving
/// in-range event so out-of-range writes cannot push an ordinary hour past the
/// expansion threshold.
pub(super) const EXPAND_HOUR_SQL: &str = "
SELECT a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.last_ts, a.items,
       e.ts, e.ok, e.fail
FROM access a
LEFT JOIN event e
  ON e.uid = a.uid
 AND e.path_id = a.path_id
 AND e.mode = a.mode
 AND e.ts BETWEEN max(a.first_ts, ?3) AND min(a.last_ts, ?4)
WHERE a.hour = ?1
  AND a.uid = ?2
  AND +a.last_ts >= ?3
  AND a.first_ts <= ?4
  AND (a.first_ts >= ?3 OR a.last_ts <= ?4 OR e.ts IS NOT NULL)
ORDER BY a.path_id, a.mode, e.ts
LIMIT ?5
";

/// Single-row primary-key aggregate check used only for clipped keys that have
/// surviving in-range events, establishing whole-key completeness without
/// materializing out-of-range events.
pub(super) const KEY_COMPLETENESS_SQL: &str = "
SELECT COALESCE(SUM(ok), 0), COALESCE(SUM(fail), 0), MIN(ts), MAX(ts)
FROM event
WHERE uid = ?1 AND path_id = ?2 AND mode = ?3 AND ts >= ?4 AND ts <= ?5
";

pub(super) enum ExpandOutcome {
    /// Hour fits within internal bounds: sorted entries and deterministic
    /// fingerprint of the materialized in-range entries.
    Normal {
        entries: Vec<AppTimelineRow>,
        fingerprint: u64,
    },
    /// Hour exceeded `MAX_HOUR_KEYS` or `MAX_HOUR_EVENT_ROWS`; caller must
    /// switch this hour to keyset overflow mode.
    Oversized,
}

#[derive(Clone, Debug)]
struct AccessKeyRow {
    path_id: i64,
    mode: Mode,
    cat: Cow<'static, str>,
    ok: i64,
    fail: i64,
    first_ts: i64,
    last_ts: i64,
    items: i64,
}

struct ResolvedKey {
    row: AccessKeyRow,
    evidence: KeyEvidence,
}

fn intern_cat(raw: &str) -> Cow<'static, str> {
    Category::parse(raw)
        .map(|cat| Cow::Borrowed(cat.as_str()))
        .unwrap_or_else(|| Cow::Owned(raw.to_owned()))
}

fn check_clipped_key_complete(
    stmt: &mut Statement<'_>,
    uid: u32,
    row: &AccessKeyRow,
) -> rusqlite::Result<bool> {
    let (sum_ok, sum_fail, min_ts, max_ts): (i64, i64, Option<i64>, Option<i64>) = stmt.query_row(
        params![uid, row.path_id, row.mode, row.first_ts, row.last_ts],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
    )?;
    Ok(sum_ok == row.ok
        && sum_fail == row.fail
        && min_ts == Some(row.first_ts)
        && max_ts == Some(row.last_ts))
}

/// Expand one hour using primary-key joins with internal caps.
pub(super) fn expand_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
) -> anyhow::Result<ExpandOutcome> {
    let end_inclusive = until.saturating_sub(1);
    let limit = (MAX_HOUR_EVENT_ROWS + 1) as i64;
    let mut stmt = conn.prepare_cached(EXPAND_HOUR_SQL)?;
    let mut completeness_stmt = conn.prepare_cached(KEY_COMPLETENESS_SQL)?;
    let mut rows = stmt.query(params![hour, uid, since, end_inclusive, limit])?;

    let mut resolved = Vec::new();
    let mut row_count = 0usize;
    let mut key_count = 0usize;
    let mut current: Option<(AccessKeyRow, Vec<SecondObs>)> = None;

    while let Some(row) = rows.next()? {
        row_count += 1;
        if row_count > MAX_HOUR_EVENT_ROWS {
            return Ok(ExpandOutcome::Oversized);
        }
        let path_id: i64 = row.get(0)?;
        let mode: Mode = row.get(1)?;
        let same_key = current
            .as_ref()
            .is_some_and(|(acc, _)| acc.path_id == path_id && acc.mode == mode);
        if !same_key {
            if let Some((acc, evs)) = current.take() {
                push_resolved(
                    &mut resolved,
                    &mut completeness_stmt,
                    uid,
                    acc,
                    evs,
                    since,
                    until,
                )?;
            }
            key_count += 1;
            if key_count > MAX_HOUR_KEYS {
                return Ok(ExpandOutcome::Oversized);
            }
            let cat_str = row.get_ref(2)?.as_str()?;
            current = Some((
                AccessKeyRow {
                    path_id,
                    mode,
                    cat: intern_cat(cat_str),
                    ok: row.get(3)?,
                    fail: row.get(4)?,
                    first_ts: row.get(5)?,
                    last_ts: row.get(6)?,
                    items: row.get(7)?,
                },
                Vec::new(),
            ));
        }
        if let Some(ev_ts) = row.get::<_, Option<i64>>(8)?
            && let Some((_, evs)) = &mut current
        {
            evs.push(SecondObs {
                ts: ev_ts,
                ok: row.get(9)?,
                fail: row.get(10)?,
            });
        }
    }
    if let Some((acc, evs)) = current.take() {
        push_resolved(
            &mut resolved,
            &mut completeness_stmt,
            uid,
            acc,
            evs,
            since,
            until,
        )?;
    }

    let mut paths = PathCache::new(conn)?;
    let entries = build_hour_entries(hour, resolved, &mut paths)?;
    let fingerprint = fingerprint_entries(&entries);
    Ok(ExpandOutcome::Normal {
        entries,
        fingerprint,
    })
}

fn push_resolved(
    resolved: &mut Vec<ResolvedKey>,
    completeness_stmt: &mut Statement<'_>,
    uid: u32,
    row: AccessKeyRow,
    evs: Vec<SecondObs>,
    since: i64,
    until: i64,
) -> rusqlite::Result<()> {
    let whole = row.first_ts >= since && row.last_ts < until;
    let clipped_complete = if !whole && !evs.is_empty() {
        check_clipped_key_complete(completeness_stmt, uid, &row)?
    } else {
        false
    };
    let evidence = evaluate_key(
        KeyStats {
            first_ts: row.first_ts,
            last_ts: row.last_ts,
            ok: row.ok,
            fail: row.fail,
            items: row.items,
        },
        evs,
        since,
        until,
        clipped_complete,
    );
    if !matches!(evidence, KeyEvidence::None) {
        resolved.push(ResolvedKey { row, evidence });
    }
    Ok(())
}

fn build_hour_entries(
    hour: i64,
    resolved: Vec<ResolvedKey>,
    paths: &mut PathCache<'_>,
) -> rusqlite::Result<Vec<AppTimelineRow>> {
    let mut groups: HashMap<DisplayKey, Vec<ResolvedKey>> = HashMap::new();
    for item in resolved {
        let meta = paths.get(item.row.path_id)?;
        let scope = if item.row.cat == Category::Storage.as_str() || meta.topic.is_some() {
            DisplayScope::None
        } else {
            DisplayScope::Path(item.row.path_id)
        };
        let key = DisplayKey {
            cat: item.row.cat.clone(),
            topic: meta.topic,
            scope,
            isolated: item.row.mode & MODE_ISOLATED != 0,
        };
        groups.entry(key).or_default().push(item);
    }

    let mut out = Vec::new();
    for (key, items) in groups {
        let all_exact = items
            .iter()
            .all(|item| matches!(item.evidence, KeyEvidence::Exact { .. }));
        if all_exact {
            emit_bursts(hour, &key, items, paths, &mut out)?;
        } else {
            out.push(emit_hourly_group(hour, &key, items, paths)?);
        }
    }
    out.sort_by(compare_rows);
    Ok(out)
}

struct ObsPoint {
    ts: i64,
    key_index: usize,
    path_id: i64,
    mode: Mode,
    ok: i64,
    fail: i64,
}

fn collect_burst_points(items: Vec<ResolvedKey>) -> (Vec<ObsPoint>, Vec<ItemsAttribution>) {
    let mut points = Vec::new();
    let mut key_items = Vec::with_capacity(items.len());
    for (idx, item) in items.into_iter().enumerate() {
        let KeyEvidence::Exact { seconds, items } = item.evidence else {
            unreachable!("checked all_exact");
        };
        key_items.push(items);
        for sec in seconds {
            points.push(ObsPoint {
                ts: sec.ts,
                key_index: idx,
                path_id: item.row.path_id,
                mode: item.row.mode,
                ok: sec.ok,
                fail: sec.fail,
            });
        }
    }
    points.sort_unstable_by(|a, b| {
        b.ts.cmp(&a.ts)
            .then_with(|| a.path_id.cmp(&b.path_id))
            .then_with(|| a.mode.cmp(&b.mode))
    });
    (points, key_items)
}

fn split_burst_slices(points: &[ObsPoint], max_gap: i64) -> Vec<(usize, usize)> {
    let mut slices = Vec::new();
    let mut start = 0usize;
    for i in 1..points.len() {
        if points[i - 1].ts - points[i].ts > max_gap {
            slices.push((start, i));
            start = i;
        }
    }
    if !points.is_empty() {
        slices.push((start, points.len()));
    }
    slices
}

fn emit_bursts(
    hour: i64,
    key: &DisplayKey,
    items: Vec<ResolvedKey>,
    paths: &mut PathCache<'_>,
    out: &mut Vec<AppTimelineRow>,
) -> rusqlite::Result<()> {
    let (points, key_items) = collect_burst_points(items);
    let max_gap = if key.cat == Category::Storage.as_str() {
        STORAGE_MERGE_GAP
    } else {
        EVENT_MERGE_GAP
    };
    let burst_slices = split_burst_slices(&points, max_gap);

    let mut key_burst_hits = vec![0usize; key_items.len()];
    for &(lo, hi) in &burst_slices {
        let mut seen = HashMap::<usize, ()>::new();
        for pt in &points[lo..hi] {
            if seen.insert(pt.key_index, ()).is_none() {
                key_burst_hits[pt.key_index] += 1;
            }
        }
    }

    let group_hash = key.group_hash();
    for (lo, hi) in burst_slices {
        let mut acc = RowBuilder::new(key);
        let mut attributable = true;
        let mut max_items: Option<i64> = None;
        for pt in &points[lo..hi] {
            acc.add(
                RowObs {
                    path_id: pt.path_id,
                    mode: pt.mode,
                    ok: pt.ok,
                    fail: pt.fail,
                    first_ts: pt.ts,
                    last_ts: pt.ts,
                },
                paths,
            )?;
            match key_items[pt.key_index] {
                ItemsAttribution::None => {}
                ItemsAttribution::Ambiguous => attributable = false,
                ItemsAttribution::Whole(n) => {
                    if key_burst_hits[pt.key_index] > 1 {
                        attributable = false;
                    } else {
                        max_items = Some(max_items.map_or(n, |cur| cur.max(n)));
                    }
                }
            }
        }
        let id = format!(
            "b:{hour}:{}:{}:{group_hash:032x}",
            acc.first_ts, acc.last_ts
        );
        let items = if attributable { max_items } else { None };
        out.push(acc.finish(id, Granularity::Burst, None, items, paths)?);
    }
    Ok(())
}

fn fold_items_attribution(
    attr: ItemsAttribution,
    attributable: &mut bool,
    max_items: &mut Option<i64>,
) {
    match attr {
        ItemsAttribution::None => {}
        ItemsAttribution::Ambiguous => *attributable = false,
        ItemsAttribution::Whole(n) => {
            *max_items = Some(max_items.map_or(n, |cur| cur.max(n)));
        }
    }
}

fn emit_hourly_group(
    hour: i64,
    key: &DisplayKey,
    items: Vec<ResolvedKey>,
    paths: &mut PathCache<'_>,
) -> rusqlite::Result<AppTimelineRow> {
    let mut acc = RowBuilder::new(key);
    let mut max_items: Option<i64> = None;
    let mut attributable = true;
    for item in items {
        match item.evidence {
            KeyEvidence::Exact { seconds, items } => {
                fold_items_attribution(items, &mut attributable, &mut max_items);
                for sec in seconds {
                    acc.add(
                        RowObs {
                            path_id: item.row.path_id,
                            mode: item.row.mode,
                            ok: sec.ok,
                            fail: sec.fail,
                            first_ts: sec.ts,
                            last_ts: sec.ts,
                        },
                        paths,
                    )?;
                }
            }
            KeyEvidence::Hourly {
                first_ts,
                last_ts,
                ok,
                fail,
                items,
            } => {
                fold_items_attribution(items, &mut attributable, &mut max_items);
                acc.add(
                    RowObs {
                        path_id: item.row.path_id,
                        mode: item.row.mode,
                        ok,
                        fail,
                        first_ts,
                        last_ts,
                    },
                    paths,
                )?;
            }
            KeyEvidence::None => {}
        }
    }
    let id = format!("h:{hour}:{:032x}", key.group_hash());
    let items = if attributable { max_items } else { None };
    acc.finish(id, Granularity::Hour, Some(hour_start(hour)), items, paths)
}
