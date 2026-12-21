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

//! Publish a picker stream into one live generation. An unnamed inode leaves
//! no partial file in either directory, even if the CLI is killed mid-copy.
use std::{
    fs::File,
    io::{self, Read, Write},
    os::fd::AsRawFd,
    path::Path,
};

use anyhow::{Context as _, ensure};
use rustix::fs::{AtFlags, CWD, FlockOperation, Mode, OFlags, flock, linkat, openat};
use serde::Deserialize;

use super::{Dir, SandboxEntry, SandboxReader, default_media, dirs, open_unlocked, user_of};
use crate::{
    dir::{component, own_file},
    packages::{PACKAGES_LIST, Packages},
    sandbox::items::Settings,
    store::{FREE_RESERVE, has_free_space},
};

// A root command started by the app inherits Android's per-app mounts.
// Verify the same installation cookie as the boot daemon in the system view.
const INSTALL_ROOT: &str = crate::dir::SYSTEM_USER_DE;

const LIMIT: u64 = 2 * 1024 * 1024 * 1024;
const CHUNK: usize = 64 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Target {
    pub uid: u32,
    pub package: String,
    pub install_id: String,
    pub name: String,
    pub size: Option<u64>,
}

impl Target {
    pub(super) fn active(&self, reader: &SandboxReader) -> anyhow::Result<SandboxEntry> {
        let entry = reader
            .sandbox_entries()?
            .into_iter()
            .find(|e| {
                e.uid == self.uid
                    && e.enabled
                    && e.install_id == self.install_id
                    && e.package == self.package
            })
            .context("installation changed")?;
        ensure!(
            available(reader, &entry)?,
            "storage unavailable for this recipient"
        );
        Ok(entry)
    }

    fn pin(&self) -> anyhow::Result<Dir> {
        ensure!(
            Packages::new(PACKAGES_LIST).for_uid(self.uid) == [self.package.as_str()],
            "installation changed"
        );
        let (pin, id) = dirs::pin_install(Path::new(INSTALL_ROOT), &self.package, self.uid, false)?;
        ensure!(id == self.install_id, "installation changed");
        Ok(pin)
    }
}

pub(super) fn available(reader: &SandboxReader, entry: &SandboxEntry) -> anyhow::Result<bool> {
    let global = Settings::parse(&reader.sandbox_global()?);
    let packages = reader.sandbox_packages(entry.uid)?;
    Ok(entry.enabled
        && !entry.install_id.is_empty()
        && packages.len() == 1
        && packages.contains(&entry.package)
        && Settings::parse(&entry.settings)
            .over(&global)
            .mounts()
            .storage
            .is_active())
}

pub(super) fn validate_name(name: &str) -> anyhow::Result<()> {
    component(name)?;
    ensure!(name.len() <= 255 && name.trim()==name && !name.starts_with('.') && !name.ends_with('.')
        && !name.eq_ignore_ascii_case("android") && !name.contains(['\\', ':', '*', '?', '"','<','>','|'])
        && !name.chars().any(|c| c.is_control() || matches!(c, '\u{00ad}' | '\u{061c}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}')), "invalid file name");
    Ok(())
}

fn number(input: &mut impl Read) -> io::Result<usize> {
    let mut bytes = [0u8; 4];
    input.read_exact(&mut bytes)?;
    Ok(u32::from_be_bytes(bytes) as usize)
}

fn header(input: &mut impl Read) -> anyhow::Result<Target> {
    ensure!(number(input)? == 1, "invalid import version");
    let n = number(input)?;
    ensure!((1..=16384).contains(&n), "invalid import header");
    let mut bytes = vec![0; n];
    input.read_exact(&mut bytes)?;
    let target: Target =
        serde_json::from_slice(&bytes).map_err(|_| anyhow::anyhow!("invalid import header"))?;
    validate_name(&target.name)?;
    ensure!(
        target.size.unwrap_or_default() <= LIMIT && !target.install_id.is_empty(),
        "invalid import"
    );
    Ok(target)
}

