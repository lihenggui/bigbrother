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

//! What the sandbox does to an app, one item at a time.
//!
//! Each item is a kind of data the app is kept from, and has a mode: off
//! (the app gets what the system gives it), on (an empty, made-up or
//! separate answer), for location, coarse (an approximate one), and for
//! location, the camera and the microphone, foreground (the data only
//! while the app is in use). The settings of a sandboxed app name the items
//! it has its own mode for; every other item has the mode of the global
//! settings, and every item is on unless set otherwise, except the network,
//! which is off: an app put in the sandbox is not cut off by that alone.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::sandbox_item::{Item, Mode};

/// The items the system server hook carries out apart from the
/// permissions it withholds ([`Item::withheld`]), in the order the sandbox
/// list names them: the device identifiers (the app's own ANDROID_ID, and
/// none of the services and providers that give identifiers), the
/// installed apps (none but itself and the system's) and storage (no file
/// grant but those of the moment).
pub const HOOKED: [Item; 3] = [Item::DeviceIds, Item::InstalledApps, Item::Storage];

/// The permission with which an app reads the advertising ID.
const AD_ID_PERMISSION: &str = "com.google.android.gms.permission.AD_ID";

/// The app op that lets an app capture the screen without asking the user
/// each time, allowed for it once and kept. Only whether an app may skip
/// the question is read from it, which the hook answers.
pub const PROJECT_MEDIA_OP: &str = "android:project_media";

/// The system services' dumps (`dumpsys`): of the places, notifications,
/// accounts, apps, devices nearby and windows each holds.
pub(super) const DUMP: &str = "android.permission.DUMP";

/// Every app's log, which records the apps started and much they do: logd
/// hands it to a process in the log group, which the permission gives.
pub const READ_LOGS: &str = "android.permission.READ_LOGS";

/// The reports of what crashed or stopped answering, kept by the system
/// (DropBox): `READ_LOGS` too, for an app that targets Android 14 or earlier.
const READ_DROPBOX_DATA: &str = "android.permission.READ_DROPBOX_DATA";

/// The group `READ_LOGS` gives (`AID_LOG`).
pub const LOG_GROUP: u32 = 1007;

const READ_NETWORK_USAGE_HISTORY: &str = "android.permission.READ_NETWORK_USAGE_HISTORY";

const READ_FRAME_BUFFER: &str = "android.permission.READ_FRAME_BUFFER";

/// The permissions native services ask about through the permission
/// controller and keep the answer to until they restart (libbinder's
/// `PermissionCache`): SurfaceFlinger to dump itself or capture the
/// screen, audioserver and sensorservice to dump themselves.
pub const KEPT: [&str; 2] = [DUMP, READ_FRAME_BUFFER];

/// The groups `platform.xml` has withheld permissions give and no other
/// permission does, which the hook leaves out of a starting process:
/// `log` and `net_bw_stats` (`AID_NET_BW_STATS`).
const PERMISSION_GROUPS: [(&str, u32); 2] =
    [(READ_LOGS, LOG_GROUP), (READ_NETWORK_USAGE_HISTORY, 3006)];

/// Every permission an item withholds ([`Item::withheld`]), and the app op
/// among them: those the app ops helper looks at for each app it holds, as
/// the system grants them to the app's packages.
pub fn withheld_by_items() -> Vec<&'static str> {
    distinct(Item::ALL.into_iter().flat_map(Item::withheld).copied())
}

/// Each name once, where it first comes: more than one item withholds some.
fn distinct(names: impl Iterator<Item = &'static str>) -> Vec<&'static str> {
    let mut seen = Vec::new();
    for name in names {
        if !seen.contains(&name) {
            seen.push(name);
        }
    }
    seen
}

/// The mode an app op is held to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OpMode {
    /// `AppOpsManager.MODE_IGNORED`: an empty answer, never a refusal.
    Ignored,
    /// `AppOpsManager.MODE_FOREGROUND`: allowed while the app is in the
    /// foreground, ignored in the background. The system keeps it for the
    /// ops of runtime permissions, as it does ignored.
    Foreground,
}

