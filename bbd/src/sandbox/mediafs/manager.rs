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
    collections::{HashMap, HashSet},
    ffi::CString,
    fs::{self, File},
    io::{self, Read as _},
    os::{
        fd::{AsRawFd as _, FromRawFd as _, OwnedFd},
        unix::fs::PermissionsExt as _,
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::{
        Arc, RwLock,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

use anyhow::Context as _;

use crate::{
    sandbox::{Effect, Entry, Resumed, dirs, items::Settings, mounts},
    sync::{read, write},
};

const READY_TIMEOUT: Duration = Duration::from_secs(3);
const STOP_WAIT: Duration = Duration::from_millis(250);
const OPEN_TREE_CLONE: libc::c_uint = 1;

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

fn meta_path(root: &Path, generation: &str) -> PathBuf {
    root.join(format!("{generation}.meta"))
}

/// Return the `(major, minor)` device numbers of an active `mediafs` FUSE mount
/// for `generation` by reading its server's `/proc/<pid>/mountinfo` (never
/// sending a blocking request into FUSE during admission or sweep).
pub fn mounted_dev(root: &Path, _uid: u32, generation: &str) -> Option<(u32, u32)> {
    let (pid, _) = read_meta(root, generation)?;
    if !server_pid_alive(pid) {
        return None;
    }
    mounted_dev_in_pid(pid, &root.join(generation))
}

fn mounted_dev_in_pid(pid: u32, target: &Path) -> Option<(u32, u32)> {
    let mountinfo = fs::read_to_string(format!("/proc/{pid}/mountinfo")).ok()?;
    mounted_dev_from(&mountinfo, target)
}

pub(super) fn mounted_dev_from(mountinfo: &str, target: &Path) -> Option<(u32, u32)> {
    let target_str = target.to_string_lossy();
    mountinfo.lines().rev().find_map(|line| {
        let mut fields = line.split(' ');
        let (Some(dev), Some(root_field), Some(mount_point)) =
            (fields.nth(2), fields.next(), fields.next())
        else {
            return None;
        };
        if mount_point != target_str.as_ref() || root_field != "/" {
            return None;
        }
        let fstype = fields.skip_while(|f| *f != "-").nth(1);
        if fstype != Some("fuse") {
            return None;
        }
        let (maj, min) = dev.split_once(':')?;
        Some((maj.parse().ok()?, min.parse().ok()?))
    })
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
    let Some((pid, _)) = read_meta(root, generation) else {
        return Ok(None);
    };
    let target = root.join(generation);
    if !server_pid_alive(pid) || mounted_dev_in_pid(pid, &target).is_none() {
        return Ok(None);
    }
    let Ok(ns_file) = File::open(format!("/proc/{pid}/ns/mnt")) else {
        return Ok(None);
    };
    let c_target = CString::new(target.as_os_str().as_encoded_bytes())
        .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
    if unsafe { libc::setns(ns_file.as_raw_fd(), libc::CLONE_NEWNS) } != 0 {
        return Ok(None);
    }
    let flags = OPEN_TREE_CLONE
        | libc::AT_SYMLINK_NOFOLLOW as libc::c_uint
        | libc::O_CLOEXEC as libc::c_uint;
    let fd = unsafe {
        libc::syscall(
            libc::SYS_open_tree,
            libc::AT_FDCWD,
            c_target.as_ptr(),
            flags,
        )
    };
    let open_err = if fd < 0 {
        Some(io::Error::last_os_error())
    } else {
        None
    };
    if unsafe { libc::setns(home.as_raw_fd(), libc::CLONE_NEWNS) } != 0 {
        let return_err = io::Error::last_os_error();
        if fd >= 0 {
            unsafe { libc::close(fd as i32) };
        }
        *lost = true;
        return Err(return_err);
    }
    if let Some(err) = open_err {
        if matches!(
            err.raw_os_error(),
            Some(libc::ENOENT | libc::ENOTCONN | libc::EIO)
        ) {
            return Ok(None);
        }
        return Err(err);
    }
    Ok(Some(unsafe { OwnedFd::from_raw_fd(fd as i32) }))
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

pub struct MediaFs {
    root: PathBuf,
    broker: PathBuf,
    devs: MediaFsDevs,
    active: HashMap<u32, (String, u32)>,
}

impl MediaFs {
    pub fn new(db: &Path, devs: MediaFsDevs) -> Self {
        Self {
            root: mediafs_root(db),
            broker: broker_socket_path(db),
            devs,
            active: HashMap::new(),
        }
    }

    fn ensure_root_dir(&self) -> anyhow::Result<()> {
        fs::create_dir_all(&self.root)
            .and_then(|()| fs::set_permissions(&self.root, fs::Permissions::from_mode(0o700)))
            .context("creating mediafs root directory")
    }

    fn ensure_mounted(&mut self, entry: &Entry) -> anyhow::Result<()> {
        self.ensure_root_dir()?;
        let generation = generation_of(entry);
        let target = self.root.join(&generation);
        // Adopt an existing FUSE server only if its PID, owning package, and
        // mountinfo device inside its own namespace still match.
        if let Some((pid, pkg)) = read_meta(&self.root, &generation) {
            if pkg == entry.package
                && server_pid_alive(pid)
                && let Some((maj, min)) = mounted_dev_in_pid(pid, &target)
            {
                let kdev = kernel_dev(maj, min);
                self.devs.insert(kdev);
                self.active.insert(entry.uid, (generation, kdev));
                return Ok(());
            }
            stop_server_pid(pid);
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
        write_meta(&self.root, &generation, pid, &entry.package)?;
        if let Some((maj, min)) = mounted_dev_in_pid(pid, &target) {
            let kdev = kernel_dev(maj, min);
            self.devs.insert(kdev);
            self.active.insert(entry.uid, (generation, kdev));
        }
        Ok(())
    }

    fn stop_uid(&mut self, uid: u32, fallback_gen: Option<&str>) {
        let prev = self.active.remove(&uid);
        let generation = prev
            .as_ref()
            .map(|(g, _)| g.clone())
            .or_else(|| fallback_gen.map(str::to_owned));
        if let Some((_, kdev)) = prev {
            self.devs.remove(kdev);
        }
        let Some(generation) = generation else {
            return;
        };
        let target = self.root.join(&generation);
        if let Some((pid, _)) = read_meta(&self.root, &generation) {
            if let Some((maj, min)) = mounted_dev_in_pid(pid, &target) {
                self.devs.remove(kernel_dev(maj, min));
            }
            stop_server_pid(pid);
        }
        detach_mount_best_effort(&target);
        let _ = fs::remove_file(meta_path(&self.root, &generation));
        let _ = fs::remove_dir(&target);
    }

    fn reap_stale_mounts(&self, wanted: &HashSet<String>) {
        for (pid, mp) in find_servers_under(&self.root) {
            let keep = mp
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(|generation| wanted.contains(generation));
            if !keep {
                stop_server_pid(pid);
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
                if let Some((pid, _)) = read_meta(&self.root, key) {
                    stop_server_pid(pid);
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
        if items.mounts().storage.is_photos()
            && let Err(e) = self.ensure_mounted(entry)
        {
            // Leave unmounted; gate falls back to the isolated bind mount.
            eprintln!(
                "bbd: sandbox: mediafs unavailable for uid {}: {e:#}",
                entry.uid
            );
        }
        Ok(())
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.stop_uid(entry.uid, Some(&generation_of(entry)));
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
        let now = after.mounts().storage.is_photos();
        match (was, now) {
            (false, true) | (true, true) => {
                if let Err(e) = self.ensure_mounted(entry) {
                    eprintln!(
                        "bbd: sandbox: mediafs unavailable for uid {}: {e:#}",
                        entry.uid
                    );
                }
            }
            (true, false) => self.stop_uid(entry.uid, Some(&generation_of(entry))),
            (false, false) => {}
        }
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        let mut wanted = HashSet::new();
        for app in apps {
            if app.items.mounts().storage.is_photos() {
                wanted.insert(generation_of(&app.entry));
                if let Err(e) = self.ensure_mounted(&app.entry) {
                    eprintln!(
                        "bbd: sandbox: mediafs unavailable on resume for uid {}: {e:#}",
                        app.entry.uid
                    );
                }
            }
        }
        self.reap_stale_mounts(&wanted);
        let live: HashSet<u32> = self.active.values().map(|(_, dev)| *dev).collect();
        self.devs.replace_all(live);
    }

    fn storage_ready(&mut self, apps: &[Resumed]) {
        for app in apps {
            if app.items.mounts().storage.is_photos()
                && let Err(e) = self.ensure_mounted(&app.entry)
            {
                eprintln!(
                    "bbd: sandbox: mediafs unavailable after unlock for uid {}: {e:#}",
                    app.entry.uid
                );
            }
        }
    }

    fn forget(&mut self, uid: u32) {
        self.stop_uid(uid, None);
    }
}

fn spawn_mediafs(
    mount_point: &Path,
    generation: &str,
    uid: u32,
    package: &str,
    broker: &Path,
) -> anyhow::Result<u32> {
    let exe = std::env::current_exe().context("locating bbd executable")?;
    let mut child = Command::new(exe)
        .args(["mediafs", "--mount-point"])
        .arg(mount_point)
        .args(["--generation", generation, "--uid"])
        .arg(uid.to_string())
        .arg("--broker")
        .arg(broker)
        .env("BB_MEDIAFS_PACKAGE", package)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()
        .context("spawning bbd mediafs")?;

    let mut stdout = child
        .stdout
        .take()
        .context("missing stdout pipe on bbd mediafs")?;
    let ready = read_ready_pid(&mut stdout, READY_TIMEOUT);
    // Close the read end immediately so a late grandchild writing READY receives EPIPE.
    drop(stdout);
    match ready {
        Ok(Some(pid)) => {
            // Reap the immediate child that double-forked into PID 1 (no zombies).
            let _ = child.wait();
            Ok(pid)
        }
        other => {
            detach_mount_best_effort(mount_point);
            let _ = child.kill();
            let _ = child.wait();
            match other {
                Ok(None) => anyhow::bail!("bbd mediafs exited before reporting READY"),
                Err(e) => Err(e),
                Ok(Some(_)) => unreachable!(),
            }
        }
    }
}

fn read_ready_pid(
    stdout: &mut std::process::ChildStdout,
    timeout: Duration,
) -> anyhow::Result<Option<u32>> {
    let deadline = Instant::now() + timeout;
    let mut buf = Vec::with_capacity(32);
    let mut chunk = [0u8; 32];
    loop {
        let Some(rem) = deadline.checked_duration_since(Instant::now()) else {
            anyhow::bail!("timed out waiting for bbd mediafs readiness");
        };
        let timeout_ms = rem.as_millis().min(i32::MAX as u128) as i32;
        let mut pfd = libc::pollfd {
            fd: stdout.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        let rc = unsafe { libc::poll(&raw mut pfd, 1, timeout_ms) };
        if rc == 0 {
            anyhow::bail!("timed out waiting for bbd mediafs readiness");
        }
        if rc < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err).context("polling bbd mediafs readiness");
        }
        let n = stdout
            .read(&mut chunk)
            .context("reading bbd mediafs readiness")?;
        if n == 0 {
            return Ok(parse_ready_pid(&buf));
        }
        buf.extend_from_slice(&chunk[..n]);
        if let Some(pos) = buf.iter().position(|&b| b == b'\n') {
            return Ok(parse_ready_pid(&buf[..pos]));
        }
        if buf.len() > 64 {
            return Ok(None);
        }
    }
}

fn parse_ready_pid(line: &[u8]) -> Option<u32> {
    let text = std::str::from_utf8(line).ok()?.trim();
    let pid_str = text.strip_prefix("READY ")?;
    pid_str.trim().parse::<u32>().ok().filter(|&pid| pid > 0)
}

fn server_pid_alive(pid: u32) -> bool {
    let Ok(stat) = fs::read_to_string(format!("/proc/{pid}/stat")) else {
        return false;
    };
    let Some(after_comm) = stat.rsplit_once(") ").map(|(_, rest)| rest) else {
        return false;
    };
    let Some(state) = after_comm.bytes().next() else {
        return false;
    };
    if matches!(state, b'Z' | b'X' | b'x') {
        return false;
    }
    let Ok(cmdline) = fs::read(format!("/proc/{pid}/cmdline")) else {
        return false;
    };
    cmdline.split(|&b| b == 0).any(|arg| arg == b"mediafs")
}

fn stop_server_pid(pid: u32) {
    if !server_pid_alive(pid) {
        return;
    }
    let _ = unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM) };
    let deadline = Instant::now() + STOP_WAIT;
    while server_pid_alive(pid) && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(10));
    }
    if server_pid_alive(pid) {
        let _ = unsafe { libc::kill(pid as libc::pid_t, libc::SIGKILL) };
        let kill_deadline = Instant::now() + STOP_WAIT;
        while server_pid_alive(pid) && Instant::now() < kill_deadline {
            thread::sleep(Duration::from_millis(10));
        }
    }
}

fn find_servers_under(root: &Path) -> Vec<(u32, PathBuf)> {
    let prefix = format!("{}/", root.to_string_lossy().trim_end_matches('/'));
    let mut found = Vec::new();
    let Ok(entries) = fs::read_dir("/proc") else {
        return found;
    };
    for entry in entries.flatten() {
        let Ok(pid) = entry.file_name().to_string_lossy().parse::<u32>() else {
            continue;
        };
        let Ok(cmdline) = fs::read(format!("/proc/{pid}/cmdline")) else {
            continue;
        };
        let args: Vec<&[u8]> = cmdline.split(|&b| b == 0).collect();
        if !args.contains(&b"mediafs".as_slice()) {
            continue;
        }
        let Some(pos) = args.iter().position(|a| *a == b"--mount-point") else {
            continue;
        };
        let Some(mp_bytes) = args.get(pos + 1) else {
            continue;
        };
        let mp = String::from_utf8_lossy(mp_bytes);
        if mp.starts_with(&prefix) && server_pid_alive(pid) {
            found.push((pid, PathBuf::from(mp.as_ref())));
        }
    }
    found
}

fn stop_all_servers_under(root: &Path) -> anyhow::Result<()> {
    let mut pids = HashSet::new();
    if let Ok(entries) = fs::read_dir(root) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if let Some(generation) = name.strip_suffix(".meta")
                && let Some((pid, _)) = read_meta(root, generation)
            {
                pids.insert(pid);
            }
        }
    }
    for (pid, _) in find_servers_under(root) {
        pids.insert(pid);
    }
    for pid in pids {
        stop_server_pid(pid);
    }
    let remaining = find_servers_under(root);
    anyhow::ensure!(
        remaining.is_empty(),
        "mediafs servers still running after teardown (count={})",
        remaining.len()
    );
    Ok(())
}

