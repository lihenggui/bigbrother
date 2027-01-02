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

//! What carries out the items, and which of it is in place for an app.

use serde::{Deserialize, Serialize};

use super::{Hidden, Item, KEPT, PERMISSION_GROUPS, PROJECT_MEDIA_OP};

/// What carries out an item. Most items are only app ops; storage is app
/// ops, mounts, and the system server hook withholding the file grants
/// the app kept from before; the device identifiers and the installed
/// apps are app ops and an answer of the hook; the network is the
/// system's packet filter, and a mount over the resolver's socket.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Part {
    Mounts,
    MountStartFailed,
    MountSetupFailed,
    MountTimedOut,
    MountLaunchRefused,
    AppOps,
    AppOpsUnknown,
    AndroidIdHook,
    AppListHook,
    VisibleAppsHook,
    UriGrantsHook,
    ContactsHook,
    ContactsUnknown,
    ClipboardHook,
    AdIdHook,
    PermissionsHook,
    LegacyAccessHook,
    ProjectionHook,
    GroupsHook,
    KeptAnswersHook,
    AudioAnswers,
    PacketFilter,
    DnsNames,
    Recording,
    AnswerKept,
    /// The broadcast of the USB port's state.
    UsbStateHook,
    /// The accessibility services that are on.
    AccessibilityHook,
    /// The names of hidden apps in other answers than the app list.
    AppNamesHook,
    /// The ports of adbd.
    DebugPorts,
    /// Loopback TCP services of hidden third-party apps.
    LocalServices,
    /// Direct local-network traffic on physical Wi-Fi and Ethernet interfaces.
    LanFilter,
    /// What tells a process of the app the state of the device.
    DeviceState,
}

impl Part {
    pub fn name(self) -> &'static str {
        match self {
            Part::Mounts => "mounts",
            Part::MountStartFailed => "mount_start_failed",
            Part::MountSetupFailed => "mount_setup_failed",
            Part::MountTimedOut => "mount_timed_out",
            Part::MountLaunchRefused => "mount_launch_refused",
            Part::AppOps => "app_ops",
            Part::AppOpsUnknown => "app_ops_unknown",
            Part::AndroidIdHook => "android_id_hook",
            Part::AppListHook => "app_list_hook",
            Part::VisibleAppsHook => "visible_apps_hook",
            Part::ContactsHook => "contacts_hook",
            Part::ContactsUnknown => "contacts_unknown",
            Part::ClipboardHook => "clipboard_hook",
            Part::UriGrantsHook => "uri_grants_hook",
            Part::AdIdHook => "ad_id_hook",
            Part::PermissionsHook => "permissions_hook",
            Part::LegacyAccessHook => "legacy_access_hook",
            Part::ProjectionHook => "projection_hook",
            Part::GroupsHook => "groups_hook",
            Part::KeptAnswersHook => "kept_answers_hook",
            Part::AudioAnswers => "audio_answers",
            Part::PacketFilter => "packet_filter",
            Part::DnsNames => "dns_names",
            Part::Recording => "recording",
            Part::AnswerKept => "answer_kept",
            Part::UsbStateHook => "usb_state_hook",
            Part::AccessibilityHook => "accessibility_hook",
            Part::AppNamesHook => "app_names_hook",
            Part::DebugPorts => "debug_ports",
            Part::LocalServices => "local_services",
            Part::LanFilter => "lan_filter",
            Part::DeviceState => "device_state",
        }
    }
}

/// Which parts are in place for an app: those that serve every app, and
/// those of its own but its app ops, which `Settings::unmet` is given apart.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct InPlace {
    pub mounts: bool,
    pub android_id_hook: bool,
    pub app_list_hook: bool,
    pub visible_apps_hook: bool,
    pub uri_grants_hook: bool,
    pub contacts_hook: bool,
    pub clipboard_hook: bool,
    pub ad_id_hook: bool,
    pub permissions_hook: bool,
    /// `LegacyPermissionManagerService` refuses device identifiers and phone
    /// number access granted through other means.
    pub legacy_access_hook: bool,
    /// audioserver has taken the permission hook's answers.
    pub audio_answers: bool,
    /// The hook answers whether an app may capture the screen without
    /// asking ([`PROJECT_MEDIA_OP`]).
    pub projection_hook: bool,
    /// The hook leaves out of a starting process the groups of the
    /// permissions it withholds ([`PERMISSION_GROUPS`]).
    pub groups_hook: bool,
    /// The hook sees the answers about [`KEPT`] native services are given.
    pub kept_answers_hook: bool,
    /// Which of [`KEPT`] a native service that still runs was told the app
    /// holds.
    pub kept: [bool; KEPT.len()],
    pub packet_filter: bool,
    pub network_dns: bool,
    pub recording: bool,
    pub dns_names: bool,
    /// The hook leaves USB debugging out of the settings and the broadcast.
    pub usb_state_hook: bool,
    /// The app cannot connect to adbd, or adbd listens on no port.
    pub debug_ports: bool,
    /// The app cannot connect to hidden third-party apps' loopback TCP ports,
    /// or no hidden third-party app listens on loopback.
    pub local_services: bool,
    /// The app cannot reach physical LAN peers, or no physical LAN is active.
    pub lan_filter: bool,
    /// The hook tells of no accessibility service of another app.
    pub accessibility_hook: bool,
    pub app_names_hook: bool,
    /// What no process of the app can tell of the state of the device.
    pub hidden: Hidden,
    /// The helper read the app back recently: the app ops it is held to,
    /// and the grants of the permissions items withhold.
    pub readback: bool,
}

impl InPlace {
    /// Which parts are missing to withhold [`Item::withheld`]'s `name` for
    /// `item`. Empty when the hook keeps `name` from the app.
    pub(super) fn missing_for_withheld(&self, item: Item, name: &str) -> Vec<Part> {
        let mut missing = Vec::new();
        if name == PROJECT_MEDIA_OP {
            if !self.projection_hook {
                missing.push(Part::ProjectionHook);
            }
            return missing;
        }
        if !self.permissions_hook {
            missing.push(Part::PermissionsHook);
        } else if item == Item::Microphone && !self.audio_answers {
            missing.push(Part::AudioAnswers);
        }
        if !self.groups_hook && PERMISSION_GROUPS.iter().any(|(gives, _)| *gives == name) {
            missing.push(Part::GroupsHook);
        }
        if KEPT.contains(&name) && !self.kept_answers_hook {
            missing.push(Part::KeptAnswersHook);
        }
        missing
    }
}
