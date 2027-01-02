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

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};

use crate::sandbox_item::Item;

use super::items::{Hidden, Part, Settings};

/// The answer to `sandbox.enable`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Enabled {
    pub uid: u32,
    /// The other packages that share the uid, and are sandboxed with it.
    pub also: Vec<String>,
}

/// The answer to `sandbox.disable`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Disabled {
    /// False if the app was not in the sandbox, and nothing was done.
    pub was_enabled: bool,
}

/// The answer to `sandbox.disable_all`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct DisabledAll {
    /// How many apps were taken out.
    pub disabled: u32,
    /// The uids that could not be, and are sandboxed still.
    pub failed: Vec<u32>,
}

/// The deadline uses the same elapsed clock as the hook. Zero means until revoked.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ClipboardChoice {
    pub allowed: bool,
    pub until_ms: i64,
}

/// Remembered clipboard read and write answers for one app.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct ClipboardChoices {
    pub read: Option<ClipboardChoice>,
    pub write: Option<ClipboardChoice>,
}

pub(super) fn clipboard_choices(text: &str, now: i64) -> BTreeMap<u32, ClipboardChoices> {
    let mut result: BTreeMap<u32, ClipboardChoices> = BTreeMap::new();
    for line in text.lines() {
        let Some((uid, is_write, choice)) = parse_clipboard_choice_line(line, now) else {
            continue;
        };
        let entry = result.entry(uid).or_default();
        if is_write {
            entry.write = Some(choice);
        } else {
            entry.read = Some(choice);
        }
    }
    result
}

fn parse_clipboard_choice_line(line: &str, now: i64) -> Option<(u32, bool, ClipboardChoice)> {
    let mut fields = line.strip_prefix("clipboard_choice=")?.split(' ');
    let uid = fields.next()?.parse().ok()?;
    let second = fields.next()?;
    let third = fields.next()?;
    let (is_write, action, until_str) = match (fields.next(), fields.next()) {
        // Legacy 3-field format from hooks that only intercepted reads.
        (None, None) => (false, second, third),
        (Some(until_str), None) => {
            let is_write = match second {
                "read" => false,
                "write" => true,
                _ => return None,
            };
            (is_write, third, until_str)
        }
        _ => return None,
    };
    let allowed = match action {
        "allow" => true,
        "deny" => false,
        _ => return None,
    };
    let until_ms: i64 = until_str.parse().ok()?;
    (until_ms == 0 || (until_ms > 0 && until_ms > now)).then_some((
        uid,
        is_write,
        ClipboardChoice { allowed, until_ms },
    ))
}

/// The answer to `sandbox.list`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Listed {
    pub apps: Vec<ListedApp>,
    #[serde(default)]
    pub hook_health: HookHealth,
}

#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ListedApp {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub clipboard_choice: Option<ClipboardChoice>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub clipboard_write_choice: Option<ClipboardChoice>,
    pub uid: u32,
    pub package: String,
    #[serde(default)]
    pub install_id: String,
    pub enabled: bool,
    /// When it was first put in the sandbox, in seconds since the epoch.
    pub created: i64,
    /// The items it has a mode of its own for.
    pub settings: Settings,
    /// What applies to it: its own settings over the global ones.
    pub items: Settings,
    /// The folders of the device's storage shared with it, which it has
    /// while its storage is isolated.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub folders: Vec<String>,
    /// For an app in the sandbox, the items that are on but not in effect,
    /// each with the parts that are not in place.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub unmet: BTreeMap<Item, Vec<Part>>,
    /// The AppOps helper is still reading back the restrictions for this app.
    #[serde(default)]
    pub appops_checking: bool,
    /// How many destinations have saved rules.
    pub network_rules: u32,
    #[serde(default)]
    pub name_rules_not_in_effect: u32,
    /// Since when its connections are recorded, in seconds since the
    /// epoch, if they are.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub recording_since: Option<i64>,
    /// When auto-isolation put this app in the sandbox, in seconds since the
    /// epoch; absent for apps added manually or disabled.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub auto_isolated_at: Option<i64>,
}

/// The answer to `sandbox.global` and `sandbox.set_global`: every item,
/// with the mode it has for an app that has none of its own.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct GlobalItems {
    pub items: Settings,
    /// Whether apps installed from now on are put in the sandbox with them
    /// (see [`auto`]).
    pub auto: bool,
}

