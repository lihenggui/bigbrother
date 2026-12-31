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

//! Directories reached without trusting what is in them.
//!
//! A sandbox directory is the sandboxed app's to write in, and the daemon
//! works in it as root. A path walked there by name could be turned, by a
//! symbolic link the app put in it, into any file on the device. So every
//! directory is opened by one name at a time from its parent's descriptor,
//! never through a link, and is changed through its own descriptor.

use std::{
    collections::BTreeMap,
    fs,
    io::{self, Read as _},
    path::{Path, PathBuf},
    sync::Mutex,
};

use rustix::{
    fs::{
        AtFlags, FileType, Mode, OFlags, Timespec, Timestamps, XattrFlags, fgetxattr, fsetxattr,
        fstat, futimens, openat, statat,
    },
    io::Errno,
};

use crate::{
    dir::{Dir, component},
    packages::user_of,
    sync::lock,
};

/// Group of the files on shared storage (`media_rw`).
pub const MEDIA_RW: u32 = 1023;

// Under `/data/media/<user>` is the directory of the sandboxes of that
// user's apps, one directory in it per app. It is owned by root and closed
// to everyone else, so that an app cannot replace its own sandbox, or reach
// another's.
//
// An app can read the mounts of its own processes, where the path of its
// sandbox shows. So the directory is not named after the project: its name
// is drawn at random when it is made, and it is found again by a file in it
// (`MARK`) that only root can see.

/// The file that marks the directory of the sandboxes as the daemon's.
/// Nobody but root can look into that directory, so the name is not seen.
const MARK: &str = "big_brother";

/// How many names are drawn for a new directory before giving up: each is
/// taken already only by a rare chance.
const NAME_DRAWS: u32 = 8;

/// What Android creates on shared storage and in a directory of it. Apps expect
/// these to be there: writing a file to one that is missing fails.
pub(super) const STANDARD: &[(&str, &[&str])] = &[
    ("Alarms", &[]),
    ("Android", &["data", "media", "obb"]),
    ("Audiobooks", &[]),
    ("DCIM", &[]),
    ("Documents", &[]),
    ("Download", &[]),
    ("Movies", &[]),
    ("Music", &[]),
    ("Notifications", &[]),
    ("Pictures", &[]),
    ("Podcasts", &[]),
    ("Recordings", &[]),
    ("Ringtones", &[]),
];

/// The mode of a directory on shared storage: its owner and `media_rw`, and
/// what is created in it keeps the group.
const SHARED_MODE: libc::mode_t = 0o2770;

impl Dir {
    /// As [`Self::make`], for a directory the app is to use: its own, with
    /// the group and mode of shared storage.
    pub fn make_shared(&self, name: &str, uid: u32, gid: u32) -> io::Result<(Self, bool)> {
        let (dir, created) = self.make(name)?;
        dir.own(uid, gid, SHARED_MODE)?;
        Ok((dir, created))
    }

    /// When it was last read and changed.
    fn dates(&self) -> io::Result<Timestamps> {
        let stat = fstat(self)?;
        let time = |seconds, nanoseconds| Timespec {
            tv_sec: seconds,
            tv_nsec: nanoseconds as _,
        };
        Ok(Timestamps {
            last_access: time(stat.st_atime, stat.st_atime_nsec),
            last_modification: time(stat.st_mtime, stat.st_mtime_nsec),
        })
    }

    /// Whether [`MARK`] is in this directory: a file of `keeper`'s, not a
    /// link to one.
    fn is_marked(&self, keeper: u32) -> bool {
        let Ok(name) = component(MARK) else {
            return false;
        };
        statat(self, &name, AtFlags::SYMLINK_NOFOLLOW).is_ok_and(|stat| {
            FileType::from_raw_mode(stat.st_mode) == FileType::RegularFile && stat.st_uid == keeper
        })
    }

    /// Put [`MARK`] in this directory.
    fn mark(&self) -> io::Result<()> {
        let name = component(MARK)?;
        let flags = OFlags::WRONLY | OFlags::CREATE | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        drop(openat(self, &name, flags, Mode::RUSR | Mode::WUSR)?);
        Ok(())
    }
}

