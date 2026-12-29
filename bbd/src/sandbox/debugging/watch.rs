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

//! Keeps the directory of sockets up to date while an app uses it.

use std::{
    io,
    os::fd::{AsFd as _, OwnedFd},
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicU8, Ordering},
    },
    thread::JoinHandle,
    time::Duration,
};

use anyhow::Context as _;
use rustix::{
    event::{EventfdFlags, PollFd, PollFlags, Timespec, eventfd, poll},
    fs::inotify::{self, CreateFlags, WatchFlags},
    io::Errno,
};

use super::sockets;
use crate::log::{Limited, Policy, SANDBOX_INTERVAL};

/// How long to wait after an error.
const RETRY: Duration = Duration::from_secs(30);

const IDLE: u8 = 0;
const WATCH: u8 = 1;
const STOP: u8 = 2;

struct Shared {
    wanted: AtomicU8,
    wake: OwnedFd,
}

impl Shared {
    fn want(&self, wanted: u8) {
        if self.wanted.swap(wanted, Ordering::AcqRel) != wanted {
            // Fails only if the counter is full, which wakes the thread as well.
            let _ = rustix::io::write(&self.wake, &1u64.to_ne_bytes());
        }
    }
}

pub struct Watcher {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<()>>,
}

impl Watcher {
    pub fn start() -> anyhow::Result<Self> {
        let shared = Arc::new(Shared {
            wanted: AtomicU8::new(IDLE),
            wake: eventfd(0, EventfdFlags::CLOEXEC | EventfdFlags::NONBLOCK)
                .context("making the wake descriptor")?,
        });
        let theirs = shared.clone();
        let thread = std::thread::Builder::new()
            .name("sockets".into())
            .spawn(move || run(&theirs))
            .context("starting the thread")?;
        Ok(Self {
            shared,
            thread: Some(thread),
        })
    }

    /// `wanted` while an app uses the directory.
    pub fn want(&self, wanted: bool) {
        self.shared.want(if wanted { WATCH } else { IDLE });
    }
}

impl Drop for Watcher {
    fn drop(&mut self) {
        self.shared.want(STOP);
        if let Some(thread) = self.thread.take()
            && thread.join().is_err()
        {
            eprintln!("bbd: sandbox: the thread watching the sockets panicked");
        }
    }
}

fn run(shared: &Shared) {
    let mut events = None;
    let mut failures = Limited::new(SANDBOX_INTERVAL, Policy::Shared);
    loop {
        let again = match shared.wanted.load(Ordering::Acquire) {
            STOP => {
                sockets::set_followed(false);
                return;
            }
            WATCH => update(&mut events)
                .inspect(|()| sockets::set_followed(true))
                .inspect_err(|e| {
                    sockets::set_followed(false);
                    failures.log(format_args!(
                        "bbd: sandbox: the directory of sockets is not up to date: {e}"
                    ));
                })
                .is_err()
                .then_some(RETRY),
            _ => {
                sockets::set_followed(false);
                events = None;
                None
            }
        };
        if let Err(e) = wait(shared, events.as_ref(), again) {
            failures.log(format_args!(
                "bbd: sandbox: waiting for changes of the sockets: {e}"
            ));
            sockets::set_followed(false);
            std::thread::sleep(RETRY);
        }
    }
}

fn update(events: &mut Option<OwnedFd>) -> io::Result<()> {
    if events.is_none() {
        *events = Some(inotify::init(CreateFlags::NONBLOCK | CreateFlags::CLOEXEC)?);
    }
    let watch = events.as_ref().ok_or(io::ErrorKind::NotFound)?;
    let mut buffer = [0; 4096];
    // Which socket changed does not matter: all of them are looked at below.
    loop {
        match rustix::io::read(watch, &mut buffer[..]) {
            Ok(0) | Err(Errno::AGAIN) => break,
            Ok(_) | Err(Errno::INTR) => {}
            Err(e) => return Err(e.into()),
        }
    }
    // Each directory is watched before it is read, so that no change is missed.
    // Watching one again changes nothing.
    follow(watch, Path::new(sockets::SOCKETS))?;
    for directory in sockets::directories()? {
        match follow(watch, &directory) {
            // It is gone since it was listed.
            Err(Errno::NOENT) => {}
            followed => followed?,
        }
    }
    sockets::sync()
}

fn follow(watch: &OwnedFd, directory: &Path) -> rustix::io::Result<()> {
    let changes = WatchFlags::CREATE | WatchFlags::DELETE | WatchFlags::MOVE | WatchFlags::ATTRIB;
    inotify::add_watch(watch, directory, changes | WatchFlags::ONLYDIR).map(drop)
}

/// Sleep until something changes, but no longer than `again`.
fn wait(shared: &Shared, events: Option<&OwnedFd>, again: Option<Duration>) -> io::Result<()> {
    let mut waited = vec![PollFd::from_borrowed_fd(shared.wake.as_fd(), PollFlags::IN)];
    waited.extend(events.map(|events| PollFd::from_borrowed_fd(events.as_fd(), PollFlags::IN)));
    let again = again
        .map(Timespec::try_from)
        .transpose()
        .map_err(|_| io::ErrorKind::InvalidInput)?;
    match poll(&mut waited, again.as_ref()) {
        Ok(_) | Err(Errno::INTR) => {}
        Err(e) => return Err(e.into()),
    }
    let mut count = [0; 8];
    // Fails if something else ended the wait.
    let _ = rustix::io::read(&shared.wake, &mut count[..]);
    Ok(())
}
