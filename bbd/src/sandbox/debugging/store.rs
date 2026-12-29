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

//! The copies of the property files, ready to be mounted.
//!
//! All copies are in one tmpfs of the daemon, because a starting app would have
//! to wait for one of its own to be mounted. The tmpfs is in a mount namespace
//! no process runs in. A copy is never written to again: when the file changes
//! a new copy takes its place, and the old one is freed with the last app that
//! has it mounted.

use std::{
    collections::HashMap,
    fs::{self, File},
    io,
    os::{
        fd::OwnedFd,
        unix::fs::{FileExt as _, PermissionsExt as _},
    },
    path::{Path, PathBuf},
};

use anyhow::Context as _;
use rustix::{
    fs::{CWD, XattrFlags, fsetxattr},
    mount::{MountFlags, MountPropagationFlags, OpenTreeFlags, mount, mount_change, open_tree},
    thread::{UnshareFlags, unshare_unsafe},
};

use super::{
    SELINUX_LABEL,
    files::{Real, path_of},
};
use crate::proc::enter;

const PAGE: usize = 4096;
/// A copy until it is complete.
const PENDING: &str = ".new";

pub struct Store {
    namespace: File,
    /// Where the tmpfs is mounted in the namespace.
    directory: PathBuf,
    kept: Kept,
}

impl Store {
    /// Mount the tmpfs on `directory`. The calling thread has to be in the
    /// daemon's mount namespace, and is left in the new one.
    pub fn new(directory: &Path) -> anyhow::Result<Self> {
        // SAFETY: only unsharing the descriptor table (`UnshareFlags::FILES`) is unsafe.
        unsafe { unshare_unsafe(UnshareFlags::NEWNS) }.context("unshare(CLONE_NEWNS)")?;
        // An unmount in the system reaches this namespace, but no change made
        // here reaches the system.
        let downstream = MountPropagationFlags::REC | MountPropagationFlags::DOWNSTREAM;
        mount_change("/", downstream).context("detaching its mounts from the system's")?;
        // Only an upper limit: the copies one app has mounted take a few
        // hundred kilobytes at most.
        let options = c"size=64m,mode=0700";
        mount("tmpfs", directory, "tmpfs", MountFlags::empty(), options)
            .context("mounting its tmpfs")?;
        Ok(Self {
            namespace: File::open("/proc/thread-self/ns/mnt").context("opening its namespace")?,
            directory: directory.to_path_buf(),
            kept: Kept::default(),
        })
    }

    /// A mount of the copy of each of `files`, by context, with the path it
    /// goes to. `None` if a value was being written while its file was read.
    /// The calling thread is left in the store's namespace.
    pub fn mounts_of<'a>(
        &mut self,
        files: impl IntoIterator<Item = (&'static str, &'a Real)>,
        turned_off: impl Fn(&str, &Real) -> io::Result<Option<Vec<u8>>>,
    ) -> anyhow::Result<Option<Vec<(String, OwnedFd)>>> {
        enter(&self.namespace).context("entering the namespace of the copies")?;
        let mut mounts = Vec::new();
        for (context, real) in files {
            let kept = self.kept.keep(&self.directory, context, real, &turned_off);
            if !kept.context("copying a property file")? {
                return Ok(None);
            }
            let flags = OpenTreeFlags::OPEN_TREE_CLONE | OpenTreeFlags::OPEN_TREE_CLOEXEC;
            let copy = open_tree(CWD, self.directory.join(context), flags);
            let copy = copy.context("cloning the mount of a copy")?;
            mounts.push((path_of(context), copy));
        }
        Ok(Some(mounts))
    }
}

/// The file each copy was made from, by context.
#[derive(Default)]
struct Kept(HashMap<&'static str, Real>);

impl Kept {
    /// Make sure `directory` has a copy of `real`. `false` if that is not
    /// possible because a value was being written.
    fn keep(
        &mut self,
        directory: &Path,
        context: &'static str,
        real: &Real,
        turned_off: impl Fn(&str, &Real) -> io::Result<Option<Vec<u8>>>,
    ) -> io::Result<bool> {
        if self.0.get(context) == Some(real) {
            return Ok(true);
        }
        let Some(content) = turned_off(context, real)? else {
            return Ok(false);
        };
        // A file of its own, as apps still have the one before mounted.
        let pending = directory.join(PENDING);
        write(&pending, &content, &real.label)?;
        fs::rename(&pending, directory.join(context))?;
        self.0.insert(context, real.clone());
        Ok(true)
    }
}

fn write(path: &Path, content: &[u8], label: &[u8]) -> io::Result<()> {
    let file = File::create(path)?;
    file.set_len(content.len() as u64)?;
    // Most of a property file is empty. Pages not written take no memory.
    for (page, content) in content.chunks(PAGE).enumerate() {
        if content.iter().any(|&byte| byte != 0) {
            file.write_all_at(content, (page * PAGE) as u64)?;
        }
    }
    if !label.is_empty() {
        fsetxattr(&file, SELINUX_LABEL, label, XattrFlags::empty())?;
    }
    // The daemon's umask leaves it unreadable for apps.
    file.set_permissions(fs::Permissions::from_mode(0o444))
}

#[cfg(test)]
mod tests {
    use std::{cell::Cell, os::unix::fs::MetadataExt as _};

    use super::*;

    const CONTEXT: &str = "u:object_r:system_prop:s0";

    fn real(text: &str) -> Real {
        let mut content = text.as_bytes().to_vec();
        content.resize(4 * PAGE, 0);
        Real {
            content,
            label: Vec::new(),
        }
    }

    #[test]
    fn a_copy_is_made_anew_only_when_the_file_has_changed() {
        let directory = std::env::temp_dir().join(format!("bbd-store-{}", std::process::id()));
        let _ = fs::remove_dir_all(&directory); // left by a run that was ended
        fs::create_dir_all(&directory).unwrap();
        let path = directory.join(CONTEXT);
        let mut kept = Kept::default();
        let copies = Cell::new(0);
        let mut keep = |real: &Real| {
            kept.keep(&directory, CONTEXT, real, |_, real| {
                copies.set(copies.get() + 1);
                let text = String::from_utf8(real.content.clone()).unwrap();
                Ok((!text.starts_with('!')).then(|| text.replace("adb", "mtp").into_bytes()))
            })
            .unwrap()
        };
        assert!(keep(&real("adb,1")));
        let first = File::open(&path).unwrap();
        assert!(keep(&real("adb,1")));
        assert_eq!(copies.get(), 1);
        assert_eq!(
            fs::metadata(&path).unwrap().ino(),
            first.metadata().unwrap().ino()
        );

        // Being written: the copy before stays, and is not taken for this one.
        assert!(!keep(&real("!adb")));
        assert!(keep(&real("adb,2")));
        assert_eq!(copies.get(), 3);
        assert_eq!(fs::read(&path).unwrap(), real("mtp,2").content);
        let held = |file: &File| {
            let mut content = vec![0; 4 * PAGE];
            file.read_exact_at(&mut content, 0).unwrap();
            content
        };
        assert_eq!(held(&first), real("mtp,1").content);
        assert_eq!(fs::metadata(&path).unwrap().mode() & 0o777, 0o444);
        fs::remove_dir_all(&directory).unwrap();
    }
}