/// A missing directory can belong to a temporarily unavailable Android user.
/// Only a reachable directory with a different owner or token rules out a match. Operational failures
/// must not silently release a sandbox or discard permission recovery state.
pub fn matches_install(root: &Path, package: &str, uid: u32, expected: &str) -> io::Result<bool> {
    match install_id(root, package, uid, false) {
        Ok(id) => Ok(id == expected),
        Err(e) if matches!(e.raw_os_error(), Some(libc::ENODATA | libc::ESTALE)) => Ok(false),
        Err(e) => Err(e),
    }
}

/// Whether the Android user's DE directory under `root` is reachable.
pub fn user_dir_exists(root: &Path, uid: u32) -> bool {
    Dir::open(root)
        .and_then(|top| top.open_child(&user_of(uid).to_string()))
        .is_ok()
}

/// An installation cookie on the package's DE directory. Android controls the
/// parent directory and only a privileged caller can change a trusted xattr.
pub fn install_id(root: &Path, package: &str, uid: u32, create: bool) -> io::Result<String> {
    Ok(pin_install(root, package, uid, create)?.1)
}

pub fn pin_install(
    root: &Path,
    package: &str,
    uid: u32,
    create: bool,
) -> io::Result<(Dir, String)> {
    let create = || {
        if create {
            random_bytes().map(Some)
        } else {
            Ok(None)
        }
    };
    pin_install_with(root, package, uid, create)
}

/// Record the same installation cookie on another member of a verified
/// shared UID, so it can own the existing sandbox if the primary package is
/// removed. An existing cookie is never replaced.
pub(super) fn share_install(root: &Path, package: &str, uid: u32, id: &str) -> io::Result<bool> {
    let create = || {
        u128::from_str_radix(id, 16)
            .map(|id| Some(id.to_be_bytes()))
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))
    };
    pin_install_with(root, package, uid, create).map(|(_, cookie)| cookie == id)
}

fn pin_install_with(
    root: &Path,
    package: &str,
    uid: u32,
    create: impl FnOnce() -> io::Result<Option<[u8; 16]>>,
) -> io::Result<(Dir, String)> {
    let dir = Dir::open(root)?
        .open_child(&user_of(uid).to_string())?
        .open_child(package)?;
    if dir.owner_and_mode()?.0 != uid {
        return Err(io::Error::from_raw_os_error(libc::ESTALE));
    }
    let key = c"trusted.big_brother.install";
    let mut bytes = [0u8; 16];
    let n = match fgetxattr(&dir, key, &mut bytes[..]) {
        Ok(n) => n,
        Err(Errno::NODATA) => {
            if let Some(new) = create()? {
                match fsetxattr(&dir, key, &new, XattrFlags::CREATE) {
                    Ok(()) | Err(Errno::EXIST) => {}
                    Err(e) => return Err(e.into()),
                }
                fgetxattr(&dir, key, &mut bytes[..])?
            } else {
                return Err(Errno::NODATA.into());
            }
        }
        Err(e) => return Err(e.into()),
    };
    if n != 16 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok((dir, format!("{:032x}", u128::from_be_bytes(bytes))))
}

/// Make sure the sandbox of `uid` exists under `media`, the directory behind
/// a user's shared storage (`/data/media/<user>`): what the app will see as
/// the root of shared storage, owned by it and `gid`. The directories apps
/// expect are put in a new one only: an existing sandbox is the app's, and
/// is left as the app has it.
pub fn prepare(media: &Path, uid: u32, gid: u32, generation: &str) -> io::Result<()> {
    prepare_under(media, (0, 0), uid, gid, generation)
}

