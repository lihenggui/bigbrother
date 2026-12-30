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

use std::collections::BTreeMap;

use super::*;
use crate::{
    sandbox::{
        appops::tests::recording_helper,
        items::Settings,
        tests::{Fixture, Recorder, enabled},
    },
    sandbox_item::{Item, Mode},
    test_sync::{Rc, RefCell},
};

#[test]
fn package_updates_retire_reassigned_uids_even_without_mount_effects() {
    let mut f = Fixture::new("sandbox-watch-reassigned");
    let mut sandbox = f.sandbox_with(Vec::new());
    assert!(!sandbox.watches_package_updates());
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    assert!(sandbox.watches_package_updates());
    std::fs::write(f.dir.join("packages.list"), "com.newcomer 10100 0 /d x\n").unwrap();
    sandbox.package_list_changed(&f.writer, &mut f.packages, &mut PackageVersions::default());
    assert!(!f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);
    assert!(!sandbox.watches_package_updates());
}

#[test]
fn an_app_stays_in_while_any_package_of_its_uid_is_installed() {
    let mut f = Fixture::new("sandbox-shared-stays");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.one", 0, 1000)
        .unwrap();
    // The package it was put in by is uninstalled, the other is not.
    std::fs::write(f.dir.join("packages.list"), "com.shared.two 10200 0 /d x\n").unwrap();
    let mut restarted = f.sandbox();
    restarted.resume(&f.writer, &mut f.packages);
    assert_eq!(enabled(&restarted), [10200]);
    assert_eq!(
        f.writer.sandbox_entry(10200).unwrap().unwrap().package,
        "com.shared.two"
    );
    // Its settings are the other's to change.
    restarted
        .configure(
            &f.writer,
            &mut f.packages,
            "com.shared.two",
            0,
            &BTreeMap::from([(Item::Camera, Some(Mode::Off))]),
        )
        .unwrap();
}

#[test]
fn a_daemon_restart_does_not_stage_unknown_permission_preimages() {
    let mut f = Fixture::new("sandbox-resume-named");
    let mut sandbox = f.sandbox_with(Vec::new());
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    // As written before the items that take the access were there.
    let mut entry = f.writer.sandbox_entry(10100).unwrap().unwrap();
    entry.saved_permissions.clear();
    f.writer.put_sandbox(&entry).unwrap();

    let mut restarted = f.sandbox_with(Vec::new());
    restarted.resume(&f.writer, &mut f.packages);
    let named = f
        .writer
        .sandbox_entry(10100)
        .unwrap()
        .unwrap()
        .saved_permissions;
    assert!(named.is_empty());
    assert_eq!(restarted.snapshot_read()[&10100].saved_permissions, named);
}

#[test]
fn a_uid_handed_to_another_app_is_taken_out() {
    let mut f = Fixture::new("sandbox-reassigned");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.one", 0, 1000)
        .unwrap();
    log.borrow_mut().clear();
    // com.app was uninstalled, and its uid given to an app installed
    // after it. The shared uid keeps the package that was named.
    std::fs::write(
        f.dir.join("packages.list"),
        "com.newcomer 10100 0 /d x\ncom.shared.one 10200 0 /d x\n",
    )
    .unwrap();

    let mut restarted = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    restarted.resume(&f.writer, &mut f.packages);
    assert_eq!(enabled(&restarted), [10200]);
    let released = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert!(!released.enabled);
    assert_eq!(released.package, "com.app");
    // Taken off the one, taken up again for the other.
    assert_eq!(*log.borrow(), ["~gate 10200"]);

    // Without a package list nothing is concluded.
    std::fs::remove_file(f.dir.join("packages.list")).unwrap();
    restarted.resume(&f.writer, &mut f.packages);
    assert_eq!(enabled(&restarted), [10200]);
}

#[test]
fn a_missing_user_directory_defers_resume_without_retiring_the_sandbox() {
    let mut f = Fixture::new("sandbox-deferred-user");
    f.sandbox()
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let original = f.writer.sandbox_entry(10100).unwrap().unwrap();
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = Sandbox::load(
        &f.writer,
        vec![Recorder::new("gate", &log)],
        Some(&f.dir.join("unavailable")),
    )
    .unwrap();
    sandbox.resume(&f.writer, &mut f.packages);
    sandbox.release_reassigned(&f.writer, &mut f.packages);
    assert!(log.borrow().is_empty());
    assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap(), original);
    // Use the fixture's matching owner once the storage is available.
    sandbox.user_data = None;
    sandbox.release_reassigned(&f.writer, &mut f.packages);
    sandbox.release_reassigned(&f.writer, &mut f.packages);
    assert_eq!(*log.borrow(), ["~gate 10100"]);
}

fn select_no_contacts() -> BTreeMap<Item, Mode> {
    BTreeMap::from([(Item::Contacts, Mode::parse("selected:").unwrap())])
}

fn contacts_mode(sandbox: &Sandbox, uid: u32) -> Mode {
    sandbox
        .items(&sandbox.snapshot_read()[&uid])
        .mode(Item::Contacts)
}

/// What the helper was asked to change, without its own checks.
fn changes(helper: std::thread::JoinHandle<Vec<String>>) -> Vec<String> {
    let mut sent = helper.join().unwrap();
    sent.retain(|line| !line.starts_with("verify ") && !line.starts_with("watch "));
    sent
}

