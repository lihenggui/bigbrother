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

//! Safe fd-relative scanning, path validation and `Android/` protection for
//! sandbox storage directories.
//!
//! Every path component is walked through [`Dir`] with `O_NOFOLLOW` so
//! symlinks, FIFOs, or path-traversal names placed inside an app-writable
//! sandbox cannot trick root into touching files outside it.

use std::{ffi::CStr, io};

use serde::Serialize;

use crate::dir::{Dir, EntryKind};

use super::super::dirs::STANDARD;

/// Maximum directory nesting walked inside an app's sandbox storage.
pub const MAX_DEPTH: usize = 16;

/// Maximum user files listed or summarized per sandbox in one pass.
pub const MAX_FILES: usize = 10_000;

/// Maximum directory entries inspected in one scan pass to bound memory/I/O.
pub const MAX_VISITED: usize = 20_000;

pub(super) type DevIno = (u64, u64);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum FileKind {
    Image,
    Video,
    Audio,
    Document,
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct StorageFile {
    pub path: String,
    pub size: u64,
    pub modified_ts: i64,
    pub kind: FileKind,
}

#[derive(Debug, Default, PartialEq, Eq)]
pub struct ScanResult {
    pub files: Vec<StorageFile>,
    pub total_bytes: u64,
    pub truncated: bool,
    /// Entries omitted because their filenames are not valid UTF-8.
    pub omitted: usize,
}

/// Scan user files inside `sandbox`, excluding `Android/` and non-regular entries.
pub fn scan_sandbox(sandbox: &Dir) -> io::Result<ScanResult> {
    scan_sandbox_with_budget(sandbox, MAX_FILES, MAX_VISITED)
}

pub(crate) fn scan_sandbox_with_budget(
    sandbox: &Dir,
    max_files: usize,
    max_visited: usize,
) -> io::Result<ScanResult> {
    let mut out = ScanResult::default();
    let mut visited = 0usize;
    let android = android_dir_id(sandbox)?;
    walk_collect(
        sandbox,
        "",
        0,
        android,
        max_files,
        max_visited,
        &mut visited,
        &mut out,
    )?;
    out.files.sort_by(|a, b| {
        b.modified_ts
            .cmp(&a.modified_ts)
            .then_with(|| a.path.cmp(&b.path))
    });
    Ok(out)
}

#[allow(clippy::too_many_arguments)]
fn walk_collect(
    dir: &Dir,
    prefix: &str,
    depth: usize,
    android: Option<DevIno>,
    max_files: usize,
    max_visited: usize,
    visited: &mut usize,
    out: &mut ScanResult,
) -> io::Result<()> {
    if depth >= MAX_DEPTH {
        out.truncated = true;
        return Ok(());
    }
    let remaining = max_visited.saturating_sub(*visited);
    if remaining == 0 {
        out.truncated = true;
        return Ok(());
    }
    let (entries, dir_truncated) = dir.read_entries_bounded(remaining)?;
    *visited += entries.len();
    if dir_truncated {
        out.truncated = true;
    }
    for entry in entries {
        if out.files.len() >= max_files {
            out.truncated = true;
            return Ok(());
        }
        // `Android/{data,obb,media}` holds bind-mounted app-private directories.
        if depth == 0 && is_android_entry(dir, &entry.cname, entry.name.as_deref(), android)? {
            continue;
        }
        let Some(name) = entry.name.as_deref() else {
            out.omitted += 1;
            continue;
        };
        let rel = join_rel(prefix, name);
        match entry.kind {
            EntryKind::File { size, modified_ts } => {
                out.total_bytes = out.total_bytes.saturating_add(size);
                out.files.push(StorageFile {
                    kind: classify_kind(name),
                    path: rel,
                    size,
                    modified_ts,
                });
            }
            EntryKind::Dir => {
                let child = match dir.open_child_cstr(&entry.cname) {
                    Ok(child) => child,
                    // Vanished or swapped concurrently with a non-directory.
                    Err(e) if is_vanished_or_not_dir(&e) => continue,
                    Err(e) => return Err(e),
                };
                walk_collect(
                    &child,
                    &rel,
                    depth + 1,
                    android,
                    max_files,
                    max_visited,
                    visited,
                    out,
                )?;
            }
            EntryKind::Other => {}
        }
    }
    Ok(())
}

/// Validate a user-provided relative path inside a sandbox.
pub fn parse_rel_path(rel: &str) -> io::Result<Vec<String>> {
    if rel.is_empty() || rel.starts_with('/') || rel.ends_with('/') {
        return Err(invalid("relative path required"));
    }
    let parts: Vec<String> = rel.split('/').map(ToOwned::to_owned).collect();
    if parts.len() > MAX_DEPTH + 1 {
        return Err(invalid("path exceeds maximum depth"));
    }
    if parts
        .first()
        .is_some_and(|first| first.eq_ignore_ascii_case("Android"))
    {
        return Err(invalid(
            "Android directory is not part of isolated user storage",
        ));
    }
    for part in &parts {
        if part.is_empty() || part == "." || part == ".." || part.contains('\0') {
            return Err(invalid("invalid path component"));
        }
    }
    Ok(parts)
}

pub(super) fn android_dir_id(sandbox: &Dir) -> io::Result<Option<DevIno>> {
    match sandbox.open_child("Android") {
        Ok(dir) => {
            let st = dir.stat()?;
            Ok(Some((st.st_dev, st.st_ino)))
        }
        Err(e) if is_vanished_or_not_dir(&e) => Ok(None),
        Err(e) => Err(e),
    }
}

pub(super) fn is_android_entry(
    sandbox: &Dir,
    cname: &CStr,
    name: Option<&str>,
    android: Option<DevIno>,
) -> io::Result<bool> {
    if name.is_some_and(|n| n.eq_ignore_ascii_case("Android")) {
        return Ok(true);
    }
    let Some(want) = android else {
        return Ok(false);
    };
    let Ok(child) = sandbox.open_child_cstr(&cname.to_owned()) else {
        return Ok(false);
    };
    let st = child.stat()?;
    Ok((st.st_dev, st.st_ino) == want)
}

pub(super) fn is_standard_dir(name: &str) -> bool {
    STANDARD
        .iter()
        .any(|(standard, _)| standard.eq_ignore_ascii_case(name))
}

pub(super) fn open_parent<'a>(
    sandbox: &Dir,
    components: &'a [String],
    android: Option<DevIno>,
) -> io::Result<Option<(Dir, &'a str)>> {
    let (file_name, dirs) = components
        .split_last()
        .ok_or_else(|| invalid("empty path"))?;
    let mut cur = sandbox.try_clone()?;
    for (i, part) in dirs.iter().enumerate() {
        cur = match cur.open_child(part) {
            Ok(next) => next,
            Err(e) if is_vanished_or_not_dir(&e) => return Ok(None),
            Err(e) => return Err(e),
        };
        if i == 0
            && let Some(want) = android
        {
            let st = cur.stat()?;
            if (st.st_dev, st.st_ino) == want {
                return Err(invalid(
                    "Android directory is not part of isolated user storage",
                ));
            }
        }
    }
    Ok(Some((cur, file_name.as_str())))
}

