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

//! Bounded keyset overflow streaming for dense hours in `app_timeline`.

use std::{
    cmp::{Ordering, Reverse},
    collections::BinaryHeap,
};

use rusqlite::{CachedStatement, Connection, OptionalExtension as _, Statement, params};

use super::{
    AppTimelineRow, Granularity, OverflowKey, PageBudget,
    activity::{SINGLE_KEY_DETAIL_SQL, read_single_key_events},
    evidence::{KeyEvidence, KeyStats, evaluate_key},
    expand::{EXPAND_HOUR_SQL, MAX_HOUR_EVENT_ROWS, MAX_HOUR_KEYS},
    hour_bounds, hour_start, is_clipped_hour,
    rows::subject_cap,
};
use crate::{
    paths,
    record::{Category, FILE_OPEN, MODE_DIR, Mode, NOT_FILE_OPEN},
    report::SubjectCount,
    rules,
    store::detail,
};

fn cat_name(code: u8) -> &'static str {
    Category::from_code(code).map_or("storage", Category::as_str)
}

const FNV64_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
const FNV64_PRIME: u64 = 0x1000_0000_01b3;

/// Whole-hour overflow SQL using `access_last` in descending order without a
/// temporary sort (`+` keeps SQLite on the index's trailing PK order). The
/// index is read on its own as `k` so that the other apps' keys of the hour
/// are passed over without a lookup of their rows.
pub(super) const OVERFLOW_FIRST_SQL: &str = "
SELECT a.last_ts, a.hour, a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.items
FROM access k INDEXED BY access_last
CROSS JOIN access a
  ON a.hour = k.hour AND a.uid = k.uid AND a.path_id = k.path_id AND a.mode = k.mode
WHERE +k.uid = ?1
  AND k.last_ts >= ?2
  AND k.last_ts < ?3
  AND +k.hour = ?4
ORDER BY k.last_ts DESC, k.hour DESC, k.uid DESC, k.path_id DESC, k.mode DESC
";

/// Direct tuple-seek continuation for equal-timestamp ties on `access_last`.
/// Seeks directly to `(last_ts, hour, uid, path_id, mode)` in O(log N) for both
/// dense and sparse ties with zero temporary sorting.
pub(super) const OVERFLOW_TIE_SQL: &str = "
SELECT a.last_ts, a.hour, a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.items
FROM access k INDEXED BY access_last
CROSS JOIN access a
  ON a.hour = k.hour AND a.uid = k.uid AND a.path_id = k.path_id AND a.mode = k.mode
WHERE k.last_ts = ?2
  AND (k.hour, k.uid, k.path_id, k.mode) < (?3, ?1, ?4, ?5)
  AND +k.uid = ?1
  AND +k.hour = ?3
ORDER BY k.last_ts DESC, k.hour DESC, k.uid DESC, k.path_id DESC, k.mode DESC
";

/// Direct tuple-seek scan of the consumed prefix `>= anchor` in a whole
/// oversized hour. Omitting a separate `last_ts >= ?2` predicate allows SQLite
/// to establish the lower bound directly on `(last_ts, hour, uid, path_id, mode)`
/// without scanning unread keys in the anchor's timestamp tie.
pub(super) const WHOLE_PREFIX_SQL: &str = "
SELECT a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.last_ts, a.items, p.path
FROM access k INDEXED BY access_last
CROSS JOIN access a
  ON a.hour = k.hour AND a.uid = k.uid AND a.path_id = k.path_id AND a.mode = k.mode
LEFT JOIN path p ON p.id = a.path_id
WHERE +k.uid = ?1
  AND k.last_ts < ?3
  AND +k.hour = ?4
  AND (k.last_ts, k.hour, k.uid, k.path_id, k.mode) >= (?2, ?4, ?1, ?5, ?6)
";

