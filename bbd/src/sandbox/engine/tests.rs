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
use crate::sandbox::items::Part;
use crate::{
    sandbox::tests::{Fixture, Recorder, enabled},
    sandbox_item::Item,
    test_sync::{Rc, RefCell},
};

#[test]
fn taking_every_app_out_answers_before_the_client_gives_up() {
    assert!(DISABLE_ALL_WAIT >= Duration::from_secs(10));
    assert!(DISABLE_ALL_WAIT + appops::ANSWER_WAIT * 2 < control::BULK_COMMAND_WAIT);
}

#[test]
fn packages_sharing_the_uid_are_sandboxed_with_it() {
    let mut f = Fixture::new("sandbox-shared");
    let mut sandbox = f.sandbox();
    let answer = sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.two", 0, 1000)
        .unwrap();
    assert_eq!(
        answer,
        Enabled {
            uid: 10200,
            also: vec!["com.shared.one".into()]
        }
    );
    let alone = sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    assert!(alone.also.is_empty());
    assert_eq!(enabled(&sandbox), [10100, 10200]);
}

#[test]
fn the_uid_is_that_of_the_given_user() {
    let mut f = Fixture::new("sandbox-user");
    let mut sandbox = f.sandbox();
    let answer = sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 10, 1000)
        .unwrap();
    assert_eq!(answer.uid, 1_010_100);
    assert!(
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", u32::MAX, 1000)
            .is_err()
    );
}

#[test]
fn refuses_system_uids_itself_and_what_is_not_installed() {
    let mut f = Fixture::new("sandbox-refuse");
    let mut sandbox = f.sandbox();
    for package in ["com.android.phone", "li.mercury.bigbrother", "com.absent"] {
        assert!(
            sandbox
                .enable(&f.writer, &mut f.packages, package, 0, 1000)
                .is_err(),
            "{package}"
        );
    }
    assert!(f.writer.sandbox_entries().unwrap().is_empty());
    // The canary is how the sandbox is tested.
    sandbox
        .enable(
            &f.writer,
            &mut f.packages,
            "li.mercury.bigbrother.canary",
            0,
            1000,
        )
        .unwrap();
    assert_eq!(enabled(&sandbox), [10301]);
}

#[test]
fn disabling_keeps_the_android_id() {
    let mut f = Fixture::new("sandbox-identity");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let first = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert_eq!(first.android_id.len(), 16);
    assert!(
        first
            .android_id
            .chars()
            .all(|c| c.is_ascii_digit() || ('a'..='f').contains(&c))
    );
    assert_eq!((first.enabled, first.created), (true, 1000));

    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    assert!(enabled(&sandbox).is_empty());
    let disabled = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert!(!disabled.enabled);
    assert_eq!(disabled.android_id, first.android_id);

    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 2000)
        .unwrap();
    assert_eq!(f.writer.sandbox_entry(10100).unwrap(), Some(first));
    // Another app gets an identity of its own.
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 10, 2000)
        .unwrap();
    let other = f.writer.sandbox_entry(1_010_100).unwrap().unwrap();
    assert_ne!(
        other.android_id,
        f.writer.sandbox_entry(10100).unwrap().unwrap().android_id
    );
}

#[test]
fn the_snapshot_is_loaded_from_the_enabled_entries() {
    let mut f = Fixture::new("sandbox-load");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.one", 0, 1000)
        .unwrap();
    sandbox
        .disable(&f.writer, &mut f.packages, "com.shared.one", 0)
        .unwrap();
    assert_eq!(enabled(&f.sandbox()), [10100]);
}

#[test]
fn enabling_twice_or_disabling_what_is_not_sandboxed_does_nothing() {
    let mut f = Fixture::new("sandbox-idempotent");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.one", 0, 1000)
        .unwrap();
    // Through another package of the same uid.
    sandbox
        .enable(&f.writer, &mut f.packages, "com.shared.two", 0, 1000)
        .unwrap();
    assert_eq!(*log.borrow(), ["+gate", "+gate"]);
    assert!(
        sandbox
            .disable(&f.writer, &mut f.packages, "com.absent", 0)
            .is_err()
    );
}

