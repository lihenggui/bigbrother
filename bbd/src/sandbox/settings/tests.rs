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

use std::path::PathBuf;

use super::*;
use crate::{
    sandbox::{
        Effect, identity,
        tests::{Fixture, Recorder, reject_global_commit},
    },
    test_sync::{Rc, RefCell},
};

/// Reads, while the effects of a change of items run, what a daemon
/// that started then would take the app up with: its row over the
/// global settings, as written.
struct Witness {
    db: PathBuf,
    seen: Rc<RefCell<Vec<Settings>>>,
}

impl Effect for Witness {
    fn name(&self) -> &'static str {
        "witness"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        _: &Settings,
        _: &Settings,
    ) -> anyhow::Result<()> {
        let written = SandboxStore::open(&self.db)?;
        let row = written.sandbox_entry(entry.uid)?.context("no row")?;
        let global = Settings::parse(&written.sandbox_global()?);
        self.seen.borrow_mut().push(items_of(&row, &global));
        Ok(())
    }
}

fn camera(mode: Option<Mode>) -> BTreeMap<Item, Option<Mode>> {
    BTreeMap::from([(Item::Camera, mode)])
}

#[test]
fn changing_items_updates_an_app_in_the_sandbox_only_if_what_applies_changes() {
    let mut f = Fixture::new("sandbox-items");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("a", &log), Recorder::new("b", &log)]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    log.borrow_mut().clear();

    let configured = sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &camera(Some(Mode::Off)),
        )
        .unwrap();
    assert_eq!(configured.items.mode(Item::Camera), Mode::Off);
    assert_eq!(*log.borrow(), ["*a", "*b"]);
    assert_eq!(
        f.writer.sandbox_entry(10100).unwrap().unwrap().settings,
        "camera=off"
    );
    // The same again changes nothing, and nothing is done.
    sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &camera(Some(Mode::Off)),
        )
        .unwrap();
    assert_eq!(log.borrow().len(), 2);

    // The global settings change the apps that follow them.
    let global = |item, mode| BTreeMap::from([(item, mode)]);
    sandbox
        .set_global(&f.writer, &mut f.packages, &global(Item::Camera, Mode::Off))
        .unwrap();
    assert_eq!(log.borrow().len(), 2);
    sandbox
        .set_global(
            &f.writer,
            &mut f.packages,
            &global(Item::Microphone, Mode::Off),
        )
        .unwrap();
    assert_eq!(log.borrow().len(), 4);
    assert_eq!(
        f.writer.sandbox_global().unwrap(),
        "camera=off,microphone=off"
    );
    // Following them again for the camera: it was off, and stays so.
    sandbox
        .configure(&f.writer, &mut f.packages, "com.app", 0, &camera(None))
        .unwrap();
    assert_eq!(log.borrow().len(), 4);

    check_disabled_settings(&mut f, &mut sandbox, &log);
}

fn check_disabled_settings(f: &mut Fixture, sandbox: &mut Sandbox, log: &RefCell<Vec<String>>) {
    // An app taken out keeps its settings for when it is put back.
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    log.borrow_mut().clear();
    sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &camera(Some(Mode::On)),
        )
        .unwrap();
    assert!(log.borrow().is_empty());
    assert_eq!(
        f.writer.sandbox_entry(10100).unwrap().unwrap().settings,
        "camera=on"
    );
    // One that never was in it has none.
    assert!(
        sandbox
            .configure(
                &f.writer,
                &mut f.packages,
                "com.shared.one",
                0,
                &camera(None)
            )
            .is_err()
    );
}

#[test]
fn a_change_of_items_that_fails_is_undone() {
    let mut f = Fixture::new("sandbox-items-failed");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut failing = Recorder::new("b", &log);
    failing.fail_update = true;
    let mut sandbox = f.sandbox_with(vec![Recorder::new("a", &log), failing]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    log.borrow_mut().clear();

    assert!(
        sandbox
            .configure(
                &f.writer,
                &mut f.packages,
                "com.app",
                0,
                &camera(Some(Mode::Off))
            )
            .is_err()
    );
    // `a` was changed, and changed back.
    assert_eq!(*log.borrow(), ["*a", "*a"]);
    assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap().settings, "");
    assert_eq!(sandbox.snapshot_read()[&10100].settings, "");

    let off = BTreeMap::from([(Item::Camera, Mode::Off)]);
    assert!(
        sandbox
            .set_global(&f.writer, &mut f.packages, &off)
            .is_err()
    );
    assert_eq!(f.writer.sandbox_global().unwrap(), "");
    assert_eq!(sandbox.global_items().items.mode(Item::Camera), Mode::On);
}

