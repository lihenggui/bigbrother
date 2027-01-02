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
use crate::{
    sandbox::tests::{Fixture, Recorder},
    test_sync::{Rc, RefCell},
};

const UID: u32 = 10100;
/// Later than any test runs.
const T: i64 = 4_000_000_000;

fn missing(parts: &[(Item, Part)]) -> BTreeMap<Item, Vec<Part>> {
    parts
        .iter()
        .map(|&(item, part)| (item, vec![part]))
        .collect()
}

fn names(names: &[&'static str]) -> Names {
    names.iter().copied().map(Into::into).collect()
}

fn found(held: &[&'static str], unknown: &[&'static str]) -> BTreeMap<u32, InForce> {
    BTreeMap::from([(
        UID,
        InForce {
            held: names(held),
            unknown: names(unknown),
        },
    )])
}

/// The spans written down, each as its items, start and end.
fn written(store: &SandboxStore) -> Vec<(String, i64, Option<i64>)> {
    let mut spans: Vec<_> = store
        .held_spans()
        .unwrap()
        .into_iter()
        .map(|span| {
            let items: Vec<_> = span.items.into_iter().collect();
            (items.join(","), span.started, span.ended)
        })
        .collect();
    spans.sort();
    spans
}

#[test]
fn only_whole_items_with_all_their_parts_are_in_force() {
    let items = Settings::parse(
        "camera=foreground,location=coarse,calendar=off,clipboard=ask,\
         installed_apps=allow:com.other",
    );
    let missing = missing(&[
        (Item::DeviceIds, Part::AndroidIdHook),
        (Item::Contacts, Part::AppOps),
    ]);
    let found = in_force(&items, &missing, false);
    assert_eq!(
        found.held,
        names(&[
            "accounts",
            "body_sensors",
            "files",
            "installed_apps",
            "messages",
            "microphone",
            "nearby_devices",
            "storage",
            "visible:com.other",
        ])
    );
    assert_eq!(found.unknown, names(&[]));
    // While the app's restrictions are read again, that says nothing yet.
    let checking = in_force(&items, &missing, true);
    assert_eq!(checking.unknown, names(&["contacts"]));
}

#[test]
fn missing_local_services_does_not_drop_installed_apps_withholding() {
    let items = Settings::default();
    let missing = missing(&[
        (Item::InstalledApps, Part::LocalServices),
        (Item::NearbyDevices, Part::LanFilter),
    ]);
    let found = in_force(&items, &missing, false);
    assert!(found.held.contains("installed_apps"));
    assert!(found.held.contains("nearby_devices"));
}

#[test]
fn exceptions_are_written_down_where_they_can_be_seen() {
    let items = Settings::parse("installed_apps=allow:com.other");
    let visible = |part, checking| {
        let missing = missing(&[(Item::InstalledApps, part)]);
        let held = in_force(&items, &missing, checking).held;
        assert!(!held.contains("installed_apps"));
        held.contains("visible:com.other")
    };
    assert!(visible(Part::AppOps, true));
    assert!(!visible(Part::VisibleAppsHook, false));
}

#[test]
fn files_are_in_force_only_while_the_mounts_leave_the_app_none() {
    let grants = missing(&[(Item::Storage, Part::UriGrantsHook)]);
    let held = in_force(&Settings::default(), &grants, false).held;
    assert!(held.contains("files") && !held.contains("storage"));
    let mounts = missing(&[(Item::Storage, Part::Mounts)]);
    let held = in_force(&Settings::default(), &mounts, false).held;
    assert!(!held.contains("files") && !held.contains("storage"));
    // The files in a shared folder are the real ones; the media library is
    // still kept from the app.
    let shared = Settings::parse("folders=Documents/Notes");
    let held = in_force(&shared, &BTreeMap::new(), false).held;
    assert!(!held.contains("files") && held.contains("storage"));
    // Photos let through are read as files.
    for mode in ["photos", "selected_photos", "off"] {
        let items = Settings::parse(&format!("storage={mode}"));
        let held = in_force(&items, &BTreeMap::new(), false).held;
        assert!(
            !held.contains("files") && !held.contains("storage"),
            "{mode}"
        );
    }
}

#[test]
fn what_stops_being_in_force_ends_when_it_was_last_seen() {
    let f = Fixture::new("held-ends");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera", "location"], &[]), T);
    held.note(&f.writer, &found(&["camera", "location"], &[]), T + 60);
    held.note(&f.writer, &found(&["camera", "contacts"], &[]), T + 120);
    assert_eq!(
        written(&f.writer),
        [
            ("camera".into(), T, None),
            ("contacts".into(), T + 120, None),
            ("location".into(), T, Some(T + 60)),
        ]
    );
    held.note(&f.writer, &BTreeMap::new(), T + 180);
    assert!(written(&f.writer).iter().all(|span| span.2.is_some()));
}

#[test]
fn an_unchanged_state_writes_nothing_until_it_is_confirmed() {
    let f = Fixture::new("held-unchanged");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera"], &[]), T);
    let changes = f.writer.total_changes();
    for at in 1..50 {
        held.note(&f.writer, &found(&["camera"], &[]), T + 60 * at);
    }
    assert_eq!(f.writer.total_changes(), changes);
    held.confirm = Instant::now();
    for at in 50..60 {
        held.note(&f.writer, &found(&["camera"], &[]), T + 60 * at);
    }
    assert_eq!(f.writer.total_changes(), changes + 1);
}

#[test]
fn restrictions_being_read_again_neither_begin_nor_end_nor_confirm() {
    let f = Fixture::new("held-checking");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&[], &["camera"]), T);
    assert!(written(&f.writer).is_empty());
    held.note(&f.writer, &found(&["camera"], &[]), T + 60);
    held.note(&f.writer, &found(&[], &["camera"]), T + 120);
    assert_eq!(written(&f.writer), [("camera".into(), T + 60, None)]);
    held.note(&f.writer, &found(&[], &[]), T + 180);
    assert_eq!(
        written(&f.writer),
        [("camera".into(), T + 60, Some(T + 60))]
    );
}