/// Primary-key scan for a clipped oversized hour where effective in-range
/// `last_ts` can differ from raw `access.last_ts`.
pub(super) const CLIPPED_OVERFLOW_SQL: &str = "
SELECT a.path_id, a.mode, a.cat, a.ok, a.fail, a.first_ts, a.last_ts, a.items, a.implicit
FROM access a
WHERE a.hour = ?1
  AND a.uid = ?2
  AND +a.last_ts >= ?3
  AND a.first_ts < ?4
";

const PATH_BY_ID_SQL: &str = "SELECT path FROM path WHERE id = ?1";

pub(super) enum OverflowResult {
    /// No more reportable rows remain in this hour.
    FinishedHour,
    /// The first reportable row of this hour did not fit in the remaining page
    /// budget; resume from the start of this hour on the next page.
    StartOfHour,
    /// More reportable rows remain strictly after this keyset in the same hour.
    ResumeAfter(OverflowKey),
    /// The hour's consumed prefix or anchor changed since this cursor was issued.
    Stale,
}

struct OverflowAccess {
    path_id: i64,
    mode: Mode,
    cat: String,
    ok: i64,
    fail: i64,
    first_ts: i64,
    last_ts: i64,
    items: i64,
    implicit: bool,
}

#[derive(Clone, Copy)]
struct EffectiveCounts {
    first_ts: i64,
    last_ts: i64,
    ok: i64,
    fail: i64,
    items: Option<i64>,
}

/// Nonlinear, order-independent multiset digest of every resolved row in the
/// consumed prefix `>= anchor`, covering identity, category, path text,
/// effective timestamps, counts and items.
#[derive(Clone, Copy, Default, PartialEq, Eq)]
struct PrefixDigest {
    count: u64,
    sum: u64,
    xor: u64,
}

impl PrefixDigest {
    fn from_key(key: OverflowKey) -> Self {
        Self {
            count: key.prefix_count,
            sum: key.prefix_a,
            xor: key.prefix_b,
        }
    }

    fn add_row(&mut self, path_id: i64, mode: Mode, cat: &str, path: &str, eff: &EffectiveCounts) {
        let rh = overflow_row_hash(path_id, mode, cat, path, eff);
        self.count = self.count.saturating_add(1);
        self.sum = self.sum.wrapping_add(rh);
        self.xor ^= rh.rotate_left(17);
    }
}

fn fnv64_bytes(h: &mut u64, bytes: &[u8]) {
    for &b in bytes {
        *h ^= u64::from(b);
        *h = h.wrapping_mul(FNV64_PRIME);
    }
}

