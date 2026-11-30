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

//! Safe fd-relative operations on sandbox storage directories.
//!
//! Every path component is walked through [`Dir`] with `O_NOFOLLOW` so
//! symlinks, FIFOs, or path-traversal names placed inside an app-writable
//! sandbox cannot trick root into touching files outside it.

use std::{
    ffi::CStr,
    fs, io,
    os::unix::fs::MetadataExt as _,
    path::Path,
    sync::atomic::{AtomicU64, Ordering},
};

use serde::Serialize;

use crate::dir::{Dir, EntryKind, has_read_lease, own_file, try_read_lease};

use super::super::dirs::STANDARD;

/// Maximum directory nesting walked inside an app's sandbox storage.
pub const MAX_DEPTH: usize = 16;

/// Maximum user files listed or summarized per sandbox in one pass.
pub const MAX_FILES: usize = 10_000;

/// Maximum directory entries inspected in one scan pass to bound memory/I/O.
pub const MAX_VISITED: usize = 20_000;

/// Maximum collision-avoidance suffixes tried before giving up (`name (1000).ext`).
const MAX_COLLISIONS: u32 = 1000;

/// Top-level media folders preserved on export so gallery apps group them naturally.
const MEDIA_FOLDERS: &[&str] = &["Pictures", "DCIM", "Movies", "Music"];

/// Subfolder under each real shared-storage root where exported files land.
const EXPORT_SUBFOLDER: &str = "BigBrother";

/// File mode applied to exported files on shared storage (`media_rw`).
const EXPORT_FILE_MODE: libc::mode_t = 0o660;

/// Directory mode applied to newly created export folders on shared storage.
const EXPORT_DIR_MODE: libc::mode_t = 0o2770;

static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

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

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct ExportResult {
    pub exported: usize,
    /// Source files removed from isolated storage (only when `--move` is set).
    pub removed: usize,
    /// Exported files left in isolated storage because exclusive move could not be guaranteed.
    pub kept: usize,
    pub skipped: usize,
    pub total_bytes: u64,
    pub truncated: bool,
    pub exported_paths: Vec<String>,
    /// Set when an error stopped the operation after earlier files already changed.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub partial_error: Option<String>,
}

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct ClearResult {
    pub deleted: usize,
    pub freed_bytes: u64,
    pub truncated: bool,
    /// Set when an error stopped the operation after earlier files were deleted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub partial_error: Option<String>,
}

type DevIno = (u64, u64);

#[derive(Clone, Copy, PartialEq, Eq)]
struct FileStamp {
    dev: u64,
    ino: u64,
    size: u64,
    mtime: i64,
    mtime_nsec: i64,
    ctime: i64,
    ctime_nsec: i64,
}

impl FileStamp {
    fn from_metadata(meta: &fs::Metadata) -> Self {
        Self {
            dev: meta.dev(),
            ino: meta.ino(),
            size: meta.size(),
            mtime: meta.mtime(),
            mtime_nsec: meta.mtime_nsec(),
            ctime: meta.ctime(),
            ctime_nsec: meta.ctime_nsec(),
        }
    }
}

/// Private `0700` staging directory created inside the keeper-owned `sandboxes`
/// root on the same filesystem so shared-storage writers cannot tamper with
/// staged exports or quarantined `--move` sources before publication.
struct StageDir<'a> {
    parent: &'a Dir,
    name: String,
    dir: Dir,
}

impl<'a> StageDir<'a> {
    fn create(parent: &'a Dir) -> io::Result<Self> {
        let pid = std::process::id();
        for _ in 0..32 {
            let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
            let name = format!(".bb_stage_{pid}_{seq}");
            match parent.make(&name) {
                Ok((dir, true)) => return Ok(Self { parent, name, dir }),
                Ok((_, false)) => continue,
                Err(e) => return Err(e),
            }
        }
        Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "could not create private export staging directory",
        ))
    }
}

impl Drop for StageDir<'_> {
    fn drop(&mut self) {
        // Best-effort removal once empty; any error during drop cannot be returned.
        let _ = self.parent.rmdir_child(&self.name);
    }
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