#[test]
fn what_a_killed_daemon_left_open_ends_when_it_was_last_confirmed() {
    let f = Fixture::new("held-restart");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera"], &[]), T);
    held.confirm = Instant::now();
    held.note(&f.writer, &found(&["camera"], &[]), T + 60);
    held.note(&f.writer, &found(&["camera"], &[]), T + 120);
    f.writer.end_held(T + 600).unwrap();
    assert_eq!(written(&f.writer), [("camera".into(), T, Some(T + 60))]);
}

#[test]
fn what_an_earlier_daemon_left_open_ends_before_anything_is_added() {
    let f = Fixture::new("held-retry");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera"], &[]), T);
    let fault =
        rusqlite::Connection::open(crate::store::sandbox_path(&f.dir.join("bb.db"))).unwrap();
    fault
        .execute_batch(
            "CREATE TRIGGER fail_end BEFORE UPDATE ON sandbox_held
             BEGIN SELECT RAISE(ABORT, 'injected failure'); END;",
        )
        .unwrap();
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["location"], &[]), T + 60);
    assert_eq!(written(&f.writer), [("camera".into(), T, None)]);
    fault.execute_batch("DROP TRIGGER fail_end").unwrap();
    held.note(&f.writer, &found(&["location"], &[]), T + 120);
    assert!(
        written(&f.writer)
            .iter()
            .any(|span| *span == ("location".into(), T + 120, None))
    );
    assert_eq!(
        written(&f.writer)
            .iter()
            .filter(|span| span.2.is_none())
            .count(),
        1
    );
}

#[test]
fn times_that_come_again_after_the_clock_is_set_back_are_forgotten() {
    let f = Fixture::new("held-clock");
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera", "clipboard"], &[]), T);
    held.note(&f.writer, &found(&["camera", "clipboard"], &[]), T + 600);
    held.note(&f.writer, &found(&["camera"], &[]), T + 660);
    held.note(&f.writer, &found(&["camera", "location"], &[]), T + 720);
    // The contacts are kept from the app only the second time around, and
    // the location was not before T + 720 the first time.
    held.note(
        &f.writer,
        &found(&["camera", "contacts", "location"], &[]),
        T + 200,
    );
    assert_eq!(
        written(&f.writer),
        [
            ("camera".into(), T, None),
            ("clipboard".into(), T, Some(T + 200)),
            ("contacts".into(), T + 720, None),
            ("location".into(), T + 720, None),
        ]
    );
}

