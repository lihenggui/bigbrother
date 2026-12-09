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

//! What apps did with the screen, kept as periods (`screen_session`).
//!
//! - A capture is a screen capture the user let an app have
//!   (MediaProjection): from when the system started it to when it stopped
//!   it, as the system tells its watchers.
//! - A display is a virtual display an app made, from when the display
//!   manager added it to when it removed it. Unless the app also has a
//!   capture or a system permission, the display holds only what the app
//!   draws on it.
//! - Reading is an accessibility service of the app receiving screen
//!   information or key presses. Android notes `android:access_accessibility`
//!   for events sent to the service, window reads, screenshots and key
//!   events. Uses close together make one period (see [`continues`]).
//!   Only the latest use is known at
//!   each reading of the app ops, about every 30 seconds while the device
//!   is in use, so a period starts at the first use seen.
//! - A grant is an app's permission to have a capture without asking the
//!   user (`android:project_media` allowed), kept as the period it was in
//!   force.
//!
//! Captures, displays and grants come from the framework helper, with the
//! permission uses: what is in force, and since when if the helper saw it
//! begin, and what ended since the previous reading, and when. One that a
//! reading no longer has, without its end, ended when it was last seen.
//! Periods a previous run left open go on if the first reading still has
//! them, and otherwise ended when that run was last known to be up.
//! A reboot also ends open captures and displays.
//!
//! The calls that ask for a capture and make a display are recorded as
//! calls (`binder`). Reading is recorded once per period, at its start, as
//! the use of the op.

use std::collections::{HashMap, HashSet};

use crate::record::{ScreenKind, ScreenSession};

/// Start of a helper row about the screen.
const ROW: &str = "screen\t";
/// The row naming the kinds the helper watches.
const WATCHING: &str = "watching";

/// The app op Android notes for accessibility access.
pub const READING_OP: &str = "android:access_accessibility";
/// A use of [`READING_OP`] as stored.
pub const READING_SUBJECT: &str = "appop:android:access_accessibility";

/// Something in force, or that ended, as the helper saw it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Item {
    pub kind: ScreenKind,
    pub uid: u32,
    pub key: i64,
    /// Unix time in seconds. `None` if it was in force before the helper
    /// began watching.
    pub start: Option<i64>,
    /// `None` while in force.
    pub end: Option<i64>,
}

/// One reading of the screen from the helper.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Snapshot {
    pub items: Vec<Item>,
    /// The kinds the helper could watch on this device.
    pub watching: Vec<ScreenKind>,
}

impl Snapshot {
    /// Whether the helper watches every kind it reports.
    pub fn complete(&self) -> bool {
        [ScreenKind::Capture, ScreenKind::Display, ScreenKind::Grant]
            .iter()
            .all(|kind| self.watching.contains(kind))
    }
}

/// Parse the screen rows of a helper reading, tab separated:
/// `screen <kind> <uid> <key> <start ms, -1 if unknown> <end ms, -1 if in force>`
/// and `screen watching <kind>,<kind>...`. `None` if it has no
/// `watching` row: a helper that does not watch the screen.
pub fn parse(output: &str) -> Option<Snapshot> {
    let mut snapshot = Snapshot::default();
    let mut watched = false;
    for row in output.lines().filter_map(|line| line.strip_prefix(ROW)) {
        let mut fields = row.split('\t');
        let Some(name) = fields.next() else {
            continue;
        };
        if name == WATCHING {
            watched = true;
            snapshot.watching = fields
                .next()
                .unwrap_or_default()
                .split(',')
                .filter_map(ScreenKind::parse)
                .collect();
            continue;
        }
        if let Some(item) = parse_item(name, fields) {
            snapshot.items.push(item);
        }
    }
    watched.then_some(snapshot)
}

fn parse_item<'a>(name: &str, mut fields: impl Iterator<Item = &'a str>) -> Option<Item> {
    let kind = ScreenKind::parse(name).filter(|kind| *kind != ScreenKind::Reading)?;
    let uid = fields.next()?.parse().ok()?;
    let key = fields.next()?.parse().ok()?;
    let time = |ms: i64| (ms >= 0).then_some(ms / 1000);
    let start = time(fields.next()?.parse().ok()?);
    let end = time(fields.next()?.parse().ok()?);
    Some(Item {
        kind,
        uid,
        key,
        start,
        end,
    })
}

/// Whether a use of [`READING_OP`] at `ts` goes on with the reading period
/// whose latest use was at `last`, rather than starting another.
///
/// The uses seen are one per reading of the app ops, the latest of all
/// since the previous reading: about every 30 seconds while the device is
/// in use, never when nothing happens on the screen.
fn continues(last: i64, ts: i64) -> bool {
    ts.saturating_sub(last) <= READING_PAUSE
}