impl Item {
    pub const ALL: [Item; 17] = [
        Item::Storage,
        Item::CpuInfo,
        Item::Contacts,
        Item::Messages,
        Item::Calendar,
        Item::ClipboardAccounts,
        Item::Location,
        Item::Camera,
        Item::Microphone,
        Item::BodySensors,
        Item::DeviceIds,
        Item::InstalledApps,
        Item::NearbyDevices,
        Item::NotificationContent,
        Item::ScreenContent,
        Item::Network,
        Item::NetworkRecord,
    ];

    /// The name the item goes by in the database, in commands and in JSON.
    pub fn name(self) -> &'static str {
        match self {
            Item::Storage => "storage",
            Item::CpuInfo => "cpu_info",
            Item::Contacts => "contacts",
            Item::Messages => "messages",
            Item::Calendar => "calendar",
            Item::ClipboardAccounts => "clipboard_accounts",
            Item::Location => "location",
            Item::Camera => "camera",
            Item::Microphone => "microphone",
            Item::BodySensors => "body_sensors",
            Item::DeviceIds => "device_ids",
            Item::InstalledApps => "installed_apps",
            Item::NearbyDevices => "nearby_devices",
            Item::NotificationContent => "notification_content",
            Item::ScreenContent => "screen_content",
            Item::Network => "network",
            Item::NetworkRecord => "network_record",
        }
    }

    /// The mode the item has where neither the app's settings nor the
    /// global ones name it. The network is left to the app: with it on,
    /// most apps do nothing at all, and an app sandboxed by a build that
    /// did not know the item must keep the network it had. Connections
    /// are recorded only of an app the user chose.
    pub fn default_mode(self) -> Mode {
        match self {
            Item::Network | Item::NetworkRecord => Mode::Off,
            _ => Mode::On,
        }
    }

    /// Whether the item keeps from the app what a running process may
    /// already hold. The network is refused packet by packet, and the
    /// recording of connections keeps nothing from the app at all.
    pub fn held_by_a_process(self) -> bool {
        !matches!(self, Item::Network | Item::NetworkRecord)
    }

    pub fn from_name(name: &str) -> Option<Item> {
        Item::ALL.into_iter().find(|item| item.name() == name)
    }

    /// Whether the item can be set to `mode`. Every item can be off or on;
    /// only storage can keep user-selected photos readable; only location can
    /// be made coarse; and only what Android itself grants while an app is in
    /// use (location, the camera and the microphone) can be left to the app
    /// in the foreground.
    pub fn allows(self, mode: Mode) -> bool {
        match mode {
            Mode::Off | Mode::On => true,
            Mode::Coarse => self == Item::Location,
            Mode::Foreground => matches!(self, Item::Location | Item::Camera | Item::Microphone),
            Mode::SelectedPhotos => self == Item::Storage,
        }
    }

    /// The permissions the system server hook answers an app with the item
    /// on that it does not hold. Besides the advertising ID's, these are
    /// the privileged permissions with which an app reads what the item
    /// keeps from it whatever its app ops: the services check them first
    /// and the app op only without them, or, to capture the screen and
    /// the sound of other apps and of calls, no app op at all. The screen
    /// content's include [`PROJECT_MEDIA_OP`], which the hook answers
    /// the app is not allowed. [`DUMP`] is withheld by each item whose data
    /// a service's dump holds, and the logs by those whose data they hold
    /// most: the apps run, the notifications posted and the places.
    pub fn withheld(self) -> &'static [&'static str] {
        match self {
            Item::DeviceIds => &[
                AD_ID_PERMISSION,
                "android.permission.READ_PRIVILEGED_PHONE_STATE",
                "android.permission.LOCAL_MAC_ADDRESS",
                DUMP,
            ],
            Item::InstalledApps => &[
                READ_NETWORK_USAGE_HISTORY,
                DUMP,
                READ_LOGS,
                READ_DROPBOX_DATA,
            ],
            Item::ClipboardAccounts => &["android.permission.GET_ACCOUNTS_PRIVILEGED", DUMP],
            Item::Location | Item::NotificationContent => &[DUMP, READ_LOGS, READ_DROPBOX_DATA],
            Item::NearbyDevices => &[DUMP],
            // In the foreground too: none of these asks whether the app is
            // in the foreground.
            Item::Microphone => &[
                "android.permission.CAPTURE_AUDIO_OUTPUT",
                "android.permission.CAPTURE_MEDIA_OUTPUT",
                "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT",
                "android.permission.CALL_AUDIO_INTERCEPTION",
                "android.permission.CAPTURE_AUDIO_HOTWORD",
            ],
            Item::ScreenContent => &[
                "android.permission.CAPTURE_VIDEO_OUTPUT",
                "android.permission.CAPTURE_SECURE_VIDEO_OUTPUT",
                "android.permission.MANAGE_MEDIA_PROJECTION",
                "android.permission.ADD_MIRROR_DISPLAY",
                READ_FRAME_BUFFER,
                PROJECT_MEDIA_OP,
                DUMP,
            ],
            Item::Storage
            | Item::CpuInfo
            | Item::Contacts
            | Item::Messages
            | Item::Calendar
            | Item::Camera
            | Item::BodySensors
            | Item::Network
            | Item::NetworkRecord => &[],
        }
    }

    /// The app ops through which the item's data is handed out. The app ops
    /// helper (`AppOpsGuardProtocol.GUARDED_OPS`) knows every one of them.
    /// The notifications and the screen content go through no app op: the
    /// system hands them to the app's services itself.
    pub fn ops(self) -> &'static [&'static str] {
        match self {
            Item::NotificationContent | Item::ScreenContent => &[],
            Item::Storage => &[
                "android:read_external_storage",
                "android:write_external_storage",
                "android:manage_external_storage",
                "android:access_media_location",
                "android:read_media_images",
                "android:read_media_video",
                "android:read_media_audio",
                "android:read_media_visual_user_selected",
            ],
            Item::CpuInfo => &[],
            Item::Contacts => &["android:read_contacts", "android:write_contacts"],
            Item::Messages => &[
                "android:read_sms",
                "android:receive_sms",
                "android:read_call_log",
            ],
            Item::Calendar => &["android:read_calendar", "android:write_calendar"],
            Item::ClipboardAccounts => &["android:read_clipboard", "android:get_accounts"],
            Item::Location => &[
                "android:coarse_location",
                "android:fine_location",
                "android:wifi_scan",
            ],
            Item::Camera => &["android:camera"],
            Item::Microphone => &["android:record_audio"],
            Item::BodySensors => &[
                "android:body_sensors",
                "android:activity_recognition",
                // From Android 16, which splits the body sensors permission.
                "android:read_heart_rate",
                "android:read_skin_temperature",
                "android:read_oxygen_saturation",
            ],
            Item::DeviceIds => &["android:read_phone_state", "android:read_phone_numbers"],
            Item::InstalledApps => &["android:get_usage_stats"],
            Item::NearbyDevices => &[
                "android:bluetooth_scan",
                "android:bluetooth_connect",
                "android:nearby_wifi_devices",
            ],
            // Refused by the packet filter.
            Item::Network => &[],
            Item::NetworkRecord => &[],
        }
    }
}

