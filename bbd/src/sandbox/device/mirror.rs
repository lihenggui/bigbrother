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

//! Copies of a directory of the system, made of hard links, that apps get
//! mounted in its place.

use std::{
    collections::HashSet,
    ffi::OsStr,
    fs, io,
    os::unix::fs::{DirBuilderExt as _, MetadataExt as _, PermissionsExt as _, chown},
    path::Path,
};

use rustix::fs::{XattrFlags, lgetxattr, lsetxattr};

use super::SELINUX_LABEL;

/// A file until it is renamed into place.
pub const PENDING: &str = ".new";

/// Create `directory` so that only root can enter it.
pub fn make_private(directory: &Path) -> io::Result<()> {
    let e = match fs::DirBuilder::new().mode(0o700).create(directory) {
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => e,
        made => return made,
    };
    let made = fs::symlink_metadata(directory)?;
    if !made.is_dir() || made.uid() != rustix::process::geteuid().as_raw() {
        return Err(e);
    }
    if made.mode() & 0o7777 != 0o700 {
        fs::set_permissions(directory, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

/// What to do about a name in the directory that is copied.
pub enum Name {
    Link,
    LeaveOut,
    /// Leave the one in the copy as it is.
    Keep,
}

/// Make `to` a copy of the directory `from`, with hard links to its files.
/// `name` is asked about each path in it. Below `depth` directories the copy is
/// empty.
pub fn mirror(from: &Path, to: &Path, name: &dyn Fn(&Path) -> Name, depth: u32) -> io::Result<()> {
    make_like(from, to)?;
    let mut names = HashSet::new();
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        match name(&entry.path()) {
            Name::LeaveOut => continue,
            Name::Keep => {}
            Name::Link => match link(from, to, &entry.file_name(), name, depth) {
                Ok(()) => {}
                // It went away since the directory was listed.
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                Err(e) => return Err(e),
            },
        }
        names.insert(entry.file_name());
    }
    for entry in fs::read_dir(to)? {
        let entry = entry?;
        if names.contains(&entry.file_name()) {
            continue;
        }
        if entry.file_type()?.is_dir() {
            fs::remove_dir_all(entry.path())?;
        } else {
            fs::remove_file(entry.path())?;
        }
    }
    Ok(())
}

fn link(
    from: &Path,
    to: &Path,
    file: &OsStr,
    name: &dyn Fn(&Path) -> Name,
    depth: u32,
) -> io::Result<()> {
    let (source, target) = (from.join(file), to.join(file));
    let real = fs::symlink_metadata(&source)?;
    if real.is_dir() {
        // At the last level a directory is created and left empty.
        return if depth == 0 {
            make_like(&source, &target)
        } else {
            mirror(&source, &target, name, depth - 1)
        };
    }
    match fs::symlink_metadata(&target) {
        Ok(linked) if linked.ino() == real.ino() && linked.dev() == real.dev() => return Ok(()),
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    // Renamed into place, so that an app looking now finds the old one or the
    // new one.
    let pending = to.join(PENDING);
    match fs::remove_file(&pending) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    fs::hard_link(&source, &pending)?;
    fs::rename(&pending, &target)
}

/// Make `to` a directory with the owner, mode and label of `from`.
fn make_like(from: &Path, to: &Path) -> io::Result<()> {
    let real = fs::symlink_metadata(from)?;
    match fs::symlink_metadata(to) {
        Ok(made) if made.is_dir() && alike(&real, &made) => return Ok(()),
        Ok(made) if made.is_dir() => {}
        Ok(_) => return Err(io::ErrorKind::AlreadyExists.into()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => fs::create_dir(to)?,
        Err(e) => return Err(e),
    }
    let mut label = [0; 256];
    match lgetxattr(from, SELINUX_LABEL, &mut label[..]) {
        Ok(length) => lsetxattr(to, SELINUX_LABEL, &label[..length], XattrFlags::empty())?,
        // A filesystem without labels, as in the tests.
        Err(rustix::io::Errno::NODATA | rustix::io::Errno::OPNOTSUPP) => {}
        Err(e) => return Err(e.into()),
    }
    chown(to, Some(real.uid()), Some(real.gid()))?;
    // Last, because a directory with the right mode counts as finished.
    fs::set_permissions(to, fs::Permissions::from_mode(real.mode() & 0o7777))
}

fn alike(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    (a.uid(), a.gid(), a.mode()) == (b.uid(), b.gid(), b.mode())
}