fn write_meta(root: &Path, generation: &str, pid: u32, package: &str) -> anyhow::Result<()> {
    let path = meta_path(root, generation);
    let content = format!("{pid}\n{package}");
    fs::write(&path, content.as_bytes())
        .and_then(|()| fs::set_permissions(&path, fs::Permissions::from_mode(0o600)))
        .context("writing mediafs owner metadata")
}

fn read_meta(root: &Path, generation: &str) -> Option<(u32, String)> {
    let stored = fs::read_to_string(meta_path(root, generation)).ok()?;
    let (pid_str, pkg) = stored.split_once('\n')?;
    let pid = pid_str.trim().parse::<u32>().ok().filter(|&p| p > 0)?;
    Some((pid, pkg.trim().to_owned()))
}

fn detach_mount_best_effort(path: &Path) {
    let _ = detach_mount_checked(path);
}

fn detach_mount_checked(path: &Path) -> anyhow::Result<()> {
    let c_path = CString::new(path.as_os_str().as_encoded_bytes())
        .context("invalid mount path for unmount")?;
    let rc = unsafe { libc::umount2(c_path.as_ptr(), libc::MNT_DETACH) };
    if rc == 0 {
        return Ok(());
    }
    let err = io::Error::last_os_error();
    if matches!(err.raw_os_error(), Some(libc::EINVAL | libc::ENOENT)) {
        return Ok(());
    }
    Err(err).context("detaching mediafs mount")
}

pub(super) fn mounts_at_or_under(mountinfo: &str, root: &Path) -> Vec<String> {
    let root_str = root.to_string_lossy();
    let prefix = format!("{root_str}/");
    let mut out = Vec::new();
    for line in mountinfo.lines() {
        let Some(mp) = line.split(' ').nth(4) else {
            continue;
        };
        if mp == root_str.as_ref() || mp.starts_with(&prefix) {
            out.push(mp.to_owned());
        }
    }
    out
}
