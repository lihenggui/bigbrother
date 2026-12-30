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
    mem::size_of,
    os::fd::OwnedFd,
    sync::{Arc, atomic::Ordering},
};

use rustix::{
    fs::{Mode, OFlags, SeekFrom, Stat, fdatasync, fstat, fsync, openat, seek},
    io::{Errno, fcntl_dupfd_cloexec, pread, pwrite},
};

use super::{
    BrokerOpenJob, FileHandle, FsState,
    upper::{FILE_MODE, apply_owner_mode, ensure_dirs, open_parent, stat_rel},
};
use crate::{
    sandbox::mediafs::{
        broker,
        protocol::{
            Device, FUSE_FSYNC_FDATASYNC, FuseCreateIn, FuseFsyncIn, FuseInHeader, FuseLseekIn,
            FuseLseekOut, FuseOpenIn, FuseOpenOut, FuseReadIn, FuseReleaseIn, FuseWriteIn,
            FuseWriteOut, as_bytes, cstr_from_slice, entry_out_for, read_struct, reply_bytes,
            reply_err, reply_two,
        },
        tree::{NodeKey, Origin, join_rel},
    },
    sync::lock,
};

pub(super) fn handle_open(dev: &Device, state: &Arc<FsState>, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseOpenIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let Some(rel) = node.rel.as_deref() else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    match node.origin {
        Origin::Media => open_media_node(dev, state, hdr.nodeid, hdr.unique, rel, inp.flags),
        Origin::Private => open_private_node(dev, state, hdr.nodeid, hdr.unique, rel, inp.flags),
        Origin::Synthetic => reply_err(dev, hdr.unique, Errno::ISDIR),
    }
}

fn open_media_node(
    dev: &Device,
    state: &Arc<FsState>,
    ino: u64,
    unique: u64,
    rel: &str,
    flags: u32,
) {
    let flags = OFlags::from_bits_retain(flags);
    if flags & OFlags::ACCMODE != OFlags::RDONLY
        || flags.intersects(OFlags::TRUNC | OFlags::APPEND | OFlags::CREATE)
    {
        reply_err(dev, unique, Errno::ROFS);
        return;
    }
    let item = state.current_media().files.get(rel).cloned();
    let Some(item) = item else {
        reply_err(dev, unique, Errno::NOENT);
        return;
    };
    state.dispatch_media_open(BrokerOpenJob {
        dev: dev.clone(),
        unique,
        ino,
        item,
    });
}

pub(super) fn complete_media_open(state: &FsState, job: BrokerOpenJob) {
    match broker::open_fd(
        &state.broker_sock,
        state.app_uid,
        &state.pkg,
        job.item.kind,
        job.item.id,
    ) {
        Ok(fd) => publish_handle(&job.dev, state, job.unique, job.ino, fd, Origin::Media),
        Err(e) => reply_err(
            &job.dev,
            job.unique,
            Errno::from_io_error(&e).unwrap_or(Errno::ACCESS),
        ),
    }
}

fn open_private_node(dev: &Device, state: &FsState, ino: u64, unique: u64, rel: &str, flags: u32) {
    // Strip O_CREAT/O_EXCL/O_DIRECT (kernel already handles page cache and creation).
    let clean_flags = OFlags::from_bits_retain(flags)
        .difference(OFlags::CREATE | OFlags::EXCL | OFlags::DIRECT)
        | OFlags::NOFOLLOW
        | OFlags::CLOEXEC;
    let opened = open_parent(&state.upper, rel)
        .and_then(|(parent, leaf)| openat(&parent, leaf, clean_flags, Mode::empty()));
    match opened {
        Ok(fd) => publish_handle(dev, state, unique, ino, fd, Origin::Private),
        Err(e) => reply_err(dev, unique, e),
    }
}