/// The Android 14+ app op for reading only the photos and videos the user
/// chose in the system permission dialog. Left unheld when [`Item::Storage`]
/// is in [`Mode::SelectedPhotos`], while all broad storage and media ops stay
/// ignored and the isolated storage mount stays in place.
pub const SELECTED_PHOTOS_OP: &str = "android:read_media_visual_user_selected";

/// The runtime permission location made coarse takes from the app. The
/// system's own "approximate location" is this permission revoked with the
/// coarse one kept, and no mode of the app ops gives the same: with the
/// precise location op ignored, the location service still takes the app
/// for one with precise location, and gives it none at all.
pub const PRECISE_LOCATION: &str = "android.permission.ACCESS_FINE_LOCATION";

/// The access to the notifications the notification content item takes from the
/// app while on: the notification listeners of its packages, which the
/// system binds with this permission, are let go. Named as a permission,
/// though it is not one an app asks for, so that the app ops helper keeps
/// it as it keeps the precise location: what was granted is saved, held
/// taken, and given back as it was.
pub const NOTIFICATION_ACCESS: &str = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE";

/// The access to the screen the screen content item takes from the app
/// while on, as [`NOTIFICATION_ACCESS`] does: its accessibility services.
pub const SCREEN_ACCESS: &str = "android.permission.BIND_ACCESSIBILITY_SERVICE";

