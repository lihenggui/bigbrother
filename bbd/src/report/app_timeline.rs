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

//! Chronological timeline for a single app (`bbd app-timeline`).
//!
//! Retained hourly `access` records are authoritative for what happened;
//! single-second `implicit = 1` rows and packed `detail` histories establish
//! exact bursts whenever they account for an aggregate key completely. Dense
//! hours that exceed internal expansion caps degrade explicitly to keyset-paged
//! hourly rows over `access_last` (for whole hours) or bounded top-k
//! selection over effective in-range timestamps (for clipped hours).

mod activity;
mod evidence;
mod expand;
mod overflow;
mod rows;

use std::io;

use rusqlite::{Connection, params};
use serde::Serialize;

use self::{
    activity::read_activity,
    expand::{ExpandOutcome, expand_hour},
    overflow::{
        OverflowResult, has_any_clipped_reportable, stream_overflow_hour, verify_overflow_cursor,
    },
};
use super::{Accesses, InForce, SubjectCount};
use crate::{
    clock::HOUR,
    record::{Category, Mode},
    store::Reader,
};

/// Default number of timeline entries per page.
pub const DEFAULT_LIMIT: u16 = 100;
/// Maximum number of timeline entries permitted per page.
pub const MAX_LIMIT: u16 = 300;
/// Maximum serialized byte budget for the complete compact JSON response of a
/// multi-entry page (at least one entry is always emitted so pagination makes
/// forward progress).
const MAX_RESPONSE_BYTES: usize = 256 * 1024;
/// Upper timestamp bound that guarantees `hour * HOUR` and `(hour + 1) * HOUR`
/// never overflow `i64`.
pub(super) const MAX_VALID_TS: i64 = (i64::MAX / HOUR - 1) * HOUR;
const MAX_CURSOR_LEN: usize = 220;
const CURSOR_VERSION: &str = "v1";

/// How an entry's timestamps and counts were derived.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Granularity {
    Burst,
    Hour,
}

/// Sparse hourly observation totals across the frozen `[since, until)` range.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct ActivityBucket {
    pub hour_ts: i64,
    pub ok: i64,
    pub fail: i64,
}

/// A page of one app's chronological timeline, most recent first.
#[derive(Debug, PartialEq, Eq, Serialize)]
pub struct AppTimeline {
    pub since: i64,
    pub until: i64,
    pub entries: Vec<AppTimelineRow>,
    /// Opaque continuation token; pass as `--cursor` to read the next page.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub next_cursor: Option<String>,
    /// True when a mid-hour continuation cursor no longer matches that hour's
    /// contents (due to eviction or late writes); callers should restart from
    /// page 1.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub stale_cursor: bool,
    /// Full-range sparse hourly counts when requested with `--activity`.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub activity: Option<Vec<ActivityBucket>>,
}

/// One chronological activity entry for a single app.
#[derive(Debug, PartialEq, Eq, Serialize)]
pub struct AppTimelineRow {
    /// Deterministic opaque identity unique across the timeline.
    pub id: String,
    pub granularity: Granularity,
    /// Start of the summarization hour for `hour` entries.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hour_ts: Option<i64>,
    pub first_ts: i64,
    pub last_ts: i64,
    pub cat: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub topic: Option<&'static str>,
    /// Distinct paths touched in this entry.
    pub paths: i64,
    /// Distinct user files opened successfully; 0 for other categories.
    pub files_read: i64,
    pub ok: i64,
    pub fail: i64,
    /// Combined mode bits of every access in this entry (includes `MODE_ISOLATED`).
    pub modes: Mode,
    /// Most entries a single provider query returned, only when attributable.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub items: Option<i64>,
    /// A query may have returned something, whether or not `items` tells
    /// how much.
    #[serde(skip)]
    returned: bool,
    /// When the first and the last of the files read were opened, if known.
    #[serde(skip)]
    opened: Option<(i64, i64)>,
    /// Primary top-level shared-storage directory for user files, when inside one.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folder: Option<String>,
    /// Up to 3 top-level shared-storage folders for user files, most-touched first.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folders: Option<Vec<String>>,
    /// Total distinct top-level shared-storage folders touched by this entry.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folder_count: Option<usize>,
    /// Representative path for files, provider URIs and topicless records.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sample_path: Option<String>,
    /// Bounded list of subjects and counts: up to 64 for `SUBJECTS_LISTED`
    /// topics (clipboard, sensors), or up to 12 preview items for detail-bearing
    /// topics and shared-storage bursts (opened files sorted before looked-for paths).
    #[serde(skip_serializing_if = "Option::is_none")]
    pub subjects: Option<Vec<SubjectCount>>,
    /// True when `subjects` was truncated to its per-entry cap.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub subjects_truncated: bool,
    /// The app's isolation was in force every time, so it got nothing.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub withheld: bool,
}