#[test]
fn item_changes_keep_the_committed_policy_visible_until_commit() {
    let mut f = Fixture::new("sandbox-items-committed");
    let seen = Rc::new(RefCell::new(Vec::new()));
    f.writer
        .put_sandbox_global(&[("location", "foreground")])
        .unwrap();
    let mut sandbox = f.sandbox_with(vec![Box::new(Witness {
        db: f.dir.join("bb.db"),
        seen: seen.clone(),
    })]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .set_global(
            &f.writer,
            &mut f.packages,
            &BTreeMap::from([(Item::Location, Mode::Coarse)]),
        )
        .unwrap();
    sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &BTreeMap::from([(Item::Location, Some(Mode::Off))]),
        )
        .unwrap();
    let modes: Vec<_> = seen
        .borrow()
        .iter()
        .map(|settings| settings.mode(Item::Location))
        .collect();
    assert_eq!(modes, [Mode::Foreground, Mode::Coarse]);
    assert_eq!(
        f.writer.sandbox_entry(10100).unwrap().unwrap().settings,
        "location=off"
    );
}

#[test]
fn a_failed_change_of_the_global_settings_leaves_the_hook_list_as_it_was() {
    let mut f = Fixture::new("sandbox-global-list");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut failing = Recorder::new("gate", &log);
    failing.fail_update = true;
    let mut sandbox = f.sandbox();
    let identity = identity::Identity::new(&sandbox.snapshot(), &sandbox.global());
    let writes = identity.writes();
    sandbox.add_effect(Box::new(identity.at(&f.dir)));
    sandbox.add_effect(failing);
    for package in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, package, 0, 1000)
            .unwrap();
    }
    let list = || {
        std::fs::read_to_string(f.dir.join("list"))
            .unwrap()
            .split_once('\n')
            .unwrap()
            .1
            .to_owned()
    };
    let listed = list();
    let before = writes.load(std::sync::atomic::Ordering::Relaxed);

    // The first app fails after its hook line was staged.
    let off = BTreeMap::from([(Item::InstalledApps, Mode::Off)]);
    assert!(
        sandbox
            .set_global(&f.writer, &mut f.packages, &off)
            .is_err()
    );
    assert_eq!(list(), listed);
    assert_eq!(writes.load(std::sync::atomic::Ordering::Relaxed), before);
}

#[test]
fn a_global_hook_change_publishes_once_for_all_apps_and_restores_once_on_commit_failure() {
    use std::sync::atomic::Ordering::Relaxed;

    let mut f = Fixture::new("sandbox-global-hook-batch");
    let mut sandbox = f.sandbox();
    let identity = identity::Identity::new(&sandbox.snapshot(), &sandbox.global());
    let writes = identity.writes();
    sandbox.add_effect(Box::new(identity.at(&f.dir)));
    for package in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, package, 0, 1000)
            .unwrap();
    }
    let list_path = f.dir.join("list");
    let writes_before = writes.load(Relaxed);
    let off = BTreeMap::from([(Item::InstalledApps, Mode::Off)]);
    sandbox
        .set_global(&f.writer, &mut f.packages, &off)
        .unwrap();
    assert_eq!(writes.load(Relaxed), writes_before + 1);
    let list = std::fs::read_to_string(&list_path).unwrap();
    for uid in [10100, 10200] {
        assert!(
            list.lines()
                .any(|line| line == format!("items {uid} device_ids,storage,debug_state"))
        );
    }
    let _fault = reject_global_commit(&f);
    let on = BTreeMap::from([(Item::InstalledApps, Mode::On)]);
    assert!(sandbox.set_global(&f.writer, &mut f.packages, &on).is_err());
    assert_eq!(writes.load(Relaxed), writes_before + 3);
    let restored = std::fs::read_to_string(&list_path).unwrap();
    assert!(restored.lines().skip(1).eq(list.lines().skip(1)));
    assert_eq!(f.writer.sandbox_global().unwrap(), "installed_apps=off");
}

