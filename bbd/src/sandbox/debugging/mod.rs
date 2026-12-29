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

//! Hides from an app that USB debugging is on, in the places the hook in
//! system_server does not cover (it answers for the settings and the broadcast).
//!
//! - The system properties of adbd, the USB port and the debugging port. A
//!   starting app gets copies of their files (`files`, `store`) in place of the
//!   ones it inherited from zygote (`mappings`).
//! - The name of adbd's socket in `/dev/socket` (`sockets`, `watch`).
//!
//! Only the app's own process changes. If a step fails the app starts anyway,
//! and the item is reported as not in effect ([`Unhidden`]).

mod area;
mod files;
mod mappings;
pub(super) mod sockets;
mod store;
mod watch;

use std::{
    collections::BTreeSet,
    fs::{self, File},
    io,
    os::fd::OwnedFd,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};

use anyhow::Context as _;
use rustix::{
    fs::CWD,
    mount::{MoveMountFlags, mount_bind, move_mount},
};

use super::{
    Effect, Entry, Resumed, items::Settings, names::SHARED_SOCKETS, resolver::path_spreads,
};
use crate::{
    proc::{Process, enter, pids, process_alive, process_start, uid_of_pid},
    sync::lock,
};
use mappings::Remembered;
use store::Store;
use watch::Watcher;

/// How often to read the property files if a value is being written, which
/// takes the system less than a microsecond.
const READS: u32 = 5;

const SELINUX_LABEL: &str = "security.selinux";

/// Hides debugging from starting apps. It changes the mount namespace of the
/// calling thread, which must not share its root directory with another.
pub(super) struct Hider {
    store: Option<Store>,
    remembered: Remembered,
    /// Where the store mounts its tmpfs, in a namespace of its own.
    directory: PathBuf,
    let_go: Arc<LetGo>,
}

/// Set once the held apps are let go, finished or not, because the daemon
/// stops or a start took too long. The memory of an app is not written to after
/// that: it may be running.
#[derive(Default)]
pub(super) struct LetGo(Mutex<bool>);

impl LetGo {
    /// To be called before the first of them is let go.
    pub fn all(&self) {
        *lock(&self.0) = true;
    }

    /// Run `change` on a held process, unless it has been let go.
    fn before<T>(&self, change: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
        let let_go = lock(&self.0);
        if *let_go {
            return Err(io::ErrorKind::TimedOut.into());
        }
        change()
    }
}

/// A stopped child of zygote that is about to become an app.
pub(super) struct Start<'a> {
    pub pid: u32,
    pub process: &'a Process,
    /// Its mount namespace, which no other process shares.
    pub namespace: &'a File,
    /// Its mounts, or empty if they could not be read.
    pub mountinfo: &'a str,
}

impl Hider {
    pub fn new(directory: &Path) -> Self {
        Self {
            store: None,
            remembered: Remembered::default(),
            directory: directory.to_path_buf(),
            let_go: Arc::default(),
        }
    }

    pub fn let_go(&self) -> Arc<LetGo> {
        self.let_go.clone()
    }

    /// Hide debugging from a starting app. The calling thread has to be in the
    /// daemon's mount namespace, and is left in another.
    pub fn hide(&mut self, start: &Start<'_>) -> anyhow::Result<()> {
        sockets::ensure().context("copying the directory of sockets")?;
        let own = |path: &str| path_spreads(start.mountinfo, path) == Some(false);
        anyhow::ensure!(
            own(sockets::SOCKETS) && files::contexts().all(|file| own(&files::path_of(file))),
            "its mounts are shared with others"
        );
        let store = match &mut self.store {
            Some(store) => store,
            none => none.insert(Store::new(&self.directory).context("making room for the copies")?),
        };
        let copies = copies(store, start.namespace)?;
        enter(start.namespace).context("entering its namespace")?;
        for (path, copy) in &copies {
            let flags = MoveMountFlags::MOVE_MOUNT_F_EMPTY_PATH;
            move_mount(copy, "", CWD, path, flags).context("replacing a property file")?;
        }
        self.remembered
            .forget(start, files::is_replaced, &self.let_go)
            .context("having the property files read anew")?;
        // Last, because `hidden_in` takes this mount as the sign that every
        // step was done.
        mount_bind(SHARED_SOCKETS, sockets::SOCKETS).context("replacing the directory of sockets")
    }
}

/// Mounts of the copies of the property files in the namespace `theirs`, each
/// with the path it goes to.
fn copies(store: &mut Store, theirs: &File) -> anyhow::Result<Vec<(String, OwnedFd)>> {
    for _ in 0..READS {
        enter(theirs).context("entering its namespace")?;
        let mut real = Vec::new();
        for context in files::contexts() {
            let file = files::read(&files::path_of(context)).context("reading a property file")?;
            real.extend(file.map(|file| (context, file)));
        }
        anyhow::ensure!(!real.is_empty(), "there are no property files");
        let files = real.iter().map(|(context, file)| (*context, file));
        if let Some(mounts) = store.mounts_of(files, files::turned_off_in)? {
            return Ok(mounts);
        }
        std::thread::sleep(Duration::from_millis(1));
    }
    anyhow::bail!("a property was being written each time")
}