/// Input parameters for [`app_timeline`].
#[derive(Clone, Debug)]
pub struct AppTimelineQuery<'a> {
    pub uid: u32,
    pub since: i64,
    pub until: i64,
    pub cursor: Option<&'a str>,
    pub limit: u16,
    pub include_activity: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct OverflowKey {
    pub(super) last_ts: i64,
    pub(super) path_id: i64,
    pub(super) mode: Mode,
    pub(super) anchor_fp: u64,
    pub(super) prefix_count: u64,
    pub(super) prefix_a: u64,
    pub(super) prefix_b: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CursorPos {
    /// Start from the newest populated hour `<= hour`.
    Hour(i64),
    /// Resume inside an ordinary hour at entry index `offset` if `fingerprint`
    /// still matches.
    WithinHour {
        hour: i64,
        offset: usize,
        fingerprint: u64,
    },
    /// Resume inside an oversized hour strictly after `key`.
    Overflow { hour: i64, key: OverflowKey },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Cursor {
    uid: u32,
    since: i64,
    until: i64,
    pos: CursorPos,
}

pub(super) fn hour_start(hour: i64) -> i64 {
    hour.saturating_mul(HOUR)
}

pub(super) fn hour_bounds(hour: i64) -> anyhow::Result<(i64, i64)> {
    let start = hour
        .checked_mul(HOUR)
        .ok_or_else(|| anyhow::anyhow!("hour out of range"))?;
    let end = hour
        .checked_add(1)
        .and_then(|next| next.checked_mul(HOUR))
        .ok_or_else(|| anyhow::anyhow!("hour out of range"))?;
    Ok((start, end))
}

pub(super) fn is_clipped_hour(hour: i64, since: i64, until: i64) -> bool {
    (since % HOUR != 0 && hour == since / HOUR) || (until % HOUR != 0 && hour == (until - 1) / HOUR)
}

impl Cursor {
    fn encode(self) -> String {
        match self.pos {
            CursorPos::Hour(hour) => {
                format!(
                    "{CURSOR_VERSION}:{}:{}:{}:{hour}:h",
                    self.uid, self.since, self.until
                )
            }
            CursorPos::WithinHour {
                hour,
                offset,
                fingerprint,
            } => format!(
                "{CURSOR_VERSION}:{}:{}:{}:{hour}:o:{offset}:{fingerprint:016x}",
                self.uid, self.since, self.until
            ),
            CursorPos::Overflow { hour, key } => format!(
                "{CURSOR_VERSION}:{}:{}:{}:{hour}:k:{}:{}:{}:{:016x}:{}:{:016x}:{:016x}",
                self.uid,
                self.since,
                self.until,
                key.last_ts,
                key.path_id,
                key.mode,
                key.anchor_fp,
                key.prefix_count,
                key.prefix_a,
                key.prefix_b
            ),
        }
    }

    fn decode(token: &str, expected_uid: u32) -> anyhow::Result<Self> {
        anyhow::ensure!(token.len() <= MAX_CURSOR_LEN, "invalid cursor");
        let parts: Vec<&str> = token.split(':').collect();
        anyhow::ensure!(
            parts.len() >= 6 && parts[0] == CURSOR_VERSION,
            "invalid cursor"
        );
        let uid: u32 = parse_field(parts[1])?;
        anyhow::ensure!(uid == expected_uid, "invalid cursor");
        let since: i64 = parse_field(parts[2])?;
        let until: i64 = parse_field(parts[3])?;
        let hour: i64 = parse_field(parts[4])?;
        anyhow::ensure!(
            since >= 0 && until > since && until <= MAX_VALID_TS,
            "invalid cursor"
        );
        let min_hour = since / HOUR;
        let max_hour = (until - 1) / HOUR;
        anyhow::ensure!((min_hour..=max_hour).contains(&hour), "invalid cursor");
        let pos = decode_cursor_pos(&parts, hour, since, until)?;
        let parsed = Self {
            uid,
            since,
            until,
            pos,
        };
        anyhow::ensure!(parsed.encode() == token, "invalid cursor");
        Ok(parsed)
    }
}

fn parse_field<T: std::str::FromStr>(raw: &str) -> anyhow::Result<T> {
    raw.parse().map_err(|_| anyhow::anyhow!("invalid cursor"))
}

fn parse_hex_u64(raw: &str) -> anyhow::Result<u64> {
    anyhow::ensure!(raw.len() == 16, "invalid cursor");
    u64::from_str_radix(raw, 16).map_err(|_| anyhow::anyhow!("invalid cursor"))
}

fn decode_cursor_pos(
    parts: &[&str],
    hour: i64,
    since: i64,
    until: i64,
) -> anyhow::Result<CursorPos> {
    match parts[5] {
        "h" if parts.len() == 6 => Ok(CursorPos::Hour(hour)),
        "o" if parts.len() == 8 => {
            let offset: usize = parse_field(parts[6])?;
            let fingerprint = parse_hex_u64(parts[7])?;
            anyhow::ensure!(offset > 0, "invalid cursor");
            Ok(CursorPos::WithinHour {
                hour,
                offset,
                fingerprint,
            })
        }
        "k" if parts.len() == 13 => {
            let last_ts: i64 = parse_field(parts[6])?;
            let path_id: i64 = parse_field(parts[7])?;
            let mode: Mode = parse_field(parts[8])?;
            let anchor_fp = parse_hex_u64(parts[9])?;
            let prefix_count: u64 = parse_field(parts[10])?;
            let prefix_a = parse_hex_u64(parts[11])?;
            let prefix_b = parse_hex_u64(parts[12])?;
            let (h_lo, h_hi) = hour_bounds(hour)?;
            let eff_min = since.max(h_lo);
            let eff_max = until.min(h_hi);
            anyhow::ensure!(
                path_id > 0 && prefix_count > 0 && last_ts >= eff_min && last_ts < eff_max,
                "invalid cursor"
            );
            Ok(CursorPos::Overflow {
                hour,
                key: OverflowKey {
                    last_ts,
                    path_id,
                    mode,
                    anchor_fp,
                    prefix_count,
                    prefix_a,
                    prefix_b,
                },
            })
        }
        _ => anyhow::bail!("invalid cursor"),
    }
}

/// Zero-allocation byte counter for exact compact UTF-8 JSON sizing.
struct CountingWriter(usize);

impl io::Write for CountingWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0 = self.0.saturating_add(buf.len());
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn json_byte_len(value: &impl Serialize) -> anyhow::Result<usize> {
    let mut counter = CountingWriter(0);
    serde_json::to_writer(&mut counter, value)?;
    Ok(counter.0)
}

#[derive(Serialize)]
struct EnvelopeOverhead<'a> {
    since: i64,
    until: i64,
    entries: &'a [()],
    next_cursor: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    activity: Option<&'a [ActivityBucket]>,
}

fn response_overhead_bytes(
    uid: u32,
    since: i64,
    until: i64,
    activity: Option<&[ActivityBucket]>,
) -> anyhow::Result<usize> {
    let worst_cursor = Cursor {
        uid,
        since,
        until,
        pos: CursorPos::Overflow {
            hour: (until - 1) / HOUR,
            key: OverflowKey {
                last_ts: until - 1,
                path_id: i64::MAX,
                mode: Mode::MAX,
                anchor_fp: u64::MAX,
                prefix_count: u64::MAX,
                prefix_a: u64::MAX,
                prefix_b: u64::MAX,
            },
        },
    }
    .encode();
    json_byte_len(&EnvelopeOverhead {
        since,
        until,
        entries: &[],
        next_cursor: &worst_cursor,
        activity,
    })
}

pub(super) struct PageBudget {
    limit: usize,
    max_bytes: usize,
    bytes: usize,
    pub(super) entries: Vec<AppTimelineRow>,
    uid: u32,
    in_force: InForce,
}

impl PageBudget {
    fn new(limit: usize, max_bytes: usize, uid: u32, in_force: InForce) -> Self {
        Self {
            limit,
            max_bytes,
            bytes: 0,
            entries: Vec::with_capacity(limit.min(128)),
            uid,
            in_force,
        }
    }

    pub(super) fn remaining_slots(&self) -> usize {
        self.limit.saturating_sub(self.entries.len())
    }

    pub(super) fn is_full(&self) -> bool {
        self.entries.len() >= self.limit || self.bytes >= self.max_bytes
    }

    /// Append `row` if within both entry and byte caps (the first entry on a
    /// page is always accepted so pagination guarantees forward progress).
    pub(super) fn try_push(&mut self, mut row: AppTimelineRow) -> anyhow::Result<bool> {
        if self.entries.len() >= self.limit {
            return Ok(false);
        }
        row.withheld = was_withheld(&self.in_force, self.uid, &row);
        let encoded = json_byte_len(&row)? + usize::from(!self.entries.is_empty());
        if !self.entries.is_empty() && self.bytes.saturating_add(encoded) > self.max_bytes {
            return Ok(false);
        }
        self.bytes = self.bytes.saturating_add(encoded);
        self.entries.push(row);
        Ok(true)
    }
}

/// An entry covers an hour at most, so what was in force from its first to
/// its last access was so all the time. That files were looked for before says
/// nothing about those opened.
fn was_withheld(in_force: &InForce, uid: u32, row: &AppTimelineRow) -> bool {
    let Some(cat) = Category::parse(&row.cat) else {
        return false;
    };
    let (first_ts, last_ts) = row.opened.unwrap_or((row.first_ts, row.last_ts));
    let held = in_force.during(&Accesses {
        uid,
        cat,
        ok: row.ok,
        items: i64::from(row.returned),
        first_ts,
        last_ts,
    });
    if held == 0 {
        return false;
    }
    let keeps = |path: &str| {
        in_force
            .items_of(uid, cat, path, row.topic, row.modes)
            .is_some_and(|items| held & items != 0)
    };
    match row.subjects.as_deref() {
        Some(subjects @ [_, ..]) => subjects.iter().any(|subject| keeps(&subject.path)),
        _ => keeps(row.sample_path.as_deref().unwrap_or_default()),
    }
}

/// Seek to the highest hour `<= max_hour` (and `>= since / HOUR`) with at least
/// one `access` row overlapping `[since, until)`.
fn next_populated_hour(
    conn: &Connection,
    uid: u32,
    since: i64,
    until: i64,
    max_hour: i64,
) -> anyhow::Result<Option<i64>> {
    let mut newest = conn.prepare_cached(
        "SELECT max(hour) FROM usage_bucket WHERE uid = ?1 AND hour >= ?2 AND hour <= ?3",
    )?;
    // The rows of a clipped hour can all be outside the range.
    let mut overlapping = conn.prepare_cached(
        "SELECT 1 FROM access
         WHERE hour = ?1 AND uid = ?2 AND +last_ts >= ?3 AND first_ts < ?4
         LIMIT 1",
    )?;
    let min_hour = since / HOUR;
    let mut cap = max_hour.min((until - 1) / HOUR);
    while cap >= min_hour {
        let hour: Option<i64> = newest.query_row(params![uid, min_hour, cap], |r| r.get(0))?;
        let Some(hour) = hour else { break };
        if overlapping.exists(params![hour, uid, since, until])? {
            return Ok(Some(hour));
        }
        cap = hour - 1;
    }
    Ok(None)
}

/// Find the next older hour `<= max_hour` that is guaranteed to yield at least
/// one reportable entry. Complete hours always do; a clipped boundary hour is
/// verified with the same evidence rules.
fn find_next_reportable_hour(
    conn: &Connection,
    uid: u32,
    since: i64,
    until: i64,
    mut max_hour: i64,
) -> anyhow::Result<Option<i64>> {
    while let Some(hour) = next_populated_hour(conn, uid, since, until, max_hour)? {
        if !is_clipped_hour(hour, since, until) {
            return Ok(Some(hour));
        }
        // Isolation divides the entries, and makes none.
        match expand_hour(conn, uid, hour, since, until, &InForce::default())? {
            ExpandOutcome::Normal { entries, .. } if entries.is_empty() => {
                if hour == 0 {
                    return Ok(None);
                }
                max_hour = hour - 1;
            }
            ExpandOutcome::Normal { .. } => return Ok(Some(hour)),
            ExpandOutcome::Oversized => {
                if has_any_clipped_reportable(conn, uid, hour, since, until)? {
                    return Ok(Some(hour));
                }
                if hour == 0 {
                    return Ok(None);
                }
                max_hour = hour - 1;
            }
        }
    }
    Ok(None)
}

/// One app's chronological activity, most recent first, bounded by entry count
/// and complete encoded byte size. Runs within a single read transaction
/// released before returning.
pub fn app_timeline(reader: &Reader, query: AppTimelineQuery<'_>) -> anyhow::Result<AppTimeline> {
    app_timeline_internal(reader, query, MAX_RESPONSE_BYTES, || {})
}

struct PageContext<'a> {
    conn: &'a Connection,
    uid: u32,
    since: i64,
    until: i64,
}