type CameraUpdate = (u32, Mode, Mode);

struct CameraWitness {
    snapshot: crate::sandbox::Snapshot,
    global: crate::sandbox::Global,
    seen: Rc<RefCell<Vec<CameraUpdate>>>,
}

impl Effect for CameraWitness {
    fn name(&self) -> &'static str {
        "camera witness"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        _: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        let snapshot = crate::sync::read(&self.snapshot);
        let global = crate::sync::read(&self.global);
        let visible = items_of(&snapshot[&entry.uid], &global).mode(Item::Camera);
        let requested = after.mode(Item::Camera);
        self.seen
            .borrow_mut()
            .push((entry.uid, visible, requested.clone()));
        entry.saved_ops = match requested {
            Mode::On => "android:camera=1".into(),
            _ => String::new(),
        };
        Ok(())
    }
}

fn watch_camera_updates(f: &mut Fixture) -> (Sandbox, Rc<RefCell<Vec<CameraUpdate>>>) {
    f.writer.put_sandbox_global(&[("camera", "off")]).unwrap();
    let mut sandbox = f.sandbox();
    let seen = Rc::new(RefCell::new(Vec::new()));
    sandbox.add_effect(Box::new(CameraWitness {
        snapshot: sandbox.snapshot(),
        global: sandbox.global(),
        seen: seen.clone(),
    }));
    for package in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, package, 0, 1000)
            .unwrap();
    }
    rusqlite::Connection::open(crate::store::sandbox_path(&f.dir.join("bb.db")))
        .unwrap()
        .execute_batch(
            "CREATE TRIGGER fail_saving_camera BEFORE UPDATE OF saved_ops ON sandbox
             WHEN NEW.uid = 10200 AND NEW.saved_ops = 'android:camera=1'
             BEGIN SELECT RAISE(ABORT, 'cannot save camera mode'); END;",
        )
        .unwrap();
    (sandbox, seen)
}

#[test]
fn a_failed_app_write_restores_the_snapshot_before_undoing_effects() {
    let mut f = Fixture::new("sandbox-app-write-failed");
    let (mut sandbox, seen) = watch_camera_updates(&mut f);
    let previous = f.writer.sandbox_entry(10200).unwrap().unwrap();

    let error = sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.shared.one",
            0,
            &camera(Some(Mode::On)),
        )
        .unwrap_err();

    assert!(format!("{error:#}").contains("cannot save camera mode"));
    assert_eq!(
        *seen.borrow(),
        [(10200, Mode::On, Mode::On), (10200, Mode::Off, Mode::Off)]
    );
    assert_eq!(sandbox.snapshot_read()[&10200], previous);
    assert_eq!(f.writer.sandbox_entry(10200).unwrap(), Some(previous));
}

#[test]
fn a_failed_global_write_restores_global_settings_before_undoing_each_app() {
    let mut f = Fixture::new("sandbox-global-write-failed");
    let (mut sandbox, seen) = watch_camera_updates(&mut f);
    let previous = f.writer.sandbox_entries().unwrap();

    let error = sandbox
        .set_global(
            &f.writer,
            &mut f.packages,
            &BTreeMap::from([(Item::Camera, Mode::On)]),
        )
        .unwrap_err();

    assert!(format!("{error:#}").contains("cannot save camera mode"));
    assert_eq!(
        *seen.borrow(),
        [
            (10100, Mode::On, Mode::On),
            (10200, Mode::On, Mode::On),
            (10200, Mode::Off, Mode::Off),
            (10100, Mode::Off, Mode::Off),
        ]
    );
    assert_eq!(f.writer.sandbox_global().unwrap(), "camera=off");
    assert_eq!(sandbox.global_items().items.mode(Item::Camera), Mode::Off);
    assert_eq!(f.writer.sandbox_entries().unwrap(), previous);
    for entry in previous {
        assert_eq!(sandbox.snapshot_read()[&entry.uid], entry);
    }
}

fn sandbox_with_foreground_location(f: &mut Fixture) -> Sandbox {
    f.writer
        .put_sandbox_global(&[("location", "foreground")])
        .unwrap();
    let mut sandbox = f.sandbox();
    for name in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, name, 0, 0)
            .unwrap();
    }
    sandbox
}

