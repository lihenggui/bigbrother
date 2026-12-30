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

use std::{collections::HashSet, mem::size_of, sync::atomic::Ordering};

use rustix::{
    fs::{self, renameat},
    io::Errno,
};

use super::{
    DirHandle, FsState,
    upper::{create_dir, ensure_dirs, errno, open_dir, open_parent, stat_rel},
};
use crate::{
    dir::Dir,
    sandbox::mediafs::{
        protocol::{
            Device, FUSE_READDIRPLUS, FUSE_RENAME, FuseDirent, FuseDirentPlus, FuseFsyncIn,
            FuseInHeader, FuseMkdirIn, FuseOpenOut, FuseReadIn, FuseReleaseIn, FuseRename2In,
            FuseRenameIn, align8, as_bytes, cstr_from_slice, entry_out_for, read_struct,
            reply_bytes, reply_err,
        },
        tree::join_rel,
    },
    sync::lock,
};

pub(super) fn handle_mkdir(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(parent) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(parent_rel) = parent.rel.as_deref() else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    if read_struct::<FuseMkdirIn>(body).is_none() {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    }
    let Some(name) = cstr_from_slice(&body[size_of::<FuseMkdirIn>()..]) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let Some(rel) = join_rel(parent_rel, &name) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    match stat_rel(&state.upper, &rel) {
        Ok(Some(_)) => {
            reply_err(dev, hdr.unique, Errno::EXIST);
            return;
        }
        Ok(None) => {
            let media = state.current_media();
            if media.files.contains_key(&rel) || media.dirs.contains_key(&rel) {
                reply_err(dev, hdr.unique, Errno::EXIST);
                return;
            }
        }
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    }
    let created = ensure_dirs(&state.upper, parent_rel, state.app_uid)
        .and_then(|parent| create_dir(&parent, &name, state.app_uid));
    if let Err(e) = created {
        reply_err(dev, hdr.unique, e);
        return;
    }
    match state.resolve_rel(&rel, true) {
        Ok(Some((ino, attr))) => {
            if reply_bytes(dev, hdr.unique, as_bytes(&entry_out_for(ino, attr))).is_err() {
                lock(&state.nodes).forget(ino, 1);
            }
        }
        Ok(None) => reply_err(dev, hdr.unique, Errno::IO),
        Err(e) => reply_err(dev, hdr.unique, e),
    }
}

