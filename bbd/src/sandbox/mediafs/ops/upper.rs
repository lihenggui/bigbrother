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

//! Descriptor-relative operations on the app's writable private sandbox upper layer.
//!
//! Every traversal opens one component at a time with `O_NOFOLLOW` so symlinks
//! placed in the sandbox can never redirect root operations outside it.

use std::{
    ffi::CString,
    io,
    mem::zeroed,
    os::fd::{AsRawFd as _, FromRawFd as _, OwnedFd},
};

use super::super::protocol::{
    FATTR_ATIME, FATTR_ATIME_NOW, FATTR_GID, FATTR_MODE, FATTR_MTIME, FATTR_MTIME_NOW, FATTR_SIZE,
    FATTR_UID, FuseSetattrIn,
};
use crate::sandbox::dirs::MEDIA_RW;

pub fn last_errno() -> i32 {
    io::Error::last_os_error()
        .raw_os_error()
        .unwrap_or(libc::EIO)
}

pub fn dup_fd(raw: i32) -> Result<OwnedFd, i32> {
    let fd = unsafe { libc::fcntl(raw, libc::F_DUPFD_CLOEXEC, 0) };
    if fd < 0 {
        Err(last_errno())
    } else {
        Ok(unsafe { OwnedFd::from_raw_fd(fd) })
    }
}