fn splitmix64(mut x: u64) -> u64 {
    x = x.wrapping_add(0x9e37_79b9_7f4a_7c15);
    x = (x ^ (x >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    x = (x ^ (x >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
    x ^ (x >> 31)
}

fn overflow_row_hash(
    path_id: i64,
    mode: Mode,
    cat: &str,
    path: &str,
    eff: &EffectiveCounts,
) -> u64 {
    let mut h = FNV64_OFFSET;
    fnv64_bytes(&mut h, &path_id.to_le_bytes());
    fnv64_bytes(&mut h, &mode.to_le_bytes());
    fnv64_bytes(&mut h, &(cat.len() as u64).to_le_bytes());
    fnv64_bytes(&mut h, cat.as_bytes());
    fnv64_bytes(&mut h, &(path.len() as u64).to_le_bytes());
    fnv64_bytes(&mut h, path.as_bytes());
    for val in [
        eff.first_ts,
        eff.last_ts,
        eff.ok,
        eff.fail,
        eff.items.unwrap_or(-1),
    ] {
        fnv64_bytes(&mut h, &val.to_le_bytes());
    }
    splitmix64(h)
}

fn anchor_fingerprint(cat: &str, path: &str, eff: &EffectiveCounts) -> u64 {
    let mut h = FNV64_OFFSET;
    fnv64_bytes(&mut h, &(cat.len() as u64).to_le_bytes());
    fnv64_bytes(&mut h, cat.as_bytes());
    fnv64_bytes(&mut h, &(path.len() as u64).to_le_bytes());
    fnv64_bytes(&mut h, path.as_bytes());
    for val in [
        eff.first_ts,
        eff.last_ts,
        eff.ok,
        eff.fail,
        eff.items.unwrap_or(-1),
    ] {
        fnv64_bytes(&mut h, &val.to_le_bytes());
    }
    h
}

fn overflow_key_of(
    path_id: i64,
    mode: Mode,
    cat: &str,
    path: &str,
    eff: &EffectiveCounts,
    prefix: PrefixDigest,
) -> OverflowKey {
    OverflowKey {
        last_ts: eff.last_ts,
        path_id,
        mode,
        anchor_fp: anchor_fingerprint(cat, path, eff),
        prefix_count: prefix.count,
        prefix_a: prefix.sum,
        prefix_b: prefix.xor,
    }
}

/// Verify that an overflow continuation cursor still refers to an oversized
/// hour whose anchor (including category and path text) and, for whole hours,
/// entire consumed prefix remain unchanged.
pub(super) fn verify_overflow_cursor(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
    key: OverflowKey,
) -> anyhow::Result<bool> {
    if !is_hour_oversized(conn, uid, hour, since, until)? {
        return Ok(false);
    }
    let anchor: Option<(u8, i64, i64, i64, i64, i64, i64)> = conn
        .prepare_cached(
            "SELECT cat, ok, fail, first_ts, last_ts, items, implicit
             FROM access
             WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
        )?
        .query_row(params![hour, uid, key.path_id, key.mode], |r| {
            Ok((
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
            ))
        })
        .optional()?;
    let Some((cat_code, ok, fail, first_ts, last_ts, items, implicit)) = anchor else {
        return Ok(false);
    };
    if last_ts < since || first_ts >= until {
        return Ok(false);
    }
    let path: String = conn
        .prepare_cached(PATH_BY_ID_SQL)?
        .query_row([key.path_id], |r| r.get(0))
        .optional()?
        .unwrap_or_default();
    let mut detail_stmt = conn.prepare_cached(SINGLE_KEY_DETAIL_SQL)?;
    let row = OverflowAccess {
        path_id: key.path_id,
        mode: key.mode,
        cat: cat_name(cat_code).to_owned(),
        ok,
        fail,
        first_ts,
        last_ts,
        items,
        implicit: implicit != 0,
    };
    let Some(eff) = resolve_overflow_counts(&mut detail_stmt, hour, uid, since, until, &row)?
    else {
        return Ok(false);
    };
    if eff.last_ts != key.last_ts || anchor_fingerprint(&row.cat, &path, &eff) != key.anchor_fp {
        return Ok(false);
    }
    if !is_clipped_hour(hour, since, until) {
        return verify_whole_prefix(conn, uid, hour, key);
    }
    // Clipped hours verify the complete resolved prefix in one pass inside
    // `stream_clipped_overflow_hour` before emitting any rows.
    Ok(true)
}

fn verify_whole_prefix(
    conn: &Connection,
    uid: u32,
    hour: i64,
    key: OverflowKey,
) -> anyhow::Result<bool> {
    let (_, h_end) = hour_bounds(hour)?;
    let mut stmt = conn.prepare_cached(WHOLE_PREFIX_SQL)?;
    let mut rows = stmt.query(params![
        uid,
        key.last_ts,
        h_end,
        hour,
        key.path_id,
        key.mode
    ])?;
    let mut live = PrefixDigest::default();
    while let Some(row) = rows.next()? {
        let path_id: i64 = row.get(0)?;
        let mode: Mode = row.get(1)?;
        let cat = cat_name(row.get(2)?);
        let items: i64 = row.get(7)?;
        let eff = EffectiveCounts {
            ok: row.get(3)?,
            fail: row.get(4)?,
            first_ts: row.get(5)?,
            last_ts: row.get(6)?,
            items: (items > 0).then_some(items),
        };
        let path = row.get_ref(8)?.as_str_or_null()?.unwrap_or_default();
        live.add_row(path_id, mode, cat, path, &eff);
    }
    Ok(live == PrefixDigest::from_key(key))
}

fn is_hour_oversized(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
) -> anyhow::Result<bool> {
    let end_inclusive = until.saturating_sub(1);
    let mut stmt = conn.prepare_cached(EXPAND_HOUR_SQL)?;
    let mut rows = stmt.query(params![hour, uid, since, end_inclusive])?;
    let mut key_count = 0usize;
    let mut row_count = 0usize;
    while let Some(row) = rows.next()? {
        let first_ts: i64 = row.get(5)?;
        let last_ts: i64 = row.get(6)?;
        let implicit = row.get::<_, i64>(8)? != 0;
        let lo = first_ts.max(since);
        let hi = last_ts.min(end_inclusive);
        let obs_count = if implicit {
            usize::from(first_ts >= lo && first_ts <= hi)
        } else if let Some(blob) = row.get::<_, Option<Vec<u8>>>(9)? {
            detail::summarize_range(hour, &blob, lo, hi)?.map_or(0, |s| s.count)
        } else {
            0
        };
        if first_ts < since && last_ts > end_inclusive && obs_count == 0 {
            continue;
        }
        key_count += 1;
        row_count += obs_count.max(1);
        if key_count > MAX_HOUR_KEYS || row_count > MAX_HOUR_EVENT_ROWS {
            return Ok(true);
        }
    }
    Ok(false)
}

/// Check whether a clipped oversized hour contains at least one reportable row.
pub(super) fn has_any_clipped_reportable(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
) -> anyhow::Result<bool> {
    let mut stmt = conn.prepare_cached(CLIPPED_OVERFLOW_SQL)?;
    let mut detail_stmt = conn.prepare_cached(SINGLE_KEY_DETAIL_SQL)?;
    let mut rows = stmt.query(params![hour, uid, since, until])?;
    while let Some(row) = rows.next()? {
        let access = OverflowAccess {
            path_id: row.get(0)?,
            mode: row.get(1)?,
            cat: String::new(),
            ok: row.get(3)?,
            fail: row.get(4)?,
            first_ts: row.get(5)?,
            last_ts: row.get(6)?,
            items: row.get(7)?,
            implicit: row.get::<_, i64>(8)? != 0,
        };
        if resolve_overflow_counts(&mut detail_stmt, hour, uid, since, until, &access)?.is_some() {
            return Ok(true);
        }
    }
    Ok(false)
}

/// Stream hourly rows for an oversized hour until `budget` is exhausted or the
/// hour completes. Whole hours stream via `access_last` using native tuple
/// seeks; clipped hours use a bounded top-`limit + 1` selection over effective
/// in-range timestamps while verifying the consumed prefix in one pass.
pub(super) fn stream_overflow_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
    resume: Option<OverflowKey>,
    budget: &mut PageBudget,
) -> anyhow::Result<OverflowResult> {
    if is_clipped_hour(hour, since, until) {
        stream_clipped_overflow_hour(conn, uid, hour, since, until, resume, budget)
    } else {
        stream_whole_overflow_hour(conn, uid, hour, resume, budget)
    }
}

struct WholeEmitState<'a> {
    hour: i64,
    path_stmt: CachedStatement<'a>,
    prefix: PrefixDigest,
    last_emitted: Option<OverflowKey>,
    page_full: bool,
}

impl WholeEmitState<'_> {
    fn accept(
        &mut self,
        row: OverflowAccess,
        budget: &mut PageBudget,
    ) -> anyhow::Result<Option<OverflowResult>> {
        if self.page_full {
            return Ok(Some(match self.last_emitted {
                Some(key) => OverflowResult::ResumeAfter(key),
                None => OverflowResult::StartOfHour,
            }));
        }
        let eff = EffectiveCounts {
            first_ts: row.first_ts,
            last_ts: row.last_ts,
            ok: row.ok,
            fail: row.fail,
            items: (row.items > 0).then_some(row.items),
        };
        let path_id = row.path_id;
        let mode = row.mode;
        let (entry, path) = build_overflow_entry(&mut self.path_stmt, self.hour, row, eff)?;
        let mut next_prefix = self.prefix;
        next_prefix.add_row(path_id, mode, &entry.cat, &path, &eff);
        let key = overflow_key_of(path_id, mode, &entry.cat, &path, &eff, next_prefix);
        if !budget.try_push(entry)? {
            return Ok(Some(match self.last_emitted {
                Some(prev) => OverflowResult::ResumeAfter(prev),
                None => OverflowResult::StartOfHour,
            }));
        }
        self.prefix = next_prefix;
        self.last_emitted = Some(key);
        if budget.is_full() {
            self.page_full = true;
        }
        Ok(None)
    }
}

fn read_indexed_overflow_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<OverflowAccess> {
    Ok(OverflowAccess {
        last_ts: row.get(0)?,
        path_id: row.get(2)?,
        mode: row.get(3)?,
        cat: cat_name(row.get(4)?).to_owned(),
        ok: row.get(5)?,
        fail: row.get(6)?,
        first_ts: row.get(7)?,
        items: row.get(8)?,
        implicit: false,
    })
}

fn stream_whole_overflow_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    resume: Option<OverflowKey>,
    budget: &mut PageBudget,
) -> anyhow::Result<OverflowResult> {
    let (min_ts, max_ts) = hour_bounds(hour)?;
    let mut state = WholeEmitState {
        hour,
        path_stmt: conn.prepare_cached(PATH_BY_ID_SQL)?,
        prefix: resume.map_or_else(PrefixDigest::default, PrefixDigest::from_key),
        last_emitted: None,
        page_full: false,
    };

    let upper_ts = match resume {
        None => max_ts,
        Some(key) => {
            let mut tie_stmt = conn.prepare_cached(OVERFLOW_TIE_SQL)?;
            let mut tie_rows =
                tie_stmt.query(params![uid, key.last_ts, hour, key.path_id, key.mode])?;
            while let Some(row) = tie_rows.next()? {
                let access = read_indexed_overflow_row(row)?;
                if let Some(done) = state.accept(access, budget)? {
                    return Ok(done);
                }
            }
            key.last_ts
        }
    };

    if upper_ts > min_ts {
        let mut stmt = conn.prepare_cached(OVERFLOW_FIRST_SQL)?;
        let mut rows = stmt.query(params![uid, min_ts, upper_ts, hour])?;
        while let Some(row) = rows.next()? {
            let access = read_indexed_overflow_row(row)?;
            if let Some(done) = state.accept(access, budget)? {
                return Ok(done);
            }
        }
    }
    Ok(OverflowResult::FinishedHour)
}

