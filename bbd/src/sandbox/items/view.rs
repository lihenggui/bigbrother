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

//! What an isolated app finds at the place of shared storage.

use crate::sandbox::folders::Folders;

/// What the sandbox mounts over `/storage/emulated/<user>` for an app.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum StorageMount {
    #[default]
    None,
    /// Bind-mounted isolated sandbox directory (`storage=on` and `storage=selected_photos`).
    Isolated,
    /// The file system of [`mediafs`](crate::sandbox::mediafs), which adds the user's
    /// photos (`storage=photos`) or shared folders to the sandbox directory.
    /// Where it is not available the app gets `Isolated`, or is not started
    /// if this is `required`: with a shared folder that looks empty it could
    /// save out of the user's sight, or delete the files elsewhere too.
    View { required: bool },
}

impl StorageMount {
    pub fn is_active(self) -> bool {
        self != Self::None
    }

    pub fn is_view(self) -> bool {
        matches!(self, Self::View { .. })
    }
}

/// What the storage of an isolated app shows of the device's.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct View {
    /// The photos and videos Android lets the app read, at their paths.
    pub photos: bool,
    pub folders: Folders,
}

impl View {
    /// Read what [`Self::to_text`] writes.
    pub fn parse(text: &str) -> Option<Self> {
        let (photos, folders) = text.split_once(' ')?;
        Some(Self {
            photos: match photos {
                "photos" => true,
                "no_photos" => false,
                _ => return None,
            },
            folders: Folders::parse(folders),
        })
    }

    pub fn to_text(&self) -> String {
        let photos = if self.photos { "photos" } else { "no_photos" };
        format!("{photos} {}", self.folders.to_text())
    }
}