impl PageContext<'_> {
    fn run(
        &self,
        start: CursorPos,
        budget: &mut PageBudget,
    ) -> anyhow::Result<Result<Option<CursorPos>, ()>> {
        let mut pos = Some(start);
        let mut next_pos: Option<CursorPos> = None;
        while let Some(step) = pos.take() {
            match step {
                CursorPos::WithinHour {
                    hour,
                    offset,
                    fingerprint,
                } => match self.expand(hour, budget)? {
                    ExpandOutcome::Normal {
                        entries,
                        fingerprint: live_fp,
                    } if live_fp == fingerprint && offset > 0 && offset < entries.len() => {
                        next_pos =
                            self.consume_normal(hour, entries, offset, live_fp, budget, &mut pos)?;
                    }
                    _ => return Ok(Err(())),
                },
                CursorPos::Overflow { hour, key } => {
                    if !verify_overflow_cursor(
                        self.conn, self.uid, hour, self.since, self.until, key,
                    )? {
                        return Ok(Err(()));
                    }
                    match self.consume_overflow(hour, Some(key), budget, &mut pos)? {
                        Ok(next) => next_pos = next,
                        Err(()) => return Ok(Err(())),
                    }
                }
                CursorPos::Hour(max_hour) => {
                    let Some(hour) =
                        next_populated_hour(self.conn, self.uid, self.since, self.until, max_hour)?
                    else {
                        break;
                    };
                    match self.expand(hour, budget)? {
                        ExpandOutcome::Normal {
                            entries,
                            fingerprint,
                        } => {
                            next_pos = self.consume_normal(
                                hour,
                                entries,
                                0,
                                fingerprint,
                                budget,
                                &mut pos,
                            )?;
                        }
                        ExpandOutcome::Oversized => {
                            match self.consume_overflow(hour, None, budget, &mut pos)? {
                                Ok(next) => next_pos = next,
                                Err(()) => return Ok(Err(())),
                            }
                        }
                    }
                }
            }
        }
        Ok(Ok(next_pos))
    }

    fn expand(&self, hour: i64, budget: &PageBudget) -> anyhow::Result<ExpandOutcome> {
        let in_force = &budget.in_force;
        expand_hour(self.conn, self.uid, hour, self.since, self.until, in_force)
    }

    fn consume_normal(
        &self,
        hour: i64,
        entries: Vec<AppTimelineRow>,
        offset: usize,
        fingerprint: u64,
        budget: &mut PageBudget,
        next_step: &mut Option<CursorPos>,
    ) -> anyhow::Result<Option<CursorPos>> {
        let total = entries.len();
        let mut consumed = offset;
        for row in entries.into_iter().skip(offset) {
            if !budget.try_push(row)? {
                return Ok(Some(if consumed == 0 {
                    CursorPos::Hour(hour)
                } else {
                    CursorPos::WithinHour {
                        hour,
                        offset: consumed,
                        fingerprint,
                    }
                }));
            }
            consumed += 1;
            if budget.is_full() && consumed < total {
                return Ok(Some(CursorPos::WithinHour {
                    hour,
                    offset: consumed,
                    fingerprint,
                }));
            }
        }
        self.advance_after(hour, budget, next_step)
    }

    fn consume_overflow(
        &self,
        hour: i64,
        resume: Option<OverflowKey>,
        budget: &mut PageBudget,
        next_step: &mut Option<CursorPos>,
    ) -> anyhow::Result<Result<Option<CursorPos>, ()>> {
        match stream_overflow_hour(
            self.conn, self.uid, hour, self.since, self.until, resume, budget,
        )? {
            OverflowResult::StartOfHour => Ok(Ok(Some(CursorPos::Hour(hour)))),
            OverflowResult::ResumeAfter(key) => Ok(Ok(Some(CursorPos::Overflow { hour, key }))),
            OverflowResult::FinishedHour => Ok(Ok(self.advance_after(hour, budget, next_step)?)),
            OverflowResult::Stale => Ok(Err(())),
        }
    }

    fn advance_after(
        &self,
        finished_hour: i64,
        budget: &PageBudget,
        next_step: &mut Option<CursorPos>,
    ) -> anyhow::Result<Option<CursorPos>> {
        if finished_hour == 0 {
            return Ok(None);
        }
        if budget.is_full() {
            return Ok(find_next_reportable_hour(
                self.conn,
                self.uid,
                self.since,
                self.until,
                finished_hour - 1,
            )?
            .map(CursorPos::Hour));
        }
        *next_step = Some(CursorPos::Hour(finished_hour - 1));
        Ok(None)
    }
}