fn assert_foreground_location_unchanged(writer: &SandboxStore, before: &[Entry]) {
    assert_eq!(writer.sandbox_global().unwrap(), "location=foreground");
    assert_eq!(writer.sandbox_entries().unwrap(), before);
}

#[test]
fn a_failed_global_commit_preserves_every_installs_undo_for_restart() {
    use std::sync::{Arc, Mutex};

    use crate::sandbox::appops::tests::{FINE, recording_helper};

    let mut f = Fixture::new("sandbox-global-undo");
    let mut sandbox = sandbox_with_foreground_location(&mut f);
    let before = f.writer.sandbox_entries().unwrap();
    let changed = Arc::new(Mutex::new(std::collections::BTreeSet::new()));
    let (effect, applied) = recording_helper({
        let changed = changed.clone();
        move |uid, command| {
            if command.starts_with("apply ") {
                changed.lock().unwrap().insert(uid);
            }
        }
    });
    sandbox.add_effect(effect);
    sandbox.resume(&f.writer, &mut f.packages);

    let fault = reject_global_commit(&f);
    assert!(
        sandbox
            .set_global(
                &f.writer,
                &mut f.packages,
                &BTreeMap::from([(Item::Location, Mode::Coarse)]),
            )
            .is_err()
    );
    assert_foreground_location_unchanged(&f.writer, &before);
    let pending = f.writer.appops_undo().unwrap();
    assert_eq!(pending.len(), 2);
    assert!(
        pending
            .iter()
            .all(|undo| undo.preimage.ends_with(&format!("{FINE}=granted+user_set")))
    );
    assert_eq!(changed.lock().unwrap().len(), 2);
    drop(sandbox);
    assert_eq!(
        applied
            .join()
            .unwrap()
            .iter()
            .filter(|line| line.starts_with("apply "))
            .count(),
        2
    );
    fault.execute_batch("DROP TRIGGER fail_global").unwrap();

    let (effect, recovered) = recording_helper({
        let changed = changed.clone();
        move |uid, command| {
            assert!(command.starts_with("undo "));
            assert!(command.ends_with(&format!("{FINE}=granted+user_set")));
            changed.lock().unwrap().remove(&uid);
        }
    });
    let mut sandbox = f.sandbox_with(vec![effect]);
    sandbox.resume(&f.writer, &mut f.packages);
    sandbox.recover_appops(&f.writer, &mut f.packages);
    assert!(changed.lock().unwrap().is_empty());
    assert!(f.writer.appops_undo().unwrap().is_empty());
    assert_foreground_location_unchanged(&f.writer, &before);
    drop(sandbox);
    assert_eq!(
        recovered
            .join()
            .unwrap()
            .iter()
            .filter(|line| line.starts_with("undo "))
            .count(),
        2
    );
}

#[test]
fn changing_visible_apps_updates_only_followers_and_rolls_back_the_list() {
    use std::sync::atomic::Ordering::Relaxed;
    let mut f = Fixture::new("sandbox-visible-apps");
    let mut sandbox = f.sandbox();
    let identity = identity::Identity::new(&sandbox.snapshot(), &sandbox.global());
    let writes = identity.writes();
    sandbox.add_effect(Box::new(identity.at(&f.dir)));
    for package in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, package, 0, 1000)
            .unwrap();
    }
    let global = |name| BTreeMap::from([(Item::InstalledApps, Mode::parse(name).unwrap())]);
    let app = |mode| BTreeMap::from([(Item::InstalledApps, mode)]);
    let visible = || {
        std::fs::read_to_string(f.dir.join("list"))
            .unwrap()
            .lines()
            .filter(|line| line.starts_with("visible "))
            .map(str::to_owned)
            .collect::<Vec<_>>()
    };
    let n = writes.load(Relaxed);
    sandbox
        .set_global(&f.writer, &mut f.packages, &global("allow:com.example.a"))
        .unwrap();
    assert_eq!(writes.load(Relaxed), n + 1);
    assert_eq!(
        visible(),
        ["visible 10100 com.example.a", "visible 10200 com.example.a"]
    );
    sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &app(Mode::parse("allow:com.example.b")),
        )
        .unwrap();
    sandbox
        .set_global(&f.writer, &mut f.packages, &global("allow:com.example.c"))
        .unwrap();
    assert_eq!(
        visible(),
        ["visible 10100 com.example.b", "visible 10200 com.example.c"]
    );
    assert_eq!(
        f.writer.sandbox_global().unwrap(),
        "installed_apps=allow:com.example.c"
    );
    assert_eq!(writes.load(Relaxed), n + 3);
    sandbox
        .set_global(&f.writer, &mut f.packages, &global("allow:com.example.c"))
        .unwrap();
    assert_eq!(writes.load(Relaxed), n + 3);
    sandbox
        .configure(&f.writer, &mut f.packages, "com.app", 0, &app(None))
        .unwrap();
    let previous = visible();
    assert_eq!(
        previous,
        ["visible 10100 com.example.c", "visible 10200 com.example.c"]
    );
    let _fault = reject_global_commit(&f);
    assert!(
        sandbox
            .set_global(&f.writer, &mut f.packages, &global("on"))
            .is_err()
    );
    assert_eq!(writes.load(Relaxed), n + 6);
    assert_eq!(visible(), previous);
}