pub(super) fn prune_empty_ancestors(sandbox: &Dir, dirs: &[String], android: Option<DevIno>) {
    for depth in (1..=dirs.len()).rev() {
        let slice = &dirs[..depth];
        let name = &slice[depth - 1];
        if depth == 1 && (name.eq_ignore_ascii_case("Android") || is_standard_dir(name)) {
            break;
        }
        let Ok(mut parent) = sandbox.try_clone() else {
            break;
        };
        let mut ok = true;
        for part in &slice[..depth - 1] {
            match parent.open_child(part) {
                Ok(next) => parent = next,
                Err(_) => {
                    ok = false;
                    break;
                }
            }
        }
        if depth == 1
            && let Some(want) = android
            && parent
                .open_child(name)
                .and_then(|d| d.stat())
                .is_ok_and(|st| (st.st_dev, st.st_ino) == want)
        {
            break;
        }
        if !ok || parent.rmdir_child(name).is_err() {
            break;
        }
    }
}

pub(super) fn is_vanished_or_not_dir(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound
        || matches!(e.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP))
}

pub(super) fn invalid(msg: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}

fn join_rel(prefix: &str, name: &str) -> String {
    if prefix.is_empty() {
        name.to_string()
    } else {
        format!("{prefix}/{name}")
    }
}

fn classify_kind(name: &str) -> FileKind {
    let ext = match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => ext.to_ascii_lowercase(),
        _ => return FileKind::Other,
    };
    match ext.as_str() {
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "heic" | "heif" | "bmp" | "avif" | "dng" => {
            FileKind::Image
        }
        "mp4" | "mkv" | "webm" | "mov" | "avi" | "3gp" | "m4v" => FileKind::Video,
        "mp3" | "m4a" | "ogg" | "opus" | "flac" | "wav" | "aac" | "amr" => FileKind::Audio,
        "pdf" | "txt" | "md" | "csv" | "json" | "xml" | "html" | "doc" | "docx" | "xls"
        | "xlsx" | "ppt" | "pptx" | "epub" | "rtf" => FileKind::Document,
        _ => FileKind::Other,
    }
}