struct ClippedCandidate {
    row: OverflowAccess,
    eff: EffectiveCounts,
}

impl ClippedCandidate {
    fn sort_key(&self) -> (i64, i64, Mode) {
        (self.eff.last_ts, self.row.path_id, self.row.mode)
    }
}

impl PartialEq for ClippedCandidate {
    fn eq(&self, other: &Self) -> bool {
        self.sort_key() == other.sort_key()
    }
}
impl Eq for ClippedCandidate {}

impl PartialOrd for ClippedCandidate {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

impl Ord for ClippedCandidate {
    fn cmp(&self, other: &Self) -> Ordering {
        self.sort_key().cmp(&other.sort_key())
    }
}

fn stream_clipped_overflow_hour(
    conn: &Connection,
    uid: u32,
    hour: i64,
    since: i64,
    until: i64,
    resume: Option<OverflowKey>,
    budget: &mut PageBudget,
) -> anyhow::Result<OverflowResult> {
    let keep = budget.remaining_slots().saturating_add(1);
    let resume_key = resume.map(|k| (k.last_ts, k.path_id, k.mode));
    let mut live_prefix = PrefixDigest::default();
    let mut heap: BinaryHeap<Reverse<ClippedCandidate>> = BinaryHeap::with_capacity(keep + 1);
    let mut stmt = conn.prepare_cached(CLIPPED_OVERFLOW_SQL)?;
    let mut detail_stmt = conn.prepare_cached(SINGLE_KEY_DETAIL_SQL)?;
    let mut path_stmt = conn.prepare_cached(PATH_BY_ID_SQL)?;
    let mut rows = stmt.query(params![hour, uid, since, until])?;

    while let Some(row) = rows.next()? {
        let access = OverflowAccess {
            path_id: row.get(0)?,
            mode: row.get(1)?,
            cat: cat_name(row.get(2)?).to_owned(),
            ok: row.get(3)?,
            fail: row.get(4)?,
            first_ts: row.get(5)?,
            last_ts: row.get(6)?,
            items: row.get(7)?,
            implicit: row.get::<_, i64>(8)? != 0,
        };
        let Some(eff) =
            resolve_overflow_counts(&mut detail_stmt, hour, uid, since, until, &access)?
        else {
            continue;
        };
        let cand_key = (eff.last_ts, access.path_id, access.mode);
        if resume_key.is_some_and(|rk| cand_key >= rk) {
            let path: String = path_stmt
                .query_row([access.path_id], |r| r.get(0))
                .optional()?
                .unwrap_or_default();
            live_prefix.add_row(access.path_id, access.mode, &access.cat, &path, &eff);
            continue;
        }
        let cand = ClippedCandidate { row: access, eff };
        if heap.len() < keep {
            heap.push(Reverse(cand));
        } else if let Some(min_kept) = heap.peek()
            && cand.sort_key() > min_kept.0.sort_key()
        {
            heap.pop();
            heap.push(Reverse(cand));
        }
    }

    if let Some(expected) = resume
        && live_prefix != PrefixDigest::from_key(expected)
    {
        return Ok(OverflowResult::Stale);
    }

    // `into_sorted_vec` on `BinaryHeap<Reverse<T>>` yields descending `T`.
    let sorted = heap.into_sorted_vec();
    emit_clipped_candidates(&mut path_stmt, hour, sorted, live_prefix, budget)
}

fn emit_clipped_candidates(
    path_stmt: &mut Statement<'_>,
    hour: i64,
    sorted: Vec<Reverse<ClippedCandidate>>,
    mut prefix: PrefixDigest,
    budget: &mut PageBudget,
) -> anyhow::Result<OverflowResult> {
    let mut last_emitted: Option<OverflowKey> = None;
    let total = sorted.len();
    for (idx, Reverse(cand)) in sorted.into_iter().enumerate() {
        let path_id = cand.row.path_id;
        let mode = cand.row.mode;
        let eff = cand.eff;
        let (entry, path) = build_overflow_entry(path_stmt, hour, cand.row, eff)?;
        let mut next_prefix = prefix;
        next_prefix.add_row(path_id, mode, &entry.cat, &path, &eff);
        let key = overflow_key_of(path_id, mode, &entry.cat, &path, &eff, next_prefix);
        if !budget.try_push(entry)? {
            return Ok(match last_emitted {
                Some(prev) => OverflowResult::ResumeAfter(prev),
                None => OverflowResult::StartOfHour,
            });
        }
        prefix = next_prefix;
        last_emitted = Some(key);
        if budget.is_full() && idx + 1 < total {
            return Ok(OverflowResult::ResumeAfter(key));
        }
    }
    Ok(OverflowResult::FinishedHour)
}

fn resolve_overflow_counts(
    detail_stmt: &mut Statement<'_>,
    hour: i64,
    uid: u32,
    since: i64,
    until: i64,
    row: &OverflowAccess,
) -> anyhow::Result<Option<EffectiveCounts>> {
    if row.first_ts >= since && row.last_ts < until {
        return Ok(Some(EffectiveCounts {
            first_ts: row.first_ts,
            last_ts: row.last_ts,
            ok: row.ok,
            fail: row.fail,
            items: (row.items > 0).then_some(row.items),
        }));
    }
    let lo = row.first_ts.max(since);
    let hi = row.last_ts.saturating_add(1).min(until);
    let events = read_single_key_events(
        detail_stmt,
        hour,
        uid,
        row.path_id,
        row.mode,
        row.implicit,
        row.ok,
        row.fail,
        row.first_ts,
        lo,
        hi,
    )?;
    let stats = KeyStats {
        first_ts: row.first_ts,
        last_ts: row.last_ts,
        ok: row.ok,
        fail: row.fail,
        items: row.items,
    };
    Ok(match evaluate_key(stats, events, since, until, false) {
        KeyEvidence::Exact { seconds, items } => Some(EffectiveCounts {
            first_ts: seconds.first().map_or(row.first_ts, |s| s.ts),
            last_ts: seconds.last().map_or(row.last_ts, |s| s.ts),
            ok: seconds.iter().fold(0i64, |acc, s| acc.saturating_add(s.ok)),
            fail: seconds
                .iter()
                .fold(0i64, |acc, s| acc.saturating_add(s.fail)),
            items: items.into_single_row_items(),
        }),
        KeyEvidence::Hourly {
            first_ts,
            last_ts,
            ok,
            fail,
            items,
        } => Some(EffectiveCounts {
            first_ts,
            last_ts,
            ok,
            fail,
            items: items.into_single_row_items(),
        }),
        KeyEvidence::None => None,
    })
}

fn build_overflow_entry(
    path_stmt: &mut Statement<'_>,
    hour: i64,
    row: OverflowAccess,
    eff: EffectiveCounts,
) -> rusqlite::Result<(AppTimelineRow, String)> {
    let path: String = path_stmt
        .query_row([row.path_id], |r| r.get(0))
        .optional()?
        .unwrap_or_default();
    let topic = rules::topic_of(&path);
    let is_storage = row.cat == Category::Storage.as_str();
    let is_open =
        is_storage && eff.ok > 0 && row.mode & NOT_FILE_OPEN == 0 && row.mode & FILE_OPEN != 0;
    let folder = if is_storage {
        paths::storage_folder(&path, row.mode & MODE_DIR != 0).map(str::to_owned)
    } else {
        None
    };
    let folders = folder.as_ref().map(|f| vec![f.clone()]);
    let folder_count = folders.as_ref().map(Vec::len);
    let sample_path = (is_storage || row.cat == Category::Provider.as_str() || topic.is_none())
        .then(|| (!path.is_empty()).then_some(path.clone()))
        .flatten();
    let subjects = subject_cap(&row.cat, topic).map(|_| {
        vec![SubjectCount {
            path: path.clone(),
            ok: eff.ok,
            fail: eff.fail,
        }]
    });

    Ok((
        AppTimelineRow {
            id: format!("k:{hour}:{}:{}", row.path_id, row.mode),
            granularity: Granularity::Hour,
            hour_ts: Some(hour_start(hour)),
            first_ts: eff.first_ts,
            last_ts: eff.last_ts,
            cat: row.cat,
            topic,
            paths: 1,
            files_read: i64::from(is_open),
            ok: eff.ok,
            fail: eff.fail,
            modes: row.mode,
            items: eff.items,
            returned: row.items > 0,
            opened: None,
            folder,
            folders,
            folder_count,
            sample_path,
            subjects,
            subjects_truncated: false,
            withheld: false,
        },
        path,
    ))
}
