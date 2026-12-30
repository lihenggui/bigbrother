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

use std::collections::BTreeSet;

use super::*;

#[test]
fn settings_are_written_and_read_back() {
    let mut settings = Settings::default();
    settings.set(Item::Camera, Some(Mode::Off)).unwrap();
    settings.set(Item::Location, Some(Mode::Coarse)).unwrap();
    let text = settings.to_text();
    assert_eq!(text, "location=coarse,camera=off");
    assert_eq!(Settings::parse(&text), settings);
    assert_eq!(Settings::parse(""), Settings::default());
}

#[test]
fn what_is_not_known_or_not_allowed_is_left_out() {
    // `deny` is not a mode (any more): the item follows the global settings.
    let settings =
        Settings::parse("camera=off,teleport=on,storage=coarse,x,=,contacts=deny,location=coarse");
    assert_eq!(settings.to_text(), "location=coarse,camera=off");
    let mut settings = Settings::default();
    assert!(settings.set(Item::Camera, Some(Mode::Coarse)).is_err());
    assert_eq!(Mode::parse("deny"), None);
    // Foreground is for what Android grants while an app is in use.
    for item in [Item::Location, Item::Camera, Item::Microphone] {
        settings.set(item, Some(Mode::Foreground)).unwrap();
    }
    for item in [Item::Contacts, Item::Storage, Item::BodySensors] {
        assert!(settings.set(item, Some(Mode::Foreground)).is_err());
    }
    assert_eq!(
        Settings::parse("contacts=foreground,camera=foreground").to_text(),
        "camera=foreground"
    );
}

#[test]
fn an_apps_own_settings_go_over_the_global_ones_and_the_rest_are_on() {
    let mut global = Settings::default();
    global.set(Item::Camera, Some(Mode::Off)).unwrap();
    global.set(Item::Microphone, Some(Mode::Off)).unwrap();
    let mut own = Settings::default();
    own.set(Item::Microphone, Some(Mode::On)).unwrap();
    let applies = own.over(&global);
    assert_eq!(applies.mode(Item::Camera), Mode::Off);
    assert_eq!(applies.mode(Item::Microphone), Mode::On);
    assert_eq!(applies.mode(Item::Contacts), Mode::On);
    // The network is left to the app unless it is set.
    assert_eq!(applies.mode(Item::Network), Mode::Off);
    assert_eq!(
        Settings::parse("network=on")
            .over(&global)
            .mode(Item::Network),
        Mode::On
    );
    assert_eq!(
        own.over(&Settings::parse("network=on")).mode(Item::Network),
        Mode::On
    );
    assert_eq!(applies.iter().count(), Item::ALL.len());
    // Following the global settings again.
    own.set(Item::Microphone, None).unwrap();
    assert_eq!(own.over(&global).mode(Item::Microphone), Mode::Off);
}

#[test]
fn recording_reports_when_dns_names_are_unavailable() {
    let mut items = Settings::default();
    for item in Item::ALL {
        items.set(item, Some(Mode::Off)).unwrap();
    }
    items.set(Item::NetworkRecord, Some(Mode::On)).unwrap();
    let missing_map = items.unmet(&InPlace::default(), |_| true);
    assert_eq!(
        serde_json::to_value(missing_map).unwrap(),
        serde_json::json!({"network_record": ["recording"]})
    );
    let recording = InPlace {
        recording: true,
        ..InPlace::default()
    };
    assert_eq!(
        items.unmet(&recording, |_| true)[&Item::NetworkRecord],
        [Part::DnsNames]
    );
    let names = InPlace {
        dns_names: true,
        ..recording
    };
    assert!(items.unmet(&names, |_| true).is_empty());
}

fn all_parts() -> InPlace {
    InPlace {
        mounts: true,
        mediafs: true,
        android_id_hook: true,
        app_list_hook: true,
        visible_apps_hook: true,
        uri_grants_hook: true,
        contacts_hook: true,
        clipboard_hook: true,
        ad_id_hook: true,
        permissions_hook: true,
        legacy_access_hook: true,
        audio_answers: true,
        projection_hook: true,
        groups_hook: true,
        kept_answers_hook: true,
        kept: [false; 2],
        packet_filter: true,
        network_dns: true,
        recording: true,
        dns_names: true,
        usb_state_hook: true,
        accessibility_hook: true,
        app_names_hook: true,
        debug_ports: true,
        hidden: Hidden::ALL,
        readback: true,
    }
}

/// Settings with `item` on and every other off.
fn only(item: Item) -> Settings {
    let mut items = Settings::default();
    for each in Item::ALL {
        let mode = if each == item { Mode::On } else { Mode::Off };
        items.modes.insert(each, mode);
    }
    items
}

