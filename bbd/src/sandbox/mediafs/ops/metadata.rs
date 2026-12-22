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

use std::os::fd::AsRawFd as _;

use super::{
    FsState,
    upper::{apply_setattr_fd, apply_setattr_rel, dup_fd, fstat_fd, stat_rel},
};
use crate::{
    sandbox::mediafs::{
        protocol::{
            FATTR_FH, FUSE_GETATTR_FH, FuseAttrOut, FuseGetattrIn, FuseInHeader, FuseSetattrIn,
            as_bytes, cstr_from_slice, entry_out_for, read_struct, reply_bytes, reply_err,
        },
        tree::{Origin, join_rel},
    },
    sync::lock,
};

pub(super) fn handle_lookup(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(name) = cstr_from_slice(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    // The app's own files come before media of the same name, so finding one
    // does not depend on the snapshot.
    let mut resolved = state.resolve_private(&rel, true);
    if matches!(resolved, Ok(None)) {
        // Refresh stale or uninitialized snapshots (bounded for non-root; non-blocking for uid 0).
        state.ensure_fresh(hdr.uid, false);
        resolved = state.resolve_rel(&rel, true);
    }
    if matches!(resolved, Ok(None)) && hdr.uid != 0 {
        state.ensure_fresh(hdr.uid, true);
        resolved = state.resolve_rel(&rel, true);
    }
    match resolved {
        Ok(Some((ino, attr))) => {
            if reply_bytes(dev, hdr.unique, as_bytes(&entry_out_for(ino, attr))).is_err() {
                lock(&state.nodes).forget(ino, 1);
            }
        }
        Ok(None) => reply_err(dev, hdr.unique, libc::ENOENT),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

pub(super) fn handle_getattr(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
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
        match fstat_fd(fd.as_raw_fd()) {
            Ok(st) => {
                let attr = state.attr_from_stat(hdr.nodeid, &st);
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
        let attr = match stat_rel(state.upper_fd.as_raw_fd(), "") {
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
                reply_err(dev, hdr.unique, libc::ENOENT);
                return;
            };
            let media = state.current_media();
            match media.files.get(rel) {
                Some(item) => reply_attr(dev, hdr.unique, state.attr_for_media(hdr.nodeid, item)),
                None => reply_err(dev, hdr.unique, libc::ENOENT),
            }
        }
        Origin::Synthetic => {
            state.ensure_fresh(hdr.uid, false);
            let media = state.current_media();
            if node
                .rel
                .as_deref()
                .is_some_and(|rel| media.dirs.contains_key(rel))
            {
                reply_attr(dev, hdr.unique, state.attr_for_synthetic_dir(hdr.nodeid));
            } else {
                reply_err(dev, hdr.unique, libc::ENOENT);
            }
        }
    }
}

fn getattr_private(dev: i32, state: &FsState, ino: u64, unique: u64, rel: Option<&str>) {
    if let Some(rel) = rel {
        match stat_rel(state.upper_fd.as_raw_fd(), rel) {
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
        match fstat_fd(fd.as_raw_fd()) {
            Ok(st) => reply_attr(dev, unique, state.attr_from_stat(ino, &st)),
            Err(e) => reply_err(dev, unique, e),
        }
    } else {
        reply_err(dev, unique, libc::ENOENT);
    }
}

pub(super) fn handle_setattr(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(inp) = read_struct::<FuseSetattrIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    if node.origin != Origin::Private {
        reply_err(dev, hdr.unique, libc::EROFS);
        return;
    }

    // When the kernel specifies FATTR_FH (e.g. ftruncate / fchmod / futimens),
    // operate directly on that open descriptor so renaming over the path can
    // never truncate or modify the replacement file.
    let result = if (inp.valid & FATTR_FH) != 0 {
        match dup_handle_fd(state, inp.fh) {
            Some(fd) => apply_setattr_fd(fd.as_raw_fd(), &inp, state.app_uid),
            None => Err(libc::EBADF),
        }
    } else if let Some(rel) = node.rel.as_deref() {
        apply_setattr_rel(state.upper_fd.as_raw_fd(), rel, &inp, state.app_uid)
    } else if let Some(fd) = dup_any_handle_for_ino(state, hdr.nodeid) {
        apply_setattr_fd(fd.as_raw_fd(), &inp, state.app_uid)
    } else {
        Err(libc::ENOENT)
    };

    match result {
        Ok(st) => reply_attr(dev, hdr.unique, state.attr_from_stat(hdr.nodeid, &st)),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

fn dup_handle_fd(state: &FsState, fh: u64) -> Option<std::os::fd::OwnedFd> {
    let handles = lock(&state.handles);
    handles.get(&fh).and_then(|h| dup_fd(h.fd.as_raw_fd()).ok())
}

fn dup_any_handle_for_ino(state: &FsState, ino: u64) -> Option<std::os::fd::OwnedFd> {
    let handles = lock(&state.handles);
    handles
        .values()
        .find(|h| h.ino == ino)
        .and_then(|h| dup_fd(h.fd.as_raw_fd()).ok())
}

fn reply_attr(dev: i32, unique: u64, attr: crate::sandbox::mediafs::protocol::FuseAttr) {
    let out = FuseAttrOut {
        attr_valid: 1,
        attr_valid_nsec: 0,
        dummy: 0,
        attr,
    };
    let _ = reply_bytes(dev, unique, as_bytes(&out));
}