#[test]
fn contact_defaults_follow_global_changes_until_overridden_even_by_an_equal_list() {
    let mut f = Fixture::new("contacts-inherit");
    let mut sandbox = f.sandbox();
    let first = Mode::parse("selected:1.0123456789abcdef0123456789abcdef").unwrap();
    let second = Mode::parse("selected:").unwrap();
    let contacts = |mode| BTreeMap::from([(Item::Contacts, mode)]);
    let change = |mode| BTreeMap::from([(Item::Contacts, mode)]);
    sandbox
        .set_global(&f.writer, &mut f.packages, &contacts(first.clone()))
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let app = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert_eq!(sandbox.items(&app).mode(Item::Contacts), first);
    assert_eq!(Settings::parse(&app.settings).get(Item::Contacts), None);
    sandbox
        .configure(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            &change(Some(first.clone())),
        )
        .unwrap();
    sandbox
        .set_global(&f.writer, &mut f.packages, &contacts(second.clone()))
        .unwrap();

    let mut sandbox = f.sandbox();
    let app = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert_eq!(sandbox.items(&app).mode(Item::Contacts), first);
    assert_eq!(Settings::parse(&app.settings).mode(Item::Contacts), first);
    assert_eq!(sandbox.global_items().items.mode(Item::Contacts), second);
    let reset = sandbox
        .configure(&f.writer, &mut f.packages, "com.app", 0, &change(None))
        .unwrap();
    assert_eq!(reset.items.mode(Item::Contacts), second);
    assert_eq!(reset.settings.get(Item::Contacts), None);
    sandbox
        .set_global(&f.writer, &mut f.packages, &contacts(Mode::On))
        .unwrap();
    assert_eq!(
        sandbox
            .items(&f.writer.sandbox_entry(10100).unwrap().unwrap())
            .mode(Item::Contacts),
        Mode::On
    );
    assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap().settings, "");
}

fn add_disabled_contacts_apps(f: &mut Fixture, mode: &str, count: u32) {
    let mut saved = f.writer.sandbox_entry(10100).unwrap().unwrap();
    saved.enabled = false;
    saved.settings = mode.into();
    let path = f.dir.join("packages.list");
    let mut packages = std::fs::read_to_string(&path).unwrap();
    for uid in 11000..11000 + count {
        saved.uid = uid;
        saved.package = format!("com.example.a{uid}");
        packages.push_str(&format!("{} {uid} 0 /d x\n", saved.package));
        f.writer.put_sandbox(&saved).unwrap();
    }
    std::fs::write(path, packages).unwrap();
    assert!(f.packages.refresh());
}

#[test]
fn shared_and_secondary_user_followers_do_not_consume_contact_slots() {
    let mut f = Fixture::new("contacts-unsupported");
    let mut sandbox = f.sandbox();
    for (name, user) in [("com.app", 0), ("com.shared.one", 0), ("com.app", 10)] {
        sandbox
            .enable(&f.writer, &mut f.packages, name, user, 1000)
            .unwrap();
    }
    add_disabled_contacts_apps(&mut f, "", 127);
    let global = BTreeMap::from([(Item::Contacts, Mode::parse("selected:").unwrap())]);
    sandbox
        .set_global(&f.writer, &mut f.packages, &global)
        .unwrap();
    let explicit = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
    for (name, user) in [("com.shared.one", 0), ("com.app", 10)] {
        assert!(
            sandbox
                .configure(&f.writer, &mut f.packages, name, user, &explicit)
                .is_err()
        );
    }
}

