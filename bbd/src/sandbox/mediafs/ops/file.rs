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

//! FUSE file handlers: `OPEN`, `CREATE`, `READ`, `WRITE`, `LSEEK`, `FSYNC`, `RELEASE`.

use std::{
    ffi::CString,
    mem::size_of,
    os::fd::{AsRawFd as _, FromRawFd as _, OwnedFd},
    sync::atomic::Ordering,
};

use super::{
    BrokerOpenJob, FileHandle, FsState,
    upper::{dup_fd, ensure_dirs, fstat_fd, last_errno, open_parent, stat_rel},
};
use crate::{
    sandbox::{
        dirs::MEDIA_RW,
        mediafs::{
            broker,
            protocol::{
                FUSE_FSYNC_FDATASYNC, FuseCreateIn, FuseFsyncIn, FuseInHeader, FuseLseekIn,
                FuseLseekOut, FuseOpenIn, FuseOpenOut, FuseReadIn, FuseReleaseIn, FuseWriteIn,
                FuseWriteOut, as_bytes, cstr_from_slice, entry_out_for, read_struct, reply_bytes,
                reply_err, reply_two,
            },
            tree::{NodeKey, Origin, join_rel},
        },
    },
    sync::{lock, read},
};

pub(super) fn handle_open(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseOpenIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let Some(rel) = node.rel.as_deref() else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    match node.origin {
        Origin::Media => open_media_node(dev, state, hdr.nodeid, hdr.unique, rel, inp.flags),
        Origin::Private => open_private_node(dev, state, hdr.nodeid, hdr.unique, rel, inp.flags),
        Origin::Synthetic => reply_err(dev, hdr.unique, libc::EISDIR),
    }
}

fn open_media_node(dev: i32, state: &FsState, ino: u64, unique: u64, rel: &str, flags: u32) {
    let f = flags as i32;
    let acc = f & libc::O_ACCMODE;
    if acc != libc::O_RDONLY || (f & (libc::O_TRUNC | libc::O_APPEND | libc::O_CREAT)) != 0 {
        reply_err(dev, unique, libc::EROFS);
        return;
    }
    let item = read(&state.media).files.get(rel).cloned();
    let Some(item) = item else {
        reply_err(dev, unique, libc::ENOENT);
        return;
    };
    let job = BrokerOpenJob {
        dev,
        unique,
        ino,
        item,
    };
    let sender = lock(&state.open_tx).clone();
    if let Some(tx) = sender {
        if tx.try_send(job).is_err() {
            reply_err(dev, unique, libc::EAGAIN);
        }
    } else {
        complete_media_open(state, job);
    }
}

pub(super) fn complete_media_open(state: &FsState, job: BrokerOpenJob) {
    match broker::open_fd(
        &state.broker_sock,
        state.app_uid,
        &state.pkg,
        job.item.kind,
        job.item.id,
    ) {
        Ok(fd) => publish_handle(job.dev, state, job.unique, job.ino, fd, Origin::Media),
        Err(e) => reply_err(
            job.dev,
            job.unique,
            e.raw_os_error().unwrap_or(libc::EACCES),
        ),
    }
}

fn open_private_node(dev: i32, state: &FsState, ino: u64, unique: u64, rel: &str, flags: u32) {
    let (parent, leaf) = match open_parent(state.upper_fd.as_raw_fd(), rel) {
        Ok(pair) => pair,
        Err(e) => {
            reply_err(dev, unique, e);
            return;
        }
    };
    // Strip O_CREAT/O_EXCL/O_DIRECT (kernel already handles page cache and creation).
    let clean_flags = ((flags as i32) & !libc::O_CREAT & !libc::O_EXCL & !libc::O_DIRECT)
        | libc::O_NOFOLLOW
        | libc::O_CLOEXEC;
    let fd = unsafe { libc::openat(parent.as_raw_fd(), leaf.as_ptr(), clean_flags) };
    if fd < 0 {
        reply_err(dev, unique, last_errno());
        return;
    }
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    publish_handle(dev, state, unique, ino, owned, Origin::Private);
}

fn publish_handle(dev: i32, state: &FsState, unique: u64, ino: u64, fd: OwnedFd, origin: Origin) {
    let fh = state.next_fh.fetch_add(1, Ordering::Relaxed);
    lock(&state.handles).insert(fh, FileHandle { ino, fd, origin });
    lock(&state.nodes).add_open(ino);
    let out = FuseOpenOut {
        fh,
        open_flags: 0,
        backing_id: 0,
    };
    if reply_bytes(dev, unique, as_bytes(&out)).is_err() {
        lock(&state.handles).remove(&fh);
        lock(&state.nodes).remove_open(ino);
    }
}

