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

//! FUSE `LOOKUP`, `GETATTR`, and `SETATTR` handlers.

use std::os::fd::OwnedFd;

use rustix::{
    fs::{FileType, OFlags, Stat, fstat, futimens},
    io::{Errno, fcntl_dupfd_cloexec},
};

use super::{
    FsState,
    changes::Opened,
    upper::{apply_setattr_fd, apply_setattr_rel, set_times, stat_rel},
};
use crate::{
    sandbox::mediafs::{
        protocol::{
            Device, FATTR_FH, FATTR_SIZE, FUSE_GETATTR_FH, FuseAttr, FuseAttrOut, FuseGetattrIn,
            FuseInHeader, FuseSetattrIn, as_bytes, cstr_from_slice, entry_out_for, read_struct,
            reply_bytes, reply_err,
        },
        tree::{FileId, Node, Origin, join_rel},
    },
    sync::lock,
};

pub(super) fn handle_lookup(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(name) = cstr_from_slice(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    // The app's own files come before media of the same name, so finding one
    // does not depend on the snapshot, nor does what is in a shared folder.
    let in_shared = state.shared.holds(&rel);
    let mut resolved = if in_shared {
        state.resolve_rel(&rel, true)
    } else {
        state.resolve_private(&rel, true)
    };
    if !in_shared && matches!(resolved, Ok(None)) {
        // Refresh stale or uninitialized snapshots (bounded for non-root; non-blocking for uid 0).
        state.ensure_fresh(hdr.uid, false);
        resolved = state.resolve_rel(&rel, true);
    }
    if !in_shared && matches!(resolved, Ok(None)) && hdr.uid != 0 {
        state.ensure_fresh(hdr.uid, true);
        resolved = state.resolve_rel(&rel, true);
    }
    match resolved {
        Ok(Some((ino, attr))) => {
            if reply_bytes(dev, hdr.unique, as_bytes(&entry_out_for(ino, attr))).is_err() {
                lock(&state.nodes).forget(ino, 1);
            }
        }
        Ok(None) => reply_err(dev, hdr.unique, Errno::NOENT),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

pub(super) fn handle_getattr(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let fh_opt = read_struct::<FuseGetattrIn>(body)
        .filter(|inp| (inp.getattr_flags & FUSE_GETATTR_FH) != 0)
        .map(|inp| inp.fh);

    // Prefer descriptor-based fstat whenever the kernel supplies a file handle
    // or when a private node is open-unlinked (`node.rel == None`).
    if let Some(fh) = fh_opt
        && let Some(fd) = dup_handle_fd(state, fh)
    {
        match fstat(&fd) {
            Ok(st) => {
                let attr = if node.origin == Origin::Shared {
                    state.attr_for_shared(hdr.nodeid, &st)
                } else {
                    state.attr_from_stat(hdr.nodeid, &st)
                };
                reply_attr(dev, hdr.unique, attr);
                return;
            }
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        }
    }

    if hdr.nodeid == 1 {
        let attr = match stat_rel(&state.upper, "") {
            Ok(Some(st)) => state.attr_from_stat(1, &st),
            Ok(None) => state.attr_for_synthetic_dir(1),
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        };
        reply_attr(dev, hdr.unique, attr);
        return;
    }

    match node.origin {
        Origin::Private => getattr_private(dev, state, hdr.nodeid, hdr.unique, node.rel.as_deref()),
        Origin::Media => {
            state.ensure_fresh(hdr.uid, false);
            let Some(rel) = node.rel.as_deref() else {
                reply_err(dev, hdr.unique, Errno::NOENT);
                return;
            };
            let media = state.current_media();
            match media.files.get(rel) {
                Some(item) => reply_attr(dev, hdr.unique, state.attr_for_media(hdr.nodeid, item)),
                None => reply_err(dev, hdr.unique, Errno::NOENT),
            }
        }
        Origin::Shared => match find_shared(state, hdr.nodeid, &node) {
            Ok((st, _)) => reply_attr(dev, hdr.unique, state.attr_for_shared(hdr.nodeid, &st)),
            Err(e) => reply_err(dev, hdr.unique, e),
        },
        Origin::Synthetic => {
            state.ensure_fresh(hdr.uid, false);
            let media = state.current_media();
            if node
                .rel
                .as_deref()
                .is_some_and(|rel| media.dirs.contains_key(rel) || state.shared.leads(rel))
            {
                reply_attr(dev, hdr.unique, state.attr_for_synthetic_dir(hdr.nodeid));
            } else {
                reply_err(dev, hdr.unique, Errno::NOENT);
            }
        }
    }
}

fn getattr_private(dev: &Device, state: &FsState, ino: u64, unique: u64, rel: Option<&str>) {
    if let Some(rel) = rel {
        match stat_rel(&state.upper, rel) {
            Ok(Some(st)) => {
                reply_attr(dev, unique, state.attr_from_stat(ino, &st));
                return;
            }
            Ok(None) => {}
            Err(e) => {
                reply_err(dev, unique, e);
                return;
            }
        }
    }
    // Fall back to any live open descriptor for an unlinked private inode.
    if let Some(fd) = dup_any_handle_for_ino(state, ino) {
        match fstat(&fd) {
            Ok(st) => reply_attr(dev, unique, state.attr_from_stat(ino, &st)),
            Err(e) => reply_err(dev, unique, e),
        }
    } else {
        reply_err(dev, unique, Errno::NOENT);
    }
}

pub(super) fn handle_setattr(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseSetattrIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    if node.origin == Origin::Shared {
        setattr_shared(dev, state, hdr, &node, &inp);
        return;
    }
    if node.origin != Origin::Private {
        reply_err(dev, hdr.unique, Errno::ROFS);
        return;
    }

    // When the kernel specifies FATTR_FH (e.g. ftruncate / fchmod / futimens),
    // operate directly on that open descriptor so renaming over the path can
    // never truncate or modify the replacement file.
    let result = if (inp.valid & FATTR_FH) != 0 {
        match dup_handle_fd(state, inp.fh) {
            Some(fd) => apply_setattr_fd(&fd, &inp, state.app_uid),
            None => Err(Errno::BADF),
        }
    } else if let Some(rel) = node.rel.as_deref() {
        apply_setattr_rel(&state.upper, rel, &inp, state.app_uid)
    } else if let Some(fd) = dup_any_handle_for_ino(state, hdr.nodeid) {
        apply_setattr_fd(&fd, &inp, state.app_uid)
    } else {
        Err(Errno::NOENT)
    };

    match result {
        Ok(st) => reply_attr(dev, hdr.unique, state.attr_from_stat(hdr.nodeid, &st)),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

fn setattr_shared(
    dev: &Device,
    state: &FsState,
    hdr: &FuseInHeader,
    node: &Node,
    inp: &FuseSetattrIn,
) {
    match change_shared(state, hdr.nodeid, node, inp) {
        Ok(st) => {
            reply_attr(dev, hdr.unique, state.attr_for_shared(hdr.nodeid, &st));
            // The times of a directory are nothing to the media library.
            if let Some(rel) = &node.rel
                && FileType::from_raw_mode(st.st_mode) == FileType::RegularFile
            {
                state.changed(rel.clone());
            }
        }
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

/// Change the size and the times of a file in a shared folder. The owner and
/// the mode are the system's.
fn change_shared(
    state: &FsState,
    ino: u64,
    node: &Node,
    inp: &FuseSetattrIn,
) -> rustix::io::Result<Stat> {
    if inp.valid & FATTR_SIZE != 0 {
        let (file, known) = if inp.valid & FATTR_FH != 0 {
            // Never at its name in place of what is open: there may be
            // another file by now.
            open_to_write(state, inp.fh)?
        } else {
            let rel = node.rel.as_deref().ok_or(Errno::NOENT)?;
            let _name = state.shared.keep_photo(rel)?;
            state.open_known(rel, OFlags::WRONLY)?
        };
        state.resize_shared(&file, known, inp.size)?;
    }
    let (stat, open) = find_shared(state, ino, node)?;
    let Some(times) = set_times(inp) else {
        return Ok(stat);
    };
    match (open, node.rel.as_deref()) {
        (Some(file), _) => futimens(&file, &times)?,
        (None, Some(rel)) => state.shared.set_times(rel, &times)?,
        (None, None) => return Err(Errno::NOENT),
    }
    find_shared(state, ino, node).map(|(stat, _)| stat)
}

/// The file in a shared folder `node` stands for, with a descriptor of it if
/// it is only open: deleted, or replaced by another at its name.
fn find_shared(
    state: &FsState,
    ino: u64,
    node: &Node,
) -> rustix::io::Result<(Stat, Option<OwnedFd>)> {
    let at_name = match node.rel.as_deref() {
        Some(rel) => state.shared.stat(rel)?,
        None => None,
    };
    if let Some(stat) = at_name
        && node.shared() == Some(FileId::of(&stat))
    {
        return Ok((stat, None));
    }
    if let Some(file) = dup_any_handle_for_ino(state, ino)
        && let Ok(stat) = fstat(&file)
    {
        return Ok((stat, Some(file)));
    }
    at_name.map(|stat| (stat, None)).ok_or(Errno::NOENT)
}

/// A file in a shared folder that the app has open to write to.
fn open_to_write(state: &FsState, fh: u64) -> rustix::io::Result<(OwnedFd, Opened)> {
    let handles = lock(&state.handles);
    let handle = handles.get(&fh).ok_or(Errno::BADF)?;
    let known = handle.shared.ok_or(Errno::INVAL)?;
    Ok((fcntl_dupfd_cloexec(&handle.fd, 0)?, known))
}

fn dup_handle_fd(state: &FsState, fh: u64) -> Option<OwnedFd> {
    let handles = lock(&state.handles);
    handles
        .get(&fh)
        .and_then(|h| fcntl_dupfd_cloexec(&h.fd, 0).ok())
}

fn dup_any_handle_for_ino(state: &FsState, ino: u64) -> Option<OwnedFd> {
    let handles = lock(&state.handles);
    handles
        .values()
        .find(|h| h.ino == ino)
        .and_then(|h| fcntl_dupfd_cloexec(&h.fd, 0).ok())
}

fn reply_attr(dev: &Device, unique: u64, attr: FuseAttr) {
    let out = FuseAttrOut {
        attr_valid: 1,
        attr_valid_nsec: 0,
        dummy: 0,
        attr,
    };
    let _ = reply_bytes(dev, unique, as_bytes(&out));
}
