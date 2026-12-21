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
    io::{self, BufRead as _, BufReader},
    os::{
        fd::{FromRawFd as _, OwnedFd},
        unix::fs::{MetadataExt as _, PermissionsExt as _},
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::mpsc,
    thread,
    time::Duration,
};

use anyhow::Context as _;
use bb_common::FUSE_SUPER_MAGIC;

use crate::sandbox::{Effect, Entry, Resumed, dirs, items::Settings, mounts};

const READY_TIMEOUT: Duration = Duration::from_secs(3);
const OPEN_TREE_CLONE: libc::c_uint = 1;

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

/// Return the `(major, minor)` device numbers of an active, healthy `mediafs`
/// FUSE mount for `(uid, generation)`, or `None` if not mounted or disconnected.
pub fn mounted_dev(root: &Path, uid: u32, generation: &str) -> Option<(u32, u32)> {
    let parent_meta = fs::metadata(root).ok()?;
    let target = root.join(generation);
    let meta = fs::metadata(&target).ok()?;
    if meta.dev() == parent_meta.dev() || meta.uid() != uid {
        return None;
    }
    if !is_fuse_path(&target) {
        return None;
    }
    let dev = meta.dev();
    Some((libc::major(dev) as u32, libc::minor(dev) as u32))
}

/// Clone an active, verified `mediafs` FUSE mount in the caller's namespace via
/// `open_tree(OPEN_TREE_CLONE)` so `mount-gate` can `move_mount` it into an
/// app's mount namespace without path lookups inside that namespace.
pub fn clone_mounted_tree(root: &Path, uid: u32, generation: &str) -> io::Result<Option<OwnedFd>> {
    if mounted_dev(root, uid, generation).is_none() {
        return Ok(None);
    }
    let target = root.join(generation);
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
                let _ = fs::remove_file(&path);
            } else {
                let _ = fs::remove_dir(&path);
            }
        }
    }
    let _ = fs::remove_dir(root);
    Ok(())
}

pub struct MediaFs {
    root: PathBuf,
    broker: PathBuf,
    active: HashMap<u32, String>,
    private_ready: bool,
}

impl MediaFs {
    pub fn new(db: &Path) -> Self {
        Self {
            root: mediafs_root(db),
            broker: broker_socket_path(db),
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
        // Adopt an already healthy FUSE mount only if its owning package still matches.
        if mounted_dev(&self.root, entry.uid, &generation).is_some()
            && meta_matches(&self.root, &generation, &entry.package)
        {
            self.active.insert(entry.uid, generation);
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

        let target = self.root.join(&generation);
        // Detach any stale, ENOTCONN, or owner-mismatched mount before mounting fresh.
        detach_mount_best_effort(&target);
        fs::create_dir_all(&target).context("creating app mediafs mount point")?;
        spawn_mediafs(
            &target,
            &generation,
            entry.uid,
            &entry.package,
            &self.broker,
        )?;
        write_meta(&self.root, &generation, &entry.package)?;
        self.active.insert(entry.uid, generation);
        Ok(())
    }

    fn stop_uid(&mut self, uid: u32, fallback_gen: Option<&str>) {
        let generation = self
            .active
            .remove(&uid)
            .or_else(|| fallback_gen.map(str::to_owned));
        let Some(generation) = generation else {
            return;
        };
        let target = self.root.join(&generation);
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
            // Fail soft: gate falls back to isolated bind mount, never exposing real storage.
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
) -> anyhow::Result<()> {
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

    let stdout = child
        .stdout
        .take()
        .context("missing stdout pipe on bbd mediafs")?;
    let (tx, rx) = mpsc::channel();
    thread::spawn(move || {
        let mut line = String::new();
        let res = BufReader::new(stdout).read_line(&mut line).map(|_| line);
        // Receiver may have timed out already.
        let _ = tx.send(res);
    });
    match rx.recv_timeout(READY_TIMEOUT) {
        Ok(Ok(line)) if line.trim() == "READY" => {
            // Reap the immediate child that double-forked into PID 1 (no zombies).
            let _ = child.wait();
            Ok(())
        }
        other => {
            let _ = child.kill();
            let _ = child.wait();
            match other {
                Ok(Ok(_)) => anyhow::bail!("bbd mediafs exited before reporting READY"),
                Ok(Err(e)) => Err(e).context("reading bbd mediafs readiness"),
                Err(_) => anyhow::bail!("timed out waiting for bbd mediafs readiness"),
            }
        }
    }
}

fn write_meta(root: &Path, generation: &str, package: &str) -> anyhow::Result<()> {
    let path = meta_path(root, generation);
    fs::write(&path, package.as_bytes())
        .and_then(|()| fs::set_permissions(&path, fs::Permissions::from_mode(0o600)))
        .context("writing mediafs owner metadata")
}

fn meta_matches(root: &Path, generation: &str, expected_pkg: &str) -> bool {
    fs::read_to_string(meta_path(root, generation))
        .is_ok_and(|stored| stored.trim() == expected_pkg)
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

fn is_fuse_path(path: &Path) -> bool {
    let Ok(c_path) = CString::new(path.as_os_str().as_encoded_bytes()) else {
        return false;
    };
    let mut stfs: libc::statfs = unsafe { std::mem::zeroed() };
    let rc = unsafe { libc::statfs(c_path.as_ptr(), &raw mut stfs) };
    rc == 0 && stfs.f_type as u64 == u64::from(FUSE_SUPER_MAGIC)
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