fn publish_handle(
    dev: &Device,
    state: &FsState,
    unique: u64,
    ino: u64,
    fd: OwnedFd,
    origin: Origin,
) {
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

pub(super) fn handle_create(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseCreateIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let Some(name) = cstr_from_slice(&body[size_of::<FuseCreateIn>()..]) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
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
) -> rustix::io::Result<(OwnedFd, Stat)> {
    // Upper layer wins if a private entry already exists; refuse to shadow a
    // lower synthetic directory or read-only media file.
    let upper_exists = stat_rel(&state.upper, rel)?.is_some();
    if !upper_exists {
        let media = state.current_media();
        if media.dirs.contains_key(rel) {
            return Err(Errno::ISDIR);
        }
        if media.files.contains_key(rel) {
            return Err(Errno::ROFS);
        }
    }
    let parent = ensure_dirs(&state.upper, parent_rel, state.app_uid)?;
    let flags = OFlags::from_bits_retain(in_flags).difference(OFlags::DIRECT)
        | OFlags::CREATE
        | OFlags::NOFOLLOW
        | OFlags::CLOEXEC;
    let file = openat(&parent, name, flags, FILE_MODE)?;
    if !upper_exists && let Err(e) = apply_owner_mode(&file, state.app_uid, FILE_MODE) {
        // The first error is the one to report.
        let _ = parent.unlink_file(name);
        return Err(e);
    }
    let st = fstat(&file)?;
    Ok((file, st))
}

pub(super) fn handle_read(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseReadIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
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
        match pread(&fd, &mut data[total..], inp.offset + total as u64) {
            Ok(0) => break,
            Ok(n) => total += n,
            Err(Errno::INTR) => {}
            Err(_) if total > 0 => break,
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        }
    }
    let _ = reply_bytes(dev, hdr.unique, &data[..total]);
}

pub(super) fn handle_write(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseWriteIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let payload = &body[size_of::<FuseWriteIn>()..];
    let want = inp.size as usize;
    if want > payload.len() {
        reply_err(dev, hdr.unique, Errno::INVAL);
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
        match pwrite(&fd, &payload[written..want], inp.offset + written as u64) {
            Ok(0) => break,
            Ok(n) => written += n,
            Err(Errno::INTR) => {}
            Err(_) if written > 0 => break,
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        }
    }
    let out = FuseWriteOut {
        size: written as u32,
        padding: 0,
    };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}

pub(super) fn handle_lseek(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseLseekIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let fd = match dup_handle(state, inp.fh, false) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    match seek_from(inp.whence, inp.offset).and_then(|to| seek(&fd, to)) {
        Ok(offset) => {
            let _ = reply_bytes(dev, hdr.unique, as_bytes(&FuseLseekOut { offset }));
        }
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

fn seek_from(whence: u32, offset: u64) -> rustix::io::Result<SeekFrom> {
    match whence as i32 {
        libc::SEEK_SET => Ok(SeekFrom::Start(offset)),
        libc::SEEK_CUR => Ok(SeekFrom::Current(offset as i64)),
        libc::SEEK_END => Ok(SeekFrom::End(offset as i64)),
        libc::SEEK_DATA => Ok(SeekFrom::Data(offset)),
        libc::SEEK_HOLE => Ok(SeekFrom::Hole(offset)),
        _ => Err(Errno::INVAL),
    }
}

pub(super) fn handle_fsync(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseFsyncIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let (fd, origin) = {
        let map = lock(&state.handles);
        match map.get(&inp.fh) {
            Some(h) => match fcntl_dupfd_cloexec(&h.fd, 0) {
                Ok(fd) => (fd, h.origin),
                Err(e) => {
                    reply_err(dev, hdr.unique, e);
                    return;
                }
            },
            None => {
                reply_err(dev, hdr.unique, Errno::BADF);
                return;
            }
        }
    };
    if origin == Origin::Media {
        let _ = reply_bytes(dev, hdr.unique, &[]);
        return;
    }
    let synced = if (inp.fsync_flags & FUSE_FSYNC_FDATASYNC) != 0 {
        fdatasync(&fd)
    } else {
        fsync(&fd)
    };
    match synced {
        Ok(()) => {
            let _ = reply_bytes(dev, hdr.unique, &[]);
        }
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

pub(super) fn handle_release(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    if let Some(inp) = read_struct::<FuseReleaseIn>(body)
        && let Some(handle) = lock(&state.handles).remove(&inp.fh)
    {
        lock(&state.nodes).remove_open(handle.ino);
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

fn dup_handle(state: &FsState, fh: u64, require_writable: bool) -> rustix::io::Result<OwnedFd> {
    let map = lock(&state.handles);
    match map.get(&fh) {
        Some(h) if require_writable && h.origin == Origin::Media => Err(Errno::ROFS),
        Some(h) => fcntl_dupfd_cloexec(&h.fd, 0),
        None => Err(Errno::BADF),
    }
}
