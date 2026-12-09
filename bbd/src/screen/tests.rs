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

use super::*;
use crate::record::ScreenKind::{Capture, Display, Grant, Reading};

fn row(uid: u32, kind: ScreenKind, key: i64, start_ts: i64, end_ts: Option<i64>) -> ScreenSession {
    ScreenSession {
        uid,
        kind,
        key,
        start_ts,
        end_ts,
    }
}

fn item(kind: ScreenKind, key: i64, start: Option<i64>, end: Option<i64>) -> Item {
    Item {
        kind,
        uid: 10100,
        key,
        start,
        end,
    }
}

fn snapshot(items: Vec<Item>) -> Snapshot {
    Snapshot {
        items,
        watching: vec![Capture, Display, Grant],
    }
}

#[test]
fn parses_rows_and_skips_the_others() {
    let output = "10100\tcom.a\tandroid:camera\t1700000100000\t-1\n\
        screen\twatching\tcapture,display,unknown\n\
        screen\tcapture\t10100\t0\t1700000100500\t-1\n\
        screen\tdisplay\t10200\t7\t-1\t1700000300000\n\
        screen\tgrant\t10300\t0\t-1\t-1\n\
        screen\treading\t10100\t0\t1\t2\n\
        screen\tcapture\tbroken\n";
    assert_eq!(
        parse(output),
        Some(Snapshot {
            items: vec![
                Item {
                    kind: Capture,
                    uid: 10100,
                    key: 0,
                    start: Some(1_700_000_100),
                    end: None,
                },
                Item {
                    kind: Display,
                    uid: 10200,
                    key: 7,
                    start: None,
                    end: Some(1_700_000_300),
                },
                Item {
                    kind: Grant,
                    uid: 10300,
                    key: 0,
                    start: None,
                    end: None,
                },
            ],
            watching: vec![Capture, Display],
        })
    );
}

#[test]
fn a_reading_without_the_watching_row_is_not_a_screen_reading() {
    assert_eq!(parse("10100\tcom.a\tandroid:camera\t1\t-1\n"), None);
    assert_eq!(
        parse("screen\twatching\t\n"),
        Some(Snapshot::default()),
        "a helper that watches nothing still says so"
    );
}

#[test]
fn a_period_is_written_when_it_starts_and_when_it_ends() {
    let mut tracker = Tracker::default();
    let started = snapshot(vec![item(Capture, 0, Some(100), None)]);
    assert_eq!(
        tracker.take(&started, 130),
        [row(10100, Capture, 0, 100, None)]
    );
    // Still in force: nothing to write.
    assert!(tracker.take(&started, 160).is_empty());
    let stopped = snapshot(vec![item(Capture, 0, Some(100), Some(170))]);
    assert_eq!(
        tracker.take(&stopped, 190),
        [row(10100, Capture, 0, 100, Some(170))]
    );
    assert!(tracker.take(&snapshot(vec![]), 220).is_empty());
}

#[test]
fn a_period_between_two_readings_is_kept() {
    let mut tracker = Tracker::default();
    let brief = snapshot(vec![item(Display, 3, Some(100), Some(104))]);
    assert_eq!(
        tracker.take(&brief, 130),
        [row(10100, Display, 3, 100, Some(104))]
    );
}

#[test]
fn a_period_missing_from_a_reading_ended_when_last_seen() {
    let mut tracker = Tracker::default();
    tracker.take(&snapshot(vec![item(Display, 3, Some(100), None)]), 130);
    tracker.take(&snapshot(vec![item(Display, 3, Some(100), None)]), 160);
    assert_eq!(
        tracker.take(&snapshot(vec![]), 190),
        [row(10100, Display, 3, 100, Some(160))]
    );
}

#[test]
fn a_new_period_of_the_same_key_ends_the_previous_one() {
    let mut tracker = Tracker::default();
    tracker.take(&snapshot(vec![item(Capture, 0, Some(100), None)]), 130);
    // Stopped and started again between two readings.
    let again = snapshot(vec![
        item(Capture, 0, Some(100), Some(140)),
        item(Capture, 0, Some(150), None),
    ]);
    assert_eq!(
        tracker.take(&again, 160),
        [
            row(10100, Capture, 0, 100, Some(140)),
            row(10100, Capture, 0, 150, None),
        ]
    );
    // A start after the period was last seen, without its end: the earlier
    // period ended unseen.
    let later = snapshot(vec![item(Capture, 0, Some(200), None)]);
    assert_eq!(
        tracker.take(&later, 210),
        [
            row(10100, Capture, 0, 150, Some(160)),
            row(10100, Capture, 0, 200, None),
        ]
    );
}

#[test]
fn a_restarted_helper_does_not_split_a_period() {
    let mut tracker = Tracker::default();
    tracker.take(&snapshot(vec![item(Grant, 0, None, None)]), 100);
    // The helper found it in force again when it came back.
    assert!(
        tracker
            .take(&snapshot(vec![item(Grant, 0, None, None)]), 400)
            .is_empty()
    );
    assert_eq!(
        tracker.take(&snapshot(vec![item(Grant, 0, None, Some(450))]), 460),
        [row(10100, Grant, 0, 100, Some(450))]
    );
}

#[test]
fn periods_left_open_go_on_or_end_when_the_previous_run_was_last_up() {
    let mut tracker = Tracker::adopt(
        vec![
            row(10100, Capture, 0, 100, None),
            row(10100, Display, 3, 120, None),
            row(10100, Display, 4, 90, Some(95)),
        ],
        200,
    );
    let first = snapshot(vec![item(Capture, 0, None, None)]);
    assert_eq!(
        tracker.take(&first, 300),
        [row(10100, Display, 3, 120, Some(200))]
    );
}

#[test]
fn absence_closes_only_periods_of_kinds_watched_in_the_snapshot() {
    let mut tracker = Tracker::adopt(
        vec![
            row(10100, Display, 3, 120, None),
            row(10100, Capture, 0, 150, None),
        ],
        200,
    );
    let partial = Snapshot {
        watching: vec![Capture],
        items: vec![],
    };
    assert_eq!(
        tracker.take(&partial, 300),
        [row(10100, Capture, 0, 150, Some(200))]
    );
    assert_eq!(
        tracker.take(&snapshot(vec![]), 330),
        [row(10100, Display, 3, 120, Some(200))]
    );
}

#[test]
fn reading_is_one_period_while_uses_follow_closely() {
    let mut tracker = Tracker::default();
    assert_eq!(
        tracker.read(10100, 1000),
        (row(10100, Reading, 0, 1000, Some(1000)), true)
    );
    assert_eq!(
        tracker.read(10100, 1030),
        (row(10100, Reading, 0, 1000, Some(1030)), false)
    );
    assert_eq!(
        tracker.read(10100, 1065),
        (row(10100, Reading, 0, 1000, Some(1065)), false)
    );
    // Another app's uses are its own.
    assert!(tracker.read(10200, 1070).1);
    // After an hour without a use, another period.
    assert_eq!(
        tracker.read(10100, 1065 + 3600),
        (row(10100, Reading, 0, 4665, Some(4665)), true)
    );
}

#[test]
fn reading_is_stored_as_the_use_of_its_op() {
    assert_eq!(
        READING_SUBJECT,
        format!("{}{READING_OP}", crate::appops::SCHEME)
    );
    assert!(crate::appops::ops().any(|op| op == READING_OP));
    assert!(crate::appops::unwatched().any(|op| op == READING_OP));
    assert_eq!(
        crate::rules::topic_of(READING_SUBJECT),
        Some(crate::topic::SCREEN_READING)
    );
}