pub(super) fn handle_unlink(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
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
    match stat_rel(&state.upper, &rel) {
        Ok(Some(_)) => {}
        Ok(None) => {
            let err = if state.current_media().files.contains_key(&rel) {
                Errno::ROFS
            } else {
                Errno::NOENT
            };
            reply_err(dev, hdr.unique, err);
            return;
        }
        Err(e) => {
            reply_err(dev, hdr.unique, e);
            return;
        }
    }
    let removed = open_parent(&state.upper, &rel)
        .and_then(|(parent, leaf)| parent.unlink_file(leaf).map_err(errno));
    if let Err(e) = removed {
        reply_err(dev, hdr.unique, e);
        return;
    }
    // Detach path binding while preserving the inode for any open file descriptors.
    lock(&state.nodes).detach_path(&rel);
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_rmdir(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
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
    // The lookup before this can have found the app's own directory without a
    // refresh; what else is in it matters here.
    state.ensure_fresh(hdr.uid, false);
    let media = state.current_media();
    let has_media_children = media.dirs.get(&rel).is_some_and(|set| !set.is_empty());
    if has_media_children {
        reply_err(dev, hdr.unique, Errno::NOTEMPTY);
        return;
    }
    if media.dirs.contains_key(&rel) {
        reply_err(dev, hdr.unique, Errno::ROFS);
        return;
    }
    let removed = open_parent(&state.upper, &rel)
        .and_then(|(parent, leaf)| parent.rmdir_child(leaf).map_err(errno));
    if let Err(e) = removed {
        reply_err(dev, hdr.unique, e);
        return;
    }
    lock(&state.nodes).detach_path(&rel);
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_rename(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some((newdir_ino, old_name, new_name)) = parse_rename(hdr.opcode, body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let (Some(old_parent), Some(new_parent)) =
        (state.node_of(hdr.nodeid), state.node_of(newdir_ino))
    else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let (Some(old_p), Some(new_p)) = (old_parent.rel.as_deref(), new_parent.rel.as_deref()) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let (Some(old_rel), Some(new_rel)) = (join_rel(old_p, &old_name), join_rel(new_p, &new_name))
    else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    if let Err(e) = validate_rename_targets(state, &old_rel, &new_rel) {
        reply_err(dev, hdr.unique, e);
        return;
    }
    let renamed = open_parent(&state.upper, &old_rel).and_then(|(old_dir, old_leaf)| {
        let new_dir = ensure_dirs(&state.upper, new_p, state.app_uid)?;
        renameat(&old_dir, old_leaf, &new_dir, &new_name)
    });
    if let Err(e) = renamed {
        reply_err(dev, hdr.unique, e);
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

fn validate_rename_targets(
    state: &FsState,
    old_rel: &str,
    new_rel: &str,
) -> rustix::io::Result<()> {
    if stat_rel(&state.upper, old_rel)?.is_none() {
        let media = state.current_media();
        return Err(
            if media.files.contains_key(old_rel) || media.dirs.contains_key(old_rel) {
                Errno::ROFS
            } else {
                Errno::NOENT
            },
        );
    }
    let dst_upper_exists = stat_rel(&state.upper, new_rel)?.is_some();
    if !dst_upper_exists {
        let media = state.current_media();
        if media.files.contains_key(new_rel) || media.dirs.contains_key(new_rel) {
            return Err(Errno::ROFS);
        }
    }
    Ok(())
}

pub(super) fn handle_opendir(dev: &Device, state: &FsState, hdr: &FuseInHeader) {
    let Some(node) = state.node_of(hdr.nodeid) else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    let Some(parent_rel) = node.rel.clone() else {
        reply_err(dev, hdr.unique, Errno::NOENT);
        return;
    };
    state.ensure_fresh(hdr.uid, false);

    let mut names = Vec::new();
    let mut seen = HashSet::new();
    let opened = open_dir(&state.upper, &parent_rel).and_then(|dir| {
        collect_upper_names(&dir, &mut seen, &mut names)?;
        Ok(dir)
    });
    let dir = match opened {
        Ok(dir) => Some(dir),
        Err(Errno::NOENT | Errno::NOTDIR) => None,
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
            dir,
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

/// The names in `dir`; an error while reading leaves out the rest.
fn collect_upper_names(
    dir: &Dir,
    seen: &mut HashSet<String>,
    out: &mut Vec<String>,
) -> rustix::io::Result<()> {
    // Opens the directory again, to read it from the first entry.
    for entry in fs::Dir::read_from(dir)?.map_while(Result::ok) {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name != "." && name != ".." && seen.insert(name.clone()) {
            out.push(name);
        }
    }
    Ok(())
}

pub(super) fn handle_readdir(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseReadIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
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
            reply_err(dev, hdr.unique, Errno::BADF);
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

pub(super) fn handle_fsyncdir(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseFsyncIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let (dir, parent_rel) = {
        let map = lock(&state.dir_handles);
        let Some(dh) = map.get(&inp.fh) else {
            reply_err(dev, hdr.unique, Errno::BADF);
            return;
        };
        let duped = match dh.dir.as_ref().map(Dir::try_clone).transpose() {
            Ok(dir) => dir,
            Err(e) => {
                reply_err(dev, hdr.unique, errno(e));
                return;
            }
        };
        (duped, dh.parent_rel.clone())
    };
    // If opened while synthetic and later materialized in upper, sync the backing dir now.
    let to_sync = match dir {
        Some(dir) => Some(dir),
        None => match open_dir(&state.upper, &parent_rel) {
            Ok(dir) => Some(dir),
            Err(Errno::NOENT | Errno::NOTDIR) => None,
            Err(e) => {
                reply_err(dev, hdr.unique, e);
                return;
            }
        },
    };
    if let Some(dir) = to_sync
        && let Err(e) = dir.sync_all()
    {
        reply_err(dev, hdr.unique, errno(e));
        return;
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}

pub(super) fn handle_releasedir(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    if let Some(inp) = read_struct::<FuseReleaseIn>(body) {
        lock(&state.dir_handles).remove(&inp.fh);
    }
    let _ = reply_bytes(dev, hdr.unique, &[]);
}
