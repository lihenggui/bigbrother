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

//! Per-key evidence resolution for `app_timeline`: reconcile hourly `access`
//! aggregates with surviving per-second observations (inline `implicit = 1`
//! or decoded `detail` blobs) under whole-hour, boundary-clipped, and
//! partially evicted states.

/// One per-second observation decoded from `detail` or an `implicit = 1` row.
#[derive(Clone, Copy, Debug)]
pub(super) struct SecondObs {
    pub(super) ts: i64,
    pub(super) ok: i64,
    pub(super) fail: i64,
}

/// Whether a source key's hourly provider `items` max can be attributed to a
/// burst or hourly group.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum ItemsAttribution {
    /// Source key recorded no item count (`items <= 0`).
    None,
    /// Whole-hour key with positive `items`; attributable when kept in one entry.
    Whole(i64),
    /// Clipped key with positive `items`; actual in-range maximum is unknown, so
    /// any entry containing this key must omit `items`.
    Ambiguous,
}

impl ItemsAttribution {
    pub(super) fn into_single_row_items(self) -> Option<i64> {
        match self {
            Self::Whole(n) => Some(n),
            Self::None | Self::Ambiguous => None,
        }
    }
}

/// Authoritative contribution of one `(hour, uid, path_id, mode)` key inside
/// `[since, until)`.
pub(super) enum KeyEvidence {
    /// Complete per-second observations accounting for the key in range.
    Exact {
        seconds: Vec<SecondObs>,
        items: ItemsAttribution,
    },
    /// Hourly aggregate contribution (used when per-second events are missing,
    /// partially evicted, or an access-only clipped endpoint was proven).
    Hourly {
        first_ts: i64,
        last_ts: i64,
        ok: i64,
        fail: i64,
        items: ItemsAttribution,
    },
    /// No observation inside `[since, until)` can be proven.
    None,
}

/// Summary fields of one `(hour, uid, path_id, mode)` `access` row.
#[derive(Clone, Copy, Debug)]
pub(super) struct KeyStats {
    pub(super) first_ts: i64,
    pub(super) last_ts: i64,
    pub(super) ok: i64,
    pub(super) fail: i64,
    pub(super) items: i64,
}

fn events_account_for_whole_key(stats: KeyStats, events: &[SecondObs]) -> bool {
    if events.is_empty() {
        return false;
    }
    let mut sum_ok = 0i64;
    let mut sum_fail = 0i64;
    let mut min_ts = i64::MAX;
    let mut max_ts = i64::MIN;
    for ev in events {
        sum_ok = sum_ok.saturating_add(ev.ok);
        sum_fail = sum_fail.saturating_add(ev.fail);
        min_ts = min_ts.min(ev.ts);
        max_ts = max_ts.max(ev.ts);
    }
    sum_ok == stats.ok
        && sum_fail == stats.fail
        && min_ts == stats.first_ts
        && max_ts == stats.last_ts
}

/// Verify per-key completeness for a whole or clipped `access` row against its
/// surviving in-range observations (`in_range_events`).
///
/// For clipped keys, `clipped_key_complete` indicates whether the key's full
/// hourly observations account for `stats` completely (established in the same
/// decode pass without loading out-of-range observations into expansion caps).
pub(super) fn evaluate_key(
    stats: KeyStats,
    in_range_events: Vec<SecondObs>,
    since: i64,
    until: i64,
    clipped_key_complete: bool,
) -> KeyEvidence {
    let whole = stats.first_ts >= since && stats.last_ts < until;
    if whole {
        let items = if stats.items > 0 {
            ItemsAttribution::Whole(stats.items)
        } else {
            ItemsAttribution::None
        };
        if stats.first_ts == stats.last_ts {
            return KeyEvidence::Exact {
                seconds: vec![SecondObs {
                    ts: stats.first_ts,
                    ok: stats.ok,
                    fail: stats.fail,
                }],
                items,
            };
        }
        if events_account_for_whole_key(stats, &in_range_events) {
            return KeyEvidence::Exact {
                seconds: in_range_events,
                items,
            };
        }
        return KeyEvidence::Hourly {
            first_ts: stats.first_ts,
            last_ts: stats.last_ts,
            ok: stats.ok,
            fail: stats.fail,
            items,
        };
    }

    evaluate_clipped_key(stats, in_range_events, since, until, clipped_key_complete)
}

fn evaluate_clipped_key(
    stats: KeyStats,
    in_range: Vec<SecondObs>,
    since: i64,
    until: i64,
    clipped_key_complete: bool,
) -> KeyEvidence {
    let items = if stats.items > 0 {
        ItemsAttribution::Ambiguous
    } else {
        ItemsAttribution::None
    };
    if clipped_key_complete {
        return if in_range.is_empty() {
            KeyEvidence::None
        } else {
            KeyEvidence::Exact {
                seconds: in_range,
                items,
            }
        };
    }

    // Incomplete or partial clipped evidence: never label as `Exact`. Preserve
    // surviving in-range seconds plus any independently proven, non-duplicated
    // uniform-outcome endpoint inside `[since, until)`.
    let mut sum_ok = 0i64;
    let mut sum_fail = 0i64;
    let mut min_ts = i64::MAX;
    let mut max_ts = i64::MIN;
    for ev in &in_range {
        sum_ok = sum_ok.saturating_add(ev.ok);
        sum_fail = sum_fail.saturating_add(ev.fail);
        min_ts = min_ts.min(ev.ts);
        max_ts = max_ts.max(ev.ts);
    }

    let endpoint = if stats.last_ts >= since && stats.last_ts < until {
        Some(stats.last_ts)
    } else if stats.first_ts >= since && stats.first_ts < until {
        Some(stats.first_ts)
    } else {
        None
    };
    if let Some(ep) = endpoint
        && !in_range.iter().any(|ev| ev.ts == ep)
    {
        if stats.fail == 0 && stats.ok > 0 {
            sum_ok = sum_ok.saturating_add(1).min(stats.ok);
            min_ts = min_ts.min(ep);
            max_ts = max_ts.max(ep);
        } else if stats.ok == 0 && stats.fail > 0 {
            sum_fail = sum_fail.saturating_add(1).min(stats.fail);
            min_ts = min_ts.min(ep);
            max_ts = max_ts.max(ep);
        }
    }

    if sum_ok == 0 && sum_fail == 0 {
        KeyEvidence::None
    } else {
        KeyEvidence::Hourly {
            first_ts: min_ts,
            last_ts: max_ts,
            ok: sum_ok,
            fail: sum_fail,
            items,
        }
    }
}