/// The accesses the user gives service by service, held as permissions.
pub const SPECIAL_ACCESS: [&str; 2] = [NOTIFICATION_ACCESS, SCREEN_ACCESS];

/// The mode of some items: an app's own, or the global settings.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct Settings(BTreeMap<Item, Mode>);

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
    UriGrantsHook,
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
    pub uri_grants_hook: bool,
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
    /// permissions it withholds ([`LOG_GROUP`]).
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
    /// The helper read the app back recently: the app ops it is held to,
    /// and the grants of the permissions items withhold.
    pub readback: bool,
}

impl InPlace {
    /// Which parts are missing to withhold [`Item::withheld`]'s `name` for
    /// `item`. Empty when the hook keeps `name` from the app.
    fn missing_for_withheld(&self, item: Item, name: &str) -> Vec<Part> {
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
        if (name == READ_LOGS || name == READ_NETWORK_USAGE_HISTORY) && !self.groups_hook {
            missing.push(Part::GroupsHook);
        }
        if KEPT.contains(&name) && !self.kept_answers_hook {
            missing.push(Part::KeptAnswersHook);
        }
        missing
    }
}

/// What the sandbox mounts in an app's namespace as it starts.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Mounts {
    pub storage: bool,
    pub cpu_info: bool,
}

impl Mounts {
    pub fn any(self) -> bool {
        self.storage || self.cpu_info
    }
}

impl Settings {
    /// Every item on: what a sandboxed app gets unless set otherwise.
    #[cfg(test)]
    pub fn all_on() -> Self {
        Self(Item::ALL.into_iter().map(|item| (item, Mode::On)).collect())
    }

    /// Read settings as [`Self::to_text`] writes them. What this build does
    /// not know, or an item cannot be set to, is left out: a later build
    /// may have written it.
    pub fn parse(text: &str) -> Self {
        let mut settings = Self::default();
        for pair in text.split(',') {
            let Some((item, mode)) = pair.split_once('=') else {
                continue;
            };
            let (Some(item), Some(mode)) = (Item::from_name(item.trim()), parse_mode(mode.trim()))
            else {
                continue;
            };
            // As documented above, a later build may have allowed this mode.
            let _ = settings.set(item, Some(mode));
        }
        settings
    }

    /// `item=mode,...`, by item.
    pub fn to_text(&self) -> String {
        self.0
            .iter()
            .map(|(item, mode)| format!("{}={}", item.name(), mode_name(*mode)))
            .collect::<Vec<_>>()
            .join(",")
    }

    /// Set `item` to `mode`, or, with `None`, have it follow the global
    /// settings again. Fails for a mode the item cannot have.
    pub fn set(&mut self, item: Item, mode: Option<Mode>) -> anyhow::Result<()> {
        match mode {
            Some(mode) => {
                anyhow::ensure!(
                    item.allows(mode),
                    "{} cannot be {}",
                    item.name(),
                    mode_name(mode)
                );
                self.0.insert(item, mode);
            }
            None => {
                self.0.remove(&item);
            }
        }
        Ok(())
    }

    /// The mode `item` has here, if it has one.
    pub fn get(&self, item: Item) -> Option<Mode> {
        self.0.get(&item).copied()
    }

    /// What applies: these settings where they name an item, `global` where
    /// they do not, and the item's own default where neither names it.
    pub fn over(&self, global: &Settings) -> Settings {
        Self(
            Item::ALL
                .into_iter()
                .map(|item| {
                    let mode = self
                        .get(item)
                        .or(global.get(item))
                        .unwrap_or(item.default_mode());
                    (item, mode)
                })
                .collect(),
        )
    }

    /// The mode of `item` in settings that apply ([`Self::over`]).
    pub fn mode(&self, item: Item) -> Mode {
        self.get(item).unwrap_or(item.default_mode())
    }

    /// Whether any item does something to the app.
    #[cfg(test)]
    pub fn any_on(&self) -> bool {
        Item::ALL
            .into_iter()
            .any(|item| self.mode(item) != Mode::Off)
    }

    /// Whether an item is on that keeps from the app what a running
    /// process may already hold: every item but the network, which is
    /// refused packet by packet.
    pub fn any_held_by_a_process(&self) -> bool {
        Item::ALL
            .into_iter()
            .any(|item| item.held_by_a_process() && self.mode(item) != Mode::Off)
    }