/// `Ask` and a contact selection work only for an app alone in its uid on
/// the primary user. The others that follow the global settings must stay
/// blocked, without one change to their app ops.
#[test]
fn followers_that_cannot_ask_or_select_stay_blocked() {
    use std::sync::{Arc, Mutex};

    use crate::sandbox::appops::tests::recording_helper;

    for (item, mode, op) in [
        (Item::Contacts, "selected:", "android:read_contacts"),
        (Item::Clipboard, "ask", "android:read_clipboard"),
    ] {
        let mut f = Fixture::new(&format!("unsupported-{}", item.name()));
        let changed = Arc::new(Mutex::new(Vec::new()));
        let (effect, helper) = recording_helper({
            let changed = changed.clone();
            move |uid, command| {
                let kind = command.split(' ').next().unwrap().to_owned();
                changed.lock().unwrap().push((uid, kind));
            }
        });
        let mut sandbox = f.sandbox_with(vec![effect]);
        for (name, user) in [("com.app", 0), ("com.shared.one", 0), ("com.app", 10)] {
            sandbox
                .enable(&f.writer, &mut f.packages, name, user, 1000)
                .unwrap();
        }
        changed.lock().unwrap().clear();

        let global = BTreeMap::from([(item, Mode::parse(mode).unwrap())]);
        sandbox
            .set_global(&f.writer, &mut f.packages, &global)
            .unwrap();
        // A daemon started later must carry out the same.
        for sandbox in [&sandbox, &f.sandbox()] {
            let holds = |uid| {
                let entry = f.writer.sandbox_entry(uid).unwrap().unwrap();
                let targets = sandbox.items(&entry).op_targets();
                targets.iter().any(|(name, _)| *name == op)
            };
            assert_eq!([10100, 10200, 1_010_100].map(holds), [false, true, true]);
        }
        let changed = changed.lock().unwrap().clone();
        assert!(changed.iter().all(|(uid, _)| *uid == 10100), "{changed:?}");
        assert!(changed.contains(&(10100, "apply".to_owned())));
        drop(sandbox);
        helper.join().unwrap();
    }
}

/// An entry written by v0.7.4, for an app that stays blocked, must say so
/// from then on: only its row changes.
#[test]
fn a_global_selection_notes_an_old_follower_that_cannot_select_or_leaves_its_row() {
    let mut f = Fixture::new("unsupported-old-entry");
    f.sandbox()
        .enable(&f.writer, &mut f.packages, "com.app", 10, 1000)
        .unwrap();
    let mut old = f.writer.sandbox_entry(1_010_100).unwrap().unwrap();
    old.settings.clear();
    f.writer.put_sandbox(&old).unwrap();

    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("a", &log)]);
    let global = BTreeMap::from([(Item::Contacts, Mode::parse("selected:").unwrap())]);
    let fault = reject_global_commit(&f);
    assert!(
        sandbox
            .set_global(&f.writer, &mut f.packages, &global)
            .is_err()
    );
    assert_eq!(f.writer.sandbox_entry(1_010_100).unwrap().unwrap(), old);
    fault.execute_batch("DROP TRIGGER fail_global").unwrap();
    sandbox
        .set_global(&f.writer, &mut f.packages, &global)
        .unwrap();
    for sandbox in [&sandbox, &f.sandbox()] {
        let entry = sandbox.snapshot_read()[&1_010_100].clone();
        assert_eq!(sandbox.items(&entry).mode(Item::Contacts), Mode::On);
    }
    assert!(log.borrow().is_empty(), "{:?}", log.borrow());
}

#[test]
fn an_oversized_global_contact_selection_leaves_existing_rules_alone() {
    let mut f = Fixture::new("contacts-inherited-capacity");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    add_disabled_contacts_apps(&mut f, "", 128);
    let global = BTreeMap::from([(Item::Contacts, Mode::parse("selected:").unwrap())]);
    let error = sandbox
        .set_global(&f.writer, &mut f.packages, &global)
        .unwrap_err();
    assert!(error.to_string().contains("too many apps"));
    assert_eq!(sandbox.global_items().items.mode(Item::Contacts), Mode::On);
    assert_eq!(f.writer.sandbox_global().unwrap(), "");
}