/// Export selected relative paths from `sandbox` into real shared storage under
/// `media` (`/data/media/<user>`), staging inside the keeper-owned `sandboxes`
/// root on the same filesystem.
pub fn export_files(
    sandbox: &Dir,
    sandboxes: &Dir,
    media: &Path,
    user: u32,
    package: &str,
    paths: &[String],
    move_files: bool,
) -> io::Result<ExportResult> {
    // Validate every requested path before touching disk so bad input cannot cause partial moves.
    let parsed: Vec<Vec<String>> = paths
        .iter()
        .map(|rel| parse_rel_path(rel))
        .collect::<io::Result<_>>()?;
    let safe_pkg = sanitize_dir_name(package)?;
    let media_dir = Dir::open(media)?;
    let media_stat = media_dir.stat()?;
    let owner = (media_stat.st_uid, media_stat.st_gid);
    let stage = StageDir::create(sandboxes)?;
    let android = android_dir_id(sandbox)?;
    let mut result = ExportResult::default();

    for components in &parsed {
        if let Err(err) = export_one(
            sandbox,
            &stage.dir,
            &media_dir,
            android,
            user,
            &safe_pkg,
            components,
            owner,
            move_files,
            &mut result,
        ) {
            if result.exported > 0 {
                result.partial_error = Some(err.to_string());
                break;
            }
            return Err(err);
        }
    }
    Ok(result)
}

#[allow(clippy::too_many_arguments)]
fn export_one(
    sandbox: &Dir,
    stage_dir: &Dir,
    media_dir: &Dir,
    android: Option<DevIno>,
    user: u32,
    safe_pkg: &str,
    components: &[String],
    owner: (u32, u32),
    move_files: bool,
    result: &mut ExportResult,
) -> io::Result<()> {
    let Some((src_dir, file_name)) = open_parent(sandbox, components, android)? else {
        result.skipped += 1;
        return Ok(());
    };
    let mut src_file = match src_dir.open_file_read(file_name) {
        Ok(file) => file,
        Err(e) if is_skippable_source(&e) => {
            result.skipped += 1;
            return Ok(());
        }
        Err(e) => return Err(e),
    };
    let dst_components = destination_rel(components, safe_pkg);
    let (dst_dir, created_parents, want_name) =
        open_export_parent(media_dir, &dst_components, owner.0, owner.1)?;

    let published = if move_files {
        export_with_move(
            sandbox,
            &src_dir,
            file_name,
            src_file,
            stage_dir,
            &dst_dir,
            &created_parents,
            want_name,
            owner,
            &components[..components.len() - 1],
            android,
        )?
    } else {
        let (final_name, bytes) =
            stage_and_publish(&mut src_file, stage_dir, &dst_dir, want_name, owner, false)?;
        MoveOutcome::Copied { final_name, bytes }
    };

    match published {
        MoveOutcome::Skipped => {
            result.skipped += 1;
            return Ok(());
        }
        MoveOutcome::Moved { final_name, bytes } => {
            result.removed += 1;
            record_exported(result, &dst_components, final_name, bytes, user);
        }
        MoveOutcome::Kept { final_name, bytes } => {
            result.kept += 1;
            record_exported(result, &dst_components, final_name, bytes, user);
        }
        MoveOutcome::Copied { final_name, bytes } => {
            record_exported(result, &dst_components, final_name, bytes, user);
        }
    }
    Ok(())
}

enum MoveOutcome {
    Moved { final_name: String, bytes: u64 },
    Kept { final_name: String, bytes: u64 },
    Copied { final_name: String, bytes: u64 },
    Skipped,
}

/// Move `src_dir/file_name` only when exclusive control of the inode can be
/// proven across copy, sync and publication; otherwise publish a synced copy
/// and leave the source untouched (`Kept`).
#[allow(clippy::too_many_arguments)]
fn export_with_move(
    sandbox: &Dir,
    src_dir: &Dir,
    file_name: &str,
    mut src_file: fs::File,
    stage_dir: &Dir,
    dst_dir: &Dir,
    created_parents: &[Dir],
    want_name: &str,
    owner: (u32, u32),
    ancestors: &[String],
    android: Option<DevIno>,
) -> io::Result<MoveOutcome> {
    let meta = src_file.metadata()?;
    if meta.nlink() != 1 || !try_read_lease(&src_file) {
        return publish_kept(
            &mut src_file,
            stage_dir,
            dst_dir,
            created_parents,
            want_name,
            owner,
        );
    }
    let tmp_src = alloc_stage_name("src");
    match src_dir.rename_noreplace_into(file_name, stage_dir, &tmp_src) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(MoveOutcome::Skipped),
        Err(e) if e.raw_os_error() == Some(libc::EXDEV) => {
            return publish_kept(
                &mut src_file,
                stage_dir,
                dst_dir,
                created_parents,
                want_name,
                owner,
            );
        }
        Err(e) => return Err(e),
    }

    let orig_id = (meta.dev(), meta.ino());
    let quarantined_matches = stage_dir
        .stat_child(&tmp_src)
        .is_ok_and(|st| (st.st_dev, st.st_ino) == orig_id);
    let after_q = src_file.metadata()?;
    if !quarantined_matches || after_q.nlink() != 1 || !has_read_lease(&src_file) {
        restore_quarantined(stage_dir, &tmp_src, src_dir, file_name);
        return publish_kept(
            &mut src_file,
            stage_dir,
            dst_dir,
            created_parents,
            want_name,
            owner,
        );
    }

    let before = FileStamp::from_metadata(&after_q);
    let staged = stage_and_publish(&mut src_file, stage_dir, dst_dir, want_name, owner, true);
    let (final_name, bytes) = match staged {
        Ok(ok) => ok,
        Err(e) => {
            restore_quarantined(stage_dir, &tmp_src, src_dir, file_name);
            return Err(e);
        }
    };
    if let Err(e) = sync_dirs(dst_dir, created_parents) {
        restore_quarantined(stage_dir, &tmp_src, src_dir, file_name);
        return Err(e);
    }
    let after = FileStamp::from_metadata(&src_file.metadata()?);
    let unchanged = after == before && bytes == before.size && has_read_lease(&src_file);
    drop(src_file);
    if !unchanged {
        restore_quarantined(stage_dir, &tmp_src, src_dir, file_name);
        return Ok(MoveOutcome::Kept { final_name, bytes });
    }
    // `tmp_src` lives in our `0700` staging dir with `nlink == 1` and an
    // unbroken read lease through copy and sync, so unlinking it cannot lose data.
    stage_dir.unlink_file(&tmp_src)?;
    prune_empty_ancestors(sandbox, ancestors, android);
    Ok(MoveOutcome::Moved { final_name, bytes })
}

