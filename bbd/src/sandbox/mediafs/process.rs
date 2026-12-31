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

//! Process, metadata, and mountinfo helpers for detached `bbd mediafs` servers.

use std::{
    collections::HashSet,
    fs,
    io::Read as _,
    os::unix::fs::PermissionsExt as _,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

use anyhow::Context as _;
use rustix::{
    event::{PollFd, PollFlags, Timespec, poll},
    io::Errno,
    mount::{UnmountFlags, unmount},
};

use crate::{
    proc::{Process, parse_stat, process_start},
    sandbox::{folders::Folders, items::View},
};

pub(super) const READY_TIMEOUT: Duration = Duration::from_secs(3);
const STOP_WAIT: Duration = Duration::from_millis(250);

const PHOTOS: View = View {
    photos: true,
    folders: Folders::NONE,
};

#[derive(Debug, PartialEq, Eq)]
pub(super) struct Meta {
    pub(super) pid: u32,
    pub(super) start_ticks: u64,
    pub(super) package: String,
    /// What it shows; the photos alone where a server from before the
    /// shared folders wrote nothing of it.
    pub(super) view: View,
}

pub(super) fn meta_path(root: &Path, generation: &str) -> PathBuf {
    root.join(format!("{generation}.meta"))
}

pub(super) fn mounted_dev_in_pid(pid: u32, target: &Path) -> Option<(u32, u32)> {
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

pub(super) fn spawn_mediafs(
    mount_point: &Path,
    generation: &str,
    uid: u32,
    package: &str,
    broker: &Path,
    view: &View,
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
        .env("BB_MEDIAFS_VIEW", view.to_text())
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
        let rem = Timespec::try_from(rem).context("converting the readiness timeout")?;
        match poll(&mut [PollFd::new(&*stdout, PollFlags::IN)], Some(&rem)) {
            Ok(0) => anyhow::bail!("timed out waiting for bbd mediafs readiness"),
            Ok(_) => {}
            Err(Errno::INTR) => continue,
            Err(e) => return Err(e).context("polling bbd mediafs readiness"),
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

pub(super) fn server_pid_alive(pid: u32, expected_start: u64) -> bool {
    let Ok(stat_bytes) = fs::read(format!("/proc/{pid}/stat")) else {
        return false;
    };
    let Some(stat) = parse_stat(&stat_bytes) else {
        return false;
    };
    let Some((state, _)) = stat.state_and_parent() else {
        return false;
    };
    if matches!(state, 'Z' | 'X' | 'x') {
        return false;
    }
    if expected_start != 0 && stat.start_time() != Some(expected_start) {
        return false;
    }
    let Ok(cmdline) = fs::read(format!("/proc/{pid}/cmdline")) else {
        return false;
    };
    cmdline.split(|&b| b == 0).any(|arg| arg == b"mediafs")
}

pub(super) fn stop_server_pid(pid: u32, expected_start: u64) {
    if !server_pid_alive(pid, expected_start) {
        return;
    }
    let Ok(process) = i32::try_from(pid).map_err(|_| ()).and_then(|raw| {
        Process::open(raw)
            .or_else(|_| Process::open_proc(pid))
            .map_err(|_| ())
    }) else {
        return;
    };
    // Re-check after pinning the descriptor so a reused PID is never signalled.
    if !server_pid_alive(pid, expected_start) {
        return;
    }
    // Whether it ended is what counts, and is checked below.
    let _ = process.signal(libc::SIGTERM);
    let deadline = Instant::now() + STOP_WAIT;
    while server_pid_alive(pid, expected_start) && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(10));
    }
    if server_pid_alive(pid, expected_start) {
        let _ = process.signal(libc::SIGKILL);
        let kill_deadline = Instant::now() + STOP_WAIT;
        while server_pid_alive(pid, expected_start) && Instant::now() < kill_deadline {
            thread::sleep(Duration::from_millis(10));
        }
    }
}

pub(super) fn find_servers_under(root: &Path) -> Vec<(u32, u64, PathBuf)> {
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
        if mp.starts_with(&prefix) {
            let start_ticks = process_start(pid).unwrap_or(0);
            if server_pid_alive(pid, start_ticks) {
                found.push((pid, start_ticks, PathBuf::from(mp.as_ref())));
            }
        }
    }
    found
}

pub(super) fn stop_all_servers_under(root: &Path) -> anyhow::Result<()> {
    let mut targets = HashSet::new();
    if let Ok(entries) = fs::read_dir(root) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().into_owned();
            if let Some(generation) = name.strip_suffix(".meta")
                && let Some(meta) = read_meta(root, generation)
            {
                targets.insert((meta.pid, meta.start_ticks));
            }
        }
    }
    for (pid, start_ticks, _) in find_servers_under(root) {
        targets.insert((pid, start_ticks));
    }
    for (pid, start_ticks) in targets {
        stop_server_pid(pid, start_ticks);
    }
    let remaining = find_servers_under(root);
    anyhow::ensure!(
        remaining.is_empty(),
        "mediafs servers still running after teardown (count={})",
        remaining.len()
    );
    Ok(())
}

pub(super) fn write_meta(
    root: &Path,
    generation: &str,
    pid: u32,
    start_ticks: u64,
    package: &str,
    view: &View,
) -> anyhow::Result<()> {
    let path = meta_path(root, generation);
    let tmp = root.join(format!("{generation}.meta.tmp"));
    let content = format!("{pid}\n{start_ticks}\n{package}\n{}", view.to_text());
    let written = fs::write(&tmp, content.as_bytes())
        .and_then(|()| fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600)))
        .and_then(|()| fs::rename(&tmp, &path));
    if written.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    written.context("writing mediafs owner metadata")
}

pub(super) fn read_meta(root: &Path, generation: &str) -> Option<Meta> {
    let stored = fs::read_to_string(meta_path(root, generation)).ok()?;
    parse_meta(&stored)
}

pub(super) fn parse_meta(stored: &str) -> Option<Meta> {
    let mut lines = stored.lines();
    let pid = lines
        .next()?
        .trim()
        .parse::<u32>()
        .ok()
        .filter(|&p| p > 0)?;
    let second = lines.next()?.trim();
    match lines.next() {
        Some(third) => {
            let start_ticks = second.parse::<u64>().ok()?;
            let package = third.trim();
            let view = match lines.next() {
                Some(view) => View::parse(view)?,
                None => PHOTOS,
            };
            if package.is_empty() || lines.next().is_some() {
                return None;
            }
            Some(Meta {
                pid,
                start_ticks,
                package: package.to_owned(),
                view,
            })
        }
        None => {
            // Legacy 2-line format written before start_ticks tracking.
            if second.is_empty() {
                return None;
            }
            Some(Meta {
                pid,
                start_ticks: 0,
                package: second.to_owned(),
                view: PHOTOS,
            })
        }
    }
}

pub(super) fn detach_mount_best_effort(path: &Path) {
    let _ = detach_mount_checked(path);
}

pub(super) fn detach_mount_checked(path: &Path) -> anyhow::Result<()> {
    match unmount(path, UnmountFlags::DETACH) {
        Ok(()) | Err(Errno::INVAL | Errno::NOENT) => Ok(()),
        Err(e) => Err(e).context("detaching mediafs mount"),
    }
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