#[test]
fn each_state_of_the_device_is_hidden_by_parts_of_its_own() {
    use Item::{AccessibilityState, BootloaderState, CpuInfo, DebugState, RootState};
    let without = |change: fn(&mut InPlace)| {
        let mut parts = all_parts();
        change(&mut parts);
        parts
    };
    for (parts, missing, items) in [
        (
            without(|parts| parts.usb_state_hook = false),
            Part::UsbStateHook,
            vec![DebugState],
        ),
        (
            without(|parts| parts.debug_ports = false),
            Part::DebugPorts,
            vec![DebugState],
        ),
        (
            without(|parts| parts.accessibility_hook = false),
            Part::AccessibilityHook,
            vec![AccessibilityState],
        ),
        (
            without(|parts| parts.hidden = Hidden::DEBUGGING),
            Part::DeviceState,
            vec![CpuInfo, RootState, BootloaderState],
        ),
        (
            without(|parts| parts.hidden = Hidden::ALL.without(Hidden::DEBUGGING)),
            Part::DeviceState,
            vec![DebugState],
        ),
    ] {
        for item in [
            CpuInfo,
            DebugState,
            RootState,
            BootloaderState,
            AccessibilityState,
        ] {
            assert!(only(item).unmet(&all_parts(), |_| true).is_empty());
            let unmet = only(item).unmet(&parts, |_| true);
            let expected = items.contains(&item).then(|| (item, vec![missing]));
            assert_eq!(unmet, expected.into_iter().collect(), "{item:?}");
        }
        // No other item goes with them.
        let all = Settings::all_on().unmet(&parts, |_| true);
        assert_eq!(all.into_keys().collect::<Vec<_>>(), items);
    }
}

#[test]
fn an_app_held_to_nothing_does_not_wait_for_the_helper() {
    let mut items = Settings::default();
    for item in Item::ALL {
        items.modes.insert(item, Mode::Off);
    }
    items.modes.insert(Item::DebugState, Mode::On);
    let unread = InPlace {
        readback: false,
        ..all_parts()
    };
    assert!(items.unmet(&unread, |_| false).is_empty());
    let unhooked = InPlace {
        permissions_hook: false,
        ..unread
    };
    assert_eq!(
        items.unmet(&unhooked, |_| false),
        BTreeMap::from([(Item::DebugState, vec![Part::PermissionsHook])])
    );
}

#[test]
fn hiding_the_state_of_the_device_changes_nothing_an_app_needs_to_start() {
    let with = Settings::all_on().mounts();
    let without = Mounts {
        hidden: Hidden::NOTHING,
        ..with
    };
    assert!(with.hidden == Hidden::ALL && with.requires_same(without));
    assert!(!with.requires_same(Mounts { chip: None, ..with }));
}

#[test]
fn an_item_is_in_effect_only_with_all_its_parts() {
    let all = all_parts();
    let items = Settings::all_on();
    assert!(items.unmet(&all, |_| true).is_empty());

    // The ANDROID_ID answered but the phone's state not held: the
    // device identifiers are not in effect, for that part only.
    let unmet = items.unmet(&all, |op| op != "android:read_phone_state");
    assert_eq!(unmet.len(), 1);
    assert_eq!(unmet[&Item::DeviceIds], [Part::AppOps]);

    let none = InPlace::default();
    let unmet = items.unmet(&none, |_| false);
    assert_eq!(
        unmet[&Item::Storage],
        [Part::Mounts, Part::AppOps, Part::UriGrantsHook]
    );
    assert_eq!(unmet[&Item::CpuInfo], [Part::Mounts]);
    assert_eq!(
        unmet[&Item::DeviceIds],
        [
            Part::AppOps,
            Part::AndroidIdHook,
            Part::AdIdHook,
            Part::PermissionsHook,
            Part::LegacyAccessHook
        ]
    );
    assert_eq!(
        unmet[&Item::InstalledApps],
        [Part::AppOps, Part::AppListHook]
    );
    assert_eq!(unmet[&Item::Accounts], [Part::AppOps]);

    // Read back: the app is granted what the items withhold.
    let read = InPlace {
        readback: true,
        ..none
    };
    let unmet = items.unmet(&read, |_| false);
    assert_eq!(
        unmet[&Item::DeviceIds],
        [
            Part::AppOps,
            Part::AndroidIdHook,
            Part::AdIdHook,
            Part::PermissionsHook,
            Part::LegacyAccessHook,
            Part::KeptAnswersHook
        ]
    );
    assert_eq!(
        unmet[&Item::InstalledApps],
        [
            Part::AppOps,
            Part::PermissionsHook,
            Part::GroupsHook,
            Part::KeptAnswersHook,
            Part::AppListHook
        ]
    );
    assert_eq!(
        unmet[&Item::Accounts],
        [Part::AppOps, Part::PermissionsHook, Part::KeptAnswersHook]
    );
    assert_eq!(unmet[&Item::Camera], [Part::AppOps]);
    assert_eq!(unmet[&Item::Network], [Part::Mounts, Part::PacketFilter]);

    // Photos mode reports Part::MediaFs when the FUSE view is not running,
    // while isolated storage does not require mediafs.
    let mut photos = Settings::default();
    photos.set(Item::Storage, Some(Mode::Photos)).unwrap();
    let without_mediafs = InPlace {
        mediafs: false,
        ..all
    };
    assert_eq!(
        photos.unmet(&without_mediafs, |_| true)[&Item::Storage],
        [Part::MediaFs]
    );
    assert_eq!(serde_json::to_value(Part::MediaFs).unwrap(), "mediafs");
    assert!(photos.unmet(&all, |_| true).is_empty());
    assert!(
        Settings::default()
            .unmet(&without_mediafs, |_| true)
            .is_empty()
    );
}

