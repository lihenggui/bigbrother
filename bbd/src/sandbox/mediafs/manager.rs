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

//! Lifecycle manager for per-app `bbd mediafs` FUSE servers inside `bbd run`.
//!
//! Each `storage=photos` app runs a detached `bbd mediafs` process reparented
//! to PID 1 in its own `MS_SLAVE` mount namespace. No mounts are created in
//! PID 1's namespace, so nothing under `<db_dir>/mediafs` ever propagates into
//! `zygote`, `/mnt/pass_through`, or app `/proc/<pid>/mountinfo`. Active
//! servers survive `bbd run` restarts without zombies or `ENOTCONN` and are
//! adopted on `resume()`.

use std::{
    collections::{BTreeSet, HashMap, HashSet},
    fs::{self, File},
    io,
    os::{
        fd::{AsFd as _, OwnedFd},
        unix::fs::PermissionsExt as _,
    },
    path::{Path, PathBuf},
    sync::{
        Arc, RwLock,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::Context as _;
use rustix::{
    fs::CWD,
    io::Errno,
    mount::{OpenTreeFlags, open_tree},
    thread::{LinkNameSpaceType, move_into_link_name_space},
};

use super::process::{
    READY_TIMEOUT, detach_mount_best_effort, detach_mount_checked, find_servers_under, meta_path,
    mounted_dev_in_pid, mounts_at_or_under, read_meta, server_pid_alive, spawn_mediafs,
    stop_all_servers_under, stop_server_pid, write_meta,
};
use crate::{
    backoff::Backoff,
    proc::process_start,
    sandbox::{Effect, Entry, Resumed, Status, dirs, items::Settings, mounts},
    sync::{read, write},
};

const HEALTH_CHECK_INTERVAL: Duration = Duration::from_secs(30);
/// Cap synchronous recovery work per maintenance pass so slow server starts
/// never starve commands or the 30-second selected-contacts lease.
const RECOVERY_PASS_BUDGET: Duration = Duration::from_secs(4);
const YIELD_INTERVAL: Duration = Duration::from_millis(50);
const RECOVERY_BACKOFF: Backoff = Backoff {
    first: Duration::from_secs(5),
    max: Duration::from_secs(300),
    healthy: Some(Duration::from_secs(600)),
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum MountOutcome {
    Adopted,
    Spawned,
    Failed,
}

/// Live set of kernel `dev_t` values (`(major << 20) | minor`) belonging to
/// active `bbd mediafs` FUSE mounts, shared with the event tracer so newly
/// mounted or reused devices are classified immediately without waiting for
/// mountinfo refresh.
#[derive(Clone, Default)]
pub struct MediaFsDevs {
    devs: Arc<RwLock<HashSet<u32>>>,
    stale_mounts: Arc<AtomicBool>,
}

impl MediaFsDevs {
    pub fn contains(&self, dev: u32) -> bool {
        read(&self.devs).contains(&dev)
    }

    pub fn insert(&self, dev: u32) {
        write(&self.devs).insert(dev);
    }

    pub fn remove(&self, dev: u32) {
        if write(&self.devs).remove(&dev) {
            self.stale_mounts.store(true, Ordering::Release);
        }
    }

    pub fn take_stale(&self) -> bool {
        self.stale_mounts.swap(false, Ordering::AcqRel)
    }

    fn replace_all(&self, devs: HashSet<u32>) {
        let mut guard = write(&self.devs);
        if guard.iter().any(|dev| !devs.contains(dev)) {
            self.stale_mounts.store(true, Ordering::Release);
        }
        *guard = devs;
    }
}

pub fn kernel_dev(major: u32, minor: u32) -> u32 {
    (major << 20) | minor
}

/// Directory holding all pre-mounted `bbd mediafs` mount points.
pub fn mediafs_root(db: &Path) -> PathBuf {
    db.with_file_name("mediafs")
}

/// Root-only Unix domain socket where the framework helper serves `LIST`/`OPEN`.
pub fn broker_socket_path(db: &Path) -> PathBuf {
    db.with_file_name("media_broker.sock")
}

pub fn generation_of(entry: &Entry) -> String {
    format!("{}-{}", entry.uid, entry.install_id)
}

/// Return the `(major, minor)` device numbers of an active `mediafs` FUSE mount
/// for `generation` by reading its server's `/proc/<pid>/mountinfo` (never
/// sending a blocking request into FUSE during admission or sweep).
pub fn mounted_dev(root: &Path, _uid: u32, generation: &str) -> Option<(u32, u32)> {
    let meta = read_meta(root, generation)?;
    if !server_pid_alive(meta.pid, meta.start_ticks) {
        return None;
    }
    mounted_dev_in_pid(meta.pid, &root.join(generation))
}

/// Clone an active `mediafs` FUSE mount from its server's private mount
/// namespace via `setns` + `open_tree(OPEN_TREE_CLONE)` and return to `home`
/// so `mount-gate` can `move_mount` it into the app's namespace.
///
/// Sets `*lost = true` if returning to `home` fails. Never spawns threads (a
/// spawned thread would share `CLONE_FS` with `mount-gate` and break `setns`).
pub fn clone_mounted_tree(
    root: &Path,
    _uid: u32,
    generation: &str,
    home: &File,
    lost: &mut bool,
) -> io::Result<Option<OwnedFd>> {
    let Some(meta) = read_meta(root, generation) else {
        return Ok(None);
    };
    let target = root.join(generation);
    if !server_pid_alive(meta.pid, meta.start_ticks)
        || mounted_dev_in_pid(meta.pid, &target).is_none()
    {
        return Ok(None);
    }
    let Ok(ns_file) = File::open(format!("/proc/{}/ns/mnt", meta.pid)) else {
        return Ok(None);
    };
    let enter = |namespace: &File| {
        move_into_link_name_space(namespace.as_fd(), Some(LinkNameSpaceType::Mount))
    };
    if enter(&ns_file).is_err() {
        return Ok(None);
    }
    let flags = OpenTreeFlags::OPEN_TREE_CLONE
        | OpenTreeFlags::AT_SYMLINK_NOFOLLOW
        | OpenTreeFlags::OPEN_TREE_CLOEXEC;
    let tree = open_tree(CWD, &target, flags);
    if let Err(e) = enter(home) {
        *lost = true;
        return Err(e.into());
    }
    match tree {
        Ok(tree) => Ok(Some(tree)),
        Err(Errno::NOENT | Errno::NOTCONN | Errno::IO) => Ok(None),
        Err(e) => Err(e.into()),
    }
}

/// Stop every `bbd mediafs` server serving under `root`, detach any legacy
/// mounts at or beneath `root`, and remove `root`.
///
/// Used by `module/uninstall.sh` before removing `/data/adb/big_brother` so
/// no mediafs server or writable FUSE mount can survive uninstall.
pub fn teardown_all(root: &Path) -> anyhow::Result<()> {
    stop_all_servers_under(root)?;
    let mountinfo = fs::read_to_string("/proc/self/mountinfo")
        .context("reading mountinfo for mediafs teardown")?;
    let mut targets = mounts_at_or_under(&mountinfo, root);
    targets.sort_by_key(|p| std::cmp::Reverse(p.len()));
    for target in &targets {
        detach_mount_checked(Path::new(target))?;
    }
    let after = fs::read_to_string("/proc/self/mountinfo")
        .context("verifying mountinfo after mediafs teardown")?;
    let remaining = mounts_at_or_under(&after, root);
    anyhow::ensure!(
        remaining.is_empty(),
        "mediafs mounts still remain after teardown (count={})",
        remaining.len()
    );
    if let Ok(entries) = fs::read_dir(root) {
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_file() {
                fs::remove_file(&path).context("removing mediafs metadata file")?;
            } else {
                fs::remove_dir(&path).context("removing mediafs mount point directory")?;
            }
        }
    }
    match fs::remove_dir(root) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e).context("removing mediafs root directory"),
    }
}