#[test]
fn an_app_uninstalled_while_sandboxed_can_be_disabled() {
    let mut f = Fixture::new("sandbox-uninstalled");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let mut gone = Packages::new(f.dir.join("absent.list").to_str().unwrap());
    sandbox.disable(&f.writer, &mut gone, "com.app", 0).unwrap();
    assert!(enabled(&sandbox).is_empty());
    assert!(!f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);
}

#[test]
fn what_the_effects_find_changed_is_kept_and_written() {
    let mut f = Fixture::new("sandbox-found");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("appops", &log)]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox.keep_found(&f.writer);
    assert_eq!(
        sandbox.snapshot_read()[&10100].saved_permissions,
        "appops=granted"
    );
    assert_eq!(
        f.writer
            .sandbox_entry(10100)
            .unwrap()
            .unwrap()
            .saved_permissions,
        "appops=granted"
    );
}

#[test]
fn a_permission_change_is_written_again_after_a_failed_write() {
    let mut f = Fixture::new("sandbox-found-retry");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("appops", &log)]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    let db = f.dir.join("bb.db");
    let connection = rusqlite::Connection::open(crate::store::sandbox_path(&db)).unwrap();
    connection
        .execute_batch(
            "CREATE TRIGGER fail_saved_permission BEFORE UPDATE OF saved_permissions ON sandbox
                 BEGIN SELECT RAISE(FAIL, 'injected write failure'); END;",
        )
        .unwrap();
    sandbox.keep_found(&f.writer);
    assert_eq!(
        sandbox.snapshot_read()[&10100].saved_permissions,
        "appops=granted"
    );
    assert_eq!(
        f.writer
            .sandbox_entry(10100)
            .unwrap()
            .unwrap()
            .saved_permissions,
        ""
    );
    connection
        .execute_batch("DROP TRIGGER fail_saved_permission")
        .unwrap();
    sandbox.keep_found(&f.writer);
    let reopened = SandboxStore::open(&db).unwrap();
    assert_eq!(
        reopened
            .sandbox_entry(10100)
            .unwrap()
            .unwrap()
            .saved_permissions,
        "appops=granted"
    );
}

#[test]
fn effects_run_in_order_and_what_they_change_is_kept() {
    let mut f = Fixture::new("sandbox-effects");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![
        Recorder::new("gate", &log),
        Recorder::new("appops", &log),
    ]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    assert_eq!(
        f.writer.sandbox_entry(10100).unwrap().unwrap().saved_ops,
        "appops=1"
    );
    assert_eq!(sandbox.snapshot_read()[&10100].saved_ops, "appops=1");
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    assert_eq!(*log.borrow(), ["+gate", "+appops", "-gate", "-appops"]);
    assert!(sandbox.status().gate);
}

#[test]
fn a_failed_enable_is_undone() {
    let mut f = Fixture::new("sandbox-enable-fails");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut failing = Recorder::new("identity", &log);
    failing.fail_enable = true;
    let mut sandbox = f.sandbox_with(vec![
        Recorder::new("gate", &log),
        Recorder::new("appops", &log),
        failing,
    ]);

    let e = sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap_err();
    assert_eq!(format!("{e:#}"), "identity: refused");
    assert_eq!(*log.borrow(), ["+gate", "+appops", "-appops", "-gate"]);
    assert!(enabled(&sandbox).is_empty());
    assert_eq!(f.writer.sandbox_entry(10100).unwrap(), None);
}