#[test]
fn an_item_is_not_in_effect_while_a_native_service_keeps_an_answer_that_grants_it() {
    let parts = all_parts();
    let items = Settings::all_on();
    assert!(items.unmet(&parts, |_| true).is_empty());

    // SurfaceFlinger told the app holds DUMP: each item that withholds it.
    let dump = InPlace {
        kept: [true, false],
        ..parts
    };
    let unmet = items.unmet(&dump, |_| true);
    let withholding: BTreeSet<Item> = Item::ALL
        .into_iter()
        .filter(|item| item.withheld().contains(&DUMP))
        .collect();
    assert_eq!(unmet.keys().copied().collect::<BTreeSet<_>>(), withholding);
    assert!(unmet.values().all(|parts| parts == &[Part::AnswerKept]));
    // The frame buffer: only the screen content.
    let frame_buffer = InPlace {
        kept: [false, true],
        ..parts
    };
    assert_eq!(
        items.unmet(&frame_buffer, |_| true),
        BTreeMap::from([(Item::ScreenContent, vec![Part::AnswerKept])])
    );

    // Without the hook seeing the answers, those granted are unknown.
    let unseen = InPlace {
        kept_answers_hook: false,
        ..parts
    };
    assert!(items.unmet(&unseen, |_| true).is_empty());
    let unmet = items.unmet(&unseen, |name| name != DUMP);
    assert_eq!(unmet.keys().copied().collect::<BTreeSet<_>>(), withholding);
    assert!(
        unmet
            .values()
            .all(|parts| parts == &[Part::KeptAnswersHook])
    );
}

#[test]
fn the_logs_are_kept_only_once_a_starting_process_is_left_without_their_group() {
    let parts = InPlace {
        groups_hook: false,
        ..all_parts()
    };
    let items = Settings::all_on();
    // The dumps and DropBox ask only the permission.
    assert!(items.unmet(&parts, |name| name != DUMP).is_empty());
    assert!(
        items
            .unmet(&parts, |name| name != READ_DROPBOX_DATA)
            .is_empty()
    );
    let unmet = items.unmet(&parts, |name| name != READ_LOGS);
    assert_eq!(
        unmet.keys().copied().collect::<BTreeSet<_>>(),
        BTreeSet::from([
            Item::InstalledApps,
            Item::Location,
            Item::NotificationContent
        ])
    );
    assert!(unmet.values().all(|parts| parts == &[Part::GroupsHook]));
    let net_usage_unmet = items.unmet(&parts, |name| name != READ_NETWORK_USAGE_HISTORY);
    assert_eq!(
        net_usage_unmet,
        BTreeMap::from([(Item::InstalledApps, vec![Part::GroupsHook])])
    );
    let with_groups = InPlace {
        groups_hook: true,
        ..parts
    };
    assert!(
        items
            .unmet(&with_groups, |name| name != READ_LOGS)
            .is_empty()
    );

    // The groups go with the items that withhold what gives them.
    assert_eq!(items.withheld_groups(), [LOG_GROUP, 3006]);
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Accounts, Some(Mode::On)).unwrap();
    assert!(own.over(&Settings::all_on()).withheld_groups().is_empty());
    own.set(Item::Location, Some(Mode::Foreground)).unwrap();
    assert_eq!(own.over(&Settings::all_on()).withheld_groups(), [LOG_GROUP]);
}

#[test]
fn the_projection_hook_is_needed_only_for_an_app_allowed_to_skip_the_question() {
    let parts = InPlace {
        projection_hook: false,
        groups_hook: false,
        ..all_parts()
    };
    let items = Settings::all_on();
    assert!(items.unmet(&parts, |_| true).is_empty());
    let unmet = items.unmet(&parts, |name| name != PROJECT_MEDIA_OP);
    assert_eq!(unmet.len(), 1);
    assert_eq!(unmet[&Item::ScreenContent], [Part::ProjectionHook]);
    // The permission hook does not answer it, nor this one the permissions.
    let capture = "android.permission.CAPTURE_VIDEO_OUTPUT";
    assert!(items.unmet(&parts, |name| name != capture).is_empty());
    let projection_only = InPlace {
        permissions_hook: false,
        projection_hook: true,
        groups_hook: true,
        ..parts
    };
    assert!(
        !items
            .unmet(&projection_only, |name| name != PROJECT_MEDIA_OP)
            .contains_key(&Item::ScreenContent)
    );
    assert_eq!(
        items.unmet(&projection_only, |name| name != capture)[&Item::ScreenContent],
        [Part::PermissionsHook]
    );
}

