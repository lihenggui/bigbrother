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

//! Hides states of the device from an app: that USB debugging is on, that the
//! phone is rooted and that its bootloader is unlocked ([`Hidden`]). Another
//! chip is named in the system properties the same way.
//!
//! The settings and the broadcast of the USB port's state are changed by the
//! hook in system_server. This module does the rest before the app's code runs:
//!
//! - A starting app gets a directory of system properties (`properties`) in
//!   place of the one whose files it inherited from zygote (`mappings`).
//! - The name of adbd's socket is left out of `/dev/socket` (`sockets`,
//!   `watch`).
//! - The mounts of root managers are detached (`root`).
//!
//! The packet filter keeps the app from the ports of adbd (`ports`).
//!
//! Only the app's own process changes. If a step fails the app starts anyway,
//! and the item is reported as not in effect ([`Unhidden`]).

mod area;
mod mappings;
mod mirror;
pub mod ports;
mod properties;
mod root;
pub(super) mod sockets;
mod watch;

use std::{
    collections::BTreeSet,
    fs::{self, File},
    io,
    path::Path,
    sync::{
        Arc, Mutex, TryLockError,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::Context as _;
use rustix::{io::Errno, mount::mount_bind};

use super::{
    Effect, Entry, Resumed,
    items::{Hidden, Settings},
    names::SHARED_SOCKETS,
    resolver::path_spreads,
};
use crate::{
    chip::Chip,
    proc::{Process, enter, pids, process_alive, process_start, uid_of_pid},
    sync::lock,
};
use mappings::Remembered;
use properties::{Copies, PROPERTIES, Told, hidden_by};
use root::Finder;
use watch::Watcher;

const SELINUX_LABEL: &str = "security.selinux";

/// Hides states of the device from starting apps. It changes the mount
/// namespace of the calling thread, which must not share its root directory
/// with another.
#[derive(Default)]
pub(super) struct Hider {
    copies: Copies,
    remembered: Remembered,
    finder: Finder,
    let_go: Arc<LetGo>,
}

/// How long hiding may take. What an app must not start without is mounted
/// after it, within the time the gate gives a start.
const TIME: Duration = Duration::from_secs(1);

/// Set once the held apps are let go, finished or not, because the daemon
/// stops or a start took too long. An app is not changed after that: it may be
/// running.
#[derive(Default)]
pub(super) struct LetGo {
    all: AtomicBool,
    cancelled_through: AtomicU64,
    in_flight: Mutex<()>,
}

/// How long optional-start cancellation waits for an in-flight `/proc/<pid>/mem`
/// mutation to finish before reporting that the worker is wedged.
const CANCEL_SYNC_WAIT: Duration = Duration::from_millis(50);

impl LetGo {
    /// To be called before the first of them is let go.
    pub fn all(&self) {
        self.all.store(true, Ordering::Release);
        let _guard = lock(&self.in_flight);
    }

    /// Cancel start `id` (and any earlier one). When `sync` is true (before
    /// resuming an optional-only process), wait briefly for any in-flight
    /// memory mutation to finish; returns `false` if the worker stays wedged
    /// inside a mutation so the caller will not resume a live process mid-write.
    pub fn cancel(&self, id: u64, sync: bool) -> bool {
        self.cancelled_through.fetch_max(id, Ordering::Release);
        if !sync {
            return true;
        }
        let deadline = Instant::now() + CANCEL_SYNC_WAIT;
        loop {
            match self.in_flight.try_lock() {
                Ok(_guard) => return true,
                Err(TryLockError::Poisoned(_)) => return true,
                Err(TryLockError::WouldBlock) => {
                    if Instant::now() >= deadline {
                        return false;
                    }
                    std::thread::sleep(Duration::from_millis(1));
                }
            }
        }
    }

    fn is_cancelled(&self, id: u64) -> bool {
        self.all.load(Ordering::Acquire)
            || (id != 0 && id <= self.cancelled_through.load(Ordering::Acquire))
    }

    /// Run `change` on a held process, unless it has been let go.
    pub(super) fn before<T>(
        &self,
        id: u64,
        change: impl FnOnce() -> io::Result<T>,
    ) -> io::Result<T> {
        let _guard = lock(&self.in_flight);
        if self.is_cancelled(id) {
            return Err(io::ErrorKind::TimedOut.into());
        }
        change()
    }
}

/// The time left to hide the states from one app, while it is held.
struct Left {
    id: u64,
    let_go: Arc<LetGo>,
    until: Instant,
}

impl Left {
    /// Fails when the time is up or the app was let go.
    fn check(&self) -> io::Result<()> {
        if self.let_go.is_cancelled(self.id) || Instant::now() >= self.until {
            return Err(io::ErrorKind::TimedOut.into());
        }
        Ok(())
    }
}

/// A stopped child of zygote that is about to become an app.
pub(super) struct Start<'a> {
    pub id: u64,
    pub pid: u32,
    pub process: &'a Process,
    /// Its mount namespace, which no other process shares.
    pub namespace: &'a File,
    /// Its mounts, or empty if they could not be read.
    pub mountinfo: &'a str,
}

impl Hider {
    pub fn let_go(&self) -> Arc<LetGo> {
        self.let_go.clone()
    }

    /// Hide `wanted` from a starting app. [`Hidden::CHIP`] names `chip` in
    /// place of the device's. Returns what is hidden from the app, and
    /// why the rest is not. The calling thread has to be in `home`, the
    /// daemon's mount namespace, and is left in another.
    pub fn hide(
        &mut self,
        start: &Start<'_>,
        home: &File,
        wanted: Hidden,
        chip: Option<&'static Chip>,
    ) -> (Hidden, anyhow::Result<()>) {
        let left = Left {
            id: start.id,
            let_go: self.let_go.clone(),
            until: Instant::now() + TIME,
        };
        let sockets = match wanted.has(Hidden::DEBUGGING) {
            true => sockets::ensure().context("copying the directory of sockets"),
            false => Ok(()),
        };
        if let Err(e) = enter(start.namespace) {
            let e = anyhow::Error::from(e).context("entering its namespace");
            return (Hidden::NOTHING, Err(e));
        }
        let mut hidden = wanted;
        let mut result = Ok(());
        if wanted.has(Hidden::ROOT)
            && let Err(e) = self.finder.detach(start.mountinfo, || left.check())
        {
            hidden = hidden.without(Hidden::ROOT);
            result = Err(e).context("detaching the mounts of root managers");
        }
        if wanted.has(Hidden::DEBUGGING)
            && let Err(e) = sockets.and_then(|()| {
                replace(start, sockets::SOCKETS, SHARED_SOCKETS.as_ref(), &left)
                    .context("replacing the directory of sockets")
            })
        {
            hidden = hidden.without(Hidden::DEBUGGING);
            result = Err(e);
        }
        // Last, because `hidden_from` takes this mount as the sign that every
        // step was done.
        if hidden.any()
            && let Err(e) = self.replace_properties(start, home, Told::new(hidden, chip), &left)
        {
            return (Hidden::NOTHING, Err(e));
        }
        (hidden, result)
    }

    fn replace_properties(
        &mut self,
        start: &Start<'_>,
        home: &File,
        told: Told,
        left: &Left,
    ) -> anyhow::Result<()> {
        left.check()?;
        // In the app's namespace, the system can have others mounted over the
        // files to copy.
        let overridden = is_mounted(start.mountinfo, PROPERTIES);
        enter(home).context("returning to make the copies")?;
        let directory = self.copies.directory(told, overridden);
        enter(start.namespace).context("entering its namespace")?;
        let directory = directory?;
        left.check()?;
        self.remembered
            .forget(start, properties::is_copied, &self.let_go)
            .context("having the property files read anew")?;
        replace(start, PROPERTIES, &directory, left)
            .context("replacing the directory of properties")
    }
}

fn hides_debugging(items: &Settings) -> bool {
    items.mounts().hidden.has(Hidden::DEBUGGING)
}

/// Mount `directory` over `path` for a starting app.
fn replace(start: &Start<'_>, path: &str, directory: &Path, left: &Left) -> anyhow::Result<()> {
    anyhow::ensure!(
        path_spreads(start.mountinfo, path) == Some(false),
        "its mounts are shared with others"
    );
    left.check()?;
    Ok(mount_bind(directory, path)?)
}

/// The root and the place of each mount in `mountinfo`.
fn mounted(mountinfo: &str) -> impl Iterator<Item = (&str, &str)> {
    mountinfo.lines().filter_map(|line| {
        let mut fields = line.split(' ').skip(3);
        Some((fields.next()?, fields.next()?))
    })
}

fn is_mounted(mountinfo: &str, place: &str) -> bool {
    mounted(mountinfo).any(|(_, point)| point == place)
}

/// What is hidden from a process with the mounts `mountinfo`.
pub(super) fn hidden_in(mountinfo: &str) -> Hidden {
    mounted(mountinfo)
        .filter(|(_, point)| *point == PROPERTIES)
        .last()
        .and_then(|(root, _)| hidden_by(root))
        .unwrap_or_default()
}

/// What is known to be hidden from the process `pid`, or `None` if it has ended.
fn hidden_from(pid: u32) -> Option<Hidden> {
    match fs::read_to_string(format!("/proc/{pid}/mountinfo")) {
        Ok(mountinfo) => Some(hidden_in(&mountinfo)),
        Err(e) => match Errno::from_io_error(&e) {
            // The last is what a process gives that waits to be reaped.
            Some(Errno::NOENT | Errno::SRCH | Errno::INVAL) => None,
            _ => Some(Hidden::NOTHING),
        },
    }
}

/// The processes of an app that can still tell a state that is to be hidden.
#[derive(Default)]
pub(super) struct Unhidden(Mutex<Processes>);

#[derive(Default)]
struct Processes {
    /// What the latest start could not hide.
    failed: Hidden,
    running: Vec<Telling>,
}

/// A process that can tell the states `shown`.
struct Telling {
    pid: u32,
    start: u64,
    shown: Hidden,
}

impl Processes {
    fn note(&mut self, pid: u32, shown: Hidden) {
        if let Some(start) = process_start(pid)
            && !self
                .running
                .iter()
                .any(|known| (known.pid, known.start) == (pid, start))
        {
            self.running.push(Telling { pid, start, shown });
        }
    }

    /// Drop the processes that have ended, and those that were found while
    /// their start was still held.
    fn recheck(&mut self) {
        self.running.retain_mut(|process| {
            if let Some(hidden) = hidden_from(process.pid) {
                process.shown = process.shown.without(hidden);
            }
            process.shown.any() && process_alive(process.pid, process.start)
        });
    }
}

impl Unhidden {
    /// Note that the process `pid` starts with `shown` not hidden from it as
    /// they should be.
    pub fn started(&self, pid: u32, shown: Hidden) {
        let mut processes = lock(&self.0);
        processes.failed = shown;
        if shown.any() {
            processes.recheck();
            processes.note(pid, shown);
        }
    }

    /// Note a process that started while nothing held it, and what it can tell.
    fn found(&self, pid: u32, shown: Hidden) {
        lock(&self.0).note(pid, shown);
    }

    /// What some running process can tell or, as far as the latest start shows,
    /// the next will.
    pub fn shown(&self) -> Hidden {
        let mut processes = lock(&self.0);
        processes.recheck();
        processes
            .running
            .iter()
            .fold(processes.failed, |shown, process| shown | process.shown)
    }
}

/// Find the running processes that can tell what is to be hidden from them, and
/// note each with its app. `of` looks up by uid what that is.
pub(super) fn note_running<'a>(of: impl Fn(u32) -> Option<(Hidden, &'a Unhidden)>) {
    // If /proc cannot be listed, no such process is known.
    for pid in pids().unwrap_or_default() {
        let pid = pid as u32;
        let Some((wanted, unhidden)) = uid_of_pid(pid).and_then(&of) else {
            continue;
        };
        if let Some(hidden) = hidden_from(pid)
            && wanted.without(hidden).any()
        {
            unhidden.found(pid, wanted.without(hidden));
        }
    }
}

