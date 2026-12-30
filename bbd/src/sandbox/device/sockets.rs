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
    fs, io,
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use super::mirror::{Name, make_private, mirror};
use crate::{sandbox::names::SHARED_SOCKETS, sync::lock};

pub const SOCKETS: &str = "/dev/socket";

/// Only root can enter it. An app kept from the network has the resolver's
/// socket covered in `/dev/socket`, and must not find another link to it here.
const PRIVATE: &str = "/dev/sockets";

const ADBD: &str = "adbd";
/// Services can have a directory of their own, but none below it is copied.
const DEPTH: u32 = 1;

static SYNC: Mutex<()> = Mutex::new(());

/// Whether the directory exists and a thread keeps it up to date.
static FOLLOWED: AtomicBool = AtomicBool::new(false);

/// Create the directory or bring it up to date.
pub fn sync() -> io::Result<()> {
    let _one_at_a_time = lock(&SYNC);
    make_private(Path::new(PRIVATE))?;
    copy(Path::new(SOCKETS), Path::new(SHARED_SOCKETS))
}

fn copy(from: &Path, to: &Path) -> io::Result<()> {
    let adbd = from.join(ADBD);
    let name = |path: &Path| match path == adbd {
        true => Name::LeaveOut,
        false => Name::Link,
    };
    mirror(from, to, &name, DEPTH)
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

#[cfg(test)]
mod tests {
    use std::os::unix::{
        fs::{MetadataExt as _, PermissionsExt as _},
        net::{UnixListener, UnixStream},
    };

    use super::{super::mirror::PENDING, *};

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
            copy(&self.0.join("socket"), &self.0.join("sockets")).unwrap();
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
        let _new = UnixListener::bind(dir.real("dnsproxyd")).unwrap();
        dir.sync();
        assert_eq!(dir.names(), ["dnsproxyd"]);
        let inode = |path| fs::metadata(path).unwrap().ino();
        assert_eq!(inode(dir.shared("dnsproxyd")), inode(dir.real("dnsproxyd")));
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