#[test]
fn a_failed_reenable_keeps_the_disabled_entry() {
    let mut f = Fixture::new("sandbox-reenable-fails");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    let disabled = f.writer.sandbox_entry(10100).unwrap();
    let mut failing = Recorder::new("gate", &log);
    failing.fail_enable = true;
    let mut sandbox = f.sandbox_with(vec![failing]);
    assert!(
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 2000)
            .is_err()
    );
    assert_eq!(f.writer.sandbox_entry(10100).unwrap(), disabled);
}

#[test]
fn a_failed_disable_is_undone() {
    let mut f = Fixture::new("sandbox-disable-fails");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut failing = Recorder::new("appops", &log);
    failing.fail_disable = true;
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log), failing]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    log.borrow_mut().clear();

    assert!(
        sandbox
            .disable(&f.writer, &mut f.packages, "com.app", 0)
            .is_err()
    );
    assert_eq!(*log.borrow(), ["-gate", "+gate"]);
    assert_eq!(enabled(&sandbox), [10100]);
    assert!(f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);
}

#[test]
fn gate_coverage_only_counts_for_registered_uids() {
    let mut f = Fixture::new("sandbox-per-uid-gate");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    for name in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, name, 0, 1000)
            .unwrap();
    }
    let list = sandbox.list(&f.writer, &f.packages).unwrap();
    for app in list.apps {
        let missing = app
            .unmet
            .get(&Item::Storage)
            .is_some_and(|parts| parts.contains(&Part::Mounts));
        assert_eq!(missing, app.uid != 10100);
    }
}

#[test]
fn a_disabled_sandbox_is_not_inherited_by_the_next_package_at_its_uid() {
    let mut f = Fixture::new("sandbox-new-install");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
        .unwrap();
    sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap();
    let mut old = f.writer.sandbox_entry(10100).unwrap().unwrap();
    old.saved_ops = "android:camera=0".into();
    old.settings = "camera=off".into();
    f.writer.put_sandbox(&old).unwrap();
    std::fs::write(f.dir.join("packages.list"), "com.successor 10100 0 /d x\n").unwrap();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.successor", 0, 2000)
        .unwrap();
    let next = f.writer.sandbox_entry(10100).unwrap().unwrap();
    assert_ne!(old.android_id, next.android_id);
    assert_ne!(old.install_id, next.install_id);
    assert_eq!(next.created, 2000);
    assert!(next.saved_ops.is_empty() && next.settings.is_empty());
}

#[test]
fn an_app_must_be_installed_for_the_user_named() {
    let mut f = Fixture::new("sandbox-user-data");
    let user_data = f.dir.join("user");
    std::fs::create_dir_all(user_data.join("0/com.app")).unwrap();
    let mut sandbox = Sandbox::load(&f.writer, Vec::new(), Some(&user_data)).unwrap();
    let e = sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 10, 1000)
        .unwrap_err();
    assert_eq!(e.to_string(), "cannot verify the installation for user 10");
    // A directory with a different owner cannot establish an installation.
    if unsafe { libc::geteuid() } != 10100 {
        assert!(
            sandbox
                .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
                .is_err()
        );
    }
    // A user whose uids Android could not hold.
    assert!(
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", LAST_USER + 1, 1000)
            .is_err()
    );
}

#[test]
fn every_app_can_be_taken_out_at_once() {
    let mut f = Fixture::new("sandbox-disable-all");
    let log = Rc::new(RefCell::new(Vec::new()));
    let mut sandbox = f.sandbox_with(vec![Recorder::new("gate", &log)]);
    for package in ["com.app", "com.shared.one"] {
        sandbox
            .enable(&f.writer, &mut f.packages, package, 0, 1000)
            .unwrap();
    }
    assert_eq!(
        sandbox.disable_all(&f.writer),
        DisabledAll {
            disabled: 2,
            failed: vec![]
        }
    );
    assert!(enabled(&sandbox).is_empty());
    assert!(
        f.writer
            .sandbox_entries()
            .unwrap()
            .iter()
            .all(|e| !e.enabled)
    );

    // One that cannot be taken out is reported, and stays.
    let mut failing = Recorder::new("appops", &log);
    failing.fail_disable = true;
    let mut sandbox = f.sandbox_with(vec![failing]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 2000)
        .unwrap();
    assert_eq!(
        sandbox.disable_all(&f.writer),
        DisabledAll {
            disabled: 0,
            failed: vec![10100]
        }
    );
    assert_eq!(enabled(&sandbox), [10100]);
}