/// Whether debugging is hidden from a process with the mounts `mountinfo`.
fn hidden_in(mountinfo: &str) -> bool {
    mountinfo.lines().any(|line| {
        let mut fields = line.split(' ').skip(3);
        fields.next() == SHARED_SOCKETS.strip_prefix("/dev")
            && fields.next() == Some(sockets::SOCKETS)
    })
}

/// Whether debugging is hidden from the process `pid`, or `None` if that cannot
/// be read, for example because it has ended.
fn is_hidden_from(pid: u32) -> Option<bool> {
    let mountinfo = fs::read_to_string(format!("/proc/{pid}/mountinfo")).ok()?;
    Some(hidden_in(&mountinfo))
}

/// The processes of an app that can still tell that debugging is on.
#[derive(Default)]
pub(super) struct Unhidden(Mutex<Processes>);

#[derive(Default)]
struct Processes {
    /// Hiding it failed at the latest start.
    failed: bool,
    /// By pid and start time.
    running: Vec<(u32, u64)>,
}

impl Processes {
    fn note(&mut self, pid: u32) {
        if let Some(start) = process_start(pid)
            && !self.running.contains(&(pid, start))
        {
            self.running.push((pid, start));
        }
    }

    /// Drop the processes that have ended, and those that were found while
    /// their start was still held.
    fn recheck(&mut self) {
        self.running
            .retain(|&(pid, start)| is_hidden_from(pid) != Some(true) && process_alive(pid, start));
    }
}

impl Unhidden {
    /// Note whether debugging was hidden from the starting process `pid`.
    pub fn started(&self, pid: u32, hidden: bool) {
        let mut processes = lock(&self.0);
        processes.failed = !hidden;
        if !hidden {
            processes.recheck();
            processes.note(pid);
        }
    }

    /// Note a process that started while nothing held it.
    fn found(&self, pid: u32) {
        lock(&self.0).note(pid);
    }

    /// Whether debugging is hidden from every running process and, as far as
    /// the latest start shows, from the next.
    pub fn none(&self) -> bool {
        let mut processes = lock(&self.0);
        processes.recheck();
        !processes.failed && processes.running.is_empty()
    }
}

/// Find the running processes that can tell that debugging is on, and note
/// each with its app, which `of` looks up by uid.
pub(super) fn note_running<'a>(of: impl Fn(u32) -> Option<&'a Unhidden>) {
    // If /proc cannot be listed, no such process is known.
    for pid in pids().unwrap_or_default() {
        let pid = pid as u32;
        let Some(unhidden) = uid_of_pid(pid).and_then(&of) else {
            continue;
        };
        if is_hidden_from(pid) == Some(false) {
            unhidden.found(pid);
        }
    }
}

/// Has the directory of sockets kept up to date while an app uses it.
pub struct Debugging {
    watcher: Option<Watcher>,
    uids: BTreeSet<u32>,
}

impl Debugging {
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
        if items.mounts().debugging {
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

impl Effect for Debugging {
    fn name(&self) -> &'static str {
        "debug_state"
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
            .filter(|app| app.items.mounts().debugging)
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
        let files = "90 21 0:140 /u:object_r:usb_control_prop:s0 /dev/__properties__/u:object_r:usb_control_prop:s0 ro - tmpfs tmpfs ro\n";
        let sockets = "91 21 0:17 /sockets/all /dev/socket rw,nosuid,relatime - tmpfs tmpfs rw\n";
        let another = "91 21 0:17 /other /dev/socket rw,nosuid,relatime - tmpfs tmpfs rw\n";
        assert!(!hidden_in(zygotes));
        assert!(!hidden_in(&format!("{zygotes}{files}")));
        assert!(!hidden_in(&format!("{zygotes}{another}")));
        assert!(hidden_in(&format!("{zygotes}{files}{sockets}")));
    }

    #[test]
    fn an_app_is_reported_until_its_last_unhidden_process_ends() {
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .unwrap();
        let app = Unhidden::default();
        assert!(app.none());
        app.found(child.id());
        assert!(!app.none());
        // A later start that has its mounts does not make up for the first.
        app.started(std::process::id(), true);
        assert!(!app.none());
        child.kill().unwrap();
        child.wait().unwrap();
        assert!(app.none());
    }

    #[test]
    fn a_failed_start_is_reported_until_one_succeeds() {
        let app = Unhidden::default();
        // Ended before it could be noted.
        app.started(u32::MAX, false);
        assert!(!app.none());
        app.started(std::process::id(), true);
        assert!(app.none());
    }
}
