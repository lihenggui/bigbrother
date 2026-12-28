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
//! left-joined to packed `detail` blobs, verify per-key completeness in a
//! single decode pass, and coalesce bounded bursts within the hour.

use std::{borrow::Cow, collections::HashMap};

use rusqlite::{Connection, params};

use super::{
    AppTimelineRow, Granularity,
    evidence::{ItemsAttribution, KeyEvidence, KeyStats, SecondObs, evaluate_key},
    hour_start,
    rows::{
        DisplayKey, DisplayScope, PathCache, RowBuilder, RowObs, compare_rows, fingerprint_entries,
    },
};
use crate::{
    record::{Category, MODE_ISOLATED, Mode},
    report::InForce,
    store::detail,
};

/// Maximum gap (in seconds) between consecutive events of the same display
/// group within an hour that coalesce into a single burst entry.
pub(super) const EVENT_MERGE_GAP: i64 = 60;

/// Longer merge gap for shared-storage activity so browsing or scanning files
/// across folders stays grouped as one burst rather than splintering.
pub(super) const STORAGE_MERGE_GAP: i64 = 300;

/// Internal cap on expanded observation rows for one hour before switching
/// the hour to bounded keyset overflow mode.
pub(super) const MAX_HOUR_EVENT_ROWS: usize = 16_384;

/// Internal cap on distinct `(path_id, mode)` aggregate keys in one hour
/// before switching the hour to bounded keyset overflow mode.
pub(super) const MAX_HOUR_KEYS: usize = 4_096;

/// Primary-key expansion query for one hour of one app. Joins each `access`
/// row 1-to-1 to its optional packed `detail` blob; single-second rows with
/// `implicit = 1` carry their exact observation inline without a `detail` row.
pub(super) const EXPAND_HOUR_SQL: &str = "
SELECT a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.last_ts, a.items,
       a.implicit, d.data
FROM access a
LEFT JOIN detail d
  ON d.hour = a.hour
 AND d.uid = a.uid
 AND d.path_id = a.path_id
 AND d.mode = a.mode
WHERE a.hour = ?1
  AND a.uid = ?2
  AND +a.last_ts >= ?3
  AND a.first_ts <= ?4
ORDER BY a.path_id, a.mode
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

fn cat_cow(code: u8) -> Cow<'static, str> {
    Cow::Borrowed(Category::from_code(code).map_or("storage", Category::as_str))
}

fn decode_row_observations(
    hour: i64,
    row: &AccessKeyRow,
    implicit: bool,
    blob: Option<&[u8]>,
    since: i64,
    end_inclusive: i64,
) -> anyhow::Result<(Vec<SecondObs>, bool)> {
    let lo = row.first_ts.max(since);
    let hi = row.last_ts.min(end_inclusive);
    if implicit {
        let evs = if row.first_ts >= lo && row.first_ts <= hi {
            vec![SecondObs {
                ts: row.first_ts,
                ok: row.ok,
                fail: row.fail,
            }]
        } else {
            Vec::new()
        };
        let complete = !evs.is_empty() && row.first_ts == row.last_ts;
        return Ok((evs, complete));
    }
    let Some(blob) = blob else {
        return Ok((Vec::new(), false));
    };
    let (obs, totals) = detail::decode_range_with_totals(hour, blob, lo, hi)?;
    let evs: Vec<SecondObs> = obs
        .into_iter()
        .map(|o| SecondObs {
            ts: o.ts,
            ok: o.ok,
            fail: o.fail,
        })
        .collect();
    let complete = !evs.is_empty()
        && totals.ok == row.ok
        && totals.fail == row.fail
        && totals.first_ts == row.first_ts
        && totals.last_ts == row.last_ts;
    Ok((evs, complete))
}

/// Expand one hour using primary-key joins with internal caps.
pub(super) fn expand_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
    in_force: &InForce,
) -> anyhow::Result<ExpandOutcome> {
    let end_inclusive = until.saturating_sub(1);
    let mut stmt = conn.prepare_cached(EXPAND_HOUR_SQL)?;
    let mut rows = stmt.query(params![hour, uid, since, end_inclusive])?;

    let mut resolved = Vec::new();
    let mut row_count = 0usize;
    let mut key_count = 0usize;

    while let Some(row) = rows.next()? {
        let acc = AccessKeyRow {
            path_id: row.get(0)?,
            mode: row.get(1)?,
            cat: cat_cow(row.get(2)?),
            ok: row.get(3)?,
            fail: row.get(4)?,
            first_ts: row.get(5)?,
            last_ts: row.get(6)?,
            items: row.get(7)?,
        };
        let implicit = row.get::<_, i64>(8)? != 0;
        let blob: Option<Vec<u8>> = row.get(9)?;
        let (evs, clipped_complete) =
            decode_row_observations(hour, &acc, implicit, blob.as_deref(), since, end_inclusive)?;
        // Exclude doubly-clipped keys with no surviving in-range observation
        // so out-of-range writes cannot push an ordinary hour past the cap.
        if acc.first_ts < since && acc.last_ts > end_inclusive && evs.is_empty() {
            continue;
        }
        key_count += 1;
        if key_count > MAX_HOUR_KEYS {
            return Ok(ExpandOutcome::Oversized);
        }
        row_count += evs.len().max(1);
        if row_count > MAX_HOUR_EVENT_ROWS {
            return Ok(ExpandOutcome::Oversized);
        }
        let whole = acc.first_ts >= since && acc.last_ts < until;
        let evidence = evaluate_key(
            KeyStats {
                first_ts: acc.first_ts,
                last_ts: acc.last_ts,
                ok: acc.ok,
                fail: acc.fail,
                items: acc.items,
            },
            evs,
            since,
            until,
            !whole && clipped_complete,
        );
        if !matches!(evidence, KeyEvidence::None) {
            resolved.push(ResolvedKey { row: acc, evidence });
        }
    }

    let mut paths = PathCache::new(conn)?;
    let entries = build_hour_entries(uid, hour, resolved, &mut paths, in_force)?;
    let fingerprint = fingerprint_entries(&entries);
    Ok(ExpandOutcome::Normal {
        entries,
        fingerprint,
    })
}

fn build_hour_entries(
    uid: u32,
    hour: i64,
    resolved: Vec<ResolvedKey>,
    paths: &mut PathCache<'_>,
    in_force: &InForce,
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
            let_through: in_force.lets_through(uid, &meta.path),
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
        let mut row = acc.finish(id, Granularity::Burst, None, items, paths)?;
        row.returned |= !attributable;
        out.push(row);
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
    let mut row = acc.finish(id, Granularity::Hour, Some(hour_start(hour)), items, paths)?;
    row.returned |= !attributable;
    Ok(row)
}