#[test]
fn the_permission_hook_is_needed_only_where_the_system_gives_what_an_item_withholds() {
    let without_hook = InPlace {
        permissions_hook: false,
        ..all_parts()
    };
    let items = Settings::all_on();
    // An app given none of them: nothing to withhold, but the device
    // identifiers, which the phone gives by other grants too.
    let hook_only = BTreeMap::from([(Item::DeviceIds, vec![Part::PermissionsHook])]);
    assert_eq!(items.unmet(&without_hook, |_| true), hook_only);

    // Losing legacy access alone only affects device identifiers.
    let no_legacy = InPlace {
        permissions_hook: true,
        legacy_access_hook: false,
        ..without_hook
    };
    assert_eq!(
        items.unmet(&no_legacy, |_| true),
        BTreeMap::from([(Item::DeviceIds, vec![Part::LegacyAccessHook])])
    );

    // A preinstalled app given the accounts of every app.
    let accounts = "android.permission.GET_ACCOUNTS_PRIVILEGED";
    let unmet = items.unmet(&without_hook, |name| name != accounts);
    assert_eq!(unmet.len(), 2);
    assert_eq!(unmet[&Item::Accounts], [Part::PermissionsHook]);
    assert_eq!(unmet[&Item::DeviceIds], [Part::PermissionsHook]);

    // With the hook, the system answers the app does not hold it.
    let with_hook = InPlace {
        permissions_hook: true,
        ..without_hook
    };
    assert!(items.unmet(&with_hook, |name| name != accounts).is_empty());
    // Until audioserver takes the hook's answers, it goes on giving the
    // microphone's capture permissions, and nothing else.
    let audio_stale = InPlace {
        audio_answers: false,
        projection_hook: true,
        groups_hook: true,
        ..with_hook
    };
    let capture = "android.permission.CAPTURE_AUDIO_OUTPUT";
    let unmet = items.unmet(&audio_stale, |name| name != capture);
    assert_eq!(unmet.len(), 1);
    assert_eq!(unmet[&Item::Microphone], [Part::AudioAnswers]);
    assert!(
        items
            .unmet(&audio_stale, |name| name != accounts)
            .is_empty()
    );

    // Its grants not read back yet: pending with the app ops, which
    // the app is not known to be held to either.
    let not_read = InPlace {
        readback: false,
        ..without_hook
    };
    let mut unmet = items.unmet(&not_read, |_| false);
    assert_eq!(
        unmet.remove(&Item::DeviceIds),
        Some(vec![Part::AppOps, Part::PermissionsHook])
    );
    assert!(unmet.values().all(|parts| parts == &[Part::AppOps]));
    assert!(unmet.contains_key(&Item::Accounts));

    // The helper looks at every permission withheld.
    let looked_at = withheld_by_items();
    for item in Item::ALL {
        assert!(item.withheld().iter().all(|name| looked_at.contains(name)));
    }
}

#[test]
fn the_network_is_not_something_a_process_holds() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Network, Some(Mode::On)).unwrap();
    let items = own.over(&Settings::default());
    assert!(items.any_on() && items.network_refused());
    assert!(!items.any_held_by_a_process());
    assert!(items.op_targets().is_empty());
    assert!(own.set(Item::Network, Some(Mode::Foreground)).is_err());
}

#[test]
fn the_notifications_and_the_screen_are_taken_as_permissions_are() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::NotificationContent, Some(Mode::On)).unwrap();
    let items = own.over(&Settings::default());
    assert_eq!(items.taken_permissions(), [NOTIFICATION_ACCESS]);
    assert!(items.op_targets().is_empty());
    assert!(items.any_on());
    assert_eq!(items.mounts(), Mounts::default());

    own.set(Item::ScreenContent, Some(Mode::On)).unwrap();
    let items = own.over(&Settings::default());
    assert_eq!(
        items.taken_permissions(),
        [NOTIFICATION_ACCESS, SCREEN_ACCESS]
    );
    // In effect only while the helper keeps the access taken.
    let all = all_parts();
    assert!(items.unmet(&all, |_| true).is_empty());
    let unmet = items.unmet(&all, |name| name != SCREEN_ACCESS);
    assert_eq!(unmet.len(), 1);
    assert_eq!(unmet[&Item::ScreenContent], [Part::AppOps]);
    // Neither has another mode.
    for item in [Item::NotificationContent, Item::ScreenContent] {
        assert!(!item.allows(&Mode::Coarse) && !item.allows(&Mode::Foreground));
    }
}

#[test]
fn items_that_are_off_coarse_or_foreground_ask_only_for_what_they_do() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Location, Some(Mode::Coarse)).unwrap();
    let items = own.over(&Settings::default());
    // Read back, the app holds none of what the hook withholds: it is
    // held from the dumps.
    let read = InPlace {
        readback: true,
        ..InPlace::default()
    };
    // Coarse takes the precise location permission and holds no op: the
    // location ops not being held is nothing missing.
    let held = |name: &str| [PRECISE_LOCATION, DUMP, READ_LOGS, READ_DROPBOX_DATA].contains(&name);
    assert!(items.unmet(&read, held).is_empty());
    let unmet = items.unmet(&InPlace::default(), |_| false);
    assert_eq!(unmet.keys().copied().collect::<Vec<_>>(), [Item::Location]);

    // Foreground holds the camera op, at another mode.
    own.set(Item::Camera, Some(Mode::Foreground)).unwrap();
    let items = own.over(&Settings::default());
    let unmet = items.unmet(&read, held);
    assert_eq!(unmet.keys().copied().collect::<Vec<_>>(), [Item::Camera]);
}