/// [`prepare`], with the directory of the sandboxes given to `keeper`
/// rather than root, which only root can give it to.
pub(crate) fn prepare_under(
    media: &Path,
    keeper: (u32, u32),
    uid: u32,
    gid: u32,
    generation: &str,
) -> io::Result<()> {
    let top = Dir::open(media)?;
    // The directory of the sandboxes may be made in it next.
    let dates = top.dates()?;
    let (_, sandboxes) = sandboxes(media, &top, keeper.0, Some(keeper))?
        .ok_or_else(|| io::Error::from(io::ErrorKind::NotFound))?;
    let (sandbox, created) = sandboxes.make_shared(generation, uid, gid)?;
    if created {
        furnish(&sandbox, &top, &dates, uid, gid)?;
    }
    Ok(())
}

/// Make the directories apps expect in a new sandbox, as old as those of the
/// user, which are in `real` with its own `dates`: an app can see when its
/// storage was made.
fn furnish(sandbox: &Dir, real: &Dir, dates: &Timestamps, uid: u32, gid: u32) -> io::Result<()> {
    for (name, within) in STANDARD {
        let (made, _) = sandbox.make_shared(name, uid, gid)?;
        // The user may have removed it.
        let theirs = real.open_child(name).ok();
        let dates = theirs.as_ref().map_or(Ok(dates.clone()), Dir::dates)?;
        for name in *within {
            let (made, _) = made.make_shared(name, uid, gid)?;
            let theirs = theirs.as_ref().and_then(|dir| dir.open_child(name).ok());
            futimens(
                &made,
                &theirs.as_ref().map_or(Ok(dates.clone()), Dir::dates)?,
            )?;
        }
        futimens(&made, &dates)?;
    }
    Ok(futimens(sandbox, dates)?)
}

/// The sandbox of `uid` under `media`, as [`prepare`] made it.
///
/// `media` is writable by the media provider, through which an app with
/// access to all files can rename what is in it. A sandbox directory put
/// there in place of the daemon's would be mounted as another app's
/// storage, for whoever made it to read. So the directory of the sandboxes
/// must be root's and closed to others, which nobody else can make it, and
/// the sandbox the app's own.
pub fn open_sandbox(media: &Path, uid: u32, generation: &str) -> io::Result<Dir> {
    open_sandbox_kept_by(media, 0, uid, generation)
}

/// Result of probing an app's sandbox directory, distinguishing locked user
/// storage from a directory that has genuinely not been created yet.
pub(crate) enum SandboxDir {
    Open {
        sandbox: Dir,
        /// The keeper-owned (`0700`) directory holding all sandboxes on this volume.
        sandboxes: Dir,
    },
    Absent,
    Locked,
}