/// The longest pause in the uses seen that a reading period goes on
/// through, in seconds: a few readings of the app ops, so that a reading
/// the daemon skips while nothing else happens does not split a period,
/// and short enough that two uses of the device minutes apart are two.
pub const READING_PAUSE: i64 = 120;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct Key {
    uid: u32,
    kind: ScreenKind,
    key: i64,
}

#[derive(Clone, Copy)]
struct Open {
    start: i64,
    /// When it was last known in force.
    seen: i64,
}

/// A reading period: its first and latest use.
#[derive(Clone, Copy)]
struct Period {
    start: i64,
    last: i64,
}

/// Turns helper readings and accessibility uses into periods to write.
#[derive(Default)]
pub struct Tracker {
    open: HashMap<Key, Open>,
    reading: HashMap<u32, Period>,
}

impl Tracker {
    /// Take over the periods a previous run left open, as last known in
    /// force at `last_up`, and continue recently sampled reading periods.
    pub fn adopt(rows: Vec<ScreenSession>, last_up: i64) -> Self {
        let mut tracker = Self::default();
        for row in rows {
            if let Some(last) = row.end_ts {
                if row.kind == ScreenKind::Reading {
                    tracker.reading.insert(
                        row.uid,
                        Period {
                            start: row.start_ts,
                            last,
                        },
                    );
                }
                continue;
            }
            tracker.open.insert(
                Key {
                    uid: row.uid,
                    kind: row.kind,
                    key: row.key,
                },
                Open {
                    start: row.start_ts,
                    seen: last_up.max(row.start_ts),
                },
            );
        }
        tracker
    }

    /// The periods a helper reading at `now` starts, ends or goes on with.
    pub fn take(&mut self, snapshot: &Snapshot, now: i64) -> Vec<ScreenSession> {
        let mut writes = Vec::new();
        let mut present = HashSet::new();
        // Ended first: a period that ended and another of the same key that
        // began between two readings are told apart by their times.
        let (ended, in_force): (Vec<_>, Vec<_>) =
            snapshot.items.iter().partition(|item| item.end.is_some());
        for item in ended {
            self.ended(item, &mut writes);
        }
        for item in in_force {
            let key = key_of(item);
            present.insert(key);
            self.in_force(key, item.start, now, &mut writes);
        }
        self.open.retain(|key, open| {
            let gone = snapshot.watching.contains(&key.kind) && !present.contains(key);
            if gone {
                writes.push(session(*key, open.start, Some(open.seen)));
            }
            !gone
        });
        writes
    }

    fn ended(&mut self, item: &Item, writes: &mut Vec<ScreenSession>) {
        let key = key_of(item);
        let end = item.end.expect("partitioned on it");
        if let Some(open) = self.open.remove(&key) {
            if item.start.is_none_or(|start| start <= open.seen) {
                writes.push(session(key, open.start, Some(end.max(open.start))));
                return;
            }
            // Another period of the same key, which ended before this one began.
            writes.push(session(key, open.start, Some(open.seen)));
        }
        let start = item.start.unwrap_or(end).min(end);
        writes.push(session(key, start, Some(end)));
    }

    fn in_force(
        &mut self,
        key: Key,
        start: Option<i64>,
        now: i64,
        writes: &mut Vec<ScreenSession>,
    ) {
        if let Some(open) = self.open.get_mut(&key) {
            if start.is_none_or(|start| start <= open.seen) {
                open.seen = now;
                return;
            }
            writes.push(session(key, open.start, Some(open.seen)));
        }
        let start = start.unwrap_or(now).min(now);
        self.open.insert(key, Open { start, seen: now });
        writes.push(session(key, start, None));
    }

    /// Take in a use of [`READING_OP`] by `uid` at `ts`: the reading period
    /// to write, and whether it is a new one.
    pub fn read(&mut self, uid: u32, ts: i64) -> (ScreenSession, bool) {
        let key = Key {
            uid,
            kind: ScreenKind::Reading,
            key: 0,
        };
        match self.reading.get_mut(&uid) {
            Some(period) if continues(period.last, ts) => {
                period.last = period.last.max(ts);
                (session(key, period.start, Some(period.last)), false)
            }
            _ => {
                self.reading.insert(
                    uid,
                    Period {
                        start: ts,
                        last: ts,
                    },
                );
                (session(key, ts, Some(ts)), true)
            }
        }
    }
}

fn key_of(item: &Item) -> Key {
    Key {
        uid: item.uid,
        kind: item.kind,
        key: item.key,
    }
}

fn session(key: Key, start_ts: i64, end_ts: Option<i64>) -> ScreenSession {
    ScreenSession {
        uid: key.uid,
        kind: key.kind,
        key: key.key,
        start_ts,
        end_ts,
    }
}

#[cfg(test)]
mod tests;
