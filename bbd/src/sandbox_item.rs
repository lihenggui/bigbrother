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

//! Item and mode names shared by the sandbox and its control protocol.
//!
//! This module lives outside `sandbox/` so the command protocol in
//! `control.rs` can use these names without depending on the sandbox engine.

use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::chip::Chip;

/// A kind of data the sandbox can keep from an app.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Item {
    /// Shared storage, and the media library behind it.
    Storage,
    /// What `/proc/cpuinfo` says about the chip.
    CpuInfo,
    Contacts,
    /// Messages and the call log.
    Messages,
    Calendar,
    Accounts,
    Clipboard,
    Location,
    Camera,
    Microphone,
    /// Body sensors and physical activity.
    BodySensors,
    /// ANDROID_ID, the phone number and the phone's state.
    DeviceIds,
    /// Whether USB debugging and the developer options are on.
    DebugState,
    /// That the phone is rooted.
    RootState,
    /// That the bootloader is unlocked.
    BootloaderState,
    /// Which accessibility services are on.
    AccessibilityState,
    /// The installed apps, and how they are used.
    InstalledApps,
    /// Bluetooth and Wi-Fi devices nearby.
    NearbyDevices,
    /// What the notifications of every app say, read by a notification
    /// listener the user let the app have.
    NotificationContent,
    /// What is on the screen in every app, read, and acted on, by an
    /// accessibility service the user let the app have.
    ScreenContent,
    /// The network: what the app sends anywhere but to the device itself.
    Network,
    /// Not something kept from the app: where it connects to is recorded.
    NetworkRecord,
}

/// The name, beside those of the items, under which the times are written
/// down when the files of the shared storage were kept from an app: also
/// while another part of `storage` is not in place.
pub const FILES_HELD: &str = "files";

/// Put before the name of an app that an isolated app may see although its
/// installed apps are kept from it, as what is in force is written down.
pub const VISIBLE_HELD: &str = "visible:";

/// What an item does to the app.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub enum Mode {
    /// Nothing: the app gets what the system gives it.
    Off,
    /// An empty, made-up or separate answer, with the permissions still
    /// shown as granted.
    On,
    /// For location: an approximate one, and nothing more precise.
    Coarse,
    /// For location, the camera and the microphone: what the system gives
    /// while the app is in use, and nothing in the background, as Android's
    /// "only while using the app".
    Foreground,
    /// For storage on Android 14+: isolated shared storage with broad media
    /// permissions ignored, while photos and videos the user chose in
    /// Android's permission picker remain readable via `MediaStore`.
    SelectedPhotos,
    /// For storage on Android 13+: isolated shared storage while photos and
    /// videos remain governed by Android's media permissions via `MediaStore`,
    /// keeping audio, media location and broad file ops ignored.
    Photos,
    /// Ask about each plain-text clipboard read.
    Ask,
    /// Installed apps only. The exceptions are part of the mode so an override
    /// never inherits, or accidentally merges with, another list.
    Allow(VisibleApps),
    /// Pinned contact fields shared by followers or selected for one installation.
    SelectedContacts(ContactSelection),
    /// For the processor information: this chip in place of the device's. On
    /// is [`Chip::stand_in`].
    Chip(&'static Chip),
}

/// A canonical, validated list shared by all followers of the global setting.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct VisibleApps(Arc<str>);

impl VisibleApps {
    pub const MAX_BYTES: usize = 16 * 1024;

    fn parse(names: &str) -> Option<Self> {
        if names.len() > Self::MAX_BYTES {
            return None;
        }
        let mut packages: Vec<_> = names.split('+').collect();
        if !packages.iter().all(|package| valid_package(package)) {
            return None;
        }
        packages.sort_unstable();
        packages.dedup();
        Some(Self(packages.join("+").into()))
    }

    pub fn names(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ContactSelection(Arc<str>);

impl std::fmt::Debug for ContactSelection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("ContactSelection")
    }
}

impl ContactSelection {
    // Even with 19-digit IDs the whole rule fits one atomic helper frame.
    fn parse(text: &str) -> Option<Self> {
        if text.is_empty() {
            return Some(Self(text.into()));
        }
        if text.len() > 48 * 53 {
            return None;
        }
        let mut rows = std::collections::BTreeMap::new();
        for row in text.split('+') {
            let (id, digest) = row.split_once('.')?;
            let n = id.parse::<i64>().ok()?;
            if n <= 0
                || n.to_string() != id
                || digest.len() != 32
                || !digest
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
                || rows.insert(n, row).is_some()
                || rows.len() > 48
            {
                return None;
            }
        }
        Some(Self(
            rows.into_values().collect::<Vec<_>>().join("+").into(),
        ))
    }
}

fn valid_package(package: &str) -> bool {
    package.len() <= 255
        && package.contains('.')
        && package.split('.').all(|part| {
            let mut bytes = part.bytes();
            bytes.next().is_some_and(|b| b.is_ascii_alphabetic())
                && bytes.all(|b| b.is_ascii_alphanumeric() || b == b'_')
        })
}

impl Mode {
    /// Whether the mode works only for an app alone in its uid on the
    /// primary user: the hooks that carry it out know the app by its uid,
    /// and keep the choices of the primary user alone.
    pub fn needs_sole_app(&self) -> bool {
        matches!(self, Self::Ask | Self::SelectedContacts(_))
    }

    pub fn parse(value: &str) -> Option<Self> {
        Some(match value {
            "off" => Self::Off,
            "on" => Self::On,
            "coarse" => Self::Coarse,
            "foreground" => Self::Foreground,
            "selected_photos" => Self::SelectedPhotos,
            "photos" => Self::Photos,
            "ask" => Self::Ask,
            _ if value.starts_with("selected:") => {
                Self::SelectedContacts(ContactSelection::parse(value.strip_prefix("selected:")?)?)
            }
            _ if value.starts_with("chip:") => {
                Self::Chip(Chip::from_id(value.strip_prefix("chip:")?)?)
            }
            _ => Self::Allow(VisibleApps::parse(value.strip_prefix("allow:")?)?),
        })
    }
}

impl std::fmt::Display for Mode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Off => "off",
            Self::On => "on",
            Self::Coarse => "coarse",
            Self::Foreground => "foreground",
            Self::SelectedPhotos => "selected_photos",
            Self::Photos => "photos",
            Self::Ask => "ask",
            Self::SelectedContacts(rows) => return write!(f, "selected:{}", rows.0),
            Self::Allow(apps) => return write!(f, "allow:{}", apps.names()),
            Self::Chip(chip) => return write!(f, "chip:{}", chip.id),
        })
    }
}

impl TryFrom<String> for Mode {
    type Error = &'static str;
    fn try_from(value: String) -> Result<Self, Self::Error> {
        Self::parse(&value).ok_or("invalid sandbox mode")
    }
}

impl From<Mode> for String {
    fn from(value: Mode) -> Self {
        value.to_string()
    }
}