struct ActiveServer {
    generation: String,
    pid: u32,
    start_ticks: u64,
    kdev: u32,
    started_at: Instant,
}

pub struct MediaFs {
    root: PathBuf,
    broker: PathBuf,
    devs: MediaFsDevs,
    wanted: HashMap<u32, Entry>,
    active: HashMap<u32, ActiveServer>,
    failures: HashMap<u32, u32>,
    retry_at: HashMap<u32, Instant>,
    /// UIDs whose server was replaced outside the health timer and still need
    /// stale FUSE mounts swept.
    pending_sweep: BTreeSet<u32>,
    last_checked: u32,
    next_check: Option<Instant>,
}

impl MediaFs {
    pub fn new(db: &Path, devs: MediaFsDevs) -> Self {
        Self {
            root: mediafs_root(db),
            broker: broker_socket_path(db),
            devs,
            wanted: HashMap::new(),
            active: HashMap::new(),
            failures: HashMap::new(),
            retry_at: HashMap::new(),
            pending_sweep: BTreeSet::new(),
            last_checked: 0,
            next_check: None,
        }
    }

    fn ensure_root_dir(&self) -> anyhow::Result<()> {
        fs::create_dir_all(&self.root)
            .and_then(|()| fs::set_permissions(&self.root, fs::Permissions::from_mode(0o700)))
            .context("creating mediafs root directory")
    }

