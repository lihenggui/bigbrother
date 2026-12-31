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
    io,
    os::fd::{AsFd, AsRawFd as _, OwnedFd},
};

use rustix::{
    fs::{
        FileType, Gid, Mode, OFlags, Stat, Timespec, Timestamps, UTIME_NOW, UTIME_OMIT, Uid,
        fchmod, fchown, fstat, ftruncate, futimens, mkdirat, openat,
    },
    io::{Errno, Result, pwrite},
    process::geteuid,
};

use super::super::protocol::{
    FATTR_ATIME, FATTR_ATIME_NOW, FATTR_GID, FATTR_MODE, FATTR_MTIME, FATTR_MTIME_NOW, FATTR_SIZE,
    FATTR_UID, FuseSetattrIn,
};
use crate::{dir::Dir, sandbox::dirs::MEDIA_RW};

/// The modes of what is created in the upper layer, as shared storage has them.
pub const DIR_MODE: Mode = Mode::from_raw_mode(0o2770);
pub const FILE_MODE: Mode = Mode::from_raw_mode(0o660);

/// The error to answer a request with. One that is not the system's comes
/// from a name [`Dir`] refuses.
pub fn errno(error: io::Error) -> Errno {
    Errno::from_io_error(&error).unwrap_or(Errno::INVAL)
}

fn components(rel: &str) -> impl Iterator<Item = &str> {
    rel.split('/').filter(|part| !part.is_empty())
}

/// Open the directory `rel` under `upper`.
pub fn open_dir(upper: &Dir, rel: &str) -> Result<Dir> {
    let mut cur = upper.try_clone().map_err(errno)?;
    for part in components(rel) {
        cur = cur.open_child(part).map_err(errno)?;
    }
    Ok(cur)
}

/// Open the directory `rel` is in, and tell its name there.
pub fn open_parent<'a>(upper: &Dir, rel: &'a str) -> Result<(Dir, &'a str)> {
    let (parent, leaf) = rel.rsplit_once('/').unwrap_or(("", rel));
    if leaf.is_empty() {
        return Err(Errno::INVAL);
    }
    Ok((open_dir(upper, parent)?, leaf))
}

/// Apply shared-storage mode and ownership to a newly created upper-layer
/// descriptor. Propagates ownership errors when running as root; non-root unit
/// tests ignore `EPERM` from `fchown`.
pub fn apply_owner_mode(fd: impl AsFd, app_uid: u32, mode: Mode) -> Result<()> {
    fchmod(&fd, mode)?;
    match own(&fd, app_uid) {
        Err(Errno::PERM) if !geteuid().is_root() => Ok(()),
        result => result,
    }
}

fn own(fd: impl AsFd, app_uid: u32) -> Result<()> {
    fchown(
        fd,
        Some(Uid::from_raw(app_uid)),
        Some(Gid::from_raw(MEDIA_RW)),
    )
}

/// Create the directory `name` in `parent`, where nothing may have that name.
pub fn create_dir(parent: &Dir, name: &str, app_uid: u32) -> Result<Dir> {
    mkdirat(parent, name, DIR_MODE)?;
    let created = parent.open_child(name).map_err(errno).and_then(|dir| {
        apply_owner_mode(&dir, app_uid, DIR_MODE)?;
        Ok(dir)
    });
    if created.is_err() {
        // The first error is the one to report.
        let _ = parent.rmdir_child(name);
    }
    created
}

pub fn ensure_dirs(upper: &Dir, rel: &str, app_uid: u32) -> Result<Dir> {
    let mut cur = upper.try_clone().map_err(errno)?;
    for part in components(rel) {
        cur = match create_dir(&cur, part, app_uid) {
            Err(Errno::EXIST) => cur.open_child(part).map_err(errno)?,
            created => created?,
        };
    }
    Ok(cur)
}

/// Stat `rel` in the upper layer without following symlinks.
///
/// Returns `Ok(None)` only for expected absence (`ENOENT`/`ENOTDIR`) or a
/// disallowed symlink; operational failures (`EIO`, `EMFILE`, `EACCES`) are
/// propagated so they never silently expose a lower media entry.
pub fn stat_rel(upper: &Dir, rel: &str) -> Result<Option<Stat>> {
    if rel.is_empty() {
        return fstat(upper).map(Some);
    }
    let stat =
        open_parent(upper, rel).and_then(|(parent, leaf)| parent.stat_child(leaf).map_err(errno));
    match stat {
        Ok(st) if FileType::from_raw_mode(st.st_mode) == FileType::Symlink => Ok(None),
        Ok(st) => Ok(Some(st)),
        Err(Errno::NOENT | Errno::NOTDIR) => Ok(None),
        Err(e) => Err(e),
    }
}

