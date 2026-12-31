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

//! Which files in shared folders have only what the app wrote.

//! Who may rename photos on shared storage, and when.

use std::{
    os::fd::OwnedFd,
    path::{Path, PathBuf},
    thread,
    time::{Duration, Instant},
};

use rustix::{
    fs::{FlockOperation, Mode, OFlags, flock, open},
    io::{Errno, Result},
};

/// Longer than the media provider is waited for.
const LONGEST_WAIT: Duration = Duration::from_secs(6);
const RETRY: Duration = Duration::from_millis(5);

/// Which photo has which name on shared storage. The media provider and the
/// system's file system find an open file by its name again, and would tell of
/// another file that has it by then.
///
/// Two apps can have the same folder, and each has a server of its own, so
/// they all lock the same two directories.
#[derive(Default)]
pub struct Names {
    names: PathBuf,
    /// Passed on the way to the lock of the names. Who waits there to change
    /// one holds it, so that photos opened one after another let it through.
    queue: PathBuf,
}

impl Names {
    pub fn new(names: PathBuf, queue: PathBuf) -> Self {
        Self { names, queue }
    }

    /// Every photo keeps its name until the returned lock is dropped.
    pub fn keep(&self) -> Result<OwnedFd> {
        self.lock(FlockOperation::NonBlockingLockShared)
    }

    /// No photo is being opened until the returned lock is dropped.
    pub fn change(&self) -> Result<OwnedFd> {
        self.lock(FlockOperation::NonBlockingLockExclusive)
    }

    fn lock(&self, operation: FlockOperation) -> Result<OwnedFd> {
        let deadline = Instant::now() + LONGEST_WAIT;
        let _turn = lock_directory(&self.queue, operation, deadline)?;
        lock_directory(&self.names, operation, deadline)
    }
}

fn lock_directory(path: &Path, operation: FlockOperation, deadline: Instant) -> Result<OwnedFd> {
    let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC;
    let lock = open(path, flags, Mode::empty()).map_err(|_| Errno::IO)?;
    loop {
        match flock(&lock, operation) {
            Err(Errno::WOULDBLOCK) if Instant::now() < deadline => thread::sleep(RETRY),
            Err(Errno::WOULDBLOCK) => return Err(Errno::BUSY),
            locked => return locked.map(|()| lock),
        }
    }
}

#[cfg(test)]
mod tests {
    use std::{
        fs,
        sync::atomic::{AtomicBool, Ordering},
    };

    use super::*;

    #[test]
    fn a_name_is_changed_while_photos_are_opened_one_after_another() {
        let directory = std::env::temp_dir().join(format!("bb_names_{}", std::process::id()));
        let queue = directory.join("queue");
        fs::create_dir_all(&queue).unwrap();
        let names = Names::new(directory.clone(), queue);
        let done = AtomicBool::new(false);
        thread::scope(|scope| {
            for _ in 0..4 {
                scope.spawn(|| {
                    while !done.load(Ordering::Relaxed) {
                        let _name = names.keep().unwrap();
                        thread::sleep(Duration::from_millis(20));
                    }
                });
            }
            thread::sleep(Duration::from_millis(50));
            let start = Instant::now();
            let changed = (0..5).try_for_each(|_| names.change().map(drop));
            done.store(true, Ordering::Relaxed);
            assert_eq!(changed, Ok(()));
            assert!(start.elapsed() < Duration::from_secs(2));
        });
        let _ = fs::remove_dir_all(directory);
    }
}
