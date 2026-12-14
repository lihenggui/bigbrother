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

use super::items::{Part, Settings};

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

pub(super) fn clipboard_choices(text: &str, now: i64) -> BTreeMap<u32, ClipboardChoice> {
    text.lines()
        .filter_map(|line| {
            let mut fields = line.strip_prefix("clipboard_choice=")?.split(' ');
            let uid = fields.next()?.parse().ok()?;
            let allowed = match fields.next()? {
                "allow" => true,
                "deny" => false,
                _ => return None,
            };
            let until_ms = fields.next()?.parse().ok()?;
            (fields.next().is_none() && (until_ms == 0 || until_ms > now))
                .then_some((uid, ClipboardChoice { allowed, until_ms }))
        })
        .collect()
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

/// The answer to `sandbox.set`.
#[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Configured {
    pub uid: u32,
    /// The items the app now has a mode of its own for.
    pub settings: Settings,
    /// What applies to it now.
    pub items: Settings,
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
    pub clipboard_choices: BTreeMap<u32, ClipboardChoice>,
    #[serde(skip)]
    pub mount_launch_refused: BTreeSet<u32>,
    #[serde(skip)]
    pub network_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub network_dns_uids: BTreeSet<u32>,
    #[serde(skip)]
    pub recording_uids: BTreeSet<u32>,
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
    let text = "clipboard_choice=10100 allow 0\nclipboard_choice=10101 deny 801\nclipboard_choice=10102 allow 800\nclipboard_choice=10103 allow -1\nclipboard_choice=10104 other 0\n";
    let choices = clipboard_choices(text, 800);
    assert_eq!(choices.len(), 2);
    assert!(choices[&10100].allowed);
    assert!(!choices[&10101].allowed);
    assert_eq!(clipboard_choices(text, 801).len(), 1);
}
