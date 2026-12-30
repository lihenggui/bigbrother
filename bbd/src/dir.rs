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

//! Directory descriptor operations safe to use with app-owned directories.

use std::{
    ffi::{CStr, CString},
    fs, io,
    os::{
        fd::{AsFd, AsRawFd, BorrowedFd, OwnedFd, RawFd},
        unix::fs::{DirBuilderExt as _, MetadataExt as _, PermissionsExt as _},
    },
    path::Path,
    sync::Once,
};

use rustix::{
    fs::{
        AtFlags, CWD, FileType, Gid, Mode, OFlags, RawDir, RenameFlags, SeekFrom, Stat, Uid,
        fchmod, fchown, fstat, fsync, mkdirat, openat, renameat_with, seek, statat, unlinkat,
    },
    io::{Errno, fcntl_dupfd_cloexec},
};

/// Device-encrypted app data directories.
pub const USER_DE: &str = "/data/user_de";

/// Device-encrypted app data directories through PID 1's mount namespace.
/// A root command started by the app inherits Android's per-app mounts, where
/// `/data/user_de` hides other packages.
pub const SYSTEM_USER_DE: &str = "/proc/1/root/data/user_de";

/// System `/data/user_de` root, using PID 1's view when reachable so a root
/// process running in an app's mount namespace still sees other packages.
pub fn user_de_root() -> &'static Path {
    // Environments without access to `/proc/1/root` fall back to local `/data/user_de`.
    if Dir::open(Path::new(SYSTEM_USER_DE)).is_ok() {
        Path::new(SYSTEM_USER_DE)
    } else {
        Path::new(USER_DE)
    }
}

