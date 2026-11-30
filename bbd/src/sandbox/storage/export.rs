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

//! Crash-safe export and move of files from isolated storage to shared storage.
//!
//! Exports stage through a private `0700` directory on the same filesystem as
//! `/data/media/<user>`. For `--move`, the original remains untouched in the
//! sandbox until the exported copy and its parent directories are synced to
//! disk, so a kill or power loss can never strand the only copy of a file.

use std::{
    fs, io,
    os::unix::fs::MetadataExt as _,
    path::Path,
    sync::atomic::{AtomicU64, Ordering},
};

use serde::Serialize;

use crate::dir::{Dir, has_read_lease, own_file, try_read_lease};

use super::scan::{
    DevIno, android_dir_id, invalid, open_parent, parse_rel_path, prune_empty_ancestors,
};

/// Maximum collision-avoidance suffixes tried before giving up (`name (1000).ext`).
const MAX_COLLISIONS: u32 = 1000;

/// Maximum UTF-8 byte length of a filename component on Linux/Android filesystems.
const MAX_NAME_BYTES: usize = 255;

/// Top-level media folders preserved on export so gallery apps group them naturally.
const MEDIA_FOLDERS: &[&str] = &["Pictures", "DCIM", "Movies", "Music"];

/// Subfolder under each real shared-storage root where exported files land.
const EXPORT_SUBFOLDER: &str = "BigBrother";

/// File mode applied to exported files on shared storage (`media_rw`).
const EXPORT_FILE_MODE: libc::mode_t = 0o660;

/// Directory mode applied to newly created export folders on shared storage.
const EXPORT_DIR_MODE: libc::mode_t = 0o2770;

static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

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

    /// Compare identity and data timestamps without `ctime`, which Linux bumps
    /// when `renameat2` moves the entry into our staging directory.
    fn same_content(&self, other: &Self) -> bool {
        self.dev == other.dev
            && self.ino == other.ino
            && self.size == other.size
            && self.mtime == other.mtime
            && self.mtime_nsec == other.mtime_nsec
    }
}

/// Private `0700` staging directory created inside the keeper-owned `sandboxes`
/// root on the same filesystem so shared-storage writers cannot tamper with
/// staged exports before publication.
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
}

/// Export `src_dir/file_name` durably first, then remove the source only when
/// exclusive control of the inode held unbroken from before copy through final
/// quarantine. Keeping the original in place until the export is synced ensures
/// a kill or power loss can never strand the only copy in `stage_dir`.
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
    let lease_taken = meta.nlink() == 1 && try_read_lease(&src_file);
    let before = FileStamp::from_metadata(&meta);

    // Publish and sync the exported copy while the source remains untouched.
    let (final_name, bytes) =
        stage_and_publish(&mut src_file, stage_dir, dst_dir, want_name, owner, true)?;
    sync_dirs(dst_dir, created_parents)?;

    if !lease_taken {
        return Ok(MoveOutcome::Kept { final_name, bytes });
    }
    let after = FileStamp::from_metadata(&src_file.metadata()?);
    let same_entry = src_dir
        .stat_child(file_name)
        .is_ok_and(|st| (st.st_dev, st.st_ino) == (before.dev, before.ino));
    if after != before || bytes != before.size || !same_entry || !has_read_lease(&src_file) {
        return Ok(MoveOutcome::Kept { final_name, bytes });
    }

    // Move the verified entry into our private staging dir so a concurrent
    // replacement cannot be unlinked, re-verify the lease, then unlink.
    let tmp_src = alloc_stage_name("src");
    match src_dir.rename_noreplace_into(file_name, stage_dir, &tmp_src) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound || e.raw_os_error() == Some(libc::EXDEV) => {
            return Ok(MoveOutcome::Kept { final_name, bytes });
        }
        Err(e) => return Err(e),
    }

    let quarantined_matches = stage_dir
        .stat_child(&tmp_src)
        .is_ok_and(|st| (st.st_dev, st.st_ino) == (before.dev, before.ino));
    let final_meta = src_file.metadata()?;
    let still_exclusive = quarantined_matches
        && final_meta.nlink() == 1
        && FileStamp::from_metadata(&final_meta).same_content(&before)
        && has_read_lease(&src_file);
    drop(src_file);
    if !still_exclusive {
        restore_quarantined(stage_dir, &tmp_src, src_dir, file_name);
        return Ok(MoveOutcome::Kept { final_name, bytes });
    }

    stage_dir.unlink_file(&tmp_src)?;
    prune_empty_ancestors(sandbox, ancestors, android);
    Ok(MoveOutcome::Moved { final_name, bytes })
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
        let candidate = numbered_name(stem, ext, n);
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

/// Build a collision-avoiding filename within `MAX_NAME_BYTES`, truncating
/// the stem (and extension if needed) on a valid UTF-8 boundary.
pub(super) fn numbered_name(stem: &str, ext: Option<&str>, n: u32) -> String {
    let suffix = format!(" ({n})");
    match ext {
        Some(ext) if suffix.len() + 1 + ext.len() < MAX_NAME_BYTES => {
            let max_stem = MAX_NAME_BYTES - suffix.len() - 1 - ext.len();
            let trimmed = &stem[..stem.floor_char_boundary(max_stem.min(stem.len()))];
            format!("{trimmed}{suffix}.{ext}")
        }
        Some(ext) => {
            let full = format!("{stem}.{ext}");
            let max_prefix = MAX_NAME_BYTES.saturating_sub(suffix.len());
            let trimmed = &full[..full.floor_char_boundary(max_prefix.min(full.len()))];
            format!("{trimmed}{suffix}")
        }
        None => {
            let max_stem = MAX_NAME_BYTES.saturating_sub(suffix.len());
            let trimmed = &stem[..stem.floor_char_boundary(max_stem.min(stem.len()))];
            format!("{trimmed}{suffix}")
        }
    }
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

fn is_skippable_source(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound
        || e.kind() == io::ErrorKind::InvalidInput
        || matches!(e.raw_os_error(), Some(libc::ELOOP | libc::EISDIR))
}
