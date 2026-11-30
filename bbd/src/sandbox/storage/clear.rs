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

//! Selective and recursive deletion of user files inside isolated storage,
//! preserving `Android/` and standard top-level folders.

use std::io;

use serde::Serialize;

use crate::dir::{Dir, EntryKind};

use super::scan::{
    DevIno, MAX_DEPTH, MAX_VISITED, android_dir_id, is_android_entry, is_standard_dir,
    is_vanished_or_not_dir, open_parent, parse_rel_path, prune_empty_ancestors,
};

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct ClearResult {
    pub deleted: usize,
    pub freed_bytes: u64,
    pub truncated: bool,
    /// Set when an error stopped the operation after earlier files were deleted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub partial_error: Option<String>,
}

/// Delete either the selected relative paths or every user file inside `sandbox`,
/// keeping `Android/` and standard top-level directories intact.
pub fn clear_files(sandbox: &Dir, paths: Option<&[String]>) -> io::Result<ClearResult> {
    let mut result = ClearResult::default();
    let android = android_dir_id(sandbox)?;
    match paths {
        None => {
            if let Err(err) = clear_tree(sandbox, 0, android, &mut result) {
                if result.deleted > 0 {
                    result.partial_error = Some(err.to_string());
                } else {
                    return Err(err);
                }
            }
        }
        Some(list) => {
            // Validate every path before unlinking anything.
            let parsed: Vec<Vec<String>> = list
                .iter()
                .map(|rel| parse_rel_path(rel))
                .collect::<io::Result<_>>()?;
            for components in &parsed {
                if let Err(err) = clear_one(sandbox, components, android, &mut result) {
                    if result.deleted > 0 {
                        result.partial_error = Some(err.to_string());
                        break;
                    }
                    return Err(err);
                }
            }
        }
    }
    Ok(result)
}

fn clear_one(
    sandbox: &Dir,
    components: &[String],
    android: Option<DevIno>,
    result: &mut ClearResult,
) -> io::Result<()> {
    let Some((parent, name)) = open_parent(sandbox, components, android)? else {
        return Ok(());
    };
    let stat = match parent.stat_child(name) {
        Ok(stat) => stat,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    };
    let is_reg = stat.st_mode & libc::S_IFMT == libc::S_IFREG;
    if stat.st_mode & libc::S_IFMT == libc::S_IFDIR {
        return Ok(());
    }
    let size = if is_reg {
        u64::try_from(stat.st_size).unwrap_or(0)
    } else {
        0
    };
    match parent.unlink_file(name) {
        Ok(()) => {
            if is_reg {
                result.deleted += 1;
                result.freed_bytes = result.freed_bytes.saturating_add(size);
            }
            prune_empty_ancestors(sandbox, &components[..components.len() - 1], android);
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e),
    }
    Ok(())
}

fn clear_tree(
    dir: &Dir,
    depth: usize,
    android: Option<DevIno>,
    result: &mut ClearResult,
) -> io::Result<()> {
    if depth >= MAX_DEPTH {
        result.truncated = true;
        return Ok(());
    }
    let (entries, truncated) = dir.read_entries_bounded(MAX_VISITED)?;
    if truncated {
        result.truncated = true;
    }
    for entry in entries {
        if depth == 0 && is_android_entry(dir, &entry.cname, entry.name.as_deref(), android)? {
            continue;
        }
        match entry.kind {
            EntryKind::File { size, .. } => match dir.unlink_cstr(&entry.cname) {
                Ok(()) => {
                    result.deleted += 1;
                    result.freed_bytes = result.freed_bytes.saturating_add(size);
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                Err(e) => return Err(e),
            },
            EntryKind::Other => {
                // Safely remove symlinks or special files without following them.
                let _ = dir.unlink_cstr(&entry.cname);
            }
            EntryKind::Dir => {
                let child = match dir.open_child_cstr(&entry.cname) {
                    Ok(child) => child,
                    Err(e) if is_vanished_or_not_dir(&e) => continue,
                    Err(e) => return Err(e),
                };
                clear_tree(&child, depth + 1, android, result)?;
                let keep = depth == 0 && entry.name.as_deref().is_some_and(is_standard_dir);
                if !keep {
                    // Best-effort rmdir; leaves dir if a running app recreated a file inside.
                    let _ = dir.rmdir_child_cstr(&entry.cname);
                }
            }
        }
    }
    Ok(())
}