    fn record_active(&mut self, uid: u32, server: ActiveServer) {
        if let Some(prev) = self.active.insert(uid, server)
            && self
                .active
                .get(&uid)
                .is_none_or(|cur| cur.kdev != prev.kdev)
        {
            self.devs.remove(prev.kdev);
        }
        if let Some(cur) = self.active.get(&uid) {
            self.devs.insert(cur.kdev);
        }
    }

    fn try_mount(&mut self, entry: &Entry, context: &str, now: Instant) -> MountOutcome {
        match self.ensure_mounted(entry, now) {
            Ok(outcome) => {
                self.retry_at.remove(&entry.uid);
                outcome
            }
            Err(e) => {
                // Leave unmounted; gate falls back to the isolated bind mount.
                eprintln!("bbd: sandbox: {context} for uid {}: {e:#}", entry.uid);
                let failures = self
                    .failures
                    .get(&entry.uid)
                    .copied()
                    .unwrap_or(0)
                    .saturating_add(1);
                self.failures.insert(entry.uid, failures);
                self.retry_at
                    .insert(entry.uid, now + RECOVERY_BACKOFF.delay(failures));
                MountOutcome::Failed
            }
        }
    }

    fn schedule_next_check(&mut self, now: Instant, yield_soon: bool) {
        if !self.pending_sweep.is_empty() || yield_soon {
            self.next_check = Some(now + YIELD_INTERVAL);
            return;
        }
        if self.wanted.is_empty() {
            self.next_check = None;
            return;
        }
        let earliest_retry = self.retry_at.values().copied().min();
        let periodic = now + HEALTH_CHECK_INTERVAL;
        self.next_check = Some(earliest_retry.map_or(periodic, |due| due.min(periodic)));
    }

    fn active_is_healthy(&mut self, uid: u32, now: Instant) -> bool {
        let Some(server) = self.active.get(&uid) else {
            return false;
        };
        let target = self.root.join(&server.generation);
        let alive = server_pid_alive(server.pid, server.start_ticks)
            && mounted_dev_in_pid(server.pid, &target).is_some();
        if alive {
            // Drop any stale retry scheduled while the server remained alive.
            self.retry_at.remove(&uid);
            if RECOVERY_BACKOFF
                .healthy
                .is_some_and(|healthy| now.saturating_duration_since(server.started_at) >= healthy)
            {
                self.failures.remove(&uid);
            }
        }
        alive
    }

    fn ensure_mounted(&mut self, entry: &Entry, now: Instant) -> anyhow::Result<MountOutcome> {
        self.ensure_root_dir()?;
        let generation = generation_of(entry);
        let target = self.root.join(&generation);
        // Adopt an existing FUSE server only if its PID, start time, owning
        // package, and mountinfo device inside its own namespace still match.
        if let Some(meta) = read_meta(&self.root, &generation) {
            if meta.package == entry.package
                && server_pid_alive(meta.pid, meta.start_ticks)
                && let Some((maj, min)) = mounted_dev_in_pid(meta.pid, &target)
            {
                let start_ticks = if meta.start_ticks != 0 {
                    meta.start_ticks
                } else {
                    let ticks = process_start(meta.pid).unwrap_or(0);
                    if ticks != 0 {
                        let _ =
                            write_meta(&self.root, &generation, meta.pid, ticks, &entry.package);
                    }
                    ticks
                };
                let started_at = self
                    .active
                    .get(&entry.uid)
                    .filter(|s| s.pid == meta.pid && s.start_ticks == start_ticks)
                    .map_or(now, |s| s.started_at);
                self.record_active(
                    entry.uid,
                    ActiveServer {
                        generation,
                        pid: meta.pid,
                        start_ticks,
                        kdev: kernel_dev(maj, min),
                        started_at,
                    },
                );
                return Ok(MountOutcome::Adopted);
            }
            stop_server_pid(meta.pid, meta.start_ticks);
        }
        // Make sure the underlying sandbox directory exists before starting mediafs.
        dirs::prepare(
            Path::new(&mounts::media_of(entry.uid)),
            entry.uid,
            dirs::MEDIA_RW,
            &generation,
        )
        .context("preparing sandbox directory for mediafs")?;

        // Detach any legacy host-namespace mount left by an older build.
        detach_mount_best_effort(&target);
        fs::create_dir_all(&target).context("creating app mediafs mount point")?;
        let pid = spawn_mediafs(
            &target,
            &generation,
            entry.uid,
            &entry.package,
            &self.broker,
        )?;
        let Some(start_ticks) = process_start(pid) else {
            stop_server_pid(pid, 0);
            anyhow::bail!("mediafs server exited before recording start time");
        };
        let Some((maj, min)) = mounted_dev_in_pid(pid, &target) else {
            stop_server_pid(pid, start_ticks);
            anyhow::bail!("mediafs FUSE mount missing after startup");
        };
        if let Err(e) = write_meta(&self.root, &generation, pid, start_ticks, &entry.package) {
            // Stop the detached server if metadata cannot be persisted so retries
            // never accumulate duplicate servers for the same generation.
            stop_server_pid(pid, start_ticks);
            return Err(e);
        }
        self.record_active(
            entry.uid,
            ActiveServer {
                generation,
                pid,
                start_ticks,
                kdev: kernel_dev(maj, min),
                started_at: now,
            },
        );
        Ok(MountOutcome::Spawned)
    }