/// Apply `SETATTR` directly to an open descriptor (`FATTR_FH` or opened without
/// following symlinks), returning the updated `stat` on success.
pub fn apply_setattr_fd(fd: impl AsFd, inp: &FuseSetattrIn, app_uid: u32) -> Result<Stat> {
    if (inp.valid & FATTR_SIZE) != 0 {
        ftruncate(&fd, inp.size)?;
    }
    if (inp.valid & FATTR_MODE) != 0 {
        let is_dir = FileType::from_raw_mode(fstat(&fd)?.st_mode) == FileType::Directory;
        // Strip setuid/sticky bits (and setgid on non-directories) so an
        // unprivileged app cannot set privileged mode bits via root FUSE.
        let mode = if is_dir {
            (inp.mode & 0o0777) | libc::S_ISGID
        } else {
            inp.mode & 0o0777
        };
        fchmod(&fd, Mode::from_raw_mode(mode as _))?;
    }
    if (inp.valid & (FATTR_UID | FATTR_GID)) != 0 {
        // Ownership inside the sandbox always stays app_uid:media_rw; ignore EPERM in non-root tests.
        match own(&fd, app_uid) {
            Ok(()) | Err(Errno::PERM) => {}
            Err(e) => return Err(e),
        }
    }
    if let Some(times) = set_times(inp) {
        futimens(&fd, &times)?;
    }
    fstat(&fd)
}

/// The times `SETATTR` asks to set, if any.
pub fn set_times(inp: &FuseSetattrIn) -> Option<Timestamps> {
    let any = FATTR_ATIME | FATTR_MTIME | FATTR_ATIME_NOW | FATTR_MTIME_NOW;
    (inp.valid & any != 0).then(|| Timestamps {
        last_access: timespec_for(
            inp.valid,
            FATTR_ATIME,
            FATTR_ATIME_NOW,
            inp.atime,
            inp.atimensec,
        ),
        last_modification: timespec_for(
            inp.valid,
            FATTR_MTIME,
            FATTR_MTIME_NOW,
            inp.mtime,
            inp.mtimensec,
        ),
    })
}

/// Apply path-based `SETATTR` by opening the target safely with `O_NOFOLLOW`
/// first so the final component can never follow a symlink.
pub fn apply_setattr_rel(
    upper: &Dir,
    rel: &str,
    inp: &FuseSetattrIn,
    app_uid: u32,
) -> Result<Stat> {
    if rel.is_empty() {
        return apply_setattr_fd(upper, inp, app_uid);
    }
    let (parent, leaf) = open_parent(upper, rel)?;
    let access = if (inp.valid & FATTR_SIZE) != 0 {
        OFlags::WRONLY
    } else {
        OFlags::RDONLY | OFlags::NONBLOCK
    };
    let flags = access | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    apply_setattr_fd(openat(&parent, leaf, flags, Mode::empty())?, inp, app_uid)
}

fn timespec_for(valid: u32, set_flag: u32, now_flag: u32, sec: u64, nsec: u32) -> Timespec {
    let (tv_sec, tv_nsec) = if (valid & now_flag) != 0 {
        (0, UTIME_NOW)
    } else if (valid & set_flag) != 0 {
        (sec as _, nsec.into())
    } else {
        (0, UTIME_OMIT)
    };
    Timespec { tv_sec, tv_nsec }
}

/// Write `data` at `offset`, or at the end without one, as much of it as
/// goes. Fails only if none does.
pub fn write_at(file: &OwnedFd, data: &[u8], offset: Option<u64>) -> Result<usize> {
    let mut written = 0;
    while written < data.len() {
        let rest = &data[written..];
        let wrote = match offset {
            Some(offset) => pwrite(file, rest, offset + written as u64),
            None => append(file, rest),
        };
        match wrote {
            Ok(0) => break,
            Ok(n) => written += n,
            Err(Errno::INTR) => {}
            Err(_) if written > 0 => break,
            Err(e) => return Err(e),
        }
    }
    Ok(written)
}

/// Write at the end of `file`, wherever another app has moved that to.
fn append(file: &OwnedFd, data: &[u8]) -> Result<usize> {
    const RWF_APPEND: libc::c_long = 0x10;
    let part = libc::iovec {
        iov_base: data.as_ptr().cast_mut().cast(),
        iov_len: data.len(),
    };
    let (parts, offset): (libc::c_long, libc::c_long) = (1, 0);
    // SAFETY: `part` covers `data`, which the kernel only reads.
    let written = unsafe {
        libc::syscall(
            libc::SYS_pwritev2,
            file.as_raw_fd(),
            &raw const part,
            parts,
            offset,
            offset,
            RWF_APPEND,
        )
    };
    usize::try_from(written).map_err(|_| errno(io::Error::last_os_error()))
}