#[test]
fn requests_are_answered_with_one_json_line() {
    let mut f = Fixture::new("sandbox-answer");
    let mut sandbox = f.sandbox();
    let mut ask = |line: &str| -> serde_json::Value {
        let answer = sandbox.answer(line, &f.writer, &mut f.packages);
        assert!(!answer.contains('\n'));
        serde_json::from_str(&answer).unwrap()
    };
    assert_eq!(
        ask(r#"{"cmd":"sandbox.enable","package":"com.shared.one","user":0}"#),
        serde_json::json!({"ok": true, "uid": 10200, "also": ["com.shared.two"]})
    );
    // The user may be left out.
    assert_eq!(
        ask(r#"{"cmd":"sandbox.enable","package":"com.app"}"#)["uid"],
        10100
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.disable","package":"com.app","user":0}"#),
        serde_json::json!({"ok": true, "was_enabled": true})
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.disable","package":"com.app","user":0}"#),
        serde_json::json!({"ok": true, "was_enabled": false})
    );
    let listed = ask(r#"{"cmd":"sandbox.list"}"#);
    let apps: Vec<_> = listed["apps"]
        .as_array()
        .unwrap()
        .iter()
        .map(|app| {
            (
                app["uid"].clone(),
                app["package"].clone(),
                app["enabled"].clone(),
            )
        })
        .collect();
    assert_eq!(
        apps,
        [
            (10100.into(), "com.app".into(), false.into()),
            (10200.into(), "com.shared.one".into(), true.into())
        ]
    );
    assert_eq!(listed["apps"][1]["settings"], serde_json::json!({}));
    assert_eq!(listed["apps"][1]["items"]["camera"], "on");
    check_item_answers(&mut ask);
    check_folder_answers(&mut ask);
    check_status_and_errors(&mut ask);
}

fn check_folder_answers(ask: &mut impl FnMut(&str) -> serde_json::Value) {
    let shared = ask(
        r#"{"cmd":"sandbox.share","package":"com.shared.one","folder":"/sdcard/Documents/Notes/"}"#,
    );
    assert_eq!(shared["folders"], serde_json::json!(["Documents/Notes"]));
    // It is no item: what the app has a mode of its own for stays the same.
    assert_eq!(
        shared["settings"],
        serde_json::json!({"location": "coarse"})
    );
    let listed = ask(r#"{"cmd":"sandbox.list"}"#);
    assert_eq!(
        listed["apps"][1]["folders"],
        serde_json::json!(["Documents/Notes"])
    );
    assert_eq!(listed["apps"][0].get("folders"), None);
    // Changing an item keeps it.
    assert_eq!(
        ask(r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"location":"coarse"}}"#)
            ["folders"],
        serde_json::json!(["Documents/Notes"])
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.share","package":"com.shared.one","folder":"Android/data"}"#)["ok"],
        false
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.unshare","package":"com.shared.one","folder":"Music"}"#),
        serde_json::json!({"ok": false, "error": "Music is not shared"})
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.unshare","package":"com.shared.one","folder":"documents/notes"}"#)
            .get("folders"),
        None
    );
}

fn check_item_answers(ask: &mut impl FnMut(&str) -> serde_json::Value) {
    // Item by item, for one app and for all.
    assert_eq!(
        ask(
            r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"camera":"off","location":"coarse"}}"#
        ),
        serde_json::json!({
            "ok": true, "uid": 10200,
            "settings": {"location": "coarse", "camera": "off"},
            "items": {
                "storage": "on", "cpu_info": "on", "contacts": "on", "messages": "on",
                "calendar": "on", "accounts": "on", "clipboard": "on", "location": "coarse", "camera": "off",
                "microphone": "on", "body_sensors": "on", "device_ids": "on", "debug_state": "on", "root_state": "on",
             "bootloader_state": "on", "accessibility_state": "on",
                "installed_apps": "on", "nearby_devices": "on", "notification_content": "on",
                "screen_content": "on", "network": "off", "network_record": "off",
            },
        })
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"camera":null}}"#)["settings"],
        serde_json::json!({"location": "coarse"})
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"storage":"coarse"}}"#),
        serde_json::json!({"ok": false, "error": "storage cannot be coarse"})
    );
    assert_eq!(
        ask(
            r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"contacts":"foreground"}}"#
        ),
        serde_json::json!({"ok": false, "error": "contacts cannot be foreground"})
    );
    assert_eq!(
        ask(
            r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"camera":"foreground"}}"#
        )["items"]["camera"],
        "foreground"
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.set","package":"com.shared.one","settings":{"camera":null}}"#)["items"]
            ["camera"],
        "on"
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.global"}"#)["items"]["microphone"],
        "on"
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.set_global","settings":{"microphone":"off"}}"#)["items"]["microphone"],
        "off"
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.list"}"#)["apps"][1]["items"]["microphone"],
        "off"
    );
}

