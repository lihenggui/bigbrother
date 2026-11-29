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
    os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
    path::Path,
    sync::Once,
};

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
        Self::open_in(libc::AT_FDCWD, &path)
    }

    fn open_in(parent: RawFd, name: &CString) -> io::Result<Self> {
        let flags = libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC;
        let fd = unsafe { libc::openat(parent, name.as_ptr(), flags) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: just opened, and owned by nothing else.
        Ok(Self(unsafe { OwnedFd::from_raw_fd(fd) }))
    }

    /// The directory `name` in this one, created if it is not there, and
    /// whether it was. Anything else by that name (a symbolic link, a file)
    /// is an error.
    pub fn make(&self, name: &str) -> io::Result<(Self, bool)> {
        let name = component(name)?;
        let created = match unsafe { libc::mkdirat(self.0.as_raw_fd(), name.as_ptr(), 0o700) } {
            0 => true,
            _ => {
                let e = io::Error::last_os_error();
                if e.kind() != io::ErrorKind::AlreadyExists {
                    return Err(e);
                }
                false
            }
        };
        Ok((Self::open_in(self.0.as_raw_fd(), &name)?, created))
    }

    /// The directory `name` in this one, which must be there. Anything else
    /// by that name (a symbolic link, a file) is an error.
    pub fn open_child(&self, name: &str) -> io::Result<Self> {
        Self::open_in(self.0.as_raw_fd(), &component(name)?)
    }

    /// Open child directory by raw `CString` name without following symlinks.
    pub fn open_child_cstr(&self, name: &CString) -> io::Result<Self> {
        Self::open_in(self.0.as_raw_fd(), name)
    }

    /// The directory's owner and its permission bits.
    pub fn owner_and_mode(&self) -> io::Result<(u32, libc::mode_t)> {
        let stat = self.stat()?;
        Ok((stat.st_uid, stat.st_mode & 0o7777))
    }

    pub fn stat(&self) -> io::Result<libc::stat> {
        let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe { libc::fstat(self.0.as_raw_fd(), stat.as_mut_ptr()) } != 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: filled in by the successful call.
        Ok(unsafe { stat.assume_init() })
    }

    /// Duplicate this directory descriptor with `O_CLOEXEC`.
    pub fn try_clone(&self) -> io::Result<Self> {
        let dup_fd = unsafe { libc::fcntl(self.0.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
        if dup_fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `dup_fd` is a fresh open directory fd owned exclusively here.
        Ok(Self(unsafe { OwnedFd::from_raw_fd(dup_fd) }))
    }

    /// Give the directory to `uid` and `gid`, with `mode`.
    pub fn own(&self, uid: u32, gid: u32, mode: libc::mode_t) -> io::Result<()> {
        let fd = self.0.as_raw_fd();
        if unsafe { libc::fchown(fd, uid, gid) } != 0 || unsafe { libc::fchmod(fd, mode) } != 0 {
            return Err(io::Error::last_os_error());
        }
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
        if unsafe { libc::fsync(self.0.as_raw_fd()) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    /// Atomically rename `from` in this directory to `to` in `dst` without
    /// replacing any existing entry (`RENAME_NOREPLACE`).
    pub fn rename_noreplace_into(&self, from: &str, dst: &Dir, to: &str) -> io::Result<()> {
        let cfrom = component(from)?;
        let cto = component(to)?;
        // `RENAME_NOREPLACE` (Linux 3.15+) fails with `EEXIST` if `to` exists.
        const RENAME_NOREPLACE: libc::c_uint = 1;
        let rc = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                self.0.as_raw_fd(),
                cfrom.as_ptr(),
                dst.0.as_raw_fd(),
                cto.as_ptr(),
                RENAME_NOREPLACE,
            )
        };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    /// Query Linux fscrypt policy and key status on this directory to tell
    /// whether an encrypted directory is currently locked (key absent).
    /// Returns `Ok(false)` on unencrypted directories or filesystems without fscrypt.
    pub fn is_fscrypt_locked(&self) -> io::Result<bool> {
        fscrypt_dir_locked(self.0.as_raw_fd())
    }

    /// Stat child `name` without following symbolic links.
    pub fn stat_child(&self, name: &str) -> io::Result<libc::stat> {
        let cname = component(name)?;
        self.stat_cstr(&cname)
    }

    fn stat_cstr(&self, name: &CStr) -> io::Result<libc::stat> {
        let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe {
            libc::fstatat(
                self.0.as_raw_fd(),
                name.as_ptr(),
                stat.as_mut_ptr(),
                libc::AT_SYMLINK_NOFOLLOW,
            )
        } != 0
        {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: filled in by the successful call.
        Ok(unsafe { stat.assume_init() })
    }

    /// List entries of this directory, skipping `.`, `..`, and non-UTF-8 names,
    /// classifying each with `fstatat(..., AT_SYMLINK_NOFOLLOW)`.
    #[cfg(test)]
    pub fn read_entries(&self) -> io::Result<Vec<Entry>> {
        Ok(self.read_entries_bounded(usize::MAX)?.0)
    }

    /// List at most `limit` entries of this directory without following symlinks.
    /// Returns `(entries, truncated)` where `truncated` is true if more entries remain.
    pub fn read_entries_bounded(&self, limit: usize) -> io::Result<(Vec<Entry>, bool)> {
        let dup_fd = unsafe { libc::fcntl(self.0.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
        if dup_fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `dup_fd` is a fresh open directory fd owned exclusively by `dirp`.
        let dirp = unsafe { libc::fdopendir(dup_fd) };
        if dirp.is_null() {
            let err = io::Error::last_os_error();
            // SAFETY: `fdopendir` failed, so `dup_fd` must be closed manually.
            unsafe { libc::close(dup_fd) };
            return Err(err);
        }
        struct DirGuard(*mut libc::DIR);
        impl Drop for DirGuard {
            fn drop(&mut self) {
                // SAFETY: `self.0` was returned by `fdopendir` and is closed once.
                unsafe { libc::closedir(self.0) };
            }
        }
        let guard = DirGuard(dirp);
        // SAFETY: `guard.0` is a valid open `DIR*`.
        unsafe { libc::rewinddir(guard.0) };

        let mut out = Vec::new();
        let mut truncated = false;
        while let Some(cname) = next_entry_name(guard.0)? {
            let bytes = cname.to_bytes();
            if bytes == b"." || bytes == b".." {
                continue;
            }
            if out.len() >= limit {
                truncated = true;
                break;
            }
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
        out.sort_by(|a, b| a.cname.as_bytes().cmp(b.cname.as_bytes()));
        Ok((out, truncated))
    }

    /// Open regular file `name` for reading without following symlinks or
    /// blocking on FIFOs.
    pub fn open_file_read(&self, name: &str) -> io::Result<fs::File> {
        let cname = component(name)?;
        let flags = libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC;
        let fd = unsafe { libc::openat(self.0.as_raw_fd(), cname.as_ptr(), flags) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `fd` is newly opened and owned exclusively here.
        let file = unsafe { fs::File::from_raw_fd(fd) };
        let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
        if unsafe { libc::fstat(file.as_raw_fd(), stat.as_mut_ptr()) } != 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: filled in by the successful call.
        let stat = unsafe { stat.assume_init() };
        if stat.st_mode & libc::S_IFMT != libc::S_IFREG {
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
            libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL | libc::O_NOFOLLOW | libc::O_CLOEXEC;
        let fd = unsafe {
            libc::openat(
                self.0.as_raw_fd(),
                cname.as_ptr(),
                flags,
                mode as libc::c_uint,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `fd` is newly opened and owned exclusively here.
        Ok(unsafe { fs::File::from_raw_fd(fd) })
    }

    /// Unlink a non-directory entry (regular file or symlink) without following it.
    pub fn unlink_file(&self, name: &str) -> io::Result<()> {
        self.unlink_cstr(&component(name)?)
    }

    /// Unlink a non-directory entry by raw `CString` name without following it.
    pub fn unlink_cstr(&self, name: &CStr) -> io::Result<()> {
        if unsafe { libc::unlinkat(self.0.as_raw_fd(), name.as_ptr(), 0) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }

    /// Remove an empty child directory.
    pub fn rmdir_child(&self, name: &str) -> io::Result<()> {
        self.rmdir_child_cstr(&component(name)?)
    }

    /// Remove an empty child directory by raw `CString` name.
    pub fn rmdir_child_cstr(&self, name: &CStr) -> io::Result<()> {
        if unsafe { libc::unlinkat(self.0.as_raw_fd(), name.as_ptr(), libc::AT_REMOVEDIR) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
}

/// Set owner, group and mode on an already-open file descriptor.
pub fn own_file(file: &fs::File, uid: u32, gid: u32, mode: libc::mode_t) -> io::Result<()> {
    let fd = file.as_raw_fd();
    if unsafe { libc::fchown(fd, uid, gid) } != 0 || unsafe { libc::fchmod(fd, mode) } != 0 {
        return Err(io::Error::last_os_error());
    }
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

fn next_entry_name(dirp: *mut libc::DIR) -> io::Result<Option<CString>> {
    set_errno(0);
    // SAFETY: `dirp` is a valid open `DIR*` guarded by the caller.
    let ent = unsafe { libc::readdir(dirp) };
    if ent.is_null() {
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(0) {
            return Err(err);
        }
        return Ok(None);
    }
    // SAFETY: `ent` is non-null and `d_name` is NUL-terminated.
    Ok(Some(
        unsafe { CStr::from_ptr((*ent).d_name.as_ptr()) }.to_owned(),
    ))
}

fn entry_kind(stat: &libc::stat) -> EntryKind {
    match stat.st_mode & libc::S_IFMT {
        libc::S_IFREG => EntryKind::File {
            size: u64::try_from(stat.st_size).unwrap_or(0),
            modified_ts: stat.st_mtime,
        },
        libc::S_IFDIR => EntryKind::Dir,
        _ => EntryKind::Other,
    }
}

fn set_errno(val: libc::c_int) {
    // SAFETY: thread-local errno pointer is always valid on Linux/Android.
    unsafe {
        #[cfg(target_os = "android")]
        {
            *libc::__errno() = val;
        }
        #[cfg(not(target_os = "android"))]
        {
            *libc::__errno_location() = val;
        }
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
}