pub fn open_child_dir(parent_fd: i32, name: &str) -> Result<OwnedFd, i32> {
    let c = CString::new(name).map_err(|_| libc::EINVAL)?;
    let fd = unsafe {
        libc::openat(
            parent_fd,
            c.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        Err(last_errno())
    } else {
        Ok(unsafe { OwnedFd::from_raw_fd(fd) })
    }
}

/// Open a fresh independent directory description for `rel` under `upper_fd`.
///
/// For `rel == ""` this uses `openat(upper_fd, ".")` rather than `dup` so each
/// `OPENDIR` owns an independent directory offset and never interferes with
/// repeated or concurrent root listings.
pub fn open_dir_fresh(upper_fd: i32, rel: &str) -> Result<OwnedFd, i32> {
    let mut cur = open_child_dir(upper_fd, ".")?;
    for part in rel.split('/').filter(|p| !p.is_empty()) {
        cur = open_child_dir(cur.as_raw_fd(), part)?;
    }
    Ok(cur)
}

pub fn open_parent(upper_fd: i32, rel: &str) -> Result<(OwnedFd, CString), i32> {
    let mut parts: Vec<&str> = rel.split('/').filter(|p| !p.is_empty()).collect();
    let leaf = parts.pop().ok_or(libc::EINVAL)?;
    let leaf_c = CString::new(leaf).map_err(|_| libc::EINVAL)?;
    let mut cur = dup_fd(upper_fd)?;
    for part in parts {
        cur = open_child_dir(cur.as_raw_fd(), part)?;
    }
    Ok((cur, leaf_c))
}

/// Apply shared-storage mode and ownership to a newly created upper-layer
/// descriptor. Propagates ownership errors when running as root; non-root unit
/// tests ignore `EPERM` from `fchown`.
pub fn apply_owner_mode(fd: i32, app_uid: u32, mode: u32) -> Result<(), i32> {
    if unsafe { libc::fchmod(fd, mode as libc::mode_t) } != 0 {
        return Err(last_errno());
    }
    if unsafe { libc::fchown(fd, app_uid, MEDIA_RW) } != 0 {
        let err = last_errno();
        if unsafe { libc::geteuid() } == 0 || err != libc::EPERM {
            return Err(err);
        }
    }
    Ok(())
}

pub fn ensure_dirs(upper_fd: i32, rel: &str, app_uid: u32) -> Result<OwnedFd, i32> {
    let mut cur = dup_fd(upper_fd)?;
    for part in rel.split('/').filter(|p| !p.is_empty()) {
        let c = CString::new(part).map_err(|_| libc::EINVAL)?;
        let rc = unsafe { libc::mkdirat(cur.as_raw_fd(), c.as_ptr(), 0o2770) };
        let created = rc == 0;
        if !created {
            let err = last_errno();
            if err != libc::EEXIST {
                return Err(err);
            }
        }
        let child = open_child_dir(cur.as_raw_fd(), part)?;
        if created && let Err(e) = apply_owner_mode(child.as_raw_fd(), app_uid, 0o2770) {
            drop(child);
            let _ = unsafe { libc::unlinkat(cur.as_raw_fd(), c.as_ptr(), libc::AT_REMOVEDIR) };
            return Err(e);
        }
        cur = child;
    }
    Ok(cur)
}

/// Stat `rel` in the upper layer without following symlinks.
///
/// Returns `Ok(None)` only for expected absence (`ENOENT`/`ENOTDIR`) or a
/// disallowed symlink; operational failures (`EIO`, `EMFILE`, `EACCES`) are
/// propagated so they never silently expose a lower media entry.
pub fn stat_rel(upper_fd: i32, rel: &str) -> Result<Option<libc::stat>, i32> {
    let mut st: libc::stat = unsafe { zeroed() };
    if rel.is_empty() {
        return if unsafe { libc::fstat(upper_fd, &raw mut st) } == 0 {
            Ok(Some(st))
        } else {
            Err(last_errno())
        };
    }
    let (parent, leaf) = match open_parent(upper_fd, rel) {
        Ok(pair) => pair,
        Err(libc::ENOENT | libc::ENOTDIR) => return Ok(None),
        Err(e) => return Err(e),
    };
    if unsafe {
        libc::fstatat(
            parent.as_raw_fd(),
            leaf.as_ptr(),
            &raw mut st,
            libc::AT_SYMLINK_NOFOLLOW,
        )
    } != 0
    {
        return match last_errno() {
            libc::ENOENT | libc::ENOTDIR => Ok(None),
            e => Err(e),
        };
    }
    if (st.st_mode & libc::S_IFMT) == libc::S_IFLNK {
        return Ok(None);
    }
    Ok(Some(st))
}

pub fn fstat_fd(fd: i32) -> Result<libc::stat, i32> {
    let mut st: libc::stat = unsafe { zeroed() };
    if unsafe { libc::fstat(fd, &raw mut st) } == 0 {
        Ok(st)
    } else {
        Err(last_errno())
    }
}

/// Apply `SETATTR` directly to an open descriptor (`FATTR_FH` or opened without
/// following symlinks), returning the updated `stat` on success.
pub fn apply_setattr_fd(fd: i32, inp: &FuseSetattrIn, app_uid: u32) -> Result<libc::stat, i32> {
    if (inp.valid & FATTR_SIZE) != 0 && unsafe { libc::ftruncate(fd, inp.size as libc::off_t) } != 0
    {
        return Err(last_errno());
    }
    if (inp.valid & FATTR_MODE) != 0 {
        let mode = (inp.mode & 0o7777) as libc::mode_t;
        if unsafe { libc::fchmod(fd, mode) } != 0 {
            return Err(last_errno());
        }
    }
    if (inp.valid & (FATTR_UID | FATTR_GID)) != 0 {
        // Ownership inside the sandbox always stays app_uid:media_rw; ignore EPERM in non-root tests.
        let rc = unsafe { libc::fchown(fd, app_uid, MEDIA_RW) };
        if rc != 0 && last_errno() != libc::EPERM {
            return Err(last_errno());
        }
    }
    if (inp.valid & (FATTR_ATIME | FATTR_MTIME | FATTR_ATIME_NOW | FATTR_MTIME_NOW)) != 0 {
        let times = [
            timespec_for(
                inp.valid,
                FATTR_ATIME,
                FATTR_ATIME_NOW,
                inp.atime,
                inp.atimensec,
            ),
            timespec_for(
                inp.valid,
                FATTR_MTIME,
                FATTR_MTIME_NOW,
                inp.mtime,
                inp.mtimensec,
            ),
        ];
        if unsafe { libc::futimens(fd, times.as_ptr()) } != 0 {
            return Err(last_errno());
        }
    }
    fstat_fd(fd)
}

/// Apply path-based `SETATTR` by opening the target safely with `O_NOFOLLOW`
/// first so the final component can never follow a symlink.
pub fn apply_setattr_rel(
    upper_fd: i32,
    rel: &str,
    inp: &FuseSetattrIn,
    app_uid: u32,
) -> Result<libc::stat, i32> {
    if rel.is_empty() {
        return apply_setattr_fd(upper_fd, inp, app_uid);
    }
    let (parent, leaf) = open_parent(upper_fd, rel)?;
    let needs_write = (inp.valid & FATTR_SIZE) != 0;
    let flags = if needs_write {
        libc::O_WRONLY | libc::O_NOFOLLOW | libc::O_CLOEXEC
    } else {
        libc::O_RDONLY | libc::O_NONBLOCK | libc::O_NOFOLLOW | libc::O_CLOEXEC
    };
    let raw = unsafe { libc::openat(parent.as_raw_fd(), leaf.as_ptr(), flags) };
    if raw < 0 {
        return Err(last_errno());
    }
    let owned = unsafe { OwnedFd::from_raw_fd(raw) };
    apply_setattr_fd(owned.as_raw_fd(), inp, app_uid)
}

fn timespec_for(valid: u32, set_flag: u32, now_flag: u32, sec: u64, nsec: u32) -> libc::timespec {
    if (valid & now_flag) != 0 {
        libc::timespec {
            tv_sec: 0,
            tv_nsec: libc::UTIME_NOW,
        }
    } else if (valid & set_flag) != 0 {
        libc::timespec {
            tv_sec: sec as libc::time_t,
            tv_nsec: nsec as libc::c_long,
        }
    } else {
        libc::timespec {
            tv_sec: 0,
            tv_nsec: libc::UTIME_OMIT,
        }
    }
}