#[test]
fn with_every_item_off_nothing_is_done() {
    let mut off = Settings::default();
    for item in Item::ALL {
        off.set(item, Some(Mode::Off)).unwrap();
    }
    let applies = off.over(&Settings::all_on());
    assert!(!applies.any_on());
    assert_eq!(applies.mounts(), Mounts::default());
    assert!(applies.hooked().is_empty());
    assert!(applies.op_targets().is_empty());
    assert!(applies.taken_permissions().is_empty());
    assert!(!applies.network_refused());
}

#[test]
fn the_hook_carries_out_its_items_that_are_on_in_list_order() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Accounts, Some(Mode::On)).unwrap();
    own.set(Item::DeviceIds, Some(Mode::On)).unwrap();
    assert_eq!(own.over(&Settings::all_on()).hooked(), [Item::DeviceIds]);
    assert_eq!(
        Settings::all_on().hooked(),
        [
            Item::DeviceIds,
            Item::InstalledApps,
            Item::Storage,
            Item::DebugState,
            Item::AccessibilityState
        ]
    );
}

#[test]
fn the_hook_withholds_the_permissions_of_the_items_that_are_not_off() {
    let mut own = Settings::default();
    own.set(Item::DeviceIds, Some(Mode::Off)).unwrap();
    own.set(Item::Accounts, Some(Mode::On)).unwrap();
    own.set(Item::Microphone, Some(Mode::Off)).unwrap();
    own.set(Item::ScreenContent, Some(Mode::Off)).unwrap();
    assert_eq!(
        own.over(&Settings::all_on()).withheld_permissions(),
        [
            "android.permission.GET_ACCOUNTS_PRIVILEGED",
            DUMP,
            READ_LOGS,
            READ_DROPBOX_DATA,
            "android.permission.READ_NETWORK_USAGE_HISTORY",
        ]
    );
    // Named once, while any item that withholds it is on.
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Location, Some(Mode::Coarse)).unwrap();
    assert_eq!(
        own.over(&Settings::all_on()).withheld_permissions(),
        [DUMP, READ_LOGS, READ_DROPBOX_DATA]
    );
    assert_eq!(
        withheld_by_items()
            .iter()
            .filter(|name| **name == DUMP)
            .count(),
        1
    );
    // Recording other apps and calls is not a use in the foreground.
    own.set(Item::Microphone, Some(Mode::Foreground)).unwrap();
    let withheld = own.over(&Settings::all_on()).withheld_permissions();
    assert!(withheld.contains(&"android.permission.CAPTURE_AUDIO_OUTPUT"));
    assert!(withheld.contains(&"android.permission.CALL_AUDIO_INTERCEPTION"));
    let mut off = Settings::default();
    for item in Item::ALL {
        off.set(item, Some(Mode::Off)).unwrap();
    }
    assert!(off.withheld_permissions().is_empty());
}

#[test]
fn op_targets_follow_the_modes() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Contacts, Some(Mode::On)).unwrap();
    own.set(Item::Location, Some(Mode::Coarse)).unwrap();
    let coarse = own.over(&Settings::default());
    // Coarse holds no location op: it takes the precise location
    // permission.
    assert_eq!(
        coarse.op_targets(),
        [
            ("android:read_contacts", OpMode::Ignored),
            ("android:write_contacts", OpMode::Ignored)
        ]
    );
    assert_eq!(coarse.taken_permissions(), [PRECISE_LOCATION]);
    own.set(Item::Location, Some(Mode::On)).unwrap();
    let on = own.over(&Settings::default());
    assert!(
        on.op_targets()
            .contains(&("android:wifi_scan", OpMode::Ignored))
    );
    assert!(on.taken_permissions().is_empty());
}

#[test]
fn foreground_holds_the_ops_in_the_foreground() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    for item in [Item::Location, Item::Camera, Item::Microphone] {
        own.set(item, Some(Mode::Foreground)).unwrap();
    }
    let foreground = own.over(&Settings::default());
    assert_eq!(
        foreground.op_targets(),
        [
            ("android:coarse_location", OpMode::Foreground),
            ("android:fine_location", OpMode::Foreground),
            ("android:wifi_scan", OpMode::Foreground),
            ("android:camera", OpMode::Foreground),
            ("android:record_audio", OpMode::Foreground),
        ]
    );
    assert!(foreground.taken_permissions().is_empty());
    assert!(foreground.any_on());
    assert_eq!(foreground.mounts(), Mounts::default());
}