/// An app may have obtained something at a time that comes again.
#[test]
fn a_clock_set_back_while_no_daemon_ran_leaves_the_records_there_are_alone() {
    let f = Fixture::new("held-clock-restart");
    let mut records = crate::store::Writer::open(&f.dir.join("bb.db")).unwrap();
    let camera = "appop:android:camera";
    let (cat, mode) = (
        crate::record::Category::Permission,
        crate::record::MODE_READ,
    );
    records.record(UID, "com.app", cat, camera.into(), mode, true, T + 600, 0);
    records
        .flush(&crate::store::Counters::default(), T + 600)
        .unwrap();
    let mut held = HeldTimes::load(&f.writer);
    held.note(&f.writer, &found(&["camera"], &[]), T);
    assert_eq!(written(&f.writer), [("camera".into(), T + 600, None)]);
    held.note(&f.writer, &found(&["camera", "location"], &[]), T + 900);
    assert!(written(&f.writer).contains(&("location".into(), T + 900, None)));
}

#[test]
fn an_app_that_could_be_seen_only_briefly_stays_written_down() {
    let f = Fixture::new("held-brief");
    let mut held = HeldTimes::load(&f.writer);
    let brief = found(&["installed_apps", "visible:com.friend"], &[]);
    held.note(&f.writer, &found(&["camera", "installed_apps"], &[]), T);
    held.note(&f.writer, &brief, T + 60);
    held.note(
        &f.writer,
        &found(&["camera", "installed_apps"], &[]),
        T + 90,
    );
    f.writer.end_held(T + 120).unwrap();
    let friend = ("visible:com.friend".into(), T + 60, Some(T + 60));
    assert!(written(&f.writer).contains(&friend));
}

/// They are deleted only as a daemon starts.
#[test]
fn reports_leave_out_what_was_in_force_before_any_record() {
    let f = Fixture::new("held-old");
    let now = crate::clock::now();
    let day = 24 * 3600;
    let mut held = HeldTimes::load(&f.writer);
    held.note(
        &f.writer,
        &found(&["camera", "location"], &[]),
        now - 120 * day,
    );
    held.note(&f.writer, &found(&["location"], &[]), now - 100 * day);
    let reader = crate::store::SandboxReader::open(&f.dir.join("bb.db")).unwrap();
    let spans = reader.held_spans().unwrap();
    assert_eq!(spans.len(), 1);
    assert!(spans[0].items.contains("location"));
}

#[test]
fn a_daemon_that_stops_writes_down_until_when_all_was_in_force() {
    let f = Fixture::new("held-stop");
    let mut sandbox = f.sandbox();
    sandbox.held.note(&f.writer, &found(&["camera"], &[]), T);
    sandbox
        .held
        .note(&f.writer, &found(&["camera"], &[]), T + 600);
    sandbox.keep_held(&f.writer);
    f.writer.end_held(T + 900).unwrap();
    assert_eq!(written(&f.writer), [("camera".into(), T, Some(T + 600))]);
}

#[test]
fn an_app_is_looked_at_while_isolated_and_anew_for_another_installation() {
    let mut f = Fixture::new("held-app");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    assert!(sandbox.next_held_look().is_none());
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    assert!(sandbox.next_held_look().is_some());
    sandbox.note_held(&f.writer, &f.packages, T);
    // The recorder reports the mounts, and nothing else is in place.
    assert_eq!(written(&f.writer), [("files".into(), T, None)]);
    let entry = f.writer.sandbox_entry(UID).unwrap().unwrap();
    f.writer.retire_sandbox(&entry).unwrap();
    assert!(written(&f.writer).is_empty());
    // The next installation has the same uid and the same items.
    sandbox.held.forget(UID);
    sandbox.note_held(&f.writer, &f.packages, T + 60);
    assert_eq!(written(&f.writer), [("files".into(), T + 60, None)]);
}

#[test]
fn an_answer_for_the_restrictions_is_waited_for_only_so_long() {
    let f = Fixture::new("held-awaited");
    let mut held = HeldTimes::load(&f.writer);
    let at = Instant::now();
    let unanswered = BTreeSet::from([UID]);
    assert_eq!(held.awaited(&unanswered, at), unanswered);
    let late = at + ANSWER_WAIT;
    assert_eq!(
        held.awaited(&unanswered, late.checked_sub(ANSWER_INTERVAL).unwrap()),
        unanswered
    );
    assert!(held.awaited(&unanswered, late).is_empty());
    assert!(held.awaited(&unanswered, late + ANSWER_WAIT).is_empty());
    // Answered, and changed again.
    assert!(held.awaited(&BTreeSet::new(), late).is_empty());
    assert_eq!(held.awaited(&unanswered, late), unanswered);
}