/// Create `directory` so that only root can enter it.
pub fn make_private(directory: &Path) -> io::Result<()> {
    let e = match fs::DirBuilder::new().mode(0o700).create(directory) {
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => e,
        made => return made,
    };
    let made = fs::symlink_metadata(directory)?;
    if !made.is_dir() || made.uid() != rustix::process::geteuid().as_raw() {
        return Err(e);
    }
    if made.mode() & 0o7777 != 0o700 {
        fs::set_permissions(directory, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

/// One entry inside an open [`Dir`], classified without following symlinks.
#[derive(Debug, PartialEq, Eq)]
pub struct Entry {
    pub cname: CString,
    /// Valid UTF-8 name, or `None` when the raw filename is not valid UTF-8.
    pub name: Option<String>,
    pub kind: EntryKind,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EntryKind {
    File {
        size: u64,
        modified_ts: i64,
    },
    Dir,
    /// Symlink, FIFO, socket, or device node.
    Other,
}

/// An open directory.
pub struct Dir(OwnedFd);

impl Dir {
    /// Open the directory at `path`, which is trusted up to its last name:
    /// that one must not be a symbolic link.
    pub fn open(path: &Path) -> io::Result<Self> {
        let path = CString::new(path.as_os_str().as_encoded_bytes())
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))?;
        Self::open_in(CWD, &path)
    }

    fn open_in(parent: impl AsFd, name: &CStr) -> io::Result<Self> {
        let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        Ok(Self(openat(parent, name, flags, Mode::empty())?))
    }

    /// The directory `name` in this one, created if it is not there, and
    /// whether it was. Anything else by that name (a symbolic link, a file)
    /// is an error.
    pub fn make(&self, name: &str) -> io::Result<(Self, bool)> {
        let name = component(name)?;
        let created = match mkdirat(&self.0, &name, Mode::RWXU) {
            Ok(()) => true,
            Err(Errno::EXIST) => false,
            Err(e) => return Err(e.into()),
        };
        Ok((Self::open_in(&self.0, &name)?, created))
    }

    /// The directory `name` in this one, which must be there. Anything else
    /// by that name (a symbolic link, a file) is an error.
    pub fn open_child(&self, name: &str) -> io::Result<Self> {
        Self::open_in(&self.0, &component(name)?)
    }

    /// Open child directory by raw `CString` name without following symlinks.
    pub fn open_child_cstr(&self, name: &CString) -> io::Result<Self> {
        Self::open_in(&self.0, name)
    }

    /// The directory's owner and its permission bits.
    pub fn owner_and_mode(&self) -> io::Result<(u32, libc::mode_t)> {
        let stat = self.stat()?;
        Ok((stat.st_uid, stat.st_mode & 0o7777))
    }

    pub fn stat(&self) -> io::Result<Stat> {
        Ok(fstat(&self.0)?)
    }

    /// Duplicate this directory descriptor with `O_CLOEXEC`.
    pub fn try_clone(&self) -> io::Result<Self> {
        Ok(Self(fcntl_dupfd_cloexec(&self.0, 0)?))
    }

    /// Give the directory to `uid` and `gid`, with `mode`.
    pub fn own(&self, uid: u32, gid: u32, mode: libc::mode_t) -> io::Result<()> {
        fchown(&self.0, Some(Uid::from_raw(uid)), Some(Gid::from_raw(gid)))?;
        fchmod(&self.0, Mode::from_raw_mode(mode))?;
        Ok(())
    }

    /// Open child directory `name`, creating and assigning ownership only when missing.
    /// Returns `(dir, created)`.
    pub fn open_or_make_owned(
        &self,
        name: &str,
        uid: u32,
        gid: u32,
        mode: libc::mode_t,
    ) -> io::Result<(Self, bool)> {
        let (dir, created) = self.make(name)?;
        if created {
            dir.own(uid, gid, mode)?;
        }
        Ok((dir, created))
    }

    /// Flush directory metadata and newly created entries to durable storage.
    pub fn sync_all(&self) -> io::Result<()> {
        Ok(fsync(&self.0)?)
    }

    /// Atomically rename `from` in this directory to `to` in `dst` without
    /// replacing any existing entry (`RENAME_NOREPLACE`).
    pub fn rename_noreplace_into(&self, from: &str, dst: &Dir, to: &str) -> io::Result<()> {
        let cfrom = component(from)?;
        let cto = component(to)?;
        Ok(renameat_with(
            &self.0,
            &cfrom,
            &dst.0,
            &cto,
            RenameFlags::NOREPLACE,
        )?)
    }

    /// Query Linux fscrypt policy and key status on this directory to tell
    /// whether an encrypted directory is currently locked (key absent).
    /// Returns `Ok(false)` on unencrypted directories or filesystems without fscrypt.
    pub fn is_fscrypt_locked(&self) -> io::Result<bool> {
        fscrypt_dir_locked(self.0.as_raw_fd())
    }

    /// Stat child `name` without following symbolic links.
    pub fn stat_child(&self, name: &str) -> io::Result<Stat> {
        let cname = component(name)?;
        self.stat_cstr(&cname)
    }

    fn stat_cstr(&self, name: &CStr) -> io::Result<Stat> {
        Ok(statat(&self.0, name, AtFlags::SYMLINK_NOFOLLOW)?)
    }

    /// List entries of this directory, skipping `.` and `..`, and classify each
    /// without following symlinks.
    #[cfg(test)]
    pub fn read_entries(&self) -> io::Result<Vec<Entry>> {
        Ok(self.read_entries_bounded(usize::MAX)?.0)
    }

    /// List at most `limit` entries of this directory without following symlinks.
    /// Returns `(entries, truncated)` where `truncated` is true if more entries remain.
    pub fn read_entries_bounded(&self, limit: usize) -> io::Result<(Vec<Entry>, bool)> {
        let dup = fcntl_dupfd_cloexec(&self.0, 0)?;
        seek(&dup, SeekFrom::Start(0))?;
        let mut out = Vec::new();
        let mut truncated = false;
        let mut buf = Vec::new();
        buf.try_reserve_exact(8192).map_err(|_| Errno::NOMEM)?;
        'read: loop {
            'resize: {
                let mut iter = RawDir::new(&dup, buf.spare_capacity_mut());
                while let Some(entry) = iter.next() {
                    let entry = match entry {
                        Err(Errno::INTR) => continue,
                        // Match libc readdir: an unlinked directory ends cleanly.
                        Err(Errno::NOENT) => break 'read,
                        Err(Errno::INVAL) => break 'resize,
                        other => other?,
                    };
                    let bytes = entry.file_name().to_bytes();
                    if bytes == b"." || bytes == b".." {
                        continue;
                    }
                    if out.len() >= limit {
                        truncated = true;
                        break 'read;
                    }
                    let cname = entry.file_name().to_owned();
                    let name = std::str::from_utf8(bytes).ok().map(ToOwned::to_owned);
                    let stat = match self.stat_cstr(&cname) {
                        Ok(stat) => stat,
                        // Entry vanished concurrently while listing.
                        Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                        Err(e) => return Err(e),
                    };
                    out.push(Entry {
                        cname,
                        name,
                        kind: entry_kind(&stat),
                    });
                }
                break 'read;
            }
            let next_cap = buf.capacity().checked_mul(2).ok_or(Errno::NOMEM)?;
            if next_cap > 1024 * 1024 {
                return Err(io::Error::from(Errno::INVAL));
            }
            buf.try_reserve_exact(next_cap - buf.len())
                .map_err(|_| Errno::NOMEM)?;
        }
        out.sort_by(|a, b| a.cname.as_bytes().cmp(b.cname.as_bytes()));
        Ok((out, truncated))
    }

    /// Open regular file `name` for reading without following symlinks or
    /// blocking on FIFOs.
    pub fn open_file_read(&self, name: &str) -> io::Result<fs::File> {
        let cname = component(name)?;
        let flags = OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC;
        let file = fs::File::from(openat(&self.0, &cname, flags, Mode::empty())?);
        let stat = fstat(&file)?;
        if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "not a regular file",
            ));
        }
        Ok(file)
    }

    /// Atomically create a new regular file `name` (failing with `AlreadyExists`
    /// if anything already exists there) without following symlinks.
    pub fn create_file_excl(&self, name: &str, mode: libc::mode_t) -> io::Result<fs::File> {
        let cname = component(name)?;
        let flags =
            OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        Ok(fs::File::from(openat(
            &self.0,
            &cname,
            flags,
            Mode::from_raw_mode(mode),
        )?))
    }

    /// Unlink a non-directory entry (regular file or symlink) without following it.
    pub fn unlink_file(&self, name: &str) -> io::Result<()> {
        self.unlink_cstr(&component(name)?)
    }

    /// Unlink a non-directory entry by raw `CString` name without following it.
    pub fn unlink_cstr(&self, name: &CStr) -> io::Result<()> {
        Ok(unlinkat(&self.0, name, AtFlags::empty())?)
    }

    /// Remove an empty child directory.
    pub fn rmdir_child(&self, name: &str) -> io::Result<()> {
        self.rmdir_child_cstr(&component(name)?)
    }

    /// Remove an empty child directory by raw `CString` name.
    pub fn rmdir_child_cstr(&self, name: &CStr) -> io::Result<()> {
        Ok(unlinkat(&self.0, name, AtFlags::REMOVEDIR)?)
    }
}

