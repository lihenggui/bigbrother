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

//! Inspect, export and clear files stored inside apps' isolated storage.
//!
//! Runs directly in the CLI process against SQLite (read-only) and the
//! filesystem so large exports never stall the daemon's main loop.

mod clear;
mod export;
mod import;
mod scan;
#[cfg(test)]
mod tests;

use std::{
    collections::BTreeSet,
    io::{self, Write as _},
    path::{Path, PathBuf},
};

use anyhow::Context as _;
use serde::Serialize;

use crate::{
    dir::Dir,
    packages::user_of,
    store::{SandboxEntry, SandboxReader},
};

use super::dirs::{self, SandboxDir};

pub use clear::ClearResult;
pub use export::ExportResult;
pub use import::import_command;
pub use scan::StorageFile;

/// Map the default `/data/user_de` path to PID 1's view so CLI commands run
/// from an app's mount namespace still see other packages.
fn system_user_de(root: &Path) -> &Path {
    if root == Path::new(crate::dir::USER_DE) {
        Path::new(crate::dir::SYSTEM_USER_DE)
    } else {
        root
    }
}

/// Which files an export or clear command operates on.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Selection {
    All,
    Paths(Vec<String>),
}

#[derive(Debug, Default, PartialEq, Eq, Serialize)]
pub struct StorageSummary {
    pub apps: Vec<AppStorageSummary>,
    /// Android users whose credential-encrypted storage is currently locked.
    pub locked_users: Vec<u32>,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
pub struct AppStorageSummary {
    pub uid: u32,
    pub package: String,
    pub install_id: String,
    pub enabled: bool,
    pub file_count: usize,
    pub total_bytes: u64,
    pub truncated: bool,
    pub omitted: usize,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
pub struct StorageListing {
    pub can_import: bool,
    pub uid: u32,
    pub package: String,
    pub install_id: String,
    pub enabled: bool,
    pub total_bytes: u64,
    pub truncated: bool,
    pub omitted: usize,
    pub files: Vec<StorageFile>,
}

/// CLI entrypoint for `bbd sandbox storage summary`.
pub fn summary_command(db: &Path, user: Option<u32>, json: bool) -> anyhow::Result<()> {
    let reader = SandboxReader::open(db)?;
    let out = summary(&reader, user, &default_media, &Dir::is_fscrypt_locked, 0)?;
    if json {
        println!("{}", serde_json::to_string(&out)?);
        return Ok(());
    }
    let mut stdout = io::stdout().lock();
    if out.apps.is_empty() && out.locked_users.is_empty() {
        writeln!(stdout, "No isolated storage entries.")?;
        return Ok(());
    }
    let mut any_truncated = false;
    let mut total_omitted = 0usize;
    if !out.apps.is_empty() {
        writeln!(
            stdout,
            "{:<10} {:<8} {:<10} PACKAGE",
            "UID", "FILES", "BYTES"
        )?;
        for app in &out.apps {
            any_truncated |= app.truncated;
            total_omitted = total_omitted.saturating_add(app.omitted);
            writeln!(
                stdout,
                "{:<10} {:<8} {:<10} {}",
                app.uid, app.file_count, app.total_bytes, app.package
            )?;
        }
    }
    if any_truncated {
        writeln!(
            stdout,
            "Warning: one or more apps exceeded the scan limit; totals may be incomplete."
        )?;
    }
    if total_omitted > 0 {
        writeln!(
            stdout,
            "Warning: {total_omitted} entry(ies) with non-UTF-8 names were omitted."
        )?;
    }
    for locked in &out.locked_users {
        writeln!(stdout, "Storage locked for user {locked}.")?;
    }
    Ok(())
}

/// CLI entrypoint for `bbd sandbox storage list`.
pub fn list_command(
    db: &Path,
    package: &str,
    user: u32,
    uid: Option<u32>,
    install_id: Option<&str>,
    json: bool,
) -> anyhow::Result<()> {
    let reader = SandboxReader::open(db)?;
    let listing = list(
        &reader,
        package,
        user,
        uid,
        install_id,
        &default_media,
        &Dir::is_fscrypt_locked,
        Some(Path::new(crate::dir::USER_DE)),
        0,
    )?;
    if json {
        println!("{}", serde_json::to_string(&listing)?);
        return Ok(());
    }
    let mut stdout = io::stdout().lock();
    if listing.files.is_empty() {
        writeln!(stdout, "No files in isolated storage.")?;
    } else {
        for file in &listing.files {
            writeln!(stdout, "{:>10}  {}", file.size, file.path)?;
        }
    }
    write_scan_warnings(&mut stdout, listing.truncated, listing.omitted, "listing")?;
    Ok(())
}

/// CLI entrypoint for `bbd sandbox storage export`.
#[allow(clippy::too_many_arguments)]
pub fn export_command(
    db: &Path,
    package: &str,
    user: u32,
    uid: Option<u32>,
    install_id: Option<&str>,
    selection: Selection,
    move_files: bool,
    json: bool,
) -> anyhow::Result<()> {
    let reader = SandboxReader::open(db)?;
    let result = export(
        &reader,
        package,
        user,
        uid,
        install_id,
        selection,
        move_files,
        &default_media,
        &Dir::is_fscrypt_locked,
        Some(Path::new(crate::dir::USER_DE)),
        0,
    )?;
    if json {
        println!("{}", serde_json::to_string(&result)?);
        return Ok(());
    }
    let mut stdout = io::stdout().lock();
    writeln!(
        stdout,
        "Exported {} file(s) ({} bytes), removed {}, kept {}, skipped {}.",
        result.exported, result.total_bytes, result.removed, result.kept, result.skipped
    )?;
    if result.truncated {
        writeln!(
            stdout,
            "Warning: export truncated at scan limit; more files remain in isolated storage."
        )?;
    }
    if let Some(err) = result.partial_error {
        anyhow::bail!("{err}");
    }
    Ok(())
}

/// CLI entrypoint for `bbd sandbox storage clear`.
pub fn clear_command(
    db: &Path,
    package: &str,
    user: u32,
    uid: Option<u32>,
    install_id: Option<&str>,
    selection: Selection,
    json: bool,
) -> anyhow::Result<()> {
    let reader = SandboxReader::open(db)?;
    let result = clear(
        &reader,
        package,
        user,
        uid,
        install_id,
        selection,
        &default_media,
        &Dir::is_fscrypt_locked,
        Some(Path::new(crate::dir::USER_DE)),
        0,
    )?;
    if json {
        println!("{}", serde_json::to_string(&result)?);
        return Ok(());
    }
    let mut stdout = io::stdout().lock();
    writeln!(
        stdout,
        "Deleted {} file(s) ({} bytes).",
        result.deleted, result.freed_bytes
    )?;
    if result.truncated {
        writeln!(
            stdout,
            "Warning: clear truncated at scan limit; more files remain in isolated storage."
        )?;
    }
    if let Some(err) = result.partial_error {
        anyhow::bail!("{err}");
    }
    Ok(())
}

/// Read a JSON array of exact relative file paths from `stdin`.
///
/// JSON preserves carriage returns, newlines, and arbitrary UTF-8 filenames
/// losslessly so selections from `list --json` never shift to another file.
pub fn read_paths_json_from_stdin() -> anyhow::Result<Vec<String>> {
    read_paths_json(io::stdin().lock())
}

pub(crate) fn read_paths_json(reader: impl io::Read) -> anyhow::Result<Vec<String>> {
    serde_json::from_reader(reader).context("reading JSON array of relative paths from stdin")
}

fn write_scan_warnings(
    out: &mut impl io::Write,
    truncated: bool,
    omitted: usize,
    op: &str,
) -> io::Result<()> {
    if truncated {
        writeln!(
            out,
            "Warning: {op} truncated at scan limit; more files remain in isolated storage."
        )?;
    }
    if omitted > 0 {
        writeln!(
            out,
            "Warning: {omitted} entry(ies) with non-UTF-8 names were omitted."
        )?;
    }
    Ok(())
}

fn default_media(user: u32) -> PathBuf {
    PathBuf::from(format!("/data/media/{user}"))
}

pub(crate) fn summary(
    reader: &SandboxReader,
    user_filter: Option<u32>,
    media_for: &dyn Fn(u32) -> PathBuf,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
    keeper: u32,
) -> anyhow::Result<StorageSummary> {
    let mut apps = Vec::new();
    let mut locked = BTreeSet::new();
    let mut seen = BTreeSet::new();
    for entry in reader.sandbox_entries()? {
        seen.insert((entry.uid, entry.install_id.clone()));
        summarize_entry(
            entry,
            false,
            user_filter,
            media_for,
            is_locked,
            keeper,
            &mut apps,
            &mut locked,
        )?;
    }
    // Include retired installations whose isolated storage still holds files
    // after their UID was reused, so users can still recover or clear them.
    for entry in reader.sandbox_retired_entries()? {
        if !seen.insert((entry.uid, entry.install_id.clone())) {
            continue;
        }
        summarize_entry(
            entry,
            true,
            user_filter,
            media_for,
            is_locked,
            keeper,
            &mut apps,
            &mut locked,
        )?;
    }
    Ok(StorageSummary {
        apps,
        locked_users: locked.into_iter().collect(),
    })
}

#[allow(clippy::too_many_arguments)]
fn summarize_entry(
    entry: SandboxEntry,
    require_content: bool,
    user_filter: Option<u32>,
    media_for: &dyn Fn(u32) -> PathBuf,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
    keeper: u32,
    apps: &mut Vec<AppStorageSummary>,
    locked: &mut BTreeSet<u32>,
) -> anyhow::Result<()> {
    let user = user_of(entry.uid);
    if user_filter.is_some_and(|want| want != user) {
        return Ok(());
    }
    let media = media_for(user);
    match dirs::open_sandbox_state_with(
        &media,
        keeper,
        entry.uid,
        &generation_of(&entry),
        is_locked,
    )
    .context("opening isolated storage")?
    {
        SandboxDir::Open { sandbox, .. } => {
            let scan = scan::scan_sandbox(&sandbox).context("scanning isolated storage")?;
            let has_content = !scan.files.is_empty() || scan.omitted > 0 || scan.truncated;
            if require_content && !has_content {
                return Ok(());
            }
            apps.push(AppStorageSummary {
                uid: entry.uid,
                package: entry.package,
                install_id: entry.install_id,
                enabled: entry.enabled,
                file_count: scan.files.len(),
                total_bytes: scan.total_bytes,
                truncated: scan.truncated,
                omitted: scan.omitted,
            });
        }
        SandboxDir::Absent => {}
        SandboxDir::Locked => {
            locked.insert(user);
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn list(
    reader: &SandboxReader,
    package: &str,
    user: u32,
    uid_filter: Option<u32>,
    install_id_filter: Option<&str>,
    media_for: &dyn Fn(u32) -> PathBuf,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
    user_data: Option<&Path>,
    keeper: u32,
) -> anyhow::Result<StorageListing> {
    let entry = resolve_entry(
        reader,
        package,
        user,
        uid_filter,
        install_id_filter,
        user_data,
    )?;
    let media = media_for(user);
    let Some((sandbox, _)) = open_unlocked(&media, keeper, &entry, is_locked)? else {
        return Ok(StorageListing {
            can_import: false,
            uid: entry.uid,
            package: entry.package,
            install_id: entry.install_id,
            enabled: entry.enabled,
            total_bytes: 0,
            truncated: false,
            omitted: 0,
            files: Vec::new(),
        });
    };
    let scan = scan::scan_sandbox(&sandbox).context("listing isolated storage")?;
    let can_import = entry.package == package
        && import::available(reader, &entry)?
        && user_data.is_some_and(|root| {
            // A missing or unreadable cookie makes this a read-only listing.
            dirs::matches_install(system_user_de(root), package, entry.uid, &entry.install_id)
                .unwrap_or(false)
        });
    Ok(StorageListing {
        can_import,
        uid: entry.uid,
        package: entry.package,
        install_id: entry.install_id,
        enabled: entry.enabled,
        total_bytes: scan.total_bytes,
        truncated: scan.truncated,
        omitted: scan.omitted,
        files: scan.files,
    })
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn export(
    reader: &SandboxReader,
    package: &str,
    user: u32,
    uid_filter: Option<u32>,
    install_id_filter: Option<&str>,
    selection: Selection,
    move_files: bool,
    media_for: &dyn Fn(u32) -> PathBuf,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
    user_data: Option<&Path>,
    keeper: u32,
) -> anyhow::Result<ExportResult> {
    let entry = resolve_entry(
        reader,
        package,
        user,
        uid_filter,
        install_id_filter,
        user_data,
    )?;
    let media = media_for(user);
    let Some((sandbox, sandboxes)) = open_unlocked(&media, keeper, &entry, is_locked)? else {
        return Ok(ExportResult::default());
    };
    let (paths, truncated, omitted) = match selection {
        Selection::All => {
            let scan = scan::scan_sandbox(&sandbox).context("scanning isolated storage")?;
            (
                scan.files.into_iter().map(|f| f.path).collect(),
                scan.truncated,
                scan.omitted,
            )
        }
        Selection::Paths(paths) => (dedup_paths(paths), false, 0),
    };
    let mut res = export::export_files(
        &sandbox,
        &sandboxes,
        &media,
        user,
        &entry.package,
        &paths,
        move_files,
    )
    .context("exporting isolated storage files")?;
    res.truncated = truncated;
    res.skipped = res.skipped.saturating_add(omitted);
    Ok(res)
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn clear(
    reader: &SandboxReader,
    package: &str,
    user: u32,
    uid_filter: Option<u32>,
    install_id_filter: Option<&str>,
    selection: Selection,
    media_for: &dyn Fn(u32) -> PathBuf,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
    user_data: Option<&Path>,
    keeper: u32,
) -> anyhow::Result<ClearResult> {
    let entry = resolve_entry(
        reader,
        package,
        user,
        uid_filter,
        install_id_filter,
        user_data,
    )?;
    let media = media_for(user);
    let Some((sandbox, _)) = open_unlocked(&media, keeper, &entry, is_locked)? else {
        return Ok(ClearResult::default());
    };
    let paths = match selection {
        Selection::All => None,
        Selection::Paths(paths) => Some(dedup_paths(paths)),
    };
    clear::clear_files(&sandbox, paths.as_deref()).context("clearing isolated storage")
}

fn resolve_entry(
    reader: &SandboxReader,
    package: &str,
    user: u32,
    uid_filter: Option<u32>,
    install_id_filter: Option<&str>,
    user_data: Option<&Path>,
) -> anyhow::Result<SandboxEntry> {
    let mut best: Option<SandboxEntry> = None;
    for entry in reader.sandbox_entries()? {
        if user_of(entry.uid) != user {
            continue;
        }
        if uid_filter.is_some_and(|want| entry.uid != want) {
            continue;
        }
        if install_id_filter.is_some_and(|want| entry.install_id != want) {
            continue;
        }
        let matches = if entry.package == package {
            true
        } else if reader.sandbox_packages(entry.uid)?.contains(package) {
            // Verify alias against live installation cookie so a stale alias or
            // an unreadable DE root never targets another UID owner's files.
            user_data.is_none_or(|root| {
                dirs::matches_install(system_user_de(root), package, entry.uid, &entry.install_id)
                    .unwrap_or(false)
            })
        } else {
            false
        };
        if !matches {
            continue;
        }
        if best
            .as_ref()
            .is_none_or(|b| (entry.enabled, entry.created) > (b.enabled, b.created))
        {
            best = Some(entry);
        }
    }
    if let Some(entry) = best {
        return Ok(entry);
    }
    // Retired installations are reachable only via an explicit UID + install_id
    // pair so an unpinned command can never touch an archived generation.
    if let (Some(want_uid), Some(want_id)) = (uid_filter, install_id_filter)
        && user_of(want_uid) == user
        && let Some(retired) = reader
            .sandbox_retired_entries()?
            .into_iter()
            .find(|e| e.uid == want_uid && e.install_id == want_id && e.package == package)
    {
        return Ok(retired);
    }
    anyhow::bail!("app has no sandbox entry for this user")
}

fn generation_of(entry: &SandboxEntry) -> String {
    format!("{}-{}", entry.uid, entry.install_id)
}

fn open_unlocked(
    media: &Path,
    keeper: u32,
    entry: &SandboxEntry,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
) -> anyhow::Result<Option<(Dir, Dir)>> {
    match dirs::open_sandbox_state_with(media, keeper, entry.uid, &generation_of(entry), is_locked)
        .context("opening isolated storage")?
    {
        SandboxDir::Open { sandbox, sandboxes } => Ok(Some((sandbox, sandboxes))),
        SandboxDir::Absent => Ok(None),
        SandboxDir::Locked => {
            anyhow::bail!("isolated storage is unavailable until the user unlocks the device")
        }
    }
}

fn dedup_paths(paths: Vec<String>) -> Vec<String> {
    let mut seen = BTreeSet::new();
    paths
        .into_iter()
        .filter(|path| seen.insert(path.clone()))
        .collect()
}