    /// Whether the app is kept from the network.
    pub fn network_refused(&self) -> bool {
        self.mode(Item::Network) != Mode::Off
    }

    /// Whether the app's connections are recorded.
    pub fn network_recorded(&self) -> bool {
        self.mode(Item::NetworkRecord) != Mode::Off
    }

    pub fn mounts(&self) -> Mounts {
        Mounts {
            storage: self.mode(Item::Storage) != Mode::Off,
            cpu_info: self.mode(Item::CpuInfo) != Mode::Off,
        }
    }

    /// The items the system server hook carries out for the app, in the
    /// order of [`HOOKED`].
    pub fn hooked(&self) -> Vec<Item> {
        HOOKED
            .into_iter()
            .filter(|&item| self.mode(item) != Mode::Off)
            .collect()
    }

    /// The groups a process of the app is not to have: those only the
    /// permissions withheld from it give.
    pub fn withheld_groups(&self) -> Vec<u32> {
        let withheld = self.withheld_permissions();
        PERMISSION_GROUPS
            .into_iter()
            .filter(|(name, _)| withheld.contains(name))
            .map(|(_, group)| group)
            .collect()
    }

    /// The permissions the system server hook withholds from the app: those
    /// of its items that are not off, in the order of the items.
    pub fn withheld_permissions(&self) -> Vec<&'static str> {
        distinct(
            Item::ALL
                .into_iter()
                .filter(|&item| self.mode(item) != Mode::Off)
                .flat_map(Item::withheld)
                .copied(),
        )
    }

    /// The app ops to hold the app to, and the mode of each: ignored for
    /// the items on, foreground for those left to the app in the
    /// foreground. Location made coarse holds none of its ops: it takes a
    /// permission instead ([`Self::taken_permissions`]).
    pub fn op_targets(&self) -> Vec<(&'static str, OpMode)> {
        Item::ALL
            .into_iter()
            .flat_map(|item| self.op_targets_of(item))
            .collect()
    }

    /// The app ops `item` holds the app to in its mode here.
    fn op_targets_of(&self, item: Item) -> Vec<(&'static str, OpMode)> {
        match self.mode(item) {
            Mode::On => item.ops().iter().map(|op| (*op, OpMode::Ignored)).collect(),
            // Keep the same logical targets through a mode change so a
            // held switch is never captured as a new original. The helper
            // groups the targets by the framework's actual switch codes.
            Mode::Foreground => item
                .ops()
                .iter()
                .map(|op| (*op, OpMode::Foreground))
                .collect(),
            Mode::SelectedPhotos => item
                .ops()
                .iter()
                .copied()
                .filter(|op| *op != SELECTED_PHOTOS_OP)
                .map(|op| (op, OpMode::Ignored))
                .collect(),
            Mode::Off | Mode::Coarse => Vec::new(),
        }
    }

    /// What the app ops helper holds for `item` in its mode here, by name:
    /// its app ops, and the permission it takes.
    fn held_for(&self, item: Item) -> Vec<&'static str> {
        self.op_targets_of(item)
            .into_iter()
            .map(|(op, _)| op)
            .chain(self.taken_of(item))
            .collect()
    }

    /// The permission `item` takes from the app in its mode here, if any.
    fn taken_of(&self, item: Item) -> Option<&'static str> {
        match (item, self.mode(item)) {
            (Item::Location, Mode::Coarse) => Some(PRECISE_LOCATION),
            (Item::NotificationContent, Mode::On) => Some(NOTIFICATION_ACCESS),
            (Item::ScreenContent, Mode::On) => Some(SCREEN_ACCESS),
            _ => None,
        }
    }

    /// The parts of each item that is on that are not in place for an app
    /// with these settings: an item is in effect only with all its parts.
    /// `held` says whether the helper holds the app to an op or permission,
    /// and, for a permission an item withholds, whether the system does not
    /// grant it to the app.
    pub fn unmet(&self, parts: &InPlace, held: impl Fn(&str) -> bool) -> BTreeMap<Item, Vec<Part>> {
        let mut unmet = BTreeMap::new();
        for item in Item::ALL {
            if self.mode(item) == Mode::Off {
                continue;
            }
            let mut missing = Vec::new();
            // The network's mount is the one over the resolver's socket.
            if (matches!(item, Item::Storage | Item::CpuInfo) && !parts.mounts)
                || (item == Item::Network && !parts.network_dns)
            {
                missing.push(Part::Mounts);
            }
            if self.held_for(item).into_iter().any(|name| !held(name)) {
                missing.push(Part::AppOps);
            }
            if item == Item::Storage && !parts.uri_grants_hook {
                missing.push(Part::UriGrantsHook);
            }
            if item == Item::DeviceIds && !parts.android_id_hook {
                missing.push(Part::AndroidIdHook);
            }
            if item == Item::DeviceIds && !parts.ad_id_hook {
                missing.push(Part::AdIdHook);
            }
            // The phone gives the identifiers and the number by other grants
            // than those the item withholds, which only the hooks refuse.
            if item == Item::DeviceIds {
                if !parts.permissions_hook {
                    missing.push(Part::PermissionsHook);
                }
                if !parts.legacy_access_hook {
                    missing.push(Part::LegacyAccessHook);
                }
            }
            push_missing_withheld(parts, item, &held, &mut missing);
            // A native service told the app holds one before keeps the
            // answer until it restarts.
            if KEPT
                .iter()
                .zip(parts.kept)
                .any(|(name, kept)| kept && item.withheld().contains(name))
            {
                missing.push(Part::AnswerKept);
            }
            if item == Item::InstalledApps && !parts.app_list_hook {
                missing.push(Part::AppListHook);
            }
            if item == Item::Network && !parts.packet_filter {
                missing.push(Part::PacketFilter);
            }
            if item == Item::NetworkRecord {
                if !parts.recording {
                    missing.push(Part::Recording);
                } else if !parts.dns_names {
                    missing.push(Part::DnsNames);
                }
            }
            if !missing.is_empty() {
                unmet.insert(item, missing);
            }
        }
        unmet
    }

    /// The permissions to keep taken: the precise location while location
    /// is coarse, and the access to the notifications and to the screen
    /// while their items are on.
    pub fn taken_permissions(&self) -> Vec<&'static str> {
        Item::ALL
            .into_iter()
            .filter_map(|item| self.taken_of(item))
            .collect()
    }

    pub fn iter(&self) -> impl Iterator<Item = (Item, Mode)> + '_ {
        self.0.iter().map(|(item, mode)| (*item, *mode))
    }
}

