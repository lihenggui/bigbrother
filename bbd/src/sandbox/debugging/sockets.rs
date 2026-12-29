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

//! A directory of the system's sockets without adbd's.
//!
//! Every app may list `/dev/socket`, and adbd's socket is there while USB
//! debugging is on. An app that must not see it gets this directory mounted in
//! its place. The directory has hard links to the other sockets, so connecting
//! to one still reaches the service. All such apps share it, and it is updated
//! when a service creates its socket again.

use std::{
    collections::HashSet,
    ffi::OsString,
    fs, io,
    os::unix::fs::{DirBuilderExt as _, MetadataExt as _, PermissionsExt as _, chown},
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use rustix::fs::{XattrFlags, lgetxattr, lsetxattr};

use super::SELINUX_LABEL;
use crate::{sandbox::names::SHARED_SOCKETS, sync::lock};

pub const SOCKETS: &str = "/dev/socket";

/// Only root can enter it. An app kept from the network has the resolver's
/// socket covered in `/dev/socket`, and must not find another link to it here.
const PRIVATE: &str = "/dev/sockets";

const ADBD: &str = "adbd";
/// A link until it is renamed into place.
const PENDING: &str = ".new";
/// Services can have a directory of their own, but none below it is copied.
const DEPTH: u32 = 1;

static SYNC: Mutex<()> = Mutex::new(());

/// Whether the directory exists and a thread keeps it up to date.
static FOLLOWED: AtomicBool = AtomicBool::new(false);

/// Create the directory or bring it up to date.
pub fn sync() -> io::Result<()> {
    let _one_at_a_time = lock(&SYNC);
    make_private(Path::new(PRIVATE))?;
    mirror(
        Path::new(SOCKETS),
        Path::new(SHARED_SOCKETS),
        Some(ADBD),
        DEPTH,
    )
}

pub fn set_followed(followed: bool) {
    FOLLOWED.store(followed, Ordering::Release);
}

/// Like [`sync`], for a starting app: it does not wait if the directory is kept
/// up to date anyway.
pub fn ensure() -> io::Result<()> {
    if FOLLOWED.load(Ordering::Acquire) {
        return Ok(());
    }
    sync()
}

/// Like [`sync`], if the directory exists.
pub fn sync_if_used() -> io::Result<()> {
    if Path::new(SHARED_SOCKETS).try_exists()? {
        sync()?;
    }
    Ok(())
}

/// The directories services have in `/dev/socket`.
pub fn directories() -> io::Result<Vec<PathBuf>> {
    let mut directories = Vec::new();
    for entry in fs::read_dir(SOCKETS)? {
        let entry = entry?;
        if entry.file_type()?.is_dir() {
            directories.push(entry.path());
        }
    }
    Ok(directories)
}

fn make_private(directory: &Path) -> io::Result<()> {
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

fn mirror(from: &Path, to: &Path, hidden: Option<&str>, depth: u32) -> io::Result<()> {
    make_like(from, to)?;
    let mut names = HashSet::new();
    for entry in fs::read_dir(from)? {
        let name = entry?.file_name();
        if hidden.is_some_and(|hidden| name == hidden) {
            continue;
        }
        match link(from, to, &name, depth) {
            Ok(()) => {}
            // The service went away since the directory was listed.
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        }
        names.insert(name);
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

fn link(from: &Path, to: &Path, name: &OsString, depth: u32) -> io::Result<()> {
    let (source, target) = (from.join(name), to.join(name));
    let real = fs::symlink_metadata(&source)?;
    if real.is_dir() {
        // At the last level a directory is created and left empty.
        return if depth == 0 {
            make_like(&source, &target)
        } else {
            mirror(&source, &target, None, depth - 1)
        };
    }
    match fs::symlink_metadata(&target) {
        Ok(linked) if linked.ino() == real.ino() && linked.dev() == real.dev() => return Ok(()),
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    // Renamed into place, so that an app connecting now finds the old socket or
    // the new one.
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

#[cfg(test)]
mod tests {
    use std::os::unix::net::{UnixListener, UnixStream};

    use super::*;

    struct Sockets(std::path::PathBuf);

    impl Sockets {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("bbd-{name}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&dir); // left by a run that was ended
            fs::create_dir_all(dir.join("socket")).unwrap();
            Self(dir)
        }

        fn real(&self, name: &str) -> std::path::PathBuf {
            self.0.join("socket").join(name)
        }

        fn shared(&self, name: &str) -> std::path::PathBuf {
            self.0.join("sockets").join(name)
        }

        fn sync(&self) {
            mirror(
                &self.0.join("socket"),
                &self.0.join("sockets"),
                Some(ADBD),
                DEPTH,
            )
            .unwrap();
        }

        fn names(&self) -> Vec<String> {
            let mut names: Vec<_> = fs::read_dir(self.0.join("sockets"))
                .unwrap()
                .map(|entry| entry.unwrap().file_name().into_string().unwrap())
                .collect();
            names.sort();
            names
        }
    }

    impl Drop for Sockets {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0); // in the system's temporary directory
        }
    }

    #[test]
    fn every_socket_but_adbds_is_there_and_reaches_its_service() {
        let dir = Sockets::new("sockets-reach");
        let _adbd = UnixListener::bind(dir.real(ADBD)).unwrap();
        let _resolver = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        dir.sync();
        assert_eq!(dir.names(), ["dnsproxyd"]);
        UnixStream::connect(dir.shared("dnsproxyd")).unwrap();
    }

    #[test]
    fn a_socket_made_anew_replaces_the_one_before_and_one_gone_goes() {
        let dir = Sockets::new("sockets-anew");
        let old = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        let _logs = UnixListener::bind(dir.real("logdw")).unwrap();
        dir.sync();
        drop(old);
        fs::remove_file(dir.real("dnsproxyd")).unwrap();
        fs::remove_file(dir.real("logdw")).unwrap();
        assert!(UnixStream::connect(dir.shared("dnsproxyd")).is_err());
        let _new = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        dir.sync();
        assert_eq!(dir.names(), ["dnsproxyd"]);
        UnixStream::connect(dir.shared("dnsproxyd")).unwrap();
    }

    #[test]
    fn an_unchanged_directory_is_not_written_to() {
        let dir = Sockets::new("sockets-same");
        let _resolver = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        dir.sync();
        let changed = || {
            let meta = fs::metadata(dir.0.join("sockets")).unwrap();
            (meta.ctime(), meta.ctime_nsec())
        };
        let before = changed();
        std::thread::sleep(std::time::Duration::from_millis(20));
        dir.sync();
        assert_eq!(changed(), before);
    }

    #[test]
    fn a_services_own_directory_is_there_with_its_sockets_and_mode() {
        let dir = Sockets::new("sockets-nested");
        fs::create_dir(dir.real("audio")).unwrap();
        fs::set_permissions(dir.real("audio"), fs::Permissions::from_mode(0o750)).unwrap();
        // Only the system's own is adbd's.
        let _inner = UnixListener::bind(dir.real("audio").join(ADBD)).unwrap();
        dir.sync();
        let shared = dir.shared("audio");
        assert_eq!(fs::metadata(&shared).unwrap().mode() & 0o7777, 0o750);
        UnixStream::connect(shared.join(ADBD)).unwrap();
        fs::remove_dir_all(dir.real("audio")).unwrap();
        dir.sync();
        assert!(dir.names().is_empty());
    }

    #[test]
    fn a_link_left_half_way_does_not_stop_the_next() {
        let dir = Sockets::new("sockets-pending");
        let _resolver = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        fs::create_dir(dir.0.join("sockets")).unwrap();
        fs::write(dir.shared(PENDING), b"").unwrap();
        dir.sync();
        assert_eq!(dir.names(), ["dnsproxyd"]);
    }

    #[test]
    fn only_the_daemon_gets_to_the_directory_but_through_a_mount() {
        let dir = Sockets::new("sockets-private");
        let private = dir.0.join("private");
        make_private(&private).unwrap();
        fs::set_permissions(&private, fs::Permissions::from_mode(0o755)).unwrap();
        make_private(&private).unwrap();
        assert_eq!(fs::metadata(&private).unwrap().mode() & 0o7777, 0o700);
        assert!(Path::new(SHARED_SOCKETS).starts_with(PRIVATE));
        fs::write(dir.0.join("file"), b"").unwrap();
        assert!(make_private(&dir.0.join("file")).is_err());
    }
}