/// The answer to `sandbox.set`, `sandbox.share` and `sandbox.unshare`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Configured {
    pub uid: u32,
    /// The items the app now has a mode of its own for.
    pub settings: Settings,
    /// What applies to it now.
    pub items: Settings,
    /// The folders of the device's storage shared with it.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub folders: Vec<String>,
}

/// The answer to `sandbox.status`: whether each part of the sandbox works on
/// this device, and how the starts of sandboxed apps went. What no effect
/// reports on stays false or zero.
#[derive(Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Status {
    /// Starting apps are held until their storage is replaced.
    pub gate: bool,
    /// Personal data is refused through app ops.
    pub appops: bool,
    /// The packet filter is available to enforce network settings.
    pub network: bool,
    /// The connections of the apps the user chose can be recorded.
    pub net_record: bool,
    /// The names apps look up are known, and can be refused.
    pub dns_names: bool,
    /// The bytes of connections are counted.
    pub traffic: bool,
    pub hook: HookStatus,
    /// Starts of sandboxed apps let through, and those that were stopped.
    pub admitted: u64,
    pub failed: u64,
    /// Starts of newly installed apps ended before they were in the
    /// sandbox (see [`auto`]).
    pub new_apps_stopped: u64,
    /// Newly installed apps not in the sandbox yet: not put in by the last
    /// look, or failed to be and waiting to be tried again.
    pub new_apps_pending: u32,
    /// Newly installed apps whose starts were released after isolation failed.
    #[serde(default)]
    pub new_apps_failed: u32,
    /// Whether starts of newly installed apps not in the sandbox yet are
    /// held.
    pub new_apps_held: bool,
    /// How long starts were held, 95th percentile, in microseconds.
    pub hold_p95_us: u64,
    /// The chips `cpu_info` can show whose instructions the device lacks.
    #[serde(default)]
    pub exceeding_chips: Vec<String>,
    /// The ops each sandboxed uid is held to and the system keeps, by uid:
    /// what [`Sandbox::list`] reports per app.
    #[serde(skip)]
    pub gated_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub mount_failures: BTreeMap<u32, Part>,
    /// Which of [`KEPT`](super::items::KEPT) a native service that still
    /// runs was told each uid holds.
    #[serde(skip)]
    pub kept_answers: BTreeMap<u32, [bool; 2]>,
    #[serde(skip)]
    pub contacts_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub contacts_unknown: bool,
    #[serde(skip)]
    pub clipboard_choices: BTreeMap<u32, ClipboardChoices>,
    #[serde(skip)]
    pub mount_launch_refused: BTreeSet<u32>,
    #[serde(skip)]
    pub network_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub network_dns_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub recording_uids: BTreeSet<u32>,
    /// What no process of a uid can tell of the state of the device.
    #[serde(skip)]
    pub hidden: BTreeMap<u32, Hidden>,
    /// While adbd listens on a port: the uids to refuse it to, and whether the
    /// packet filter has them listed.
    #[serde(skip)]
    pub adb_ports: BTreeMap<u32, bool>,
    /// While third-party user apps listen on loopback: the uids isolating
    /// `installed_apps` and whether the packet filter has them listed.
    #[serde(skip)]
    pub local_services: BTreeMap<u32, bool>,
    /// While a physical LAN interface is active or topology is incomplete:
    /// the uids isolating `nearby_devices` and whether LAN blocking is active.
    #[serde(skip)]
    pub lan_filter: BTreeMap<u32, bool>,
    /// Uids whose DNS uses the active relay.
    #[serde(skip)]
    pub dns_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub held_ops: BTreeMap<u32, BTreeSet<String>>,
    #[serde(skip)]
    pub checking_appops: BTreeSet<u32>,
    #[serde(skip)]
    pub unknown_appops: BTreeSet<u32>,
}