#[test]
fn items_and_modes_have_stable_names() {
    for item in Item::ALL {
        assert_eq!(Item::from_name(item.name()), Some(item));
        let json = serde_json::to_string(&item).unwrap();
        assert_eq!(json, format!("\"{}\"", item.name()));
    }
    assert_eq!(Mode::parse("coarse"), Some(Mode::Coarse));
    assert_eq!(serde_json::to_string(&Mode::Coarse).unwrap(), "\"coarse\"");
    assert_eq!(Mode::parse("foreground"), Some(Mode::Foreground));
    assert_eq!(
        serde_json::to_string(&Mode::Foreground).unwrap(),
        "\"foreground\""
    );
    assert_eq!(Mode::parse("selected_photos"), Some(Mode::SelectedPhotos));
    assert_eq!(
        serde_json::to_string(&Mode::SelectedPhotos).unwrap(),
        "\"selected_photos\""
    );
    assert_eq!(Mode::parse("photos"), Some(Mode::Photos));
    assert_eq!(serde_json::to_string(&Mode::Photos).unwrap(), "\"photos\"");
}

#[test]
fn selected_photos_is_storage_only_and_leaves_user_selected_op_unheld() {
    for item in Item::ALL {
        assert_eq!(item.allows(&Mode::SelectedPhotos), item == Item::Storage);
    }
    assert_eq!(
        Settings::parse("storage=selected_photos,camera=selected_photos").to_text(),
        "storage=selected_photos"
    );

    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Storage, Some(Mode::SelectedPhotos)).unwrap();
    let selected = own.over(&Settings::default());
    assert_eq!(selected.mounts().storage, StorageMount::Isolated);
    assert!(selected.any_held_by_a_process());
    assert!(selected.taken_permissions().is_empty());

    let targets = selected.op_targets();
    assert_eq!(targets.len(), Item::Storage.ops().len() - 1);
    assert!(!targets.iter().any(|(op, _)| *op == SELECTED_PHOTOS_OP));
    for op in Item::Storage.ops() {
        if *op != SELECTED_PHOTOS_OP {
            assert!(targets.contains(&(*op, OpMode::Ignored)), "missing {op}");
        }
    }

    let in_place = InPlace {
        mounts: true,
        mediafs: true,
        uri_grants_hook: true,
        contacts_hook: true,
        clipboard_hook: true,
        ..InPlace::default()
    };
    assert!(
        selected
            .unmet(&in_place, |op| op != SELECTED_PHOTOS_OP)
            .is_empty()
    );
    let unmet = selected.unmet(&in_place, |op| op != "android:read_media_images");
    assert_eq!(unmet[&Item::Storage], [Part::AppOps]);
}

#[test]
fn photos_mode_is_storage_only_and_releases_only_visual_media_ops() {
    for item in Item::ALL {
        assert_eq!(item.allows(&Mode::Photos), item == Item::Storage);
    }
    assert_eq!(
        Settings::parse("storage=photos,camera=photos").to_text(),
        "storage=photos"
    );

    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Storage, Some(Mode::Photos)).unwrap();
    let photos = own.over(&Settings::default());
    assert_eq!(photos.mounts().storage, StorageMount::Photos);
    assert!(photos.any_held_by_a_process());
    assert!(photos.taken_permissions().is_empty());

    let targets = photos.op_targets();
    assert_eq!(targets.len(), Item::Storage.ops().len() - PHOTOS_OPS.len());
    for released in PHOTOS_OPS {
        assert!(
            !targets.iter().any(|(op, _)| *op == released),
            "unexpectedly held {released}"
        );
    }
    for op in Item::Storage.ops() {
        if !PHOTOS_OPS.contains(op) {
            assert!(targets.contains(&(*op, OpMode::Ignored)), "missing {op}");
        }
    }

    let in_place = InPlace {
        mounts: true,
        mediafs: true,
        uri_grants_hook: true,
        contacts_hook: true,
        clipboard_hook: true,
        ..InPlace::default()
    };
    assert!(
        photos
            .unmet(&in_place, |op| !PHOTOS_OPS.contains(&op))
            .is_empty()
    );
    let unmet = photos.unmet(&in_place, |op| op != "android:read_media_audio");
    assert_eq!(unmet[&Item::Storage], [Part::AppOps]);
}

#[test]
fn old_global_and_app_clipboard_choices_split_without_changing_access() {
    let global = Settings::parse("clipboard_accounts=off");
    assert_eq!(global.to_text(), "accounts=off,clipboard=off");
    let mut own = Settings::parse("clipboard_accounts=on");
    assert_eq!(own.over(&global).mode(Item::Accounts), Mode::On);
    own.set(Item::Clipboard, None).unwrap();
    assert_eq!(own.over(&global).mode(Item::Clipboard), Mode::Off);
    assert_eq!(own.to_text(), "accounts=on");
    assert_eq!(
        Settings::parse("clipboard=ask,clipboard_accounts=off").mode(Item::Clipboard),
        Mode::Ask
    );
}