/// Set owner, group and mode on an already-open file descriptor.
pub fn own_file(file: &fs::File, uid: u32, gid: u32, mode: libc::mode_t) -> io::Result<()> {
    fchown(file, Some(Uid::from_raw(uid)), Some(Gid::from_raw(gid)))?;
    fchmod(file, Mode::from_raw_mode(mode))?;
    Ok(())
}

/// Try to acquire a Linux `F_RDLCK` read lease on `file`.
///
/// Succeeds only when no process currently holds an open writable descriptor
/// to this inode. Ignores `SIGIO` once so a concurrent lease break never
/// terminates the CLI process.
pub fn try_read_lease(file: &fs::File) -> bool {
    static IGNORE_SIGIO: Once = Once::new();
    IGNORE_SIGIO.call_once(|| {
        // SAFETY: setting `SIGIO` disposition to `SIG_IGN` is async-signal-safe.
        unsafe {
            libc::signal(libc::SIGIO, libc::SIG_IGN);
        }
    });
    // SAFETY: `file` is a valid open fd.
    unsafe { libc::fcntl(file.as_raw_fd(), libc::F_SETLEASE, libc::F_RDLCK) == 0 }
}

/// Returns whether `file` still holds an unbroken `F_RDLCK` lease.
pub fn has_read_lease(file: &fs::File) -> bool {
    // SAFETY: `file` is a valid open fd.
    unsafe { libc::fcntl(file.as_raw_fd(), libc::F_GETLEASE) == libc::F_RDLCK }
}