pub(super) fn handle_create(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseCreateIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let Some(name) = cstr_from_slice(&body[size_of::<FuseCreateIn>()..]) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let (owned, st) = match create_upper_file(state, parent_rel, &name, &rel, inp.flags) {
        Ok(pair) => pair,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let key = NodeKey::Private {
        dev: st.st_dev,
        ino: st.st_ino,
    };
    let ino = lock(&state.nodes).lookup_or_alloc(&rel, Origin::Private, key);
    let fh = state.next_fh.fetch_add(1, Ordering::Relaxed);
    lock(&state.handles).insert(
        fh,
        FileHandle {
            ino,
            fd: owned,
            origin: Origin::Private,
        },
    );
    lock(&state.nodes).add_open(ino);
    let entry = entry_out_for(ino, state.attr_from_stat(ino, &st));
    let open_out = FuseOpenOut {
        fh,
        open_flags: 0,
        backing_id: 0,
    };
    if reply_two(dev, hdr.unique, as_bytes(&entry), as_bytes(&open_out)).is_err() {
        lock(&state.handles).remove(&fh);
        let mut nodes = lock(&state.nodes);
        nodes.remove_open(ino);
        nodes.forget(ino, 1);
    }
}

fn create_upper_file(
    state: &FsState,
    parent_rel: &str,
    name: &str,
    rel: &str,
    in_flags: u32,
) -> Result<(OwnedFd, libc::stat), i32> {
    // Upper layer wins if a private entry already exists; only an unshadowed lower media entry is EROFS.
    let upper_exists = stat_rel(state.upper_fd.as_raw_fd(), rel)?.is_some();
    if !upper_exists && read(&state.media).files.contains_key(rel) {
        return Err(libc::EROFS);
    }
    let dir_fd = ensure_dirs(state.upper_fd.as_raw_fd(), parent_rel, state.app_uid)?;
    let leaf = CString::new(name).map_err(|_| libc::EINVAL)?;
    let flags =
        ((in_flags as i32) & !libc::O_DIRECT) | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_CLOEXEC;
    let raw = unsafe { libc::openat(dir_fd.as_raw_fd(), leaf.as_ptr(), flags, 0o660) };
    if raw < 0 {
        return Err(last_errno());
    }
    let owned = unsafe { OwnedFd::from_raw_fd(raw) };
    if !upper_exists {
        // Explicit shared-storage mode independent of the daemon's umask.
        let _ = unsafe { libc::fchmod(owned.as_raw_fd(), 0o660) };
        let _ = unsafe { libc::fchown(owned.as_raw_fd(), state.app_uid, MEDIA_RW) };
    }
    let st = fstat_fd(owned.as_raw_fd())?;
    Ok((owned, st))
}

pub(super) fn handle_read(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseReadIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let fd = match dup_handle(state, inp.fh, false) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let size = (inp.size as usize).min(1024 * 1024);
    let mut data = vec![0u8; size];
    let mut total = 0usize;
    while total < size {
        let n = unsafe {
            libc::pread(
                fd.as_raw_fd(),
                data[total..].as_mut_ptr().cast(),
                size - total,
                (inp.offset + total as u64) as libc::off_t,
            )
        };
        if n < 0 {
            let err = last_errno();
            if err == libc::EINTR {
                continue;
            }
            if total > 0 {
                break;
            }
            reply_err(dev, hdr.unique, err);
            return;
        }
        if n == 0 {
            break;
        }
        total += n as usize;
    }
    let _ = reply_bytes(dev, hdr.unique, &data[..total]);
}

pub(super) fn handle_write(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseWriteIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let payload = &body[size_of::<FuseWriteIn>()..];
    let want = inp.size as usize;
    if want > payload.len() {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    }
    let fd = match dup_handle(state, inp.fh, true) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let mut written = 0usize;
    while written < want {
        let n = unsafe {
            libc::pwrite(
                fd.as_raw_fd(),
                payload[written..want].as_ptr().cast(),
                want - written,
                (inp.offset + written as u64) as libc::off_t,
            )
        };
        if n < 0 {
            let err = last_errno();
            if err == libc::EINTR {
                continue;
            }
            if written > 0 {
                break;
            }
            reply_err(dev, hdr.unique, err);
            return;
        }
        if n == 0 {
            break;
        }
        written += n as usize;
    }
    let out = FuseWriteOut {
        size: written as u32,
        padding: 0,
    };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}

pub(super) fn handle_lseek(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseLseekIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let fd = match dup_handle(state, inp.fh, false) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let off = unsafe { libc::lseek(fd.as_raw_fd(), inp.offset as libc::off_t, inp.whence as i32) };
    if off < 0 {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    let out = FuseLseekOut { offset: off as u64 };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}

pub(super) fn handle_fsync(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseFsyncIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let (fd, origin) = {
        let map = lock(&state.handles);
        match map.get(&inp.fh) {
            Some(h) => match dup_fd(h.fd.as_raw_fd()) {
                Ok(fd) => (fd, h.origin),
                Err(e) => {
                    reply_err(dev, hdr.unique, e);
                    return;
                }
            },
            None => {
                reply_err(dev, hdr.unique, libc::EBADF);
                return;
            }
        }
    };
    if origin == Origin::Media {
        let _ = reply_bytes(dev, hdr.unique, &[]);
        return;
    }
    let rc = if (inp.fsync_flags & FUSE_FSYNC_FDATASYNC) != 0 {
        unsafe { libc::fdatasync(fd.as_raw_fd()) }
    } else {
        unsafe { libc::fsync(fd.as_raw_fd()) }
    };
    if rc != 0 {
        reply_err(dev, hdr.unique, last_errno());
    } else {
        let _ = reply_bytes(dev, hdr.unique, &[]);
    }
}

pub(super) fn handle_release(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    if let Some(inp) = read_struct::<FuseReleaseIn>(body)
        && let Some(handle) = lock(&state.handles).remove(&inp.fh)
    {
        lock(&state.nodes).remove_open(handle.ino);
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

fn dup_handle(state: &FsState, fh: u64, require_writable: bool) -> Result<OwnedFd, i32> {
    let map = lock(&state.handles);
    match map.get(&fh) {
        Some(h) if require_writable && h.origin == Origin::Media => Err(libc::EROFS),
        Some(h) => dup_fd(h.fd.as_raw_fd()),
        None => Err(libc::EBADF),
    }
}
