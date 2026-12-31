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

//! The folders of the device's storage shared with the app.
//!
//! What the app does in one of them reaches the device's own files, through
//! the system's file system for shared storage: it keeps the media library
//! and what other apps have open in step, which writing beneath it would not.
//! No path goes through a symlink or leaves the storage. A photo or a video
//! is read through the media provider, which leaves out where it was taken.

use std::{
    os::fd::OwnedFd,
    path::PathBuf,
    sync::{Mutex, RwLock},
};

use rustix::{
    fs::{
        AtFlags, FileType, Mode, OFlags, ResolveFlags, Stat, Timestamps, fstat, mkdirat, open,
        openat2, renameat, statat, unlinkat, utimensat,
    },
    io::{Errno, Result},
};

use super::{
    names::Names,
    own::OwnFiles,
    photos::{is_disguised, kind_of},
    upper::{DIR_MODE, FILE_MODE},
};
use crate::sandbox::folders::{Folders, Place, same_name};

/// Where the system mounts the storage of each user, for root too.
const STORAGE: &str = "/mnt/user";

/// What a file is opened with of what the app asks for.
const OPEN_FLAGS: OFlags = OFlags::ACCMODE.union(OFlags::DSYNC).union(OFlags::SYNC);

#[derive(Default)]
pub struct Shared {
    folders: Folders,
    /// The storage of the app's user.
    storage: PathBuf,
    /// Held while the app changes a photo, for it to stay the app's own, or
    /// not, until that is done.
    pub(super) own: Mutex<OwnFiles>,
    pub(super) names: Names,
    /// Held for writing while a directory is renamed, for a file that is made
    /// or renamed in it meanwhile not to be remembered at its old path. Taken
    /// after the names.
    pub(super) paths: RwLock<()>,
}

impl Shared {
    pub fn new(folders: Folders, storage: PathBuf, names: Names) -> Self {
        Self {
            folders,
            storage,
            own: Mutex::default(),
            names,
            paths: RwLock::default(),
        }
    }

    /// `folders` in the storage of Android user `user`.
    pub fn of_user(folders: Folders, user: u32, names: Names) -> Self {
        let storage = format!("{STORAGE}/{user}/emulated/{user}").into();
        Self::new(folders, storage, names)
    }

    /// Held while the file `rel` is opened: a photo keeps its name so long.
    pub(super) fn keep_photo(&self, rel: &str) -> Result<Option<OwnedFd>> {
        kind_of(rel).map(|_| self.names.keep()).transpose()
    }

    pub fn folders(&self) -> impl Iterator<Item = &str> {
        self.folders.iter()
    }

    /// Whether `rel` is a shared folder or in one.
    pub fn holds(&self, rel: &str) -> bool {
        matches!(self.folders.place(rel), Place::Folder | Place::Inside)
    }

    pub fn is_folder(&self, rel: &str) -> bool {
        self.folders.place(rel) == Place::Folder
    }

    /// Whether `rel` is a directory on the way to a shared folder.
    pub fn leads(&self, rel: &str) -> bool {
        self.folders.place(rel) == Place::Above
    }

    /// Add the names in the directory `rel` that lead to a shared folder.
    pub fn add_names(&self, rel: &str, names: &mut Vec<String>) {
        for name in self.folders.names_in(rel) {
            if !names.iter().any(|other| same_name(other, name)) {
                names.push(name.to_owned());
            }
        }
    }

    /// Opened for each request: the system mounts the storage again when the
    /// media provider restarts, and what was open before is lost then.
    fn open(&self, rel: &str, flags: OFlags, mode: Mode) -> Result<OwnedFd> {
        // Without the storage nothing is known of its files. The app must not
        // take them for deleted.
        let storage = open(
            &self.storage,
            OFlags::PATH | OFlags::DIRECTORY | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(|_| Errno::IO)?;
        if rel.is_empty() {
            return Ok(storage);
        }
        openat2(
            &storage,
            rel,
            flags | OFlags::CLOEXEC,
            mode,
            ResolveFlags::BENEATH | ResolveFlags::NO_SYMLINKS | ResolveFlags::NO_MAGICLINKS,
        )
    }

    /// The directory `rel` is in, and its name there.
    fn parent<'a>(&self, rel: &'a str) -> Result<(OwnedFd, &'a str)> {
        let (parent, name) = rel.rsplit_once('/').unwrap_or(("", rel));
        let parent = self.open(parent, OFlags::PATH | OFlags::DIRECTORY, Mode::empty())?;
        Ok((parent, name))
    }

    pub fn stat(&self, rel: &str) -> Result<Option<Stat>> {
        if is_disguised(rel) {
            return Ok(None);
        }
        let stat = self
            .parent(rel)
            .and_then(|(parent, name)| statat(&parent, name, AtFlags::SYMLINK_NOFOLLOW));
        match stat {
            Ok(stat)
                if matches!(
                    FileType::from_raw_mode(stat.st_mode),
                    FileType::RegularFile | FileType::Directory
                ) =>
            {
                Ok(Some(stat))
            }
            Ok(_) | Err(Errno::NOENT | Errno::NOTDIR) => Ok(None),
            Err(e) => Err(e),
        }
    }

    /// Open the file `rel` as the app asked to. The kernel empties it itself
    /// where the app wants that.
    pub fn open_file(&self, rel: &str, flags: OFlags) -> Result<OwnedFd> {
        if is_disguised(rel) {
            return Err(Errno::NOENT);
        }
        self.open(rel, flags & OPEN_FLAGS, Mode::empty())
    }

    pub fn create_file(&self, rel: &str, flags: OFlags) -> Result<(OwnedFd, Stat)> {
        if self.is_folder(rel) {
            return Err(Errno::ACCESS);
        }
        if is_disguised(rel) {
            return Err(Errno::INVAL);
        }
        let flags = (flags & OPEN_FLAGS) | OFlags::CREATE | OFlags::EXCL;
        let file = self.open(rel, flags, FILE_MODE)?;
        let stat = fstat(&file)?;
        Ok((file, stat))
    }

    pub fn create_dir(&self, rel: &str) -> Result<()> {
        if is_disguised(rel) {
            return Err(Errno::INVAL);
        }
        let (parent, name) = self.parent(rel)?;
        mkdirat(&parent, name, DIR_MODE)
    }

    pub fn remove(&self, rel: &str, flags: AtFlags) -> Result<()> {
        if self.is_folder(rel) {
            return Err(Errno::BUSY);
        }
        let (parent, name) = self.parent(rel)?;
        unlinkat(&parent, name, flags)
    }

    pub fn rename(&self, from: &str, to: &str) -> Result<()> {
        if self.is_folder(from) || self.is_folder(to) {
            return Err(Errno::BUSY);
        }
        if is_disguised(to) {
            return Err(Errno::INVAL);
        }
        let ((old, old_name), (new, new_name)) = (self.parent(from)?, self.parent(to)?);
        renameat(&old, old_name, &new, new_name)
    }

    pub fn names(&self, rel: &str) -> Result<Vec<String>> {
        let dir = self.open(rel, OFlags::RDONLY | OFlags::DIRECTORY, Mode::empty())?;
        let mut names = Vec::new();
        for entry in rustix::fs::Dir::new(dir)? {
            let name = entry?.file_name().to_string_lossy().into_owned();
            if name != "." && name != ".." {
                names.push(name);
            }
        }
        Ok(names)
    }

    pub fn set_times(&self, rel: &str, times: &Timestamps) -> Result<()> {
        let (parent, name) = self.parent(rel)?;
        utimensat(&parent, name, times, AtFlags::SYMLINK_NOFOLLOW)
    }
}