    fn stop_uid(&mut self, uid: u32, fallback_gen: Option<&str>) {
        self.wanted.remove(&uid);
        self.failures.remove(&uid);
        self.retry_at.remove(&uid);
        self.pending_sweep.remove(&uid);
        let prev = self.active.remove(&uid);
        let generation = prev
            .as_ref()
            .map(|s| s.generation.clone())
            .or_else(|| fallback_gen.map(str::to_owned));
        if let Some(prev) = &prev {
            self.devs.remove(prev.kdev);
        }
        let Some(generation) = generation else {
            return;
        };
        let target = self.root.join(&generation);
        if let Some(meta) = read_meta(&self.root, &generation) {
            if let Some((maj, min)) = mounted_dev_in_pid(meta.pid, &target) {
                self.devs.remove(kernel_dev(maj, min));
            }
            stop_server_pid(meta.pid, meta.start_ticks);
        } else if let Some(prev) = prev {
            stop_server_pid(prev.pid, prev.start_ticks);
        }
        detach_mount_best_effort(&target);
        let _ = fs::remove_file(meta_path(&self.root, &generation));
        let _ = fs::remove_dir(&target);
    }

    fn reap_stale_mounts(&self, wanted: &HashSet<String>) {
        for (pid, start_ticks, mp) in find_servers_under(&self.root) {
            let keep = mp
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(|generation| wanted.contains(generation));
            if !keep {
                stop_server_pid(pid, start_ticks);
            }
        }
        let Ok(entries) = fs::read_dir(&self.root) else {
            return;
        };
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            let key = name.strip_suffix(".meta").unwrap_or(&name);
            if wanted.contains(key) {
                continue;
            }
            let path = entry.path();
            if name.ends_with(".meta") {
                if let Some(meta) = read_meta(&self.root, key) {
                    stop_server_pid(meta.pid, meta.start_ticks);
                }
                let _ = fs::remove_file(&path);
            } else {
                detach_mount_best_effort(&path);
                let _ = fs::remove_dir(&path);
            }
        }
    }
}