fn publish_kept(
    src_file: &mut fs::File,
    stage_dir: &Dir,
    dst_dir: &Dir,
    created_parents: &[Dir],
    want_name: &str,
    owner: (u32, u32),
) -> io::Result<MoveOutcome> {
    let (final_name, bytes) =
        stage_and_publish(src_file, stage_dir, dst_dir, want_name, owner, true)?;
    sync_dirs(dst_dir, created_parents)?;
    Ok(MoveOutcome::Kept { final_name, bytes })
}

fn restore_quarantined(stage_dir: &Dir, tmp_src: &str, src_dir: &Dir, orig_name: &str) {
    if stage_dir
        .rename_noreplace_into(tmp_src, src_dir, orig_name)
        .is_ok()
    {
        return;
    }
    // If the app already created a new file at `orig_name`, put the original
    // back beside it under a non-colliding name so nothing is lost in `stage_dir`.
    let _ = publish_unique(stage_dir, tmp_src, src_dir, orig_name);
}

fn record_exported(
    result: &mut ExportResult,
    dst_components: &[String],
    final_name: String,
    bytes: u64,
    user: u32,
) {
    let mut exported_rel = dst_components[..dst_components.len() - 1].to_vec();
    exported_rel.push(final_name);
    result.exported += 1;
    result.total_bytes = result.total_bytes.saturating_add(bytes);
    result.exported_paths.push(format!(
        "/storage/emulated/{user}/{}",
        exported_rel.join("/")
    ));
}

/// Remove either all user files inside `sandbox` (`paths == None`) or only the
/// named relative paths, preserving `Android/` and top-level `STANDARD` dirs.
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

/// Compute destination components under `/data/media/<user>` for an exported file.
///
/// Media roots (`Pictures`, `DCIM`, `Movies`, `Music`) stay in their own gallery
/// roots under `BigBrother/<pkg>/`. All other paths keep their full relative
/// hierarchy under `Download/BigBrother/<pkg>/` so distinct source trees
/// (for example `Download/Documents` vs `Documents/report.pdf`) never collide.
pub fn destination_rel(components: &[String], safe_pkg: &str) -> Vec<String> {
    let top = components[0].as_str();
    let mut dst = Vec::with_capacity(components.len() + 3);
    if let Some(&canonical) = MEDIA_FOLDERS
        .iter()
        .find(|&&folder| folder.eq_ignore_ascii_case(top))
        && components.len() >= 2
    {
        dst.push(canonical.to_string());
        dst.push(EXPORT_SUBFOLDER.to_string());
        dst.push(safe_pkg.to_string());
        dst.extend(components[1..].iter().cloned());
    } else {
        dst.push("Download".to_string());
        dst.push(EXPORT_SUBFOLDER.to_string());
        dst.push(safe_pkg.to_string());
        dst.extend(components.iter().cloned());
    }
    dst
}

fn android_dir_id(sandbox: &Dir) -> io::Result<Option<DevIno>> {
    match sandbox.open_child("Android") {
        Ok(dir) => {
            let st = dir.stat()?;
            Ok(Some((st.st_dev, st.st_ino)))
        }
        Err(e) if is_vanished_or_not_dir(&e) => Ok(None),
        Err(e) => Err(e),
    }
}

