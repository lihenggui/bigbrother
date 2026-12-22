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

//! FUSE directory & namespace mutation handlers (`MKDIR`, `UNLINK`, `RMDIR`,
//! `RENAME`, `OPENDIR`, `READDIR`, `READDIRPLUS`, `FSYNCDIR`, `RELEASEDIR`).

use std::{
    collections::HashSet,
    ffi::{CStr, CString},
    mem::size_of,
    os::fd::{AsRawFd as _, OwnedFd},
    sync::atomic::Ordering,
};

use super::{
    DirHandle, FsState,
    upper::{
        apply_owner_mode, dup_fd, ensure_dirs, last_errno, open_child_dir, open_dir_fresh,
        open_parent, stat_rel,
    },
};
use crate::{
    sandbox::mediafs::{
        protocol::{
            FUSE_READDIRPLUS, FUSE_RENAME, FuseDirent, FuseDirentPlus, FuseFsyncIn, FuseInHeader,
            FuseMkdirIn, FuseOpenOut, FuseReadIn, FuseReleaseIn, FuseRename2In, FuseRenameIn,
            align8, as_bytes, cstr_from_slice, entry_out_for, read_struct, reply_bytes, reply_err,
        },
        tree::join_rel,
    },
    sync::lock,
};

pub(super) fn handle_mkdir(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    if read_struct::<FuseMkdirIn>(body).is_none() {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    }
    let Some(name) = cstr_from_slice(&body[size_of::<FuseMkdirIn>()..]) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let dir_fd = match ensure_dirs(state.upper_fd.as_raw_fd(), parent_rel, state.app_uid) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let Ok(leaf) = CString::new(name.as_str()) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    if unsafe { libc::mkdirat(dir_fd.as_raw_fd(), leaf.as_ptr(), 0o2770) } != 0 {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    let created = match open_child_dir(dir_fd.as_raw_fd(), &name) {
        Ok(fd) => fd,
        Err(e) => {
            let _ =
                unsafe { libc::unlinkat(dir_fd.as_raw_fd(), leaf.as_ptr(), libc::AT_REMOVEDIR) };
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    if let Err(e) = apply_owner_mode(created.as_raw_fd(), state.app_uid, 0o2770) {
        drop(created);
        let _ = unsafe { libc::unlinkat(dir_fd.as_raw_fd(), leaf.as_ptr(), libc::AT_REMOVEDIR) };
        reply_err(dev, hdr.unique, e);
        return;
    }
    match state.resolve_rel(&rel, true) {
        Ok(Some((ino, attr))) => {
            if reply_bytes(dev, hdr.unique, as_bytes(&entry_out_for(ino, attr))).is_err() {
                lock(&state.nodes).forget(ino, 1);
            }
        }
        Ok(None) => reply_err(dev, hdr.unique, libc::EIO),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

pub(super) fn handle_unlink(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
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
    match stat_rel(state.upper_fd.as_raw_fd(), &rel) {
        Ok(Some(_)) => {}
        Ok(None) => {
            let err = if state.current_media().files.contains_key(&rel) {
                libc::EROFS
            } else {
                libc::ENOENT
            };
            reply_err(dev, hdr.unique, err);
            return;
        }
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    }
    let (dir_fd, leaf) = match open_parent(state.upper_fd.as_raw_fd(), &rel) {
        Ok(pair) => pair,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    if unsafe { libc::unlinkat(dir_fd.as_raw_fd(), leaf.as_ptr(), 0) } != 0 {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    // Detach path binding while preserving the inode for any open file descriptors.
    lock(&state.nodes).detach_path(&rel);
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_rmdir(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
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
    // The lookup before this can have found the app's own directory without a
    // refresh; what else is in it matters here.
    state.ensure_fresh(hdr.uid, false);
    let media = state.current_media();
    let has_media_children = media.dirs.get(&rel).is_some_and(|set| !set.is_empty());
    if has_media_children {
        reply_err(dev, hdr.unique, libc::ENOTEMPTY);
        return;
    }
    if media.dirs.contains_key(&rel) {
        reply_err(dev, hdr.unique, libc::EROFS);
        return;
    }
    let (dir_fd, leaf) = match open_parent(state.upper_fd.as_raw_fd(), &rel) {
        Ok(pair) => pair,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    if unsafe { libc::unlinkat(dir_fd.as_raw_fd(), leaf.as_ptr(), libc::AT_REMOVEDIR) } != 0 {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    lock(&state.nodes).detach_path(&rel);
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_rename(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some((newdir_ino, old_name, new_name)) = parse_rename(hdr.opcode, body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let (Some(old_parent), Some(new_parent)) =
        (state.node_of(hdr.nodeid), state.node_of(newdir_ino))
    else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let (Some(old_p), Some(new_p)) = (old_parent.rel.as_deref(), new_parent.rel.as_deref()) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let (Some(old_rel), Some(new_rel)) = (join_rel(old_p, &old_name), join_rel(new_p, &new_name))
    else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    if let Err(e) = validate_rename_targets(state, &old_rel, &new_rel) {
        reply_err(dev, hdr.unique, e);
        return;
    }
    let (old_dir, old_leaf) = match open_parent(state.upper_fd.as_raw_fd(), &old_rel) {
        Ok(pair) => pair,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let new_dir = match ensure_dirs(state.upper_fd.as_raw_fd(), new_p, state.app_uid) {
        Ok(fd) => fd,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    let Ok(new_leaf) = CString::new(new_name.as_str()) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    if unsafe {
        libc::renameat(
            old_dir.as_raw_fd(),
            old_leaf.as_ptr(),
            new_dir.as_raw_fd(),
            new_leaf.as_ptr(),
        )
    } != 0
    {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    // Preserve inode identity for source and descendants, detaching any replaced destination.
    lock(&state.nodes).rename_path(&old_rel, &new_rel);
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

fn parse_rename(opcode: u32, body: &[u8]) -> Option<(u64, String, String)> {
    let (newdir, rest) = if opcode == FUSE_RENAME {
        let inp = read_struct::<FuseRenameIn>(body)?;
        (inp.newdir, &body[size_of::<FuseRenameIn>()..])
    } else {
        let inp = read_struct::<FuseRename2In>(body)?;
        if inp.flags != 0 {
            return None;
        }
        (inp.newdir, &body[size_of::<FuseRename2In>()..])
    };
    let nul = rest.iter().position(|&b| b == 0)?;
    let old_name = std::str::from_utf8(&rest[..nul]).ok()?.to_owned();
    let new_name = cstr_from_slice(&rest[nul + 1..])?;
    Some((newdir, old_name, new_name))
}

fn validate_rename_targets(state: &FsState, old_rel: &str, new_rel: &str) -> Result<(), i32> {
    if stat_rel(state.upper_fd.as_raw_fd(), old_rel)?.is_none() {
        let media = state.current_media();
        return Err(
            if media.files.contains_key(old_rel) || media.dirs.contains_key(old_rel) {
                libc::EROFS
            } else {
                libc::ENOENT
            },
        );
    }
    let dst_upper_exists = stat_rel(state.upper_fd.as_raw_fd(), new_rel)?.is_some();
    if !dst_upper_exists {
        let media = state.current_media();
        if media.files.contains_key(new_rel) || media.dirs.contains_key(new_rel) {
            return Err(libc::EROFS);
        }
    }
    Ok(())
}

pub(super) fn handle_opendir(dev: i32, state: &FsState, hdr: &FuseInHeader) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    let Some(parent_rel) = node.rel.clone() else {
        reply_err(dev, hdr.unique, libc::ENOENT);
        return;
    };
    state.ensure_fresh(hdr.uid, false);

    let mut names = Vec::new();
    let mut seen = HashSet::new();
    let dir_fd = match open_dir_fresh(state.upper_fd.as_raw_fd(), &parent_rel) {
        Ok(fd) => {
            if let Ok(list_fd) = dup_fd(fd.as_raw_fd()) {
                collect_upper_names(list_fd, &mut seen, &mut names);
            }
            Some(fd)
        }
        Err(libc::ENOENT | libc::ENOTDIR) => None,
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    };
    if let Some(media_set) = state.current_media().dirs.get(&parent_rel) {
        for name in media_set {
            if seen.insert(name.clone()) {
                names.push(name.clone());
            }
        }
    }
    let fh = state.next_fh.fetch_add(1, Ordering::Relaxed);
    lock(&state.dir_handles).insert(
        fh,
        DirHandle {
            parent_rel,
            dir_fd,
            names,
        },
    );
    let out = FuseOpenOut {
        fh,
        open_flags: 0,
        backing_id: 0,
    };
    if reply_bytes(dev, hdr.unique, as_bytes(&out)).is_err() {
        lock(&state.dir_handles).remove(&fh);
    }
}

fn collect_upper_names(dir_fd: OwnedFd, seen: &mut HashSet<String>, out: &mut Vec<String>) {
    let raw = dir_fd.as_raw_fd();
    let dirp = unsafe { libc::fdopendir(raw) };
    if dirp.is_null() {
        return;
    }
    // fdopendir takes ownership of `raw`; prevent double-close.
    std::mem::forget(dir_fd);
    loop {
        let ent = unsafe { libc::readdir(dirp) };
        if ent.is_null() {
            break;
        }
        let name = unsafe { CStr::from_ptr((*ent).d_name.as_ptr()) }
            .to_string_lossy()
            .into_owned();
        if name != "." && name != ".." && seen.insert(name.clone()) {
            out.push(name);
        }
    }
    unsafe { libc::closedir(dirp) };
}

pub(super) fn handle_readdir(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseReadIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let plus = hdr.opcode == FUSE_READDIRPLUS;
    let max_size = (inp.size as usize).min(1024 * 1024);
    let header_len = if plus {
        size_of::<FuseDirentPlus>()
    } else {
        size_of::<FuseDirent>()
    };
    let min_entry_bytes = align8(header_len + 1);
    let max_entries = (max_size / min_entry_bytes).saturating_add(1);
    let (parent_rel, slice) = {
        let map = lock(&state.dir_handles);
        let Some(dh) = map.get(&inp.fh) else {
            reply_err(dev, hdr.unique, libc::EBADF);
            return;
        };
        let start = (inp.offset as usize).min(dh.names.len());
        let end = start.saturating_add(max_entries).min(dh.names.len());
        (dh.parent_rel.clone(), dh.names[start..end].to_vec())
    };
    let mut out = Vec::with_capacity(max_size.min(64 * 1024));
    let mut looked_up_inos = Vec::new();
    let base_idx = inp.offset as usize;

    for (offset, name) in slice.iter().enumerate() {
        let nb = name.as_bytes();
        let ent_size = align8(header_len + nb.len());
        if out.len() + ent_size > max_size {
            break;
        }
        let Some(child_rel) = join_rel(&parent_rel, name) else {
            continue;
        };
        let Ok(Some((ino, attr))) = state.resolve_rel(&child_rel, plus) else {
            continue;
        };
        if plus {
            looked_up_inos.push(ino);
        }
        let typ = if (attr.mode & libc::S_IFMT) == libc::S_IFDIR {
            libc::DT_DIR as u32
        } else {
            libc::DT_REG as u32
        };
        let dirent = FuseDirent {
            ino,
            off: (base_idx + offset + 1) as u64,
            namelen: nb.len() as u32,
            typ,
        };
        if plus {
            let dp = FuseDirentPlus {
                entry_out: entry_out_for(ino, attr),
                dirent,
            };
            out.extend_from_slice(as_bytes(&dp));
        } else {
            out.extend_from_slice(as_bytes(&dirent));
        }
        out.extend_from_slice(nb);
        out.resize(out.len() + (ent_size - (header_len + nb.len())), 0);
    }

    if reply_bytes(dev, hdr.unique, &out).is_err() && !looked_up_inos.is_empty() {
        let mut nodes = lock(&state.nodes);
        for ino in looked_up_inos {
            nodes.forget(ino, 1);
        }
    }
}

pub(super) fn handle_fsyncdir(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseFsyncIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let (dir_fd, parent_rel) = {
        let map = lock(&state.dir_handles);
        let Some(dh) = map.get(&inp.fh) else {
            reply_err(dev, hdr.unique, libc::EBADF);
            return;
        };
        let duped = match dh.dir_fd.as_ref() {
            Some(f) => match dup_fd(f.as_raw_fd()) {
                Ok(fd) => Some(fd),
                Err(e) => {
                    reply_err(dev, hdr.unique, e);
                    return;
                }
            },
            None => None,
        };
        (duped, dh.parent_rel.clone())
    };
    // If opened while synthetic and later materialized in upper, sync the backing dir now.
    let to_sync = match dir_fd {
        Some(fd) => Some(fd),
        None => match open_dir_fresh(state.upper_fd.as_raw_fd(), &parent_rel) {
            Ok(fd) => Some(fd),
            Err(libc::ENOENT | libc::ENOTDIR) => None,
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        },
    };
    if let Some(fd) = to_sync
        && unsafe { libc::fsync(fd.as_raw_fd()) } != 0
    {
        reply_err(dev, hdr.unique, last_errno());
        return;
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_releasedir(dev: i32, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    if let Some(inp) = read_struct::<FuseReleaseIn>(body) {
        lock(&state.dir_handles).remove(&inp.fh);
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}
