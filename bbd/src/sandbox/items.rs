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

mod enforcement;

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::sandbox_item::{Item, Mode};

/// The items the system server hook carries out apart from the
/// permissions it withholds ([`Item::withheld`]), in the order the sandbox
/// list names them: the device identifiers (the app's own ANDROID_ID, and
/// none of the services and providers that give identifiers), the
/// installed apps (system, self and explicit exceptions) and storage (no file
/// grant but those of the moment).
pub const HOOKED: [Item; 4] = [
    Item::DeviceIds,
    Item::InstalledApps,
    Item::Storage,
    Item::Clipboard,
];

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
    pub const ALL: [Item; 18] = [
        Item::Storage,
        Item::CpuInfo,
        Item::Contacts,
        Item::Messages,
        Item::Calendar,
        Item::Accounts,
        Item::Clipboard,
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
    pub const fn name(self) -> &'static str {
        match self {
            Item::Storage => "storage",
            Item::CpuInfo => "cpu_info",
            Item::Contacts => "contacts",
            Item::Messages => "messages",
            Item::Calendar => "calendar",
            Item::Accounts => "accounts",
            Item::Clipboard => "clipboard",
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

    /// All items accept on and off. Each other mode applies only to its own items.
    pub fn allows(self, mode: &Mode) -> bool {
        match mode {
            Mode::Off | Mode::On => true,
            Mode::Coarse => self == Item::Location,
            Mode::Foreground => matches!(self, Item::Location | Item::Camera | Item::Microphone),
            Mode::SelectedContacts(_) => self == Item::Contacts,
            Mode::Ask => self == Item::Clipboard,
            Mode::Allow(_) => self == Item::InstalledApps,
            Mode::SelectedPhotos | Mode::Photos => self == Item::Storage,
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
            Item::Accounts => &["android.permission.GET_ACCOUNTS_PRIVILEGED", DUMP],
            Item::Location | Item::NotificationContent => &[DUMP, READ_LOGS, READ_DROPBOX_DATA],
            Item::NearbyDevices | Item::Clipboard => &[DUMP],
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
            Item::Accounts => &["android:get_accounts"],
            Item::Clipboard => &["android:read_clipboard"],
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

/// The app ops left unheld when [`Item::Storage`] is in [`Mode::Photos`]:
/// visual media library reads follow Android's permissions while shared
/// storage mounts, audio, media location and broad storage ops stay held.
pub const PHOTOS_OPS: [&str; 3] = [
    "android:read_media_images",
    "android:read_media_video",
    SELECTED_PHOTOS_OP,
];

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

/// How an app's settings are written to say it is limited. A daemon that
/// does not know it reads past it, as past an item it does not know.
const LIMITED: &str = "limited=yes";

/// The mode of some items: an app's own, or the global settings.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(transparent)]
pub struct Settings {
    modes: BTreeMap<Item, Mode>,
    /// Ties the user's answers to one selection of [`Mode::Ask`].
    #[serde(skip)]
    clipboard_key: Option<String>,
    /// Whether the app is one that cannot ask or select contacts
    /// ([`Mode::needs_sole_app`]). Kept with the app's own settings, and
    /// changed only along with what the app is held to: it says what is
    /// carried out now, also to a daemon that starts later.
    #[serde(skip)]
    limited: bool,
}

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

/// What the sandbox mounts over `/storage/emulated/<user>` for an app.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum StorageMount {
    #[default]
    None,
    /// Bind-mounted isolated sandbox directory (`storage=on` and `storage=selected_photos`).
    Isolated,
    /// Pre-mounted dual-source visual media FUSE (`storage=photos`), falling back to `Isolated`.
    Photos,
}

impl StorageMount {
    pub fn is_active(self) -> bool {
        self != Self::None
    }

    pub fn is_photos(self) -> bool {
        self == Self::Photos
    }
}

/// What the sandbox mounts in an app's namespace as it starts.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Mounts {
    pub storage: StorageMount,
    pub cpu_info: bool,
}

impl Mounts {
    pub fn any(self) -> bool {
        self.storage.is_active() || self.cpu_info
    }
}

impl Settings {
    /// Every item on: what a sandboxed app gets unless set otherwise.
    #[cfg(test)]
    pub fn all_on() -> Self {
        Self {
            modes: Item::ALL.into_iter().map(|item| (item, Mode::On)).collect(),
            ..Self::default()
        }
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
            // Both global rows and per-app settings used a single switch through v0.6.3.
            if item.trim() == "clipboard_accounts" {
                if let Some(mode @ (Mode::On | Mode::Off)) = Mode::parse(mode.trim()) {
                    for split in [Item::Accounts, Item::Clipboard] {
                        settings.modes.entry(split).or_insert_with(|| mode.clone());
                    }
                }
                continue;
            }
            let (Some(item), Some(mode)) = (Item::from_name(item.trim()), Mode::parse(mode.trim()))
            else {
                continue;
            };
            // As documented above, a later build may have allowed this mode.
            let _ = settings.set(item, Some(mode));
        }
        if !matches!(settings.get(Item::Clipboard), Some(mode) if mode != Mode::Ask) {
            settings.clipboard_key = text
                .split(',')
                .find_map(|part| part.strip_prefix("ask_key="))
                .filter(|key| key.len() == 32 && key.bytes().all(|b| b.is_ascii_hexdigit()))
                .map(str::to_owned);
        }
        settings.limited = text.split(',').any(|part| part == LIMITED);
        settings
    }

    /// A choice must not outlive a return to Jail or a fresh selection of Ask,
    /// even when the hook missed the intermediate policy while offline.
    pub(super) fn renew_clipboard_key(&mut self) -> anyhow::Result<()> {
        if !matches!(self.get(Item::Clipboard), Some(mode) if mode != Mode::Ask) {
            let bytes = super::dirs::random_bytes::<16>()?;
            self.clipboard_key = Some(format!("{:032x}", u128::from_ne_bytes(bytes)));
        }
        Ok(())
    }

    pub(super) fn clear_clipboard_key(&mut self) {
        self.clipboard_key = None;
    }

    pub(super) fn clipboard_key(&self) -> Option<&str> {
        self.clipboard_key.as_deref()
    }

    /// Note whether the app is one that cannot have the modes that need an
    /// app alone in its uid, and tell whether that changed.
    pub(super) fn set_limited(&mut self, limited: bool) -> bool {
        std::mem::replace(&mut self.limited, limited) != limited
    }

    /// `item=mode,...`, by item.
    pub fn to_text(&self) -> String {
        self.modes
            .iter()
            .map(|(item, mode)| format!("{}={mode}", item.name()))
            .chain(self.clipboard_key().map(|key| format!("ask_key={key}")))
            .chain(self.limited.then(|| LIMITED.to_owned()))
            .collect::<Vec<_>>()
            .join(",")
    }

    /// Set `item` to `mode`, or, with `None`, have it follow the global
    /// settings again. Fails for a mode the item cannot have.
    pub fn set(&mut self, item: Item, mode: Option<Mode>) -> anyhow::Result<()> {
        match mode {
            Some(mode) => {
                anyhow::ensure!(
                    item.allows(&mode),
                    "{} cannot be {}",
                    item.name(),
                    if matches!(mode, Mode::SelectedContacts(_)) {
                        "selected".to_owned()
                    } else if matches!(mode, Mode::Allow(_)) {
                        "allow".to_owned()
                    } else {
                        mode.to_string()
                    }
                );
                self.modes.insert(item, mode);
            }
            None => {
                self.modes.remove(&item);
            }
        }
        if item == Item::Clipboard {
            self.clipboard_key = None;
        }
        Ok(())
    }

    /// The mode `item` has here, if it has one.
    pub fn get(&self, item: Item) -> Option<Mode> {
        self.modes.get(&item).cloned()
    }

    /// What applies: these settings where they name an item, `global` where
    /// they do not, and the item's own default where neither names it. A mode
    /// that cannot work for the app is carried out as on, not left undone:
    /// the item is one the user wants kept from the app.
    pub fn over(&self, global: &Settings) -> Settings {
        let modes: BTreeMap<Item, Mode> = Item::ALL
            .into_iter()
            .map(|item| {
                let mode = self
                    .get(item)
                    .or(global.get(item))
                    .unwrap_or(item.default_mode());
                if self.limited && mode.needs_sole_app() {
                    (item, Mode::On)
                } else {
                    (item, mode)
                }
            })
            .collect();
        let clipboard_key = (modes.get(&Item::Clipboard) == Some(&Mode::Ask))
            .then(|| self.clipboard_key.clone())
            .flatten();
        Self {
            modes,
            clipboard_key,
            // Worked into the modes.
            limited: false,
        }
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
            .any(|item| self.requires_restart(item))
    }

    pub(super) fn requires_restart(&self, item: Item) -> bool {
        item.held_by_a_process()
            && !matches!(self.mode(item), Mode::Off | Mode::SelectedContacts(_))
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
        let storage = match self.mode(Item::Storage) {
            Mode::Off => StorageMount::None,
            Mode::Photos => StorageMount::Photos,
            _ => StorageMount::Isolated,
        };
        Mounts {
            storage,
            cpu_info: self.mode(Item::CpuInfo) != Mode::Off,
        }
    }

    /// The items the system server hook carries out for the app, in the
    /// order of [`HOOKED`].
    pub fn hooked(&self) -> Vec<Item> {
        HOOKED
            .into_iter()
            .filter(|&item| match item {
                Item::Clipboard => self.mode(item) == Mode::Ask,
                _ => self.mode(item) != Mode::Off,
            })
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
            Mode::On | Mode::Allow(_) => {
                item.ops().iter().map(|op| (*op, OpMode::Ignored)).collect()
            }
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
            Mode::Photos => item
                .ops()
                .iter()
                .copied()
                .filter(|op| !PHOTOS_OPS.contains(op))
                .map(|op| (op, OpMode::Ignored))
                .collect(),
            Mode::Off | Mode::Coarse | Mode::Ask | Mode::SelectedContacts(_) => Vec::new(),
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

    /// The permissions to keep taken: the precise location while location
    /// is coarse, and the access to the notifications and to the screen
    /// while their items are on.
    pub fn taken_permissions(&self) -> Vec<&'static str> {
        Item::ALL
            .into_iter()
            .filter_map(|item| self.taken_of(item))
            .collect()
    }

    pub fn iter(&self) -> impl Iterator<Item = (Item, &Mode)> {
        self.modes.iter().map(|(item, mode)| (*item, mode))
    }
}

#[cfg(test)]
mod tests;