fn is_android_entry(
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

fn is_standard_dir(name: &str) -> bool {
    STANDARD.iter().any(|s| s.eq_ignore_ascii_case(name))
}

fn open_parent<'a>(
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

fn open_export_parent<'a>(
    media_dir: &Dir,
    dst_components: &'a [String],
    uid: u32,
    gid: u32,
) -> io::Result<(Dir, Vec<Dir>, &'a str)> {
    let (file_name, dirs) = dst_components
        .split_last()
        .ok_or_else(|| invalid("empty destination"))?;
    let mut cur = media_dir.try_clone()?;
    let mut created_parents = Vec::new();
    for part in dirs {
        let (next, created) = cur.open_or_make_owned(part, uid, gid, EXPORT_DIR_MODE)?;
        if created {
            created_parents.push(cur);
        }
        cur = next;
    }
    Ok((cur, created_parents, file_name.as_str()))
}

fn stage_and_publish(
    src: &mut fs::File,
    stage_dir: &Dir,
    dst_dir: &Dir,
    want_name: &str,
    owner: (u32, u32),
    sync: bool,
) -> io::Result<(String, u64)> {
    let (tmp_name, mut tmp_file) = create_temp(stage_dir)?;
    let copied = (|| -> io::Result<u64> {
        let bytes = io::copy(src, &mut tmp_file)?;
        own_file(&tmp_file, owner.0, owner.1, EXPORT_FILE_MODE)?;
        if sync {
            tmp_file.sync_all()?;
        }
        Ok(bytes)
    })();
    drop(tmp_file);
    let bytes = match copied {
        Ok(bytes) => bytes,
        Err(e) => {
            // Best-effort cleanup of incomplete staging file.
            let _ = stage_dir.unlink_file(&tmp_name);
            return Err(e);
        }
    };
    match publish_unique(stage_dir, &tmp_name, dst_dir, want_name) {
        Ok(final_name) => Ok((final_name, bytes)),
        Err(e) => {
            // Best-effort cleanup if publishing failed.
            let _ = stage_dir.unlink_file(&tmp_name);
            Err(e)
        }
    }
}

fn alloc_stage_name(tag: &str) -> String {
    let pid = std::process::id();
    let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
    format!(".bb_{tag}_{pid}_{seq}.tmp")
}

fn create_temp(dir: &Dir) -> io::Result<(String, fs::File)> {
    for _ in 0..32 {
        let name = alloc_stage_name("export");
        match dir.create_file_excl(&name, EXPORT_FILE_MODE) {
            Ok(file) => return Ok((name, file)),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::new(
        io::ErrorKind::AlreadyExists,
        "could not allocate temporary export file",
    ))
}

fn publish_unique(
    stage_dir: &Dir,
    tmp_name: &str,
    dst_dir: &Dir,
    name: &str,
) -> io::Result<String> {
    match stage_dir.rename_noreplace_into(tmp_name, dst_dir, name) {
        Ok(()) => return Ok(name.to_string()),
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
        Err(e) => return Err(e),
    }
    let (stem, ext) = split_name(name);
    for n in 1..=MAX_COLLISIONS {
        let candidate = match ext {
            Some(ext) => format!("{stem} ({n}).{ext}"),
            None => format!("{stem} ({n})"),
        };
        match stage_dir.rename_noreplace_into(tmp_name, dst_dir, &candidate) {
            Ok(()) => return Ok(candidate),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::new(
        io::ErrorKind::AlreadyExists,
        "too many files with the same name at export destination",
    ))
}

fn sync_dirs(dst_dir: &Dir, created_parents: &[Dir]) -> io::Result<()> {
    dst_dir.sync_all()?;
    for parent in created_parents.iter().rev() {
        parent.sync_all()?;
    }
    Ok(())
}

fn split_name(name: &str) -> (&str, Option<&str>) {
    // Keep leading dot on hidden files (`.nomedia` has no extension).
    match name.rfind('.') {
        Some(dot) if dot > 0 && dot + 1 < name.len() => (&name[..dot], Some(&name[dot + 1..])),
        _ => (name, None),
    }
}

fn prune_empty_ancestors(sandbox: &Dir, dirs: &[String], android: Option<DevIno>) {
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

fn sanitize_dir_name(package: &str) -> io::Result<String> {
    if package.is_empty()
        || package == "."
        || package == ".."
        || package.contains('/')
        || package.contains('\0')
    {
        return Err(invalid("invalid package name"));
    }
    Ok(package.to_string())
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

fn is_vanished_or_not_dir(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound
        || matches!(e.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP))
}

fn is_skippable_source(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound
        || e.kind() == io::ErrorKind::InvalidInput
        || matches!(e.raw_os_error(), Some(libc::ELOOP | libc::EISDIR))
}

fn invalid(msg: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg)
}