fn check_status_and_errors(ask: &mut impl FnMut(&str) -> serde_json::Value) {
    assert_eq!(
        ask(r#"{"cmd":"sandbox.status"}"#),
        serde_json::json!({
            "exceeding_chips": crate::sandbox::cpu::exceeding(),
            "ok": true, "gate": false, "appops": false, "network": false,
            "net_record": false, "dns_names": false, "traffic": false,
            "hook": {
                "android_id": false, "app_list": false, "uri_grants": false, "ad_id": false,
                "permissions": false, "legacy_access": false, "audio_answers": false,
                "projection": false, "groups": false, "kept_answers": false,
                "health": {
                    "android_id_hook": "not_loaded", "app_list_hook": "not_loaded",
                    "visible_apps_hook": "not_loaded",
                    "clipboard_hook": "not_loaded", "uri_grants_hook": "not_loaded", "ad_id_hook": "not_loaded",
                    "permissions_hook": "not_loaded", "legacy_access_hook": "not_loaded",
                    "projection_hook": "not_loaded", "groups_hook": "not_loaded",
                    "kept_answers_hook": "not_loaded", "self_ops_hook": "not_loaded", "usb_state_hook": "not_loaded",
                    "accessibility_hook": "not_loaded",
                    "app_names_hook": "not_loaded",
                },
            },
            "admitted": 0, "failed": 0, "new_apps_stopped": 0, "new_apps_pending": 0,
            "new_apps_held": false, "new_apps_failed": 0, "hold_p95_us": 0,
        })
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.enable","package":"com.absent"}"#),
        serde_json::json!({"ok": false, "error": "com.absent is not installed"})
    );
    assert_eq!(
        ask(r#"{"cmd":"sandbox.shred"}"#),
        serde_json::json!({"ok": false, "error": "unknown command"})
    );
    assert_eq!(ask("not json")["ok"], false);
    assert_eq!(ask(r#"{"cmd":"sandbox.enable"}"#)["ok"], false);
}

#[test]
fn a_failed_enable_commit_leaves_the_preimage_until_the_restart_can_clear_it() {
    use std::sync::Mutex;

    use crate::sandbox::appops::tests::recording_helper;

    let mut f = Fixture::new("sandbox-enable-commit-failure");
    let changed = Arc::new(Mutex::new(false));
    let (effect, set) = recording_helper({
        let changed = changed.clone();
        move |_, command| {
            if command.starts_with("set ") {
                *changed.lock().unwrap() = true;
            }
        }
    });
    let db = rusqlite::Connection::open(crate::store::sandbox_path(&f.dir.join("bb.db"))).unwrap();
    db.execute_batch(
        "CREATE TRIGGER fail_commit BEFORE INSERT ON sandbox
         BEGIN SELECT RAISE(ABORT, 'injected commit failure'); END;",
    )
    .unwrap();
    let mut sandbox = f.sandbox_with(vec![effect]);
    assert!(
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 0)
            .is_err()
    );
    assert!(*changed.lock().unwrap());
    assert!(f.writer.sandbox_entries().unwrap().is_empty());
    assert_eq!(f.writer.appops_undo().unwrap().len(), 1);
    drop(sandbox);
    assert!(
        set.join()
            .unwrap()
            .iter()
            .any(|command| command.starts_with("set "))
    );

    db.execute_batch(
        "DROP TRIGGER fail_commit;
         CREATE TRIGGER fail_clear BEFORE DELETE ON sandbox_appops_undo
         BEGIN SELECT RAISE(ABORT, 'injected clear failure'); END;",
    )
    .unwrap();
    let (effect, undo) = recording_helper({
        let changed = changed.clone();
        move |_, command| {
            assert!(command.starts_with("undo 10100 android:camera=4,"));
            *changed.lock().unwrap() = false;
        }
    });
    let mut restarted = f.sandbox_with(vec![effect]);
    restarted.resume(&f.writer, &mut f.packages);
    restarted.recover_appops(&f.writer, &mut f.packages);
    assert!(!*changed.lock().unwrap());
    assert_eq!(f.writer.appops_undo().unwrap().len(), 1);
    db.execute_batch("DROP TRIGGER fail_clear").unwrap();
    restarted.recover_appops(&f.writer, &mut f.packages);
    assert!(f.writer.appops_undo().unwrap().is_empty());
    assert!(f.writer.sandbox_entries().unwrap().is_empty());
    drop(restarted);
    assert_eq!(
        undo.join()
            .unwrap()
            .iter()
            .filter(|line| line.starts_with("undo ") || line.starts_with("check-undo "))
            .count(),
        2
    );
}

#[test]
fn a_stale_enable_clears_the_unused_undo_before_capturing_again() {
    use crate::{sandbox::appops::tests::helper_rejecting_stale_changes, store::SandboxReader};

    let mut f = Fixture::new("sandbox-stale-enable");
    let db = f.dir.join("bb.db");
    let mut attempts = 0;
    let (effect, sent) = helper_rejecting_stale_changes(move |command| {
        let reader = SandboxReader::open(&db).unwrap();
        if command.starts_with("capture ") {
            assert!(reader.appops_undo().unwrap().is_empty());
        }
        if command.starts_with("set ") {
            assert_eq!(reader.appops_undo().unwrap().len(), 1);
            attempts += 1;
            return attempts == 1;
        }
        false
    });
    let mut sandbox = f.sandbox_with(vec![effect]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 0)
        .unwrap();
    assert_eq!(enabled(&sandbox), [10100]);
    assert!(sandbox.appops_undo.is_empty());
    assert!(f.writer.appops_undo().unwrap().is_empty());
    assert!(f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);
    drop(sandbox);
    let sent = sent.join().unwrap();
    let kinds: Vec<_> = sent
        .iter()
        .map(|line| line.split_ascii_whitespace().next().unwrap())
        .collect();
    assert_eq!(kinds, ["capture", "set", "capture", "set", "verify"]);
}

#[test]
fn exhausting_stale_disable_attempts_keeps_the_entry_and_clears_the_undo() {
    use crate::sandbox::appops::tests::helper_rejecting_stale_changes;

    let mut f = Fixture::new("sandbox-stale-disable");
    let (effect, sent) = helper_rejecting_stale_changes(|command| command.starts_with("restore "));
    let mut sandbox = f.sandbox_with(vec![effect]);
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 0)
        .unwrap();
    let original = f.writer.sandbox_entry(10100).unwrap();

    let error = sandbox
        .disable(&f.writer, &mut f.packages, "com.app", 0)
        .unwrap_err();

    assert!(error.is::<appops::StalePreimage>());
    assert_eq!(f.writer.sandbox_entry(10100).unwrap(), original);
    assert_eq!(sandbox.snapshot_read().get(&10100), original.as_ref());
    assert!(sandbox.appops_undo.is_empty());
    assert!(f.writer.appops_undo().unwrap().is_empty());
    drop(sandbox);
    let sent = sent.join().unwrap();
    assert_eq!(
        sent.iter()
            .filter(|line| line.starts_with("restore "))
            .count(),
        3
    );
    assert_eq!(
        sent.iter()
            .filter(|line| line.starts_with("capture "))
            .count(),
        4
    );
    assert!(sent.iter().all(|line| !line.starts_with("undo ")));
}

#[test]
fn a_stale_undo_whose_delete_failed_is_cleared_without_applying_it() {
    use crate::sandbox::appops::tests::helper_rejecting_stale_changes;

    let mut f = Fixture::new("sandbox-stale-delete");
    let (effect, sent) = helper_rejecting_stale_changes(|command| command.starts_with("set "));
    let db = rusqlite::Connection::open(crate::store::sandbox_path(&f.dir.join("bb.db"))).unwrap();
    db.execute_batch(
        "CREATE TRIGGER fail_clear BEFORE DELETE ON sandbox_appops_undo
         BEGIN SELECT RAISE(ABORT, 'injected clear failure'); END;",
    )
    .unwrap();
    let mut sandbox = f.sandbox_with(vec![effect]);
    assert!(
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 0)
            .is_err()
    );
    assert_eq!(f.writer.appops_undo().unwrap().len(), 1);

    db.execute_batch("DROP TRIGGER fail_clear").unwrap();
    sandbox.recover_appops(&f.writer, &mut f.packages);

    assert!(sandbox.appops_undo.is_empty());
    assert!(f.writer.appops_undo().unwrap().is_empty());
    assert!(f.writer.sandbox_entry(10100).unwrap().is_none());
    drop(sandbox);
    let sent = sent.join().unwrap();
    assert_eq!(
        sent.iter().filter(|line| line.starts_with("set ")).count(),
        1
    );
    assert!(sent.iter().all(|line| !line.starts_with("undo ")));
}

#[test]
fn disable_matching_rejects_mismatched_uid_or_install_id() {
    let mut f = Fixture::new("sandbox-disable-matching");
    let mut sandbox = f.sandbox();
    sandbox
        .enable(&f.writer, &mut f.packages, "com.app", 0, 0)
        .unwrap();
    let entry = f.writer.sandbox_entry(10100).unwrap().unwrap();

    // Wrong UID refuses without disabling the live sandbox entry.
    assert!(
        sandbox
            .disable_matching(
                &f.writer,
                &mut f.packages,
                "com.app",
                0,
                Some(10199),
                Some(&entry.install_id),
            )
            .is_err()
    );
    // Wrong install_id refuses without disabling the live sandbox entry.
    assert!(
        sandbox
            .disable_matching(
                &f.writer,
                &mut f.packages,
                "com.app",
                0,
                Some(10100),
                Some("00000000000000000000000000000000"),
            )
            .is_err()
    );
    assert!(f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);

    // Exact match disables cleanly.
    let disabled = sandbox
        .disable_matching(
            &f.writer,
            &mut f.packages,
            "com.app",
            0,
            Some(10100),
            Some(&entry.install_id),
        )
        .unwrap();
    assert!(disabled.was_enabled);
    assert!(!f.writer.sandbox_entry(10100).unwrap().unwrap().enabled);
}