/// What the system server hook reports it has in place.
#[derive(Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct HookStatus {
    pub android_id: bool,
    pub app_list: bool,
    /// Whether file grants an app kept from before its storage was
    /// isolated are withheld from it.
    pub uri_grants: bool,
    /// Whether the services and providers that give advertising and
    /// device identifiers are kept from the apps whose device identifiers
    /// are.
    pub ad_id: bool,
    /// Whether the permission manager answers that an app does not hold
    /// the permissions its items withhold, such as the advertising ID's.
    pub permissions: bool,
    /// Whether LegacyPermissionManagerService refuses device identifiers and
    /// phone number access granted through other means.
    #[serde(default)]
    pub legacy_access: bool,
    /// Whether audioserver has taken the hook's answers about the
    /// permissions of the list it took up. It keeps those it was given of
    /// some of the microphone's (docs/sandbox.md).
    #[serde(default)]
    pub audio_answers: bool,
    /// The hook answers whether an app may capture the screen without
    /// asking.
    #[serde(default)]
    pub projection: bool,
    /// The hook leaves the groups of the permissions it withholds out of a
    /// starting process.
    #[serde(default)]
    pub groups: bool,
    /// The hook sees the answers native services are given about the
    /// permissions whose answers they keep.
    #[serde(default)]
    pub kept_answers: bool,
    #[serde(default)]
    pub health: HookHealth,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct HookHealth {
    pub android_id_hook: HookState,
    pub app_list_hook: HookState,
    #[serde(default)]
    pub visible_apps_hook: HookState,
    pub uri_grants_hook: HookState,
    #[serde(default)]
    pub clipboard_hook: HookState,
    pub ad_id_hook: HookState,
    pub permissions_hook: HookState,
    #[serde(default)]
    pub legacy_access_hook: HookState,
    #[serde(default)]
    pub projection_hook: HookState,
    #[serde(default)]
    pub groups_hook: HookState,
    #[serde(default)]
    pub kept_answers_hook: HookState,
    /// The hook answers an app about its own app ops as its permissions say.
    #[serde(default)]
    pub self_ops_hook: HookState,
    /// The hook leaves USB debugging out of the settings and of the
    /// broadcast of the USB port's state.
    #[serde(default)]
    pub usb_state_hook: HookState,
    /// The hook answers which accessibility services are on.
    #[serde(default)]
    pub accessibility_hook: HookState,
    #[serde(default)]
    pub app_names_hook: HookState,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HookState {
    #[default]
    NotLoaded,
    Incompatible,
    Degraded,
    Working,
}

impl From<HookHealth> for HookStatus {
    fn from(health: HookHealth) -> Self {
        Self {
            android_id: health.android_id_hook == HookState::Working,
            app_list: health.app_list_hook == HookState::Working,
            uri_grants: health.uri_grants_hook == HookState::Working,
            ad_id: health.ad_id_hook == HookState::Working,
            permissions: health.permissions_hook == HookState::Working,
            legacy_access: health.legacy_access_hook == HookState::Working,
            audio_answers: false,
            projection: health.projection_hook == HookState::Working,
            groups: health.groups_hook == HookState::Working,
            kept_answers: health.kept_answers_hook == HookState::Working,
            health,
        }
    }
}

#[test]
fn clipboard_status_ignores_expired_or_invalid_choices() {
    let text = concat!(
        "clipboard_choice=10100 read allow 0\n",
        "clipboard_choice=10100 write deny 900\n",
        "clipboard_choice=10101 deny 801\n",
        "clipboard_choice=10102 read allow 800\n",
        "clipboard_choice=10103 write allow -1\n",
        "clipboard_choice=10104 read other 0\n",
        "clipboard_choice=10105 unknown allow 0\n",
        "clipboard_choice=10106 read allow 0 extra\n",
    );
    let choices = clipboard_choices(text, 800);
    assert_eq!(choices.len(), 2);
    assert_eq!(
        choices[&10100].read,
        Some(ClipboardChoice {
            allowed: true,
            until_ms: 0
        })
    );
    assert_eq!(
        choices[&10100].write,
        Some(ClipboardChoice {
            allowed: false,
            until_ms: 900
        })
    );
    assert_eq!(
        choices[&10101].read,
        Some(ClipboardChoice {
            allowed: false,
            until_ms: 801
        })
    );
    assert_eq!(choices[&10101].write, None);
    let later = clipboard_choices(text, 900);
    assert_eq!(later.len(), 1);
    assert!(later[&10100].read.is_some());
    assert!(later[&10100].write.is_none());
}