/// Query Linux `FS_IOC_GET_ENCRYPTION_POLICY_EX` + `FS_IOC_GET_ENCRYPTION_KEY_STATUS`.
fn fscrypt_dir_locked(fd: RawFd) -> io::Result<bool> {
    // From `<linux/fscrypt.h>`, identical across x86_64 and aarch64 Linux.
    const FS_IOC_GET_ENCRYPTION_POLICY_EX: libc::c_ulong = 0xc009_6616;
    const FS_IOC_GET_ENCRYPTION_KEY_STATUS: libc::c_ulong = 0xc080_661a;
    const FSCRYPT_POLICY_V1: u8 = 0;
    const FSCRYPT_POLICY_V2: u8 = 2;
    const FSCRYPT_KEY_SPEC_TYPE_DESCRIPTOR: u32 = 1;
    const FSCRYPT_KEY_SPEC_TYPE_IDENTIFIER: u32 = 2;
    const FSCRYPT_KEY_STATUS_ABSENT: u32 = 1;
    const FSCRYPT_KEY_STATUS_INCOMPLETELY_REMOVED: u32 = 3;

    #[repr(C)]
    struct PolicyExArg {
        policy_size: u64,
        policy: [u8; 24],
    }

    #[repr(C)]
    struct KeyStatusArg {
        spec_type: u32,
        spec_reserved: u32,
        spec_u: [u8; 32],
        in_reserved: [u32; 6],
        status: u32,
        status_flags: u32,
        user_count: u32,
        out_reserved: [u32; 13],
    }

    let mut policy = PolicyExArg {
        policy_size: 24,
        policy: [0; 24],
    };
    #[allow(clippy::cast_possible_truncation)]
    let rc = unsafe { libc::ioctl(fd, FS_IOC_GET_ENCRYPTION_POLICY_EX as _, &mut policy) };
    if rc != 0 {
        let err = io::Error::last_os_error();
        return match err.raw_os_error() {
            // Unencrypted directory or filesystem without fscrypt support.
            Some(libc::ENODATA | libc::ENOTTY | libc::EOPNOTSUPP | libc::EINVAL) => Ok(false),
            Some(libc::ENOKEY) => Ok(true),
            _ => Err(err),
        };
    }

    let mut key = KeyStatusArg {
        spec_type: 0,
        spec_reserved: 0,
        spec_u: [0; 32],
        in_reserved: [0; 6],
        status: 0,
        status_flags: 0,
        user_count: 0,
        out_reserved: [0; 13],
    };
    match policy.policy[0] {
        FSCRYPT_POLICY_V2 => {
            key.spec_type = FSCRYPT_KEY_SPEC_TYPE_IDENTIFIER;
            key.spec_u[..16].copy_from_slice(&policy.policy[8..24]);
        }
        FSCRYPT_POLICY_V1 => {
            key.spec_type = FSCRYPT_KEY_SPEC_TYPE_DESCRIPTOR;
            key.spec_u[..8].copy_from_slice(&policy.policy[4..12]);
        }
        _ => return Ok(false),
    }

    #[allow(clippy::cast_possible_truncation)]
    let rc = unsafe { libc::ioctl(fd, FS_IOC_GET_ENCRYPTION_KEY_STATUS as _, &mut key) };
    if rc != 0 {
        let err = io::Error::last_os_error();
        return match err.raw_os_error() {
            Some(libc::ENOKEY) => Ok(true),
            Some(libc::ENOTTY | libc::EOPNOTSUPP) => Ok(false),
            _ => Err(err),
        };
    }
    Ok(matches!(
        key.status,
        FSCRYPT_KEY_STATUS_ABSENT | FSCRYPT_KEY_STATUS_INCOMPLETELY_REMOVED
    ))
}

fn entry_kind(stat: &Stat) -> EntryKind {
    match FileType::from_raw_mode(stat.st_mode) {
        FileType::RegularFile => EntryKind::File {
            size: u64::try_from(stat.st_size).unwrap_or(0),
            modified_ts: stat.st_mtime,
        },
        FileType::Directory => EntryKind::Dir,
        _ => EntryKind::Other,
    }
}

impl AsFd for Dir {
    fn as_fd(&self) -> BorrowedFd<'_> {
        self.0.as_fd()
    }
}

impl AsRawFd for Dir {
    fn as_raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
}

/// One name of a path: not empty, not `.` or `..`, and without a slash.
pub(crate) fn component(name: &str) -> io::Result<CString> {
    if name.is_empty() || name == "." || name == ".." || name.contains('/') {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "not a single file name",
        ));
    }
    CString::new(name).map_err(|_| io::Error::from(io::ErrorKind::InvalidInput))
}

