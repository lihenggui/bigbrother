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
    os::fd::{IntoRawFd as _, OwnedFd},
    sync::{Arc, atomic::Ordering},
};

use rustix::{
    fs::{Mode, OFlags, SeekFrom, Stat, fdatasync, fstat, fsync, openat, seek},
    io::{Errno, fcntl_dupfd_cloexec, pread},
};

use super::{
    BrokerOpen, BrokerOpenJob, FileHandle, FsState,
    changes::Opened,
    photos::kind_of,
    upper::{FILE_MODE, apply_owner_mode, ensure_dirs, open_parent, stat_rel, write_at},
};
use crate::{
    sandbox::mediafs::{
        broker,
        protocol::{
            Device, FUSE_FSYNC_FDATASYNC, FuseCreateIn, FuseFlushIn, FuseFsyncIn, FuseInHeader,
            FuseLseekIn, FuseLseekOut, FuseOpenIn, FuseOpenOut, FuseReadIn, FuseReleaseIn,
            FuseWriteIn, FuseWriteOut, as_bytes, cstr_from_slice, entry_out_for, read_struct,
            reply_bytes, reply_err, reply_two,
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
        Origin::Shared => open_shared_node(dev, state, hdr.nodeid, hdr.unique, rel, inp.flags),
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
    state.dispatch_open(BrokerOpenJob {
        dev: dev.clone(),
        unique,
        ino,
        what: BrokerOpen::Media(item),
    });
}

fn open_shared_node(
    dev: &Device,
    state: &Arc<FsState>,
    ino: u64,
    unique: u64,
    rel: &str,
    flags: u32,
) {
    let flags = OFlags::from_bits_retain(flags);
    let mode = flags & OFlags::ACCMODE;
    let opened = if kind_of(rel).is_some() {
        if mode == OFlags::WRONLY {
            let name = state.shared.keep_photo(rel);
            name.and_then(|_name| state.open_known(rel, flags).map(Some))
        } else {
            let last_seen = state.node_of(ino).and_then(|node| node.shared());
            state.open_own_photo(rel, last_seen, flags)
        }
        .map(|opened| opened.map(|(file, known)| (file, Some(known))))
    } else if mode == OFlags::RDONLY {
        state
            .shared
            .open_file(rel, flags)
            .map(|file| Some((file, None)))
    } else {
        let opened = state.open_known(rel, flags);
        opened.map(|(file, known)| Some((file, Some(known))))
    };
    let Some(opened) = opened.transpose() else {
        state.dispatch_open(BrokerOpenJob {
            dev: dev.clone(),
            unique,
            ino,
            what: BrokerOpen::Shared(flags),
        });
        return;
    };
    match opened {
        Ok((fd, known)) => {
            let mut handle = FileHandle::new(ino, fd, Origin::Shared);
            handle.shared = known;
            publish_handle(dev, state, unique, handle);
        }
        Err(e) => reply_err(dev, unique, e),
    }
}

pub(super) fn complete_open(state: &FsState, job: BrokerOpenJob) {
    let (sock, uid, pkg) = (&state.broker_sock, state.app_uid, &state.pkg);
    let opened = match &job.what {
        BrokerOpen::Media(item) => broker::open_fd(sock, uid, pkg, item.kind, item.id)
            .map(|fd| FileHandle::new(job.ino, fd, Origin::Media)),
        BrokerOpen::Shared(flags) => open_without_location(state, job.ino, *flags),
    };
    match opened {
        Ok(handle) => publish_handle(&job.dev, state, job.unique, handle),
        Err(e) => reply_err(
            &job.dev,
            job.unique,
            Errno::from_io_error(&e).unwrap_or(Errno::ACCESS),
        ),
    }
}

/// Open a photo or video of another app: to be read through the media
/// provider, and written to as it is.
fn open_without_location(state: &FsState, ino: u64, flags: OFlags) -> std::io::Result<FileHandle> {
    let _names = state.shared.names.keep()?;
    let rel = state.node_of(ino).and_then(|node| node.rel);
    let rel = rel.ok_or(Errno::NOENT)?;
    let redacted = broker::open_shared(&state.broker_sock, state.app_uid, &state.pkg, &rel)?;
    let mut handle = FileHandle::new(ino, redacted, Origin::Shared);
    if flags & OFlags::ACCMODE != OFlags::RDONLY {
        let (file, known) = state.open_known(&rel, flags)?;
        handle.read_from = Some(std::mem::replace(&mut handle.fd, file));
        handle.shared = Some(known);
    }
    Ok(handle)
}

fn open_private_node(dev: &Device, state: &FsState, ino: u64, unique: u64, rel: &str, flags: u32) {
    // Strip O_CREAT/O_EXCL/O_DIRECT (kernel already handles page cache and creation).
    let clean_flags = OFlags::from_bits_retain(flags)
        .difference(OFlags::CREATE | OFlags::EXCL | OFlags::DIRECT | OFlags::APPEND)
        | OFlags::NOFOLLOW
        | OFlags::CLOEXEC;
    let opened = open_parent(&state.upper, rel)
        .and_then(|(parent, leaf)| openat(&parent, leaf, clean_flags, Mode::empty()));
    match opened {
        Ok(fd) => publish_handle(
            dev,
            state,
            unique,
            FileHandle::new(ino, fd, Origin::Private),
        ),
        Err(e) => reply_err(dev, unique, e),
    }
}

fn publish_handle(dev: &Device, state: &FsState, unique: u64, handle: FileHandle) {
    let fh = state.next_fh.fetch_add(1, Ordering::Relaxed);
    let ino = handle.ino;
    lock(&state.handles).insert(fh, handle);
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
    let shared = state.shared.holds(&rel);
    let flags = OFlags::from_bits_retain(inp.flags);
    let created = if shared {
        let created = state.create_shared(&rel, flags);
        created.map(|(file, known, stat, ino)| (file, Some(known), stat, ino))
    } else {
        let created = create_upper_file(state, parent_rel, &name, &rel, flags);
        created.map(|(file, stat)| {
            let (dev, ino) = (stat.st_dev, stat.st_ino);
            let key = NodeKey::Private { dev, ino };
            let ino = lock(&state.nodes).lookup_or_alloc(&rel, Origin::Private, key);
            (file, None, stat, ino)
        })
    };
    let (owned, known, st, ino) = match created {
        Ok(created) => created,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let origin = if shared {
        Origin::Shared
    } else {
        Origin::Private
    };
    let fh = state.next_fh.fetch_add(1, Ordering::Relaxed);
    let mut handle = FileHandle::new(ino, owned, origin);
    handle.changed = shared;
    handle.shared = known;
    lock(&state.handles).insert(fh, handle);
    lock(&state.nodes).add_open(ino);
    let attr = if shared {
        state.attr_for_shared(ino, &st)
    } else {
        state.attr_from_stat(ino, &st)
    };
    let entry = entry_out_for(ino, attr);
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
    in_flags: OFlags,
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
    let flags = in_flags.difference(OFlags::DIRECT | OFlags::APPEND)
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
    let fd = match readable(state, inp.fh) {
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
    let data = &payload[..want];
    // As the app has it open now. What it changed in memory comes without
    // flags, for the place it is in, so no descriptor here appends by itself.
    let appends = OFlags::from_bits_retain(inp.flags).contains(OFlags::APPEND);
    let written = writable(state, inp.fh).and_then(|(file, known)| {
        let offset = (!appends).then_some(inp.offset);
        match known {
            Some(known) => state.write_shared(&file, known, data, offset),
            None => write_at(&file, data, offset),
        }
    });
    match written {
        Ok(written) => {
            let out = FuseWriteOut {
                size: written as u32,
                padding: 0,
            };
            let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
        }
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

/// The storage may tell only as a file is closed that it could not keep all
/// of it, so the app is told as it closes one it wrote to.
pub(super) fn handle_flush(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseFlushIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let changed = match lock(&state.handles).get(&inp.fh) {
        Some(handle) if handle.changed => dup(&handle.fd).map(Some),
        _ => Ok(None),
    };
    match changed.and_then(|file| file.map_or(Ok(()), close)) {
        Ok(()) => {
            let _ = reply_bytes(dev, hdr.unique, &[]);
        }
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

/// Close `file`, telling what dropping it would not.
fn close(file: OwnedFd) -> rustix::io::Result<()> {
    // SAFETY: the descriptor is this function's own, and not used again.
    match unsafe { libc::close(file.into_raw_fd()) } {
        0 => Ok(()),
        _ => Err(Errno::from_io_error(&std::io::Error::last_os_error()).unwrap_or(Errno::IO)),
    }
}

pub(super) fn handle_lseek(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseLseekIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let fd = match readable(state, inp.fh) {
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
    if let Some(inp) = read_struct::<FuseReleaseIn>(body) {
        // Out of the condition below, which would keep the table locked.
        let handle = lock(&state.handles).remove(&inp.fh);
        if let Some(handle) = handle {
            release(state, handle);
        }
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

fn release(state: &FsState, handle: FileHandle) {
    let rel = state.node_of(handle.ino).and_then(|node| node.rel);
    lock(&state.nodes).remove_open(handle.ino);
    let (changed, known) = (handle.changed, handle.shared);
    // Closed first, for the media library to find the file as it is.
    drop(handle);
    match (rel, known) {
        (Some(rel), _) if changed => state.changed(rel),
        (None, Some(known)) => state.forget_deleted(known.id),
        _ => {}
    }
}

/// What the open file `fh` is read from.
fn readable(state: &FsState, fh: u64) -> rustix::io::Result<OwnedFd> {
    let (file, without_location, known) = {
        let handles = lock(&state.handles);
        let handle = handles.get(&fh).ok_or(Errno::BADF)?;
        let without_location = handle.read_from.as_ref().map(dup).transpose()?;
        (dup(&handle.fd)?, without_location, handle.shared)
    };
    match (without_location, known) {
        // Emptied since it was opened, it has only what the app wrote.
        (Some(_), Some(known)) if state.is_own(known.id, &file)? => Ok(file),
        (Some(redacted), _) => Ok(redacted),
        (None, _) => Ok(file),
    }
}

/// The open file `fh`, for the app to write to: a descriptor, and what is
/// known of it in a shared folder.
fn writable(state: &FsState, fh: u64) -> rustix::io::Result<(OwnedFd, Option<Opened>)> {
    let mut handles = lock(&state.handles);
    let handle = handles.get_mut(&fh).ok_or(Errno::BADF)?;
    if handle.origin == Origin::Media {
        return Err(Errno::ROFS);
    }
    handle.changed = handle.origin == Origin::Shared;
    Ok((dup(&handle.fd)?, handle.shared))
}

fn dup(fd: &OwnedFd) -> rustix::io::Result<OwnedFd> {
    fcntl_dupfd_cloexec(fd, 0)
}
