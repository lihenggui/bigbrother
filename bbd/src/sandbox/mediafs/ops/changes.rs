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

//! What the app changes in shared folders, with what that makes its own.
//!
//! With a photo or video of another app it can do all but what would hide
//! the location in it from the media provider: change bytes in the middle of
//! it, or give it a name of another kind.

use std::os::fd::OwnedFd;

use rustix::{
    fs::{AtFlags, FileType, OFlags, Stat, fstat, ftruncate},
    io::{Errno, Result},
};

use super::{FsState, lock, photos::kind_of, upper::write_at};
use crate::{
    sandbox::mediafs::tree::{FileId, NodeKey, Origin},
    sync::{read, write},
};

/// What is known of a file in a shared folder since it was opened. Asked
/// later, the system would tell of another one that has got its name.
#[derive(Clone, Copy)]
pub struct Opened {
    pub id: FileId,
    pub is_photo: bool,
}

/// `None` for a file that was deleted, which the system does not find then.
fn length_of(file: &OwnedFd) -> Result<Option<u64>> {
    match fstat(file) {
        Ok(stat) => Ok(Some(stat.st_size as u64)),
        Err(Errno::NOENT) => Ok(None),
        Err(e) => Err(e),
    }
}

impl FsState {
    /// Open the file `rel` as it is, to be written to or as a photo of the
    /// app's own. The caller holds [`Shared::keep_photo`](super::Shared).
    pub(super) fn open_known(&self, rel: &str, flags: OFlags) -> Result<(OwnedFd, Opened)> {
        let file = self.shared.open_file(rel, flags)?;
        let id = FileId::of(&fstat(&file)?);
        let is_photo = kind_of(rel).is_some();
        Ok((file, Opened { id, is_photo }))
    }

    /// Open the photo or video `rel` as it is, if it is one of the app's own.
    /// `last_seen` is the file found at that name before.
    pub(super) fn open_own_photo(
        &self,
        rel: &str,
        last_seen: Option<FileId>,
        flags: OFlags,
    ) -> Result<Option<(OwnedFd, Opened)>> {
        if last_seen.is_none_or(|id| lock(&self.shared.own).length(id).is_none()) {
            return Ok(None);
        }
        let _name = self.shared.keep_photo(rel)?;
        let (file, opened) = self.open_known(rel, flags)?;
        Ok(self.is_own(opened.id, &file)?.then_some((file, opened)))
    }

    /// Whether the open file `id` has only what the app wrote.
    pub(super) fn is_own(&self, id: FileId, file: &OwnedFd) -> Result<bool> {
        let mut own = lock(&self.shared.own);
        Ok(own.length(id).is_some() && own.has(id, length_of(file)?))
    }

    /// Create the file `rel`, and tell its inode with it.
    pub(super) fn create_shared(
        &self,
        rel: &str,
        flags: OFlags,
    ) -> Result<(OwnedFd, Opened, Stat, u64)> {
        let _name = self.shared.keep_photo(rel)?;
        let _paths = read(&self.shared.paths);
        let (file, stat) = self.shared.create_file(rel, flags)?;
        let id = FileId::of(&stat);
        lock(&self.shared.own).set(id, 0);
        let is_photo = kind_of(rel).is_some();
        let ino = lock(&self.nodes).lookup_or_alloc(rel, Origin::Shared, NodeKey::Shared(id));
        Ok((file, Opened { id, is_photo }, stat, ino))
    }

    /// Write at `offset`, or at the end without one.
    pub(super) fn write_shared(
        &self,
        file: &OwnedFd,
        Opened { id, is_photo }: Opened,
        data: &[u8],
        offset: Option<u64>,
    ) -> Result<usize> {
        let end = |length: u64, written: usize| match offset {
            Some(offset) => length.max(offset + written as u64),
            None => length + written as u64,
        };
        if !is_photo {
            let written = write_at(file, data, offset)?;
            // It may become a photo: apps save under another name first.
            let mut own = lock(&self.shared.own);
            if let Some(length) = own.length(id) {
                own.set(id, end(length, written));
            }
            return Ok(written);
        }
        let mut own = lock(&self.shared.own);
        let length = length_of(file)?;
        let known = own.has(id, length).then(|| own.length(id)).flatten();
        let in_middle = offset.is_some_and(|offset| length.is_none_or(|length| offset < length));
        if known.is_none() && in_middle {
            return Err(Errno::PERM);
        }
        let written = write_at(file, data, offset)?;
        if let Some(length) = known {
            own.set(id, end(length, written));
        }
        Ok(written)
    }

    /// Emptied, a file is the app's own. One that was empty may be of another
    /// app that is about to write to it.
    pub(super) fn resize_shared(
        &self,
        file: &OwnedFd,
        Opened { id, is_photo }: Opened,
        size: u64,
    ) -> Result<()> {
        let mut own = lock(&self.shared.own);
        let length = length_of(file)?;
        let is_own = own.has(id, length) || (size == 0 && length.is_some_and(|length| length > 0));
        if is_photo && !is_own && length.is_none_or(|length| size < length) {
            return Err(Errno::PERM);
        }
        ftruncate(file, size)?;
        if is_own {
            own.set(id, size);
        }
        Ok(())
    }

    pub(super) fn rename_shared(&self, from: &str, to: &str) -> Result<()> {
        let stat = || self.shared.stat(from)?.ok_or(Errno::NOENT);
        if kind_of(from).is_none() && kind_of(to).is_none() {
            let _paths = read(&self.shared.paths);
            let stat = stat()?;
            // A directory takes the photos in it along.
            if FileType::from_raw_mode(stat.st_mode) != FileType::Directory {
                return self.rename_locked(from, to, &stat);
            }
        }
        let _names = self.shared.names.change()?;
        let _paths = write(&self.shared.paths);
        self.rename_locked(from, to, &stat()?)
    }

    fn rename_locked(&self, from: &str, to: &str, stat: &Stat) -> Result<()> {
        let id = FileId::of(stat);
        let kind = kind_of(to);
        // Under a name of another kind a photo would be read with its location.
        if kind_of(from).is_some_and(|before| kind != Some(before))
            && FileType::from_raw_mode(stat.st_mode) != FileType::Directory
            && !lock(&self.shared.own).has(id, Some(stat.st_size as u64))
        {
            return Err(Errno::PERM);
        }
        self.shared.rename(from, to)?;
        let replaced = lock(&self.nodes).shared_at(to);
        lock(&self.nodes).rename_path(from, to);
        for handle in lock(&self.handles).values_mut() {
            if let Some(opened) = handle.shared.as_mut().filter(|opened| opened.id == id) {
                opened.is_photo = kind.is_some();
            }
        }
        if let Some(replaced) = replaced.filter(|&replaced| replaced != id) {
            self.forget_deleted(replaced);
        }
        Ok(())
    }

    pub(super) fn remove_shared(&self, rel: &str, flags: AtFlags) -> Result<()> {
        let _names = kind_of(rel)
            .map(|_| self.shared.names.change())
            .transpose()?;
        self.shared.remove(rel, flags)?;
        let deleted = lock(&self.nodes).shared_at(rel);
        lock(&self.nodes).detach_path(rel);
        if let Some(deleted) = deleted {
            self.forget_deleted(deleted);
        }
        Ok(())
    }

    /// Another file can get the place of a deleted one once nothing has it
    /// open.
    pub(super) fn forget_deleted(&self, id: FileId) {
        let is_open = lock(&self.handles)
            .values()
            .any(|handle| handle.shared.as_ref().is_some_and(|opened| opened.id == id));
        if !is_open {
            lock(&self.shared.own).forget(id);
        }
    }
}
