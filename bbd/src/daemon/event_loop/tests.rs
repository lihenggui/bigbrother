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

use std::{fs, path::PathBuf, sync::mpsc};

use bb_common::{EV_FILE, EventHeader, FileEvent, PROC_SUPER_MAGIC};

use super::*;
use crate::{
    sensors::Sensors,
    store::{
        Reader,
        net::{NetKey, NetSeen},
    },
};

const APP: u32 = 10100;
const OTHER_APP: u32 = 10200;

struct Fixture {
    dir: PathBuf,
    tracer: Tracer,
    reader: Reader,
}

impl Fixture {
    fn new(test: &str) -> Self {
        let dir =
            std::env::temp_dir().join(format!("bbd-event-loop-{test}-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let list = dir.join("packages.list");
        fs::write(
            &list,
            "com.example.app 10100 0 /data/user/0/com.example.app default none\n",
        )
        .unwrap();
        let db = dir.join("bb.db");
        let tracer = Tracer::new(
            list.to_str().unwrap(),
            Writer::open(&db).unwrap(),
            Sensors::new(|| Ok(String::new())),
            false,
            false,
            false,
        );
        Self {
            dir,
            tracer,
            reader: Reader::open(&db).unwrap(),
        }
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.dir).unwrap();
    }
}

fn permission_uses() -> PermissionUses {
    let (_, initial) = tokio::sync::mpsc::channel(1);
    PermissionUses {
        bridge: Bridge::new(),
        initial,
        tracker: appops::Tracker::new(100),
        screen: screen::Tracker::default(),
        coverage: COVERAGE_PENDING,
        screen_coverage: COVERAGE_PENDING,
        schedule: PollSchedule::default(),
    }
}

#[test]
fn usage_waits_for_activity_or_dirty_and_always_reads_on_query_and_shutdown() {
    let start = Instant::now();
    let later = start + APPOPS_POLL_MIN_INTERVAL;
    let mut schedule = PollSchedule::default();
    let mut count = 0;
    let mut flush = |kind, now, dirty, activity| {
        let wait = schedule.wait(kind, now, dirty, activity);
        count += usize::from(wait.is_some());
        wait
    };
    assert_eq!(flush(FlushKind::Periodic, start, false, 0), None);
    assert_eq!(flush(FlushKind::Periodic, later, false, 0), None);
    assert_eq!(
        flush(FlushKind::Query, later, false, 0),
        Some(USAGE_QUERY_WAIT)
    );
    assert_eq!(flush(FlushKind::Periodic, later, false, 1), None);
    assert_eq!(
        flush(FlushKind::Periodic, later, true, 1),
        Some(USAGE_QUERY_WAIT)
    );
    assert_eq!(
        flush(
            FlushKind::Periodic,
            later + APPOPS_POLL_MIN_INTERVAL,
            false,
            2
        ),
        Some(USAGE_QUERY_WAIT)
    );
    assert_eq!(
        flush(
            FlushKind::Shutdown,
            later + APPOPS_POLL_MIN_INTERVAL,
            false,
            2
        ),
        Some(USAGE_SHUTDOWN_WAIT)
    );
    assert_eq!(count, 4);
}

#[test]
fn permission_readings_update_coverage_and_record_each_new_use_once() {
    let mut f = Fixture::new("permissions");
    let mut permissions = permission_uses();
    f.tracer
        .writer
        .set_meta("coverage_appops", COVERAGE_PENDING)
        .unwrap();

    permissions.ingest(&mut f.tracer, None);
    assert_eq!(f.tracer.writer.meta("coverage_appops").unwrap(), Some(0));

    let reading = "10100\tcom.example.app\tandroid:camera\t101000\t102000";
    for _ in 0..2 {
        permissions.ingest(&mut f.tracer, Some(Usage::parse(reading)));
    }
    f.tracer.writer.flush(&f.tracer.counters, 103).unwrap();
    assert_eq!(f.tracer.writer.meta("coverage_appops").unwrap(), Some(1));
    let rows = f.reader.history(APP, "appop:android:camera", 0).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!((rows[0].ts, rows[0].ok, rows[0].fail), (102, 0, 1));
    assert_eq!((rows[1].ts, rows[1].ok, rows[1].fail), (101, 1, 0));
}

#[test]
fn screen_readings_keep_periods_and_record_reading_once_a_period() {
    let mut f = Fixture::new("screen");
    let mut permissions = permission_uses();
    permissions.ingest(&mut f.tracer, None);
    assert_eq!(f.tracer.writer.meta("coverage_screen").unwrap(), Some(0));

    let first = "screen\twatching\tcapture,display,grant\n\
        screen\tcapture\t10100\t0\t101000\t-1\n\
        screen\tdisplay\t10100\t5\t101500\t102000\n\
        screen\tcapture\t1000\t0\t101000\t-1\n\
        10100\tcom.example.app\tandroid:access_accessibility\t101000\t-1\n";
    permissions.ingest(&mut f.tracer, Some(Usage::parse(first)));
    let later = "screen\twatching\tcapture,display,grant\n\
        10100\tcom.example.app\tandroid:access_accessibility\t131000\t-1\n";
    permissions.ingest(&mut f.tracer, Some(Usage::parse(later)));
    f.tracer.writer.flush(&f.tracer.counters, 140).unwrap();

    assert_eq!(f.tracer.writer.meta("coverage_screen").unwrap(), Some(1));
    let periods = f.reader.screen_sessions(APP, 0).unwrap();
    let periods: Vec<_> = periods
        .iter()
        .map(|p| (p.kind.as_str(), p.start_ts, p.end_ts))
        .collect();
    // The capture ended unseen between the readings: when last seen, the
    // first reading, now. The system's own capture is not kept.
    let [capture, display, reading] = periods[..] else {
        panic!("{periods:?}");
    };
    assert_eq!(display, ("display", 101, Some(102)));
    assert_eq!(reading, ("reading", 101, Some(131)));
    assert_eq!(capture.0, "capture");
    assert!(
        capture.2.is_some_and(|end| end >= now() - 60),
        "{capture:?}"
    );
    assert!(f.reader.screen_sessions(1000, 0).unwrap().is_empty());
    let uses = f
        .reader
        .history(APP, "appop:android:access_accessibility", 0)
        .unwrap();
    assert_eq!(uses.len(), 1, "one record for the period, at its start");
    assert_eq!(uses[0].ts, 101);
}

#[test]
fn a_reply_stashed_during_a_poll_is_applied_before_the_fresh_reply() {
    let mut f = Fixture::new("late-screen");
    let mut permissions = permission_uses();
    permissions.ingest_late(&mut f.tracer);
    permissions
        .bridge
        .stash_late_usage("screen\twatching\tcapture\nscreen\tcapture\t10100\t0\t101000\t-1");
    permissions.ingest_poll(
        &mut f.tracer,
        Ok(Usage::parse(
            "screen\twatching\tcapture\nscreen\tcapture\t10100\t0\t101000\t102000",
        )),
    );
    f.tracer.writer.flush(&f.tracer.counters, 103).unwrap();
    let rows = f.reader.screen_sessions(APP, 0).unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!((rows[0].start_ts, rows[0].end_ts), (101, Some(102)));
}

#[test]
fn restart_continues_the_latest_reading_period_without_a_second_record() {
    let mut f = Fixture::new("resume-reading");
    let mut old = permission_uses();
    for ts in [101, 1000, 1010] {
        old.ingest(
            &mut f.tracer,
            Some(Usage::parse(&format!(
                "10100\tcom.example.app\tandroid:access_accessibility\t{}\t-1",
                ts * 1000
            ))),
        );
    }
    f.tracer.writer.flush(&f.tracer.counters, 1010).unwrap();
    let (_, initial) = tokio::sync::mpsc::channel(1);
    let mut restarted = PermissionUses::start(&f.tracer.writer, Bridge::new(), initial).unwrap();
    for ts in [1010, 1020] {
        restarted.ingest(
            &mut f.tracer,
            Some(Usage::parse(&format!(
                "10100\tcom.example.app\tandroid:access_accessibility\t{}\t-1",
                ts * 1000
            ))),
        );
    }
    f.tracer.writer.flush(&f.tracer.counters, 1021).unwrap();
    let rows = f.reader.screen_sessions(APP, 0).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!((rows[0].start_ts, rows[0].end_ts), (1000, Some(1020)));
    assert_eq!((rows[1].start_ts, rows[1].end_ts), (101, Some(101)));
    let history = f.reader.history(APP, screen::READING_SUBJECT, 0).unwrap();
    assert_eq!(
        history.iter().map(|row| row.ts).collect::<Vec<_>>(),
        [1000, 101]
    );
}

#[test]
fn a_new_boot_ends_open_captures_and_displays_and_keeps_grants() {
    let mut f = Fixture::new("new-screen-boot");
    let start = |writer: &Writer, boot| {
        let (_, initial) = tokio::sync::mpsc::channel(1);
        PermissionUses::start_on_boot(writer, Bridge::new(), initial, Some(boot)).unwrap()
    };
    let output = "screen\twatching\tcapture,display,grant\n\
        screen\tcapture\t10100\t0\t-1\t-1\n\
        screen\tdisplay\t10100\t7\t-1\t-1\n\
        screen\tgrant\t10100\t0\t-1\t-1";
    let snapshot = Usage::parse(output).screen.unwrap();
    let mut before = start(&f.tracer.writer, "first");
    f.tracer.record_screen(before.screen.take(&snapshot, 100));
    f.tracer.writer.flush(&f.tracer.counters, 190).unwrap();
    f.tracer.writer.set_meta("stopped_at", 200).unwrap();

    let mut same_boot = start(&f.tracer.writer, "first");
    assert!(same_boot.screen.take(&snapshot, 250).is_empty());

    let mut restarted = start(&f.tracer.writer, "second");
    let open = f.tracer.writer.open_screen_sessions().unwrap();
    assert_eq!(open.len(), 1);
    assert_eq!(open[0].kind.as_str(), "grant");
    f.tracer
        .record_screen(restarted.screen.take(&snapshot, 300));
    f.tracer.writer.flush(&f.tracer.counters, 300).unwrap();

    let periods = f.reader.screen_sessions(APP, 0).unwrap();
    let periods: Vec<_> = periods
        .iter()
        .map(|row| (row.kind.as_str(), row.start_ts, row.end_ts))
        .collect();
    assert_eq!(
        periods,
        [
            ("capture", 300, None),
            ("display", 300, None),
            ("grant", 100, None),
            ("capture", 100, Some(200)),
            ("display", 100, Some(200)),
        ]
    );
    assert!(
        !f.reader
            .stats()
            .unwrap()
            .meta
            .contains_key("screen_boot_id")
    );
}

fn record_connection(writer: &mut Writer, uid: u32, at: i64) {
    writer.net_record(
        NetKey {
            uid,
            hour: 0,
            host: String::new(),
            addr: "203.0.113.7".into(),
            port: 443,
        },
        NetSeen {
            conn: 1,
            ..Default::default()
        },
        at,
    );
}

#[test]
fn clear_notifications_drop_only_the_named_apps_pending_and_written_network_rows() {
    let mut f = Fixture::new("clear-net");
    let (send, receive) = mpsc::channel();
    record_connection(&mut f.tracer.writer, APP, 100);
    f.tracer.writer.flush(&f.tracer.counters, 100).unwrap();
    record_connection(&mut f.tracer.writer, APP, 101);
    record_connection(&mut f.tracer.writer, OTHER_APP, 101);

    send.send((APP, Some(101))).unwrap();
    send.send((APP, Some(101))).unwrap();
    drop_cleared_net(&mut f.tracer, &receive, None);
    f.tracer.writer.flush(&f.tracer.counters, 102).unwrap();

    assert!(f.reader.net_rows(APP, 0, 3600).unwrap().is_empty());
    let other = f.reader.net_rows(OTHER_APP, 0, 3600).unwrap();
    assert_eq!(other.len(), 1);
    assert_eq!(other[0].seen.conn, 1);
    record_connection(&mut f.tracer.writer, APP, 150);
    send.send((APP, None)).unwrap();
    drop_cleared_net(&mut f.tracer, &receive, None);
    f.tracer.writer.flush(&f.tracer.counters, 151).unwrap();
    assert!(f.reader.net_rows(APP, 0, 3600).unwrap().is_empty());
}

#[tokio::test]
async fn keeps_connections_recorded_after_clear_before_next_flush() {
    let mut f = Fixture::new("review-net-order");
    let mut sandbox = SandboxStore::open(&f.dir.join("bb.db")).unwrap();
    sandbox
        .put_sandbox(&crate::store::SandboxEntry {
            install_id: "abc".into(),
            uid: APP,
            package: "com.example.app".into(),
            enabled: true,
            android_id: "1234567890123456".into(),
            saved_ops: "".into(),
            saved_permissions: "".into(),
            created: 1,
            settings: "network_record=on".into(),
        })
        .unwrap();
    let (send, receive) = mpsc::channel();
    sandbox.tell_net_cleared(send);
    let mut permissions = permission_uses();
    record_connection(&mut f.tracer.writer, APP, 100);
    f.tracer.writer.flush(&f.tracer.counters, 100).unwrap();
    record_connection(&mut f.tracer.writer, APP, 105);
    assert_eq!(sandbox.request_net_clear(APP, 110).unwrap(), 1);
    assert_eq!(sandbox.pending_net_clears().unwrap(), vec![(APP, 110)]);
    record_connection(&mut f.tracer.writer, APP, 120);
    record_connection(&mut f.tracer.writer, APP, 110);
    record_connection(&mut f.tracer.writer, OTHER_APP, 120);
    flush_records(
        &mut f.tracer,
        &mut permissions,
        &receive,
        Some(&sandbox),
        true,
        || 125,
    )
    .await;
    assert!(sandbox.pending_net_clears().unwrap().is_empty());
    assert_eq!(f.reader.net_rows(OTHER_APP, 0, 3600).unwrap().len(), 1);
    let rows = f.reader.net_rows(APP, 0, 3600).unwrap();
    assert_eq!(
        rows.iter()
            .map(|r| (r.first_ts, r.last_ts, r.seen.conn))
            .collect::<Vec<_>>(),
        vec![(120, 120, 1)]
    );
}

#[test]
fn a_later_call_does_not_decide_an_earlier_calls_outcome() {
    let mut f = Fixture::new("review-missing-result");
    stage_open(&mut f.tracer, 100);
    // No result arrived for that open. Another open on the same thread fails.
    stage_open(&mut f.tracer, 101);
    let result = bb_common::ResultEvent {
        hdr: EventHeader {
            kind: bb_common::EV_RESULT,
            uid: APP,
            pid: 12,
            tid: 12,
            boot_ns_low: 101,
            boot_ns_high: 0,
        },
        call: bb_common::CallId::new((1 << 32) | 101),
        ret: -libc::EACCES,
    };
    assert_eq!(f.tracer.counters.unresolved, 1);
    for stale in [
        bb_common::ResultEvent {
            call: bb_common::CallId::new(101),
            ret: 0,
            ..result
        },
        bb_common::ResultEvent {
            hdr: EventHeader {
                uid: OTHER_APP,
                ..result.hdr
            },
            ret: 0,
            ..result
        },
        bb_common::ResultEvent {
            hdr: EventHeader {
                pid: 13,
                ..result.hdr
            },
            ret: 0,
            ..result
        },
    ] {
        f.tracer
            .on_test_event(crate::selftest::event_bytes(&stale), 101);
    }
    stage_file(&mut f.tracer, 101, 102);
    f.tracer
        .on_test_event(crate::selftest::event_bytes(&result), 101);
    f.tracer.writer.flush(&f.tracer.counters, 102).unwrap();
    let history = f.reader.history(APP, "/proc/cpuinfo", 0).unwrap();
    assert_eq!((history.len(), history[0].fail, history[0].ok), (1, 2, 0));
    assert_eq!(
        history
            .iter()
            .filter(|row| row.fail > 0)
            .map(|row| row.ts)
            .collect::<Vec<_>>(),
        vec![101]
    );
}

fn stage_open(tracer: &mut Tracer, at: i64) {
    stage_file(tracer, at, at as u32);
}

fn stage_file(tracer: &mut Tracer, at: i64, stamp: u32) {
    let components = b"cpuinfo\0";
    let file = FileEvent {
        hdr: EventHeader {
            kind: EV_FILE,
            uid: APP,
            pid: 12,
            tid: 12,
            boot_ns_low: stamp,
            boot_ns_high: 0,
        },
        flags: libc::O_RDONLY as u32,
        magic: PROC_SUPER_MAGIC,
        dev: 0,
        mode: libc::S_IFREG | 0o444,
        call: bb_common::CallId::new((1 << 32) | at as u64),
        truncated: 0,
        data_len: components.len() as u32,
    };
    let mut bytes = crate::selftest::event_bytes(&file).to_vec();
    bytes.extend_from_slice(components);
    tracer.on_test_event(&bytes, at);
}

#[tokio::test]
async fn flush_counts_missing_results_once_without_assuming_success() {
    let mut f = Fixture::new("expire");
    let mut permissions = permission_uses();
    let (_clear, net) = mpsc::channel();
    stage_open(&mut f.tracer, 100);

    flush_records(&mut f.tracer, &mut permissions, &net, None, false, || 109).await;
    assert!(
        f.reader
            .history(APP, "/proc/cpuinfo", 0)
            .unwrap()
            .is_empty()
    );
    assert_eq!(f.tracer.writer.meta("last_flush").unwrap(), None);

    flush_records(&mut f.tracer, &mut permissions, &net, None, true, || 110).await;
    assert!(
        f.reader
            .history(APP, "/proc/cpuinfo", 0)
            .unwrap()
            .is_empty()
    );
    assert_eq!(f.tracer.counters.unresolved, 1);
    flush_records(&mut f.tracer, &mut permissions, &net, None, true, || 120).await;
    assert_eq!(f.tracer.counters.unresolved, 1);
    assert!(
        f.reader
            .history(APP, "/proc/cpuinfo", 0)
            .unwrap()
            .is_empty()
    );
}