/// Only the hook keeps a withheld permission from an app the system grants it;
/// most apps are granted none of them. Until the helper reads the grants back,
/// that is pending with the app ops.
fn push_missing_withheld(
    parts: &InPlace,
    item: Item,
    held: &impl Fn(&str) -> bool,
    missing: &mut Vec<Part>,
) {
    let mut any_not_withheld = false;
    for &name in item.withheld() {
        let needed = parts.missing_for_withheld(item, name);
        if needed.is_empty() {
            continue;
        }
        any_not_withheld = true;
        if parts.readback && !held(name) {
            for part in needed {
                if !missing.contains(&part) {
                    missing.push(part);
                }
            }
        }
    }
    if any_not_withheld && !parts.readback && !missing.contains(&Part::AppOps) {
        missing.push(Part::AppOps);
    }
}

pub fn mode_name(mode: Mode) -> &'static str {
    match mode {
        Mode::Off => "off",
        Mode::On => "on",
        Mode::Coarse => "coarse",
        Mode::Foreground => "foreground",
        Mode::SelectedPhotos => "selected_photos",
    }
}

pub fn parse_mode(name: &str) -> Option<Mode> {
    [
        Mode::Off,
        Mode::On,
        Mode::Coarse,
        Mode::Foreground,
        Mode::SelectedPhotos,
    ]
    .into_iter()
    .find(|mode| mode_name(*mode) == name)
}

#[cfg(test)]
mod tests {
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
        let settings = Settings::parse(
            "camera=off,teleport=on,storage=coarse,x,=,contacts=deny,location=coarse",
        );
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
        let held =
            |name: &str| [PRECISE_LOCATION, DUMP, READ_LOGS, READ_DROPBOX_DATA].contains(&name);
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
}