#[test]
fn selecting_one_app_too_many_preserves_the_existing_settings() {
    let mut f = Fixture::new("contacts-capacity");
    let mut sandbox = f.sandbox_with(vec![]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    add_disabled_contacts_apps(&mut f, "contacts=selected:", 128);
    let changes = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
    assert!(
        sandbox
            .configure(&f.writer, &mut f.packages, "com.app", 0, &changes)
            .is_err()
    );
    assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap().settings, "");
}

#[test]
fn global_clipboard_ask_mints_rotates_and_clears_per_app_keys_without_marking_custom() {
    let mut f = Fixture::new("clipboard-global-ask");
    let mut sandbox = f.sandbox();
    let identity = identity::Identity::new(&sandbox.snapshot(), &sandbox.global());
    sandbox.add_effect(Box::new(identity.at(&f.dir)));
    for (name, user) in [("com.app", 0), ("com.shared.one", 0), ("com.app", 10)] {
        sandbox
            .enable(&f.writer, &mut f.packages, name, user, 1000)
            .unwrap();
    }
    let ask_lines = || {
        std::fs::read_to_string(f.dir.join("list"))
            .unwrap()
            .lines()
            .filter(|line| line.starts_with("ask "))
            .map(str::to_owned)
            .collect::<Vec<_>>()
    };

    // Enabling global Ask mints a key only for eligible followers, without setting a custom mode.
    let global_ask = BTreeMap::from([(Item::Clipboard, Mode::Ask)]);
    sandbox
        .set_global(&f.writer, &mut f.packages, &global_ask)
        .unwrap();
    let app_entry = f.writer.sandbox_entry(10100).unwrap().unwrap();
    let own = Settings::parse(&app_entry.settings);
    assert_eq!(own.get(Item::Clipboard), None);
    let first_key = own.clipboard_key().unwrap().to_owned();
    assert_eq!(ask_lines(), [format!("ask 10100 {first_key}")]);
    assert_eq!(
        Settings::parse(&f.writer.sandbox_entry(10200).unwrap().unwrap().settings).clipboard_key(),
        None
    );
    assert_eq!(
        Settings::parse(&f.writer.sandbox_entry(1_010_100).unwrap().unwrap().settings)
            .clipboard_key(),
        None
    );

    // Clearing one inheriting app's choice rotates its key without marking it custom.
    let reset = BTreeMap::from([(Item::Clipboard, None)]);
    sandbox
        .configure(&f.writer, &mut f.packages, "com.app", 0, &reset)
        .unwrap();
    let second_key = Settings::parse(&f.writer.sandbox_entry(10100).unwrap().unwrap().settings)
        .clipboard_key()
        .unwrap()
        .to_owned();
    assert_ne!(second_key, first_key);
    assert_eq!(
        Settings::parse(&f.writer.sandbox_entry(10100).unwrap().unwrap().settings)
            .get(Item::Clipboard),
        None
    );
    assert_eq!(ask_lines(), [format!("ask 10100 {second_key}")]);

    // Re-selecting global Ask rotates the key again.
    sandbox
        .set_global(&f.writer, &mut f.packages, &global_ask)
        .unwrap();
    let third_key = Settings::parse(&f.writer.sandbox_entry(10100).unwrap().unwrap().settings)
        .clipboard_key()
        .unwrap()
        .to_owned();
    assert_ne!(third_key, second_key);
    assert_eq!(ask_lines(), [format!("ask 10100 {third_key}")]);

    // Re-entering Jail while global Ask is active mints a fresh key.
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 2000)
        .unwrap();
    let fourth_key = Settings::parse(&f.writer.sandbox_entry(10100).unwrap().unwrap().settings)
        .clipboard_key()
        .unwrap()
        .to_owned();
    assert_ne!(fourth_key, third_key);
    assert_eq!(ask_lines(), [format!("ask 10100 {fourth_key}")]);

    // Switching global back to On clears inherited keys.
    sandbox
        .set_global(
            &f.writer,
            &mut f.packages,
            &BTreeMap::from([(Item::Clipboard, Mode::On)]),
        )
        .unwrap();
    assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap().settings, "");
    assert!(ask_lines().is_empty());
}