pub(crate) fn open_sandbox_state_with(
    media: &Path,
    keeper: u32,
    uid: u32,
    generation: &str,
    is_locked: &dyn Fn(&Dir) -> io::Result<bool>,
) -> io::Result<SandboxDir> {
    let top = match Dir::open(media) {
        Ok(dir) => dir,
        Err(e) if matches!(e.raw_os_error(), Some(libc::ENOKEY | libc::EACCES)) => {
            return Ok(SandboxDir::Locked);
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(SandboxDir::Absent),
        Err(e) => return Err(e),
    };
    if is_locked(&top)? {
        return Ok(SandboxDir::Locked);
    }
    let Some((_, sandboxes)) = sandboxes(media, &top, keeper, None)? else {
        return Ok(SandboxDir::Absent);
    };
    match sandboxes.open_child(generation) {
        Ok(sandbox) => {
            if sandbox.owner_and_mode()?.0 != uid {
                return Err(not_the_daemons());
            }
            Ok(SandboxDir::Open { sandbox, sandboxes })
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(SandboxDir::Absent),
        Err(e) if e.raw_os_error() == Some(libc::ENOKEY) => Ok(SandboxDir::Locked),
        Err(e) => Err(e),
    }
}

pub(crate) fn open_sandbox_kept_by(
    media: &Path,
    keeper: u32,
    uid: u32,
    generation: &str,
) -> io::Result<Dir> {
    let top = Dir::open(media)?;
    let Some((_, sandboxes)) = sandboxes(media, &top, keeper, None)? else {
        return Err(io::Error::from(io::ErrorKind::NotFound));
    };
    let sandbox = sandboxes.open_child(generation)?;
    if sandbox.owner_and_mode()?.0 != uid {
        return Err(not_the_daemons());
    }
    Ok(sandbox)
}

/// The name of the directory of the sandboxes under `media`; `None` if
/// there is none yet, or none can be reached (before the user unlocks the
/// device).
pub fn sandboxes_name(media: &Path) -> io::Result<Option<String>> {
    let top = Dir::open(media)?;
    Ok(sandboxes(media, &top, 0, None)?.map(|(name, _)| name))
}

/// The name of the directory of the sandboxes found under each `media`.
///
/// Held while one is looked for or made, which the gate thread
/// and the main loop both do: two of them at once could each make one. It
/// is never held for longer than a few calls on the directory itself.
static FOUND: Mutex<BTreeMap<PathBuf, String>> = Mutex::new(BTreeMap::new());

/// The directory of the sandboxes in `top`, which is `media`, and its name:
/// the one of `keeper`'s that bears the mark. If there is none, one is made
/// for `make` (its owner and group) or `None` is the answer.
fn sandboxes(
    media: &Path,
    top: &Dir,
    keeper: u32,
    make: Option<(u32, u32)>,
) -> io::Result<Option<(String, Dir)>> {
    let mut found = lock(&FOUND);
    if let Some(name) = found.get(media) {
        match top.open_child(name) {
            Ok(dir) if kept_by(&dir, keeper).is_ok() && dir.is_marked(keeper) => {
                return Ok(Some((name.clone(), dir)));
            }
            // Removed, or no longer as the daemon made it: looked for anew.
            _ => {
                found.remove(media);
            }
        }
    }
    let sandboxes = match find_marked(media, top, keeper)? {
        Some(marked) => Some(marked),
        None => make.map(|keeper| make_sandboxes(top, keeper)).transpose()?,
    };
    if let Some((name, _)) = &sandboxes {
        found.insert(media.to_path_buf(), name.clone());
    }
    Ok(sandboxes)
}

/// The hidden directory in `top` (which is `media`) that is `keeper`'s,
/// closed to others and marked. There is one at most, being made only
/// while [`FOUND`] is held and none is found; should there be more, the
/// first by name, so that it is always the same one.
fn find_marked(media: &Path, top: &Dir, keeper: u32) -> io::Result<Option<(String, Dir)>> {
    let mut names: Vec<String> = fs::read_dir(media)?
        .filter_map(|entry| match entry {
            Ok(entry) => entry.file_name().into_string().ok(),
            Err(e) => {
                eprintln!("bbd: sandbox: cannot read a sandbox directory entry: {e}");
                None
            }
        })
        .filter(|name| name.starts_with('.'))
        .collect();
    names.sort();
    for name in names {
        // Not a directory, or not one to open: not the one looked for.
        let Ok(dir) = top.open_child(&name) else {
            continue;
        };
        if kept_by(&dir, keeper).is_ok() && dir.is_marked(keeper) {
            return Ok(Some((name, dir)));
        }
    }
    Ok(None)
}

/// A new directory of the sandboxes in `top`, `keeper`'s and marked, under
/// a name drawn at random. A name that is taken, by a directory or by a
/// file an app put there, is drawn again.
fn make_sandboxes(top: &Dir, keeper: (u32, u32)) -> io::Result<(String, Dir)> {
    for _ in 0..NAME_DRAWS {
        let name = draw_name()?;
        let sandboxes = match top.make(&name) {
            Ok((sandboxes, true)) => sandboxes,
            Ok((_, false)) => continue,
            Err(e) if is_not_a_directory(&e) => continue,
            Err(e) => return Err(e),
        };
        // Marked first, so that it is found again whatever happens next.
        sandboxes.mark()?;
        sandboxes.own(keeper.0, keeper.1, 0o700)?;
        return Ok((name, sandboxes));
    }
    Err(no_free_name())
}

/// Whether opening a directory failed because nothing, or something else
/// than a directory (a file, a link), is there by that name.
fn is_not_a_directory(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::NotFound
        || matches!(e.raw_os_error(), Some(libc::ENOTDIR | libc::ELOOP))
}

/// `N` random bytes, from the kernel's generator.
pub(super) fn random_bytes<const N: usize>() -> std::io::Result<[u8; N]> {
    let mut bytes = [0; N];
    fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes)
}

/// A hidden name, drawn at random: one dot and eight hex digits.
fn draw_name() -> io::Result<String> {
    let bytes = random_bytes::<4>()?;
    Ok(format!(".{:08x}", u32::from_le_bytes(bytes)))
}

/// Whether `name` is of the form that [`draw_name`] gives.
pub(super) fn is_drawn_name(name: &str) -> bool {
    name.strip_prefix('.')
        .is_some_and(|digits| digits.len() == 8 && digits.bytes().all(|b| b.is_ascii_hexdigit()))
}

fn no_free_name() -> io::Error {
    io::Error::new(
        io::ErrorKind::AlreadyExists,
        "every name drawn for the sandbox directory was taken",
    )
}

/// Check that the directory of the sandboxes belongs to `keeper` alone:
/// its own, and closed to its group and to others. (The directory it is
/// made in passes its group on, with the bit that says so.)
fn kept_by(sandboxes: &Dir, keeper: u32) -> io::Result<()> {
    let (owner, mode) = sandboxes.owner_and_mode()?;
    if owner != keeper || mode & 0o077 != 0 {
        return Err(not_the_daemons());
    }
    Ok(())
}

fn not_the_daemons() -> io::Error {
    io::Error::new(
        io::ErrorKind::PermissionDenied,
        "the sandbox directory is not as the daemon made it",
    )
}

#[cfg(test)]
mod tests {
    use std::{
        fs,
        os::unix::fs::{MetadataExt as _, PermissionsExt as _},
        path::PathBuf,
    };

    use super::*;

    fn test_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("bbd-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// The hidden directories in `dir`, by name.
    fn hidden(dir: &Path) -> Vec<String> {
        let mut names: Vec<String> = fs::read_dir(dir)
            .unwrap()
            .map(|entry| entry.unwrap().file_name().into_string().unwrap())
            .filter(|name| name.starts_with('.'))
            .collect();
        names.sort();
        names
    }

    fn ids() -> (u32, u32) {
        (
            rustix::process::getuid().as_raw(),
            rustix::process::getgid().as_raw(),
        )
    }

    #[test]
    fn a_new_sandbox_gets_the_directories_apps_expect() {
        let dir = test_dir("dirs-prepare");
        let (uid, gid) = ids();
        let old = std::time::SystemTime::UNIX_EPOCH + std::time::Duration::from_secs(1_700_000_000);
        for name in ["Android", "Android/data", "Pictures"] {
            fs::create_dir(dir.join(name)).unwrap();
        }
        for name in ["Android/data", "Pictures", ""] {
            fs::File::open(dir.join(name))
                .and_then(|dir| dir.set_modified(old))
                .unwrap();
        }
        prepare_under(&dir, (uid, gid), uid, gid, &uid.to_string()).unwrap();
        let mode = |path: &Path| fs::metadata(path).unwrap().mode() & 0o7777;
        let [sandboxes] = hidden(&dir).try_into().unwrap();
        assert_eq!(mode(&dir.join(&sandboxes)), 0o700);
        let sandbox = dir.join(format!("{sandboxes}/{uid}"));
        assert_eq!(mode(&sandbox), 0o2770);
        for name in ["Android/data", "Android/media", "Android/obb", "DCIM"] {
            assert_eq!(mode(&sandbox.join(name)), 0o2770, "{name}");
        }
        // As old as those of the user, which has no Alarms.
        let changed = |path: &Path| fs::metadata(path).unwrap().modified().unwrap();
        for name in ["Android/data", "Pictures", "Alarms", ""] {
            assert_eq!(changed(&sandbox.join(name)), old, "{name}");
        }
        assert_eq!(
            changed(&sandbox.join("Android")),
            changed(&dir.join("Android"))
        );
        // What the app removed is not put back.
        fs::remove_dir(sandbox.join("Music")).unwrap();
        prepare_under(&dir, (uid, gid), uid, gid, &uid.to_string()).unwrap();
        assert!(!sandbox.join("Music").exists());
        open_sandbox_kept_by(&dir, uid, uid, &uid.to_string()).unwrap();
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_directory_of_the_sandboxes_is_named_at_random_and_found_again() {
        let dir = test_dir("dirs-name");
        let (uid, gid) = ids();
        prepare_under(&dir, (uid, gid), uid, gid, &uid.to_string()).unwrap();
        let [name] = hidden(&dir).try_into().unwrap();
        assert_eq!(name.len(), 9, "{name}");
        assert!(name[1..].chars().all(|c| c.is_ascii_hexdigit()), "{name}");
        // Found again rather than made anew.
        prepare_under(&dir, (uid, gid), uid, gid, &uid.to_string()).unwrap();
        assert_eq!(hidden(&dir), std::slice::from_ref(&name));
        open_sandbox_kept_by(&dir, uid, uid, &uid.to_string()).unwrap();

        // A hidden directory of the same owner without the mark is not it.
        fs::remove_file(dir.join(format!("{name}/{MARK}"))).unwrap();
        let e = open_sandbox_kept_by(&dir, uid, uid, &uid.to_string())
            .err()
            .unwrap();
        assert_eq!(e.kind(), io::ErrorKind::NotFound);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_sandbox_directory_someone_else_made_is_refused() {
        let dir = test_dir("dirs-planted");
        let (uid, gid) = ids();
        // None yet: told apart from one that is not right.
        let e = open_sandbox_kept_by(&dir, uid, uid, &uid.to_string())
            .err()
            .unwrap();
        assert_eq!(e.kind(), io::ErrorKind::NotFound);

        // Hidden, marked and with a sandbox in it, but open to others, as a
        // directory made through the media provider would be: left alone,
        // and not used.
        let planted = ".planted";
        fs::create_dir_all(dir.join(format!("{planted}/{uid}"))).unwrap();
        fs::write(dir.join(format!("{planted}/{MARK}")), "").unwrap();
        fs::set_permissions(dir.join(planted), fs::Permissions::from_mode(0o770)).unwrap();
        let e = open_sandbox_kept_by(&dir, uid, uid, &uid.to_string())
            .err()
            .unwrap();
        assert_eq!(e.kind(), io::ErrorKind::NotFound);
        prepare_under(&dir, (uid, gid), uid, gid, &uid.to_string()).unwrap();
        let names = hidden(&dir);
        assert_eq!(names.len(), 2);
        let name = names.into_iter().find(|name| name != planted).unwrap();

        // Marked, but open to others.
        fs::set_permissions(dir.join(&name), fs::Permissions::from_mode(0o770)).unwrap();
        assert!(open_sandbox_kept_by(&dir, uid, uid, &uid.to_string()).is_err());
        // Closed, but another's; and the daemon's, with another's sandbox.
        fs::set_permissions(dir.join(&name), fs::Permissions::from_mode(0o700)).unwrap();
        assert!(open_sandbox_kept_by(&dir, uid + 1, uid, &uid.to_string()).is_err());
        fs::create_dir(dir.join(format!("{name}/1"))).unwrap();
        if uid != 1 {
            assert!(open_sandbox_kept_by(&dir, uid, 1, &uid.to_string()).is_err());
        }
        // A link in its place.
        fs::remove_dir_all(dir.join(format!("{name}/{uid}"))).unwrap();
        std::os::unix::fs::symlink("/", dir.join(format!("{name}/{uid}"))).unwrap();
        assert!(open_sandbox_kept_by(&dir, uid, uid, &uid.to_string()).is_err());
        // A link in place of the mark.
        fs::remove_file(dir.join(format!("{name}/{MARK}"))).unwrap();
        std::os::unix::fs::symlink("/etc/hosts", dir.join(format!("{name}/{MARK}"))).unwrap();
        let e = open_sandbox_kept_by(&dir, uid, uid, &uid.to_string())
            .err()
            .unwrap();
        assert_eq!(e.kind(), io::ErrorKind::NotFound);
        fs::remove_dir_all(dir).unwrap();
    }
}