fn app_timeline_internal(
    reader: &Reader,
    query: AppTimelineQuery<'_>,
    max_bytes: usize,
    after_activity: impl FnOnce(),
) -> anyhow::Result<AppTimeline> {
    reader.require_split_schema()?;
    anyhow::ensure!(
        (1..=MAX_LIMIT).contains(&query.limit),
        "limit must be between 1 and {MAX_LIMIT}"
    );
    let (since, until, start_pos) = match query.cursor {
        Some(token) => {
            let parsed = Cursor::decode(token, query.uid)?;
            (parsed.since, parsed.until, parsed.pos)
        }
        None => {
            anyhow::ensure!(
                query.since >= 0 && query.until > query.since && query.until <= MAX_VALID_TS,
                "invalid period"
            );
            let max_hour = (query.until - 1) / HOUR;
            (query.since, query.until, CursorPos::Hour(max_hour))
        }
    };

    // Single read snapshot for activity, expansion and lookahead; released
    // when `tx` drops before JSON serialization.
    let tx = reader.connection().unchecked_transaction()?;
    let activity = if query.include_activity {
        Some(read_activity(&tx, query.uid, since, until)?)
    } else {
        None
    };
    after_activity();

    let overhead = response_overhead_bytes(query.uid, since, until, activity.as_deref())?;
    let entry_budget = max_bytes.saturating_sub(overhead);
    let mut budget = PageBudget::new(
        usize::from(query.limit),
        entry_budget,
        query.uid,
        InForce::of(reader),
    );
    let ctx = PageContext {
        conn: &tx,
        uid: query.uid,
        since,
        until,
    };
    let page_result = ctx.run(start_pos, &mut budget)?;
    drop(tx);

    match page_result {
        Err(()) => Ok(AppTimeline {
            since,
            until,
            entries: Vec::new(),
            next_cursor: None,
            stale_cursor: true,
            activity,
        }),
        Ok(next_pos) => Ok(AppTimeline {
            since,
            until,
            entries: budget.entries,
            next_cursor: next_pos.map(|pos| {
                Cursor {
                    uid: query.uid,
                    since,
                    until,
                    pos,
                }
                .encode()
            }),
            stale_cursor: false,
            activity,
        }),
    }
}

#[cfg(test)]
mod tests;