#[test]
fn asking_only_releases_the_clipboard_op_and_requires_a_live_hook() {
    let mut items = Settings::all_on();
    assert!(items.set(Item::Accounts, Some(Mode::Ask)).is_err());
    let before = items.op_targets();
    items.set(Item::Clipboard, Some(Mode::Ask)).unwrap();
    assert_eq!(
        items.op_targets(),
        before
            .into_iter()
            .filter(|(op, _)| *op != "android:read_clipboard")
            .collect::<Vec<_>>()
    );
    assert!(items.hooked().contains(&Item::Clipboard));
    let mut parts = InPlace {
        readback: true,
        ..Default::default()
    };
    assert_eq!(
        items.unmet(&parts, |_| true)[&Item::Clipboard],
        [Part::ClipboardHook]
    );
    parts.clipboard_hook = true;
    assert!(!items.unmet(&parts, |_| true).contains_key(&Item::Clipboard));
    assert_eq!(Settings::parse(&items.to_text()), items);
}

#[test]
fn a_remembered_choice_belongs_to_one_period_of_asking() {
    let mut own = Settings::parse("clipboard=ask");
    own.renew_clipboard_key().unwrap();
    let key = own.clipboard_key().unwrap().to_owned();
    assert_eq!(key.len(), 32);
    assert_eq!(
        serde_json::to_string(&own).unwrap(),
        r#"{"clipboard":"ask"}"#
    );
    let mut other = Settings::parse(&own.to_text());
    other.set(Item::Camera, Some(Mode::Off)).unwrap();
    assert_eq!(
        other.over(&Settings::default()).clipboard_key(),
        Some(key.as_str())
    );
    other.renew_clipboard_key().unwrap();
    assert_ne!(other.clipboard_key(), Some(key.as_str()));
    other.set(Item::Clipboard, None).unwrap();
    assert_eq!(other.clipboard_key(), None);
    assert_eq!(other.to_text(), "camera=off");
    assert_eq!(
        Settings::parse("clipboard=ask,ask_key=bad").clipboard_key(),
        None
    );
}

#[test]
fn visible_apps_are_an_atomic_installed_apps_mode() {
    let mode = Mode::parse("allow:com.example.b+com.example.a+com.example.a").unwrap();
    let text = "installed_apps=allow:com.example.a+com.example.b";
    let global = Settings::parse(text);
    assert_eq!(global.get(Item::InstalledApps), Some(mode.clone()));
    assert_eq!(global.to_text(), text);
    assert_eq!(
        serde_json::to_string(&global).unwrap(),
        r#"{"installed_apps":"allow:com.example.a+com.example.b"}"#
    );
    let mut own = Settings::default();
    assert!(own.set(Item::Camera, Some(mode.clone())).is_err());
    for setting in [
        Mode::Off,
        Mode::On,
        Mode::parse("allow:com.example.c").unwrap(),
    ] {
        own.set(Item::InstalledApps, Some(setting.clone())).unwrap();
        assert_eq!(own.over(&global).mode(Item::InstalledApps), setting);
    }
    own.set(Item::InstalledApps, None).unwrap();
    let resolved = own.over(&global);
    assert_eq!(resolved.mode(Item::InstalledApps), mode);
    let default = Settings::default();
    assert_eq!(resolved.op_targets(), default.op_targets());
    assert_eq!(
        resolved.withheld_permissions(),
        default.withheld_permissions()
    );
    assert_eq!(resolved.hooked(), default.hooked());
    let mut parts = InPlace {
        app_list_hook: true,
        ..Default::default()
    };
    let missing = |parts: &InPlace| {
        resolved.unmet(parts, |_| true)[&Item::InstalledApps].contains(&Part::VisibleAppsHook)
    };
    assert!(missing(&parts));
    assert!(
        !default.unmet(&parts, |_| true)[&Item::InstalledApps].contains(&Part::VisibleAppsHook)
    );
    parts.visible_apps_hook = true;
    assert!(!missing(&parts));
    // The names of hidden apps in other answers are told apart from the list.
    let unmet = |parts: &InPlace| default.unmet(parts, |_| true)[&Item::InstalledApps].clone();
    assert!(unmet(&parts).contains(&Part::AppNamesHook));
    parts.app_list_hook = false;
    assert!(!unmet(&parts).contains(&Part::AppNamesHook));
}

#[test]
fn invalid_visible_apps_cannot_cross_the_control_or_hook_protocol() {
    for value in [
        "allow:",
        "allow:+a.b",
        "allow:a.b+",
        "allow:a..b",
        "allow:*.b",
        "allow:a.b,camera=off",
        "allow:a.b\nitems 10200 none",
        "allow:a.b/c",
        "allow:a.0",
        "allow:single",
    ] {
        assert!(Mode::parse(value).is_none());
        assert!(serde_json::from_value::<Mode>(serde_json::json!(value)).is_err());
    }
    assert!(Mode::parse(&format!("allow:a.{}", "b".repeat(255))).is_none());
    let limit = format!("allow:{}a.bc", "a.b+".repeat(4095));
    assert_eq!(Mode::parse(&limit).unwrap().to_string(), "allow:a.b+a.bc");
    assert!(Mode::parse(&format!("{limit}d")).is_none());
    let stored = Settings::parse("camera=off,installed_apps=allow:a.b+*,location=coarse");
    assert_eq!(stored.to_text(), "location=coarse,camera=off");
}