/// v0.7.4 left the contacts to a follower that cannot select, and kept
/// nothing that says so.
#[test]
fn an_upgrade_blocks_the_followers_left_open_once_and_journals_their_state() {
    let mut f = Fixture::new("settle-upgrade");
    let mut old = f.sandbox();
    old.set_global(&f.writer, &mut f.packages, &select_no_contacts())
        .unwrap();
    for user in [0, 10] {
        old.enable(&f.writer, &mut f.packages, "com.app", user, 1000)
            .unwrap();
    }
    let mut entry = f.writer.sandbox_entry(1_010_100).unwrap().unwrap();
    entry.settings.clear();
    f.writer.put_sandbox(&entry).unwrap();
    let mut primary = f.writer.sandbox_entry(10100).unwrap().unwrap();
    primary.saved_ops = "android:write_contacts=default".into();
    f.writer.put_sandbox(&primary).unwrap();

    let (effect, helper) = recording_helper(|_, _| {});
    let mut sandbox = f.sandbox_with(vec![effect]);
    sandbox.resume(&f.writer, &mut f.packages);
    // Until it is settled, what the app is held to is told as it is.
    assert!(matches!(
        contacts_mode(&sandbox, 1_010_100),
        Mode::SelectedContacts(_)
    ));
    assert!(sandbox.next_settle().is_some());
    for _ in 0..2 {
        sandbox.settle_modes(&f.writer, &mut f.packages);
        assert_eq!(sandbox.next_settle(), None);
        assert_eq!(contacts_mode(&sandbox, 1_010_100), Mode::On);
        assert!(matches!(
            contacts_mode(&sandbox, 10100),
            Mode::SelectedContacts(_)
        ));
    }
    let written = f.writer.sandbox_entry(1_010_100).unwrap().unwrap();
    assert_eq!(written, sandbox.snapshot_read()[&1_010_100]);
    assert_eq!(Settings::parse(&written.settings).get(Item::Contacts), None);
    assert!(f.writer.appops_undo().unwrap().is_empty());
    drop(sandbox);

    let sent = changes(helper);
    assert_eq!(sent.len(), 2, "{sent:?}");
    assert!(sent[0].starts_with("capture 1010100 "));
    assert!(sent[0].contains("android:read_contacts=1"));
    assert!(sent[1].starts_with("apply 1010100 "));
    assert!(sent[1].contains("android:read_contacts=1"));
}

#[test]
fn a_selection_follows_the_packages_that_come_to_share_the_uid_and_go() {
    let mut f = Fixture::new("settle-siblings");
    let (effect, helper) = recording_helper(|_, _| {});
    let mut sandbox = f.sandbox_with(vec![effect]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let own = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
    sandbox
        .configure(&f.writer, &mut f.packages, "com.app", 0, &own)
        .unwrap();

    let alone = "com.app 10100 0 /d x\n";
    let mut versions = PackageVersions::default();
    let mut list = |sandbox: &mut Sandbox, text: &str| {
        std::fs::write(f.dir.join("packages.list"), text).unwrap();
        sandbox.package_list_changed(&f.writer, &mut f.packages, &mut versions);
        sandbox.settle_modes(&f.writer, &mut f.packages);
        contacts_mode(sandbox, 10100)
    };
    let shared = format!("{alone}com.sibling 10100 0 /d x\n");
    assert_eq!(list(&mut sandbox, &shared), Mode::On);
    let with_another = format!("{shared}com.other 10400 0 /d x\n");
    assert_eq!(list(&mut sandbox, &with_another), Mode::On);
    assert_eq!(Some(list(&mut sandbox, alone)), Mode::parse("selected:"));
    drop(sandbox);

    let applied: Vec<bool> = changes(helper)
        .iter()
        .filter(|line| line.starts_with("apply "))
        .map(|line| {
            let targets = line.split(' ').nth(2).unwrap();
            targets.contains("android:read_contacts=1")
        })
        .collect();
    // Selecting, the sibling coming, the sibling going.
    assert_eq!(applied, [false, true, false]);
}

#[test]
fn an_app_that_cannot_be_settled_is_tried_again_less_and_less_often() {
    let mut f = Fixture::new("settle-retry");
    let mut old = f.sandbox();
    old.set_global(&f.writer, &mut f.packages, &select_no_contacts())
        .unwrap();
    old.enable(&f.writer, &mut f.packages, "com.app", 10, 1000)
        .unwrap();
    let mut entry = f.writer.sandbox_entry(1_010_100).unwrap().unwrap();
    entry.settings.clear();
    f.writer.put_sandbox(&entry).unwrap();

    let log = Rc::new(RefCell::new(Vec::new()));
    let mut refusing = Recorder::new("a", &log);
    refusing.fail_update = true;
    let mut sandbox = f.sandbox_with(vec![refusing]);
    for wait in [10, 20, 40] {
        let from = Instant::now();
        sandbox.settle_modes(&f.writer, &mut f.packages);
        let delay = sandbox.next_settle().unwrap() - from;
        assert!(delay >= Duration::from_secs(wait) && delay < Duration::from_secs(wait + 5));
        assert_eq!(f.writer.sandbox_entry(1_010_100).unwrap().unwrap(), entry);
        assert_eq!(sandbox.snapshot_read()[&1_010_100], entry);
    }
    let mut sandbox = f.sandbox_with(vec![Recorder::new("b", &log)]);
    sandbox.settle_modes(&f.writer, &mut f.packages);
    assert_eq!(sandbox.next_settle(), None);
    assert_eq!(*log.borrow(), ["*b"]);
    assert_eq!(contacts_mode(&sandbox, 1_010_100), Mode::On);
}
