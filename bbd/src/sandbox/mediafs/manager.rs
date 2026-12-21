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

//! Lifecycle manager for per-app `bbd mediafs` pre-mounts inside `bbd run`.
//!
//! Each `storage=photos` app gets a pre-mounted FUSE instance under
//! `<db_dir>/mediafs/<uid>-<install_id>` (in a private mount subtree so mounts
//! never propagate to `/mnt/pass_through`). Because `bbd mediafs` double-forks
//! into PID 1 without `PR_SET_PDEATHSIG`, active mounts survive `bbd run`
//! restarts without zombies or `ENOTCONN` and are adopted on `resume()`.

use std::{
    collections::{HashMap, HashSet},
    ffi::CString,
    fs,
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
        mpsc,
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
const ADOPT_PROBE_TIMEOUT: Duration = Duration::from_millis(250);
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
/// for `generation` by reading `/proc/self/mountinfo` (never sending a blocking
/// `stat`/`statfs` request into the FUSE daemon during gate admission).
pub fn mounted_dev(root: &Path, _uid: u32, generation: &str) -> Option<(u32, u32)> {
    let mountinfo = fs::read_to_string("/proc/self/mountinfo").ok()?;
    mounted_dev_from(&mountinfo, &root.join(generation))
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

/// Clone an active `mediafs` FUSE mount in the caller's namespace via
/// `open_tree(OPEN_TREE_CLONE)` so `mount-gate` can `move_mount` it into an
/// app's mount namespace without path lookups inside that namespace.
///
/// Verifies liveness via `/proc/<pid>` without spawning threads (a spawned
/// thread would share `CLONE_FS` with `mount-gate` and break `setns`).
pub fn clone_mounted_tree(root: &Path, uid: u32, generation: &str) -> io::Result<Option<OwnedFd>> {
    if mounted_dev(root, uid, generation).is_none() {
        return Ok(None);
    }
    let target = root.join(generation);
    if !read_meta(root, generation).is_some_and(|(pid, _)| server_pid_alive(pid)) {
        detach_mount_best_effort(&target);
        return Ok(None);
    }
    let c_target = CString::new(target.as_os_str().as_encoded_bytes())
        .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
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
    if fd < 0 {
        let err = io::Error::last_os_error();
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

/// Detach every mount at or beneath `root` (including disconnected `ENOTCONN`
/// mounts and the private self-bind on `root`), verifying via `mountinfo` that
/// zero mounts remain before returning `Ok(())`.
///
/// Used by `module/uninstall.sh` before removing `/data/adb/big_brother` so
/// recursive deletion can never descend into a surviving writable FUSE mount.
pub fn teardown_all(root: &Path) -> anyhow::Result<()> {
    let mountinfo = fs::read_to_string("/proc/self/mountinfo")
        .context("reading mountinfo for mediafs teardown")?;
    let mut targets = mounts_at_or_under(&mountinfo, root);
    // Unmount deepest child mounts before the private self-bind on `root`.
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
    private_ready: bool,
}

impl MediaFs {
    pub fn new(db: &Path, devs: MediaFsDevs) -> Self {
        Self {
            root: mediafs_root(db),
            broker: broker_socket_path(db),
            devs,
            active: HashMap::new(),
            private_ready: false,
        }
    }

    fn ensure_private_root(&mut self) -> anyhow::Result<()> {
        if self.private_ready {
            return Ok(());
        }
        fs::create_dir_all(&self.root)
            .and_then(|()| fs::set_permissions(&self.root, fs::Permissions::from_mode(0o700)))
            .context("creating private mediafs root")?;
        let mountinfo = fs::read_to_string("/proc/self/mountinfo").unwrap_or_default();
        if !is_private_mount_point(&mountinfo, &self.root) {
            let c_root = CString::new(self.root.as_os_str().as_encoded_bytes())
                .context("invalid mediafs root path")?;
            let rc_bind = unsafe {
                libc::mount(
                    c_root.as_ptr(),
                    c_root.as_ptr(),
                    std::ptr::null(),
                    libc::MS_BIND as libc::c_ulong,
                    std::ptr::null(),
                )
            };
            anyhow::ensure!(
                rc_bind == 0,
                "binding mediafs root failed: {}",
                io::Error::last_os_error()
            );
            let rc_priv = unsafe {
                libc::mount(
                    std::ptr::null(),
                    c_root.as_ptr(),
                    std::ptr::null(),
                    libc::MS_PRIVATE as libc::c_ulong,
                    std::ptr::null(),
                )
            };
            anyhow::ensure!(
                rc_priv == 0,
                "making mediafs root private failed: {}",
                io::Error::last_os_error()
            );
        }
        self.private_ready = true;
        Ok(())
    }

    fn ensure_mounted(&mut self, entry: &Entry) -> anyhow::Result<()> {
        self.ensure_private_root()?;
        let generation = generation_of(entry);
        let target = self.root.join(&generation);
        // Adopt an existing FUSE mount only if its server process and owning
        // package still match and a bounded stat probe succeeds.
        if let Some((maj, min)) = mounted_dev(&self.root, entry.uid, &generation)
            && read_meta(&self.root, &generation)
                .is_some_and(|(pid, pkg)| pkg == entry.package && server_pid_alive(pid))
            && probe_healthy(&target, ADOPT_PROBE_TIMEOUT)
        {
            let kdev = kernel_dev(maj, min);
            self.devs.insert(kdev);
            self.active.insert(entry.uid, (generation, kdev));
            return Ok(());
        }
        // Make sure the underlying sandbox directory exists before starting mediafs.
        dirs::prepare(
            Path::new(&mounts::media_of(entry.uid)),
            entry.uid,
            dirs::MEDIA_RW,
            &generation,
        )
        .context("preparing sandbox directory for mediafs")?;

        // Detach any stale, ENOTCONN, or owner-mismatched mount before mounting fresh.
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
        if let Some((maj, min)) = mounted_dev(&self.root, entry.uid, &generation) {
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
        if let Some((maj, min)) = mounted_dev(&self.root, uid, &generation) {
            self.devs.remove(kernel_dev(maj, min));
        }
        detach_mount_best_effort(&target);
        let _ = fs::remove_file(meta_path(&self.root, &generation));
        let _ = fs::remove_dir(&target);
    }

    fn reap_stale_mounts(&self, wanted: &HashSet<String>) {
        // Enumerate via mountinfo first so disconnected ENOTCONN mounts are always found.
        if let Ok(mountinfo) = fs::read_to_string("/proc/self/mountinfo") {
            let root_prefix = format!("{}/", self.root.to_string_lossy());
            for mp in mounts_at_or_under(&mountinfo, &self.root) {
                let Some(rel) = mp.strip_prefix(&root_prefix) else {
                    continue;
                };
                if !wanted.contains(rel) {
                    detach_mount_best_effort(Path::new(&mp));
                }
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

fn probe_healthy(target: &Path, timeout: Duration) -> bool {
    let path = target.to_path_buf();
    let (tx, rx) = mpsc::channel();
    if thread::Builder::new()
        .name("mediafs-probe".into())
        .spawn(move || {
            let _ = tx.send(fs::symlink_metadata(&path).is_ok());
        })
        .is_err()
    {
        return false;
    }
    rx.recv_timeout(timeout).unwrap_or(false)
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

pub(super) fn is_private_mount_point(mountinfo: &str, path: &Path) -> bool {
    let target = path.to_string_lossy();
    mountinfo.lines().any(|line| {
        let mut fields = line.split(' ');
        let mount_point = fields.nth(4);
        if mount_point != Some(target.as_ref()) {
            return false;
        }
        let optional: Vec<&str> = fields.skip(1).take_while(|field| *field != "-").collect();
        !optional
            .iter()
            .any(|tag| tag.starts_with("shared:") || tag.starts_with("master:"))
    })
}