#[test]
fn selected_contacts_use_the_provider_and_keep_write_contacts_ignored() {
    let mut own = Settings::default();
    for item in Item::ALL {
        own.set(item, Some(Mode::Off)).unwrap();
    }
    own.set(Item::Contacts, Some(Mode::On)).unwrap();
    assert_eq!(own.op_targets().len(), 2);
    let mode = Mode::parse("selected:1.0123456789abcdef0123456789abcdef").unwrap();
    assert!(own.set(Item::Messages, Some(mode.clone())).is_err());
    own.set(Item::Contacts, Some(mode)).unwrap();
    assert_eq!(Settings::parse(&own.to_text()), own);
    assert_eq!(
        own.op_targets(),
        [("android:write_contacts", OpMode::Ignored)]
    );
    assert!(!own.any_held_by_a_process());
    let mut parts = InPlace::default();
    assert_eq!(
        own.unmet(&parts, |_| false)[&Item::Contacts],
        [Part::AppOps, Part::ContactsHook]
    );
    assert_eq!(
        own.unmet(&parts, |op| op == "android:write_contacts")[&Item::Contacts],
        [Part::ContactsHook]
    );
    parts.contacts_hook = true;
    assert!(
        own.unmet(&parts, |op| op == "android:write_contacts")
            .is_empty()
    );
}

#[test]
fn a_limited_app_is_blocked_where_it_cannot_ask_or_select() {
    let global = Settings::parse("contacts=selected:,clipboard=ask,location=coarse");
    let mut own = Settings::default();
    assert!(own.set_limited(true));
    assert!(!own.set_limited(true));
    for own in [&own, &Settings::parse(&own.to_text())] {
        let items = own.over(&global);
        assert_eq!(items.mode(Item::Contacts), Mode::On);
        assert_eq!(items.mode(Item::Clipboard), Mode::On);
        assert_eq!(items.mode(Item::Location), Mode::Coarse);
        // What the user chose is still told as chosen.
        assert_eq!(own.get(Item::Contacts), None);
    }
    let left = Settings::parse("contacts=off,clipboard=off,limited=yes").over(&global);
    assert_eq!(left.mode(Item::Contacts), Mode::Off);
    assert_eq!(left.mode(Item::Clipboard), Mode::Off);
    own.set_limited(false);
    assert_eq!(own.to_text(), "");
    assert_eq!(own.over(&global).mode(Item::Clipboard), Mode::Ask);
}

#[test]
fn contact_selections_are_canonical_and_bounded() {
    let hash = "0123456789abcdef0123456789abcdef";
    let mode = Mode::parse(&format!("selected:2.{hash}+1.{hash}")).unwrap();
    assert_eq!(mode.to_string(), format!("selected:1.{hash}+2.{hash}"));
    assert_eq!(Mode::parse("selected:").unwrap().to_string(), "selected:");
    for bad in [
        "1.abc",
        "-1",
        "",
        "0",
        "01",
        "9223372036854775808",
        "1.hello+2",
    ] {
        assert!(Mode::parse(&format!("selected:{bad}.{hash}")).is_none());
    }
    assert!(Mode::parse(&format!("selected:1.{hash}+1.{hash}")).is_none());
    let oversized = (1..=49)
        .map(|i| format!("{i}.{hash}"))
        .collect::<Vec<_>>()
        .join("+");
    assert!(Mode::parse(&format!("selected:{oversized}")).is_none());
}

#[test]
fn reads_the_contact_selection_protocol() {
    for case in crate::protocol_cases::cases(
        include_str!("../../../../testdata/protocol/contact-selection.txt"),
        &["line", "bad"],
        &["canonical"],
    ) {
        let actual = Mode::parse(&case.line).map(|mode| mode.to_string());
        assert_eq!(
            actual.as_deref(),
            (case.kind == "line").then(|| case.get("canonical").unwrap_or(&case.line))
        );
    }
}

#[test]
fn a_chip_is_chosen_only_for_the_processor_information() {
    let settings = Settings::parse("cpu_info=chip:gs201,camera=chip:gs201");
    assert_eq!(settings.to_text(), "cpu_info=chip:gs201");
    assert_eq!(settings.mounts().chip, Chip::from_id("gs201"));
    let settings = Settings::parse("cpu_info=off");
    assert_eq!(settings.mounts().chip, None);
    assert!(!settings.mounts().hidden.has(Hidden::CHIP));
}

#[test]
fn the_default_chip_and_one_of_a_later_build_read_as_on() {
    for text in ["cpu_info=chip:msm8998", "cpu_info=chip:later"] {
        let own = Settings::parse(text);
        assert_eq!(own.to_text(), "cpu_info=on", "{text}");
        let applied = own.over(&Settings::parse("cpu_info=off"));
        assert_eq!(applied.mounts().chip, Some(Chip::stand_in()), "{text}");
    }
    assert_eq!(Settings::parse("camera=chip:later").to_text(), "");
}