pub(super) fn copy(
    mut input: impl Read,
    output: &mut impl Write,
    size: Option<u64>,
    media: &Path,
) -> anyhow::Result<u64> {
    let mut total = 0;
    let mut buf = vec![0u8; CHUNK];
    loop {
        let n = number(&mut input)?;
        if n == 0 {
            break;
        }
        ensure!(n <= CHUNK, "invalid chunk size");
        total += n as u64;
        ensure!(total <= size.unwrap_or(LIMIT).min(LIMIT), "file too large");
        input.read_exact(&mut buf[..n])?;
        ensure!(
            has_free_space(media, FREE_RESERVE + n as u64)?,
            "insufficient free space"
        );
        output.write_all(&buf[..n])?;
    }
    ensure!(
        size.is_none_or(|s| s == total) && input.read(&mut buf[..1])? == 0,
        "incomplete import"
    );
    Ok(total)
}

pub(super) fn temporary(parent: &Dir) -> io::Result<File> {
    let flags = OFlags::TMPFILE | OFlags::WRONLY | OFlags::CLOEXEC;
    Ok(File::from(openat(
        parent,
        c".",
        flags,
        Mode::RUSR | Mode::WUSR,
    )?))
}

pub(super) fn publish(file: &File, dir: &Dir, name: &str) -> io::Result<()> {
    let target = component(name)?;
    // Only the source follows a link. This process owns the live descriptor.
    let source = format!("/proc/self/fd/{}", file.as_raw_fd());
    Ok(linkat(CWD, source, dir, &target, AtFlags::SYMLINK_FOLLOW)?)
}

fn same(before: &Dir, after: &Dir) -> anyhow::Result<()> {
    let (a, b) = (before.stat()?, after.stat()?);
    ensure!(
        a.st_dev == b.st_dev && a.st_ino == b.st_ino,
        "installation changed"
    );
    Ok(())
}

pub fn import_command(db: &Path) -> anyhow::Result<()> {
    let mut input = io::stdin().lock();
    let target = header(&mut input)?;
    let reader = SandboxReader::open(db)?;
    let entry = target.active(&reader)?;
    let session = reader.sandbox_session(target.uid)?;
    let pin = target.pin()?;
    let media = default_media(user_of(target.uid));
    let open = |entry: &SandboxEntry| {
        open_unlocked(&media, 0, entry, &Dir::is_fscrypt_locked)?.context("storage unavailable")
    };
    let (dir, parent) = open(&entry)?;
    let mut file = temporary(&parent)?;
    let bytes = copy(&mut input, &mut file, target.size, &media)?;
    own_file(&file, target.uid, dirs::MEDIA_RW, 0o660)?;
    file.sync_all()?;
    // Serialize case-insensitive conflict detection between publishers, without
    // holding the policy database while scanning a potentially large directory.
    // The lock is held until `dir` is dropped at the end of publication.
    flock(&dir, FlockOperation::NonBlockingLockExclusive)?;
    let (entries, truncated) = dir.read_entries_bounded(super::scan::MAX_VISITED)?;
    ensure!(!truncated, "too many files");
    let name = target.name.to_lowercase();
    if entries
        .iter()
        .any(|e| e.name.as_ref().is_some_and(|v| v.to_lowercase() == name))
    {
        println!("exists");
        return Ok(());
    }
    // Serialize only the final checks and publication with sandbox changes. Never wait
    // for the provider or sync storage while holding the SQLite writer reservation.
    let result = SandboxReader::with_stable_settings(db, |latest| {
        let current = target.active(latest)?;
        ensure!(
            latest.sandbox_session(target.uid)? == session,
            "session changed"
        );
        same(&pin, &target.pin()?)?;
        same(&dir, &open(&current)?.0)?;
        Ok(publish(&file, &dir, &target.name))
    })?;
    match result {
        Ok(()) => {
            if dir.sync_all().is_ok() {
                println!("copied {bytes}");
            } else {
                println!("uncertain");
            }
        }
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => println!("exists"),
        Err(e) => return Err(e.into()),
    }
    Ok(())
}