/// Has the directory of sockets kept up to date while an app uses it.
pub struct DeviceState {
    watcher: Option<Watcher>,
    uids: BTreeSet<u32>,
}

impl DeviceState {
    pub fn new() -> Self {
        Self {
            // Without it, each start updates the directory.
            watcher: Watcher::start()
                .inspect_err(|e| eprintln!("bbd: warning: cannot watch the sockets: {e:#}"))
                .ok(),
            uids: BTreeSet::new(),
        }
    }

    fn set(&mut self, uid: u32, items: &Settings) {
        if hides_debugging(items) {
            self.uids.insert(uid);
        } else {
            self.uids.remove(&uid);
        }
        self.tell();
    }

    fn tell(&self) {
        if let Some(watcher) = &self.watcher {
            watcher.want(!self.uids.is_empty());
        }
    }
}

impl Effect for DeviceState {
    fn name(&self) -> &'static str {
        "device_state"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.set(entry.uid, items);
        Ok(())
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.forget(entry.uid);
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        _: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        self.set(entry.uid, after);
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        self.uids = apps
            .iter()
            .filter(|app| hides_debugging(&app.items))
            .map(|app| app.entry.uid)
            .collect();
        self.tell();
    }

    fn forget(&mut self, uid: u32) {
        self.uids.remove(&uid);
        self.tell();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_process_is_told_by_the_mount_made_last() {
        let zygotes = "21 20 0:17 / /dev rw,nosuid,relatime master:2 - tmpfs tmpfs rw\n";
        let sockets = "91 21 0:17 /sockets/all /dev/socket rw,nosuid,relatime - tmpfs tmpfs rw\n";
        let systems = "92 21 0:17 /__properties__/appcompat_override /dev/__properties__ rw - tmpfs tmpfs rw\n";
        let ours = "93 92 0:17 /properties/5 /dev/__properties__ rw - tmpfs tmpfs rw\n";
        assert_eq!(
            hidden_in(&format!("{zygotes}{sockets}{systems}")),
            Hidden::NOTHING
        );
        assert_eq!(
            hidden_in(&format!("{zygotes}{sockets}{systems}{ours}")),
            Hidden::DEBUGGING | Hidden::BOOTLOADER
        );
        assert!(is_mounted(systems, PROPERTIES) && !is_mounted(sockets, PROPERTIES));
        let another = "94 93 0:9 / /dev/__properties__ rw - tmpfs tmpfs rw\n";
        assert_eq!(hidden_in(&format!("{ours}{another}")), Hidden::NOTHING);
    }

    #[test]
    fn an_app_is_reported_until_its_last_unhidden_process_ends() {
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .unwrap();
        let app = Unhidden::default();
        assert_eq!(app.shown(), Hidden::NOTHING);
        app.found(child.id(), Hidden::ROOT);
        assert_eq!(app.shown(), Hidden::ROOT);
        // A later start that has its mounts does not make up for the first.
        app.started(std::process::id(), Hidden::NOTHING);
        assert_eq!(app.shown(), Hidden::ROOT);
        child.kill().unwrap();
        child.wait().unwrap();
        assert_eq!(app.shown(), Hidden::NOTHING);
    }

    #[test]
    fn nothing_more_is_hidden_once_the_app_is_let_go_or_the_time_is_over() {
        let let_go = Arc::new(LetGo::default());
        let left = |id, time| Left {
            id,
            let_go: let_go.clone(),
            until: Instant::now() + time,
        };
        assert!(left(1, TIME).check().is_ok());
        assert!(left(1, Duration::ZERO).check().is_err());
        assert!(let_go.cancel(1, true));
        assert!(left(1, TIME).check().is_err());
        assert!(let_go.before(1, || Ok(())).is_err());
        // Later starts remain authorized after an earlier start is cancelled.
        assert!(left(2, TIME).check().is_ok());
        assert!(let_go.before(2, || Ok(())).is_ok());
        let_go.all();
        assert!(left(2, TIME).check().is_err());
        assert!(let_go.before(2, || Ok(())).is_err());
    }

    #[test]
    fn a_failed_start_is_reported_until_one_succeeds() {
        let app = Unhidden::default();
        // Ended before it could be noted.
        app.started(u32::MAX, Hidden::DEBUGGING);
        assert_eq!(app.shown(), Hidden::DEBUGGING);
        app.started(std::process::id(), Hidden::NOTHING);
        assert_eq!(app.shown(), Hidden::NOTHING);
    }
}
