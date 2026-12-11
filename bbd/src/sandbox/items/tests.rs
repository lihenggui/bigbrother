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
    assert_eq!(parse_mode("deny"), None);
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

#[test]
fn an_item_is_in_effect_only_with_all_its_parts() {
    let all = InPlace {
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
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
        readback: true,
    };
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
    assert_eq!(unmet[&Item::ClipboardAccounts], [Part::AppOps]);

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
        unmet[&Item::ClipboardAccounts],
        [Part::AppOps, Part::PermissionsHook, Part::KeptAnswersHook]
    );
    assert_eq!(unmet[&Item::Camera], [Part::AppOps]);
    assert_eq!(unmet[&Item::Network], [Part::Mounts, Part::PacketFilter]);
}

#[test]
fn an_item_is_not_in_effect_while_a_native_service_keeps_an_answer_that_grants_it() {
    let parts = InPlace {
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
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
        readback: true,
    };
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
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
        ad_id_hook: true,
        permissions_hook: true,
        legacy_access_hook: true,
        audio_answers: true,
        projection_hook: true,
        groups_hook: false,
        kept_answers_hook: true,
        kept: [false; 2],
        packet_filter: true,
        network_dns: true,
        recording: true,
        dns_names: true,
        readback: true,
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
    own.set(Item::ClipboardAccounts, Some(Mode::On)).unwrap();
    assert!(own.over(&Settings::all_on()).withheld_groups().is_empty());
    own.set(Item::Location, Some(Mode::Foreground)).unwrap();
    assert_eq!(own.over(&Settings::all_on()).withheld_groups(), [LOG_GROUP]);
}

#[test]
fn the_projection_hook_is_needed_only_for_an_app_allowed_to_skip_the_question() {
    let parts = InPlace {
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
        ad_id_hook: true,
        permissions_hook: true,
        legacy_access_hook: true,
        audio_answers: true,
        projection_hook: false,
        groups_hook: false,
        kept_answers_hook: true,
        kept: [false; 2],
        packet_filter: true,
        network_dns: true,
        recording: true,
        dns_names: true,
        readback: true,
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
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
        ad_id_hook: true,
        permissions_hook: false,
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
        readback: true,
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
    assert_eq!(unmet[&Item::ClipboardAccounts], [Part::PermissionsHook]);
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
    assert!(unmet.contains_key(&Item::ClipboardAccounts));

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
    assert!(!items.mounts().any());

    own.set(Item::ScreenContent, Some(Mode::On)).unwrap();
    let items = own.over(&Settings::default());
    assert_eq!(
        items.taken_permissions(),
        [NOTIFICATION_ACCESS, SCREEN_ACCESS]
    );
    // In effect only while the helper keeps the access taken.
    let all = InPlace {
        mounts: true,
        android_id_hook: true,
        app_list_hook: true,
        uri_grants_hook: true,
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
        readback: true,
    };
    assert!(items.unmet(&all, |_| true).is_empty());
    let unmet = items.unmet(&all, |name| name != SCREEN_ACCESS);
    assert_eq!(unmet.len(), 1);
    assert_eq!(unmet[&Item::ScreenContent], [Part::AppOps]);
    // Neither has another mode.
    for item in [Item::NotificationContent, Item::ScreenContent] {
        assert!(!item.allows(Mode::Coarse) && !item.allows(Mode::Foreground));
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
    assert!(!applies.mounts().any());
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
    own.set(Item::ClipboardAccounts, Some(Mode::On)).unwrap();
    own.set(Item::DeviceIds, Some(Mode::On)).unwrap();
    assert_eq!(own.over(&Settings::all_on()).hooked(), [Item::DeviceIds]);
    assert_eq!(Settings::all_on().hooked(), HOOKED);
}

#[test]
fn the_hook_withholds_the_permissions_of_the_items_that_are_not_off() {
    let mut own = Settings::default();
    own.set(Item::DeviceIds, Some(Mode::Off)).unwrap();
    own.set(Item::ClipboardAccounts, Some(Mode::On)).unwrap();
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
    assert!(!foreground.mounts().any());
}

#[test]
fn items_and_modes_have_stable_names() {
    for item in Item::ALL {
        assert_eq!(Item::from_name(item.name()), Some(item));
        let json = serde_json::to_string(&item).unwrap();
        assert_eq!(json, format!("\"{}\"", item.name()));
    }
    assert_eq!(parse_mode("coarse"), Some(Mode::Coarse));
    assert_eq!(serde_json::to_string(&Mode::Coarse).unwrap(), "\"coarse\"");
    assert_eq!(parse_mode("foreground"), Some(Mode::Foreground));
    assert_eq!(
        serde_json::to_string(&Mode::Foreground).unwrap(),
        "\"foreground\""
    );
    assert_eq!(parse_mode("selected_photos"), Some(Mode::SelectedPhotos));
    assert_eq!(
        serde_json::to_string(&Mode::SelectedPhotos).unwrap(),
        "\"selected_photos\""
    );
}

#[test]
fn selected_photos_is_storage_only_and_leaves_user_selected_op_unheld() {
    for item in Item::ALL {
        assert_eq!(item.allows(Mode::SelectedPhotos), item == Item::Storage);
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
    assert!(selected.mounts().storage);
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
        uri_grants_hook: true,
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