impl Effect for MediaFs {
    fn name(&self) -> &'static str {
        "mediafs"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        if items.mounts().storage.is_photos() {
            let now = Instant::now();
            self.wanted.insert(entry.uid, entry.clone());
            self.failures.remove(&entry.uid);
            self.retry_at.remove(&entry.uid);
            let _ = self.try_mount(entry, "mediafs unavailable", now);
            self.schedule_next_check(now, false);
        }
        Ok(())
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.stop_uid(entry.uid, Some(&generation_of(entry)));
        self.schedule_next_check(Instant::now(), false);
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        let was = before.mounts().storage.is_photos();
        let now_photos = after.mounts().storage.is_photos();
        let now = Instant::now();
        match (was, now_photos) {
            (false, true) => {
                self.wanted.insert(entry.uid, entry.clone());
                self.failures.remove(&entry.uid);
                self.retry_at.remove(&entry.uid);
                let _ = self.try_mount(entry, "mediafs unavailable", now);
            }
            (true, true) => {
                self.wanted.insert(entry.uid, entry.clone());
                self.failures.remove(&entry.uid);
                self.retry_at.remove(&entry.uid);
                if self.try_mount(entry, "mediafs unavailable", now) == MountOutcome::Spawned {
                    // Replaced a crashed server during an unrelated setting update:
                    // schedule a sweep so processes drop any disconnected FUSE mount.
                    self.pending_sweep.insert(entry.uid);
                }
            }
            (true, false) => self.stop_uid(entry.uid, Some(&generation_of(entry))),
            (false, false) => {}
        }
        self.schedule_next_check(now, false);
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        let now = Instant::now();
        let previous_wanted: HashSet<u32> = self.wanted.keys().copied().collect();
        self.wanted.clear();
        self.failures.clear();
        self.retry_at.clear();
        let mut wanted = HashSet::new();
        for app in apps {
            if app.items.mounts().storage.is_photos() {
                self.wanted.insert(app.entry.uid, app.entry.clone());
                wanted.insert(generation_of(&app.entry));
                if self.try_mount(&app.entry, "mediafs unavailable on resume", now)
                    == MountOutcome::Spawned
                    && previous_wanted.contains(&app.entry.uid)
                {
                    // Reconciliation replaced a server for an already-resumed UID.
                    self.pending_sweep.insert(app.entry.uid);
                }
            }
        }
        self.pending_sweep
            .retain(|uid| self.wanted.contains_key(uid));
        self.reap_stale_mounts(&wanted);
        let live: HashSet<u32> = self.active.values().map(|s| s.kdev).collect();
        self.devs.replace_all(live);
        self.schedule_next_check(now, false);
    }

    fn storage_ready(&mut self, apps: &[Resumed]) {
        let now = Instant::now();
        for app in apps {
            if app.items.mounts().storage.is_photos() {
                self.wanted.insert(app.entry.uid, app.entry.clone());
                self.failures.remove(&app.entry.uid);
                self.retry_at.remove(&app.entry.uid);
                if self.try_mount(&app.entry, "mediafs unavailable after unlock", now)
                    == MountOutcome::Spawned
                {
                    self.pending_sweep.insert(app.entry.uid);
                }
            }
        }
        self.schedule_next_check(now, false);
    }

    fn next_mediafs_check(&self) -> Option<Instant> {
        self.next_check
    }

    fn check_mediafs(&mut self) -> Vec<u32> {
        let now = Instant::now();
        let deadline = now + RECOVERY_PASS_BUDGET;
        let mut recovered: BTreeSet<u32> = std::mem::take(&mut self.pending_sweep);
        let mut wanted: Vec<Entry> = self.wanted.values().cloned().collect();
        wanted.sort_unstable_by_key(|entry| entry.uid);
        if !wanted.is_empty() {
            let next = wanted.partition_point(|entry| entry.uid <= self.last_checked);
            let count = wanted.len();
            wanted.rotate_left(next % count);
        }
        let mut budget_hit = false;
        let mut attempted = 0usize;
        for entry in wanted {
            let uid = entry.uid;
            if self.active_is_healthy(uid, now) {
                self.last_checked = uid;
                continue;
            }
            if let Some(dead) = self.active.remove(&uid) {
                self.devs.remove(dead.kdev);
                let prev = self.failures.get(&uid).copied().unwrap_or(0);
                let elapsed = now.saturating_duration_since(dead.started_at);
                if prev > 0 && RECOVERY_BACKOFF.healthy.is_some_and(|h| elapsed < h) {
                    let failures = RECOVERY_BACKOFF.failures_after_run(prev, elapsed);
                    self.failures.insert(uid, failures);
                    self.retry_at
                        .insert(uid, now + RECOVERY_BACKOFF.delay(failures));
                    self.last_checked = uid;
                    continue;
                }
                // Record the crash so a quick follow-up crash backs off instead of thrashing.
                self.failures.insert(uid, 1);
            }
            if self.retry_at.get(&uid).is_some_and(|&due| due > now) {
                self.last_checked = uid;
                continue;
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if attempted > 0 && remaining < READY_TIMEOUT {
                budget_hit = true;
                break;
            }
            self.last_checked = uid;
            attempted += 1;
            if self.try_mount(&entry, "mediafs recovery failed", Instant::now())
                != MountOutcome::Failed
            {
                recovered.insert(uid);
            }
        }
        self.schedule_next_check(Instant::now(), budget_hit);
        recovered.into_iter().collect()
    }

    fn report(&self, status: &mut Status) {
        status.mediafs_uids.extend(self.active.keys().copied());
    }

    fn report_live(&self, status: &mut Status) {
        for (&uid, server) in &self.active {
            if server_pid_alive(server.pid, server.start_ticks)
                && mounted_dev_in_pid(server.pid, &self.root.join(&server.generation)).is_some()
            {
                status.mediafs_uids.insert(uid);
            }
        }
    }

    fn forget(&mut self, uid: u32) {
        self.stop_uid(uid, None);
        self.schedule_next_check(Instant::now(), false);
    }
}