#[cfg(test)]
mod tests {
    use std::fs;

    use super::*;

    fn test_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("bbd-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn a_directory_is_made_once_and_opened_after() {
        let dir = test_dir("dirs-make");
        let top = Dir::open(&dir).unwrap();
        assert!(top.make("a").unwrap().1);
        let (a, created) = top.make("a").unwrap();
        assert!(!created);
        a.make("b").unwrap();
        assert!(dir.join("a/b").is_dir());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_symbolic_link_is_not_followed() {
        let dir = test_dir("dirs-link");
        fs::create_dir(dir.join("real")).unwrap();
        std::os::unix::fs::symlink(dir.join("real"), dir.join("link")).unwrap();
        let top = Dir::open(&dir).unwrap();
        assert!(top.make("link").is_err());
        assert!(Dir::open(&dir.join("link")).is_err());
        // Nor one further down, when it is walked a name at a time.
        let (real, _) = top.make("real").unwrap();
        std::os::unix::fs::symlink("/", dir.join("real/out")).unwrap();
        assert!(real.make("out").is_err());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_file_in_place_of_a_directory_is_an_error() {
        let dir = test_dir("dirs-file");
        fs::write(dir.join("file"), "").unwrap();
        assert!(Dir::open(&dir).unwrap().make("file").is_err());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn only_single_names_are_taken() {
        let dir = test_dir("dirs-names");
        let top = Dir::open(&dir).unwrap();
        for name in ["", ".", "..", "a/b", "/etc", "a\0b"] {
            assert!(top.make(name).is_err(), "{name:?}");
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn lists_reads_creates_and_unlinks_without_following_symlinks() {
        use std::io::{Read as _, Write as _};

        let dir = test_dir("dirs-ops");
        let outside = dir.join("outside.txt");
        fs::write(&outside, "secret").unwrap();
        let inner = dir.join("inner");
        fs::create_dir(&inner).unwrap();
        fs::write(inner.join("note.txt"), "hello").unwrap();
        fs::create_dir(inner.join("sub")).unwrap();
        std::os::unix::fs::symlink(&outside, inner.join("link")).unwrap();

        let top = Dir::open(&inner).unwrap();
        let entries = top.read_entries().unwrap();
        assert_eq!(entries.len(), 3);
        assert_eq!(entries[0].name.as_deref(), Some("link"));
        assert_eq!(entries[0].kind, EntryKind::Other);
        assert_eq!(entries[1].name.as_deref(), Some("note.txt"));
        assert!(matches!(entries[1].kind, EntryKind::File { size: 5, .. }));
        assert_eq!(entries[2].name.as_deref(), Some("sub"));
        assert_eq!(entries[2].kind, EntryKind::Dir);
        assert!(!top.is_fscrypt_locked().unwrap());

        // Reading refuses symlinks and directories.
        assert!(top.open_file_read("link").is_err());
        assert!(top.open_file_read("sub").is_err());
        let mut text = String::new();
        top.open_file_read("note.txt")
            .unwrap()
            .read_to_string(&mut text)
            .unwrap();
        assert_eq!(text, "hello");

        // Exclusive create refuses existing file or symlink, succeeds on fresh name.
        assert_eq!(
            top.create_file_excl("note.txt", 0o600).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        assert_eq!(
            top.create_file_excl("link", 0o600).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        top.create_file_excl("new.txt", 0o600)
            .unwrap()
            .write_all(b"ok")
            .unwrap();

        // Unlinking symlink removes only the link, leaving target intact.
        top.unlink_file("link").unwrap();
        assert_eq!(fs::read_to_string(&outside).unwrap(), "secret");
        top.rmdir_child("sub").unwrap();
        assert!(!inner.join("sub").exists());

        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn reading_an_unlinked_directory_returns_empty() {
        let dir = test_dir("dirs-unlinked");
        let sub = dir.join("gone");
        fs::create_dir(&sub).unwrap();
        let open = Dir::open(&sub).unwrap();
        fs::remove_dir(&sub).unwrap();
        assert_eq!(open.read_entries().unwrap(), Vec::new());
        fs::remove_dir_all(dir).unwrap();
    }
}
