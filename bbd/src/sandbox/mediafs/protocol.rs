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

//! Linux FUSE 7.x wire protocol structures and checked reply helpers.

use std::{
    io,
    mem::{size_of, zeroed},
};

pub const FUSE_KERNEL_VERSION: u32 = 7;
pub const FUSE_KERNEL_MINOR_VERSION: u32 = 31;

pub const FUSE_LOOKUP: u32 = 1;
pub const FUSE_FORGET: u32 = 2;
pub const FUSE_GETATTR: u32 = 3;
pub const FUSE_SETATTR: u32 = 4;
pub const FUSE_MKDIR: u32 = 9;
pub const FUSE_UNLINK: u32 = 10;
pub const FUSE_RMDIR: u32 = 11;
pub const FUSE_RENAME: u32 = 12;
pub const FUSE_OPEN: u32 = 14;
pub const FUSE_READ: u32 = 15;
pub const FUSE_WRITE: u32 = 16;
pub const FUSE_STATFS: u32 = 17;
pub const FUSE_RELEASE: u32 = 18;
pub const FUSE_FSYNC: u32 = 20;
pub const FUSE_FLUSH: u32 = 25;
pub const FUSE_INIT: u32 = 26;
pub const FUSE_OPENDIR: u32 = 27;
pub const FUSE_READDIR: u32 = 28;
pub const FUSE_RELEASEDIR: u32 = 29;
pub const FUSE_FSYNCDIR: u32 = 30;
pub const FUSE_ACCESS: u32 = 34;
pub const FUSE_CREATE: u32 = 35;
pub const FUSE_DESTROY: u32 = 38;
pub const FUSE_BATCH_FORGET: u32 = 42;
pub const FUSE_READDIRPLUS: u32 = 44;
pub const FUSE_RENAME2: u32 = 45;
pub const FUSE_LSEEK: u32 = 46;

pub const FUSE_DO_READDIRPLUS: u32 = 1 << 13;
pub const FUSE_READDIRPLUS_AUTO: u32 = 1 << 14;
pub const FUSE_BIG_WRITES: u32 = 1 << 5;

pub const FUSE_GETATTR_FH: u32 = 1 << 0;
pub const FUSE_FSYNC_FDATASYNC: u32 = 1 << 0;

pub const FATTR_MODE: u32 = 1 << 0;
pub const FATTR_UID: u32 = 1 << 1;
pub const FATTR_GID: u32 = 1 << 2;
pub const FATTR_SIZE: u32 = 1 << 3;
pub const FATTR_ATIME: u32 = 1 << 4;
pub const FATTR_MTIME: u32 = 1 << 5;
pub const FATTR_FH: u32 = 1 << 6;
pub const FATTR_ATIME_NOW: u32 = 1 << 7;
pub const FATTR_MTIME_NOW: u32 = 1 << 8;

/// Marker trait for audited `#[repr(C)]` FUSE wire structs with no uninitialized padding.
///
/// # Safety
/// Every byte pattern of `size_of::<Self>()` must be a valid representation, and the
/// struct layout must match the Linux FUSE kernel ABI with zero implicit padding.
pub unsafe trait WireType: Copy {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseInHeader {
    pub len: u32,
    pub opcode: u32,
    pub unique: u64,
    pub nodeid: u64,
    pub uid: u32,
    pub gid: u32,
    pub pid: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseInHeader {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseOutHeader {
    pub len: u32,
    pub error: i32,
    pub unique: u64,
}
unsafe impl WireType for FuseOutHeader {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseForgetIn {
    pub nlookup: u64,
}
unsafe impl WireType for FuseForgetIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseBatchForgetIn {
    pub count: u32,
    pub dummy: u32,
}
unsafe impl WireType for FuseBatchForgetIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseForgetOne {
    pub nodeid: u64,
    pub nlookup: u64,
}
unsafe impl WireType for FuseForgetOne {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseGetattrIn {
    pub getattr_flags: u32,
    pub dummy: u32,
    pub fh: u64,
}
unsafe impl WireType for FuseGetattrIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseFsyncIn {
    pub fh: u64,
    pub fsync_flags: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseFsyncIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseAttr {
    pub ino: u64,
    pub size: u64,
    pub blocks: u64,
    pub atime: u64,
    pub mtime: u64,
    pub ctime: u64,
    pub atimensec: u32,
    pub mtimensec: u32,
    pub ctimensec: u32,
    pub mode: u32,
    pub nlink: u32,
    pub uid: u32,
    pub gid: u32,
    pub rdev: u32,
    pub blksize: u32,
    pub flags: u32,
}
unsafe impl WireType for FuseAttr {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseEntryOut {
    pub nodeid: u64,
    pub generation: u64,
    pub entry_valid: u64,
    pub attr_valid: u64,
    pub entry_valid_nsec: u32,
    pub attr_valid_nsec: u32,
    pub attr: FuseAttr,
}
unsafe impl WireType for FuseEntryOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseAttrOut {
    pub attr_valid: u64,
    pub attr_valid_nsec: u32,
    pub dummy: u32,
    pub attr: FuseAttr,
}
unsafe impl WireType for FuseAttrOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseInitIn {
    pub major: u32,
    pub minor: u32,
    pub max_readahead: u32,
    pub flags: u32,
}
unsafe impl WireType for FuseInitIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseInitOut {
    pub major: u32,
    pub minor: u32,
    pub max_readahead: u32,
    pub flags: u32,
    pub max_background: u16,
    pub congestion_threshold: u16,
    pub max_write: u32,
    pub time_gran: u32,
    pub max_pages: u16,
    pub map_alignment: u16,
    pub flags2: u32,
    pub unused: [u32; 7],
}
unsafe impl WireType for FuseInitOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseOpenIn {
    pub flags: u32,
    pub open_flags: u32,
}
unsafe impl WireType for FuseOpenIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseOpenOut {
    pub fh: u64,
    pub open_flags: u32,
    pub backing_id: i32,
}
unsafe impl WireType for FuseOpenOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseCreateIn {
    pub flags: u32,
    pub mode: u32,
    pub umask: u32,
    pub open_flags: u32,
}
unsafe impl WireType for FuseCreateIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseReadIn {
    pub fh: u64,
    pub offset: u64,
    pub size: u32,
    pub read_flags: u32,
    pub lock_owner: u64,
    pub flags: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseReadIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseWriteIn {
    pub fh: u64,
    pub offset: u64,
    pub size: u32,
    pub write_flags: u32,
    pub lock_owner: u64,
    pub flags: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseWriteIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseWriteOut {
    pub size: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseWriteOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseReleaseIn {
    pub fh: u64,
    pub flags: u32,
    pub release_flags: u32,
    pub lock_owner: u64,
}
unsafe impl WireType for FuseReleaseIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseMkdirIn {
    pub mode: u32,
    pub umask: u32,
}
unsafe impl WireType for FuseMkdirIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseRenameIn {
    pub newdir: u64,
}
unsafe impl WireType for FuseRenameIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseRename2In {
    pub newdir: u64,
    pub flags: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseRename2In {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseSetattrIn {
    pub valid: u32,
    pub padding: u32,
    pub fh: u64,
    pub size: u64,
    pub lock_owner: u64,
    pub atime: u64,
    pub mtime: u64,
    pub ctime: u64,
    pub atimensec: u32,
    pub mtimensec: u32,
    pub ctimensec: u32,
    pub mode: u32,
    pub unused4: u32,
    pub uid: u32,
    pub gid: u32,
    pub unused5: u32,
}
unsafe impl WireType for FuseSetattrIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseLseekIn {
    pub fh: u64,
    pub offset: u64,
    pub whence: u32,
    pub padding: u32,
}
unsafe impl WireType for FuseLseekIn {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseLseekOut {
    pub offset: u64,
}
unsafe impl WireType for FuseLseekOut {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseDirent {
    pub ino: u64,
    pub off: u64,
    pub namelen: u32,
    pub typ: u32,
}
unsafe impl WireType for FuseDirent {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseDirentPlus {
    pub entry_out: FuseEntryOut,
    pub dirent: FuseDirent,
}
unsafe impl WireType for FuseDirentPlus {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseKstatfs {
    pub blocks: u64,
    pub bfree: u64,
    pub bavail: u64,
    pub files: u64,
    pub ffree: u64,
    pub bsize: u32,
    pub namelen: u32,
    pub frsize: u32,
    pub padding: u32,
    pub spare: [u32; 6],
}
unsafe impl WireType for FuseKstatfs {}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FuseStatfsOut {
    pub st: FuseKstatfs,
}
unsafe impl WireType for FuseStatfsOut {}

pub fn read_struct<T: WireType>(buf: &[u8]) -> Option<T> {
    if buf.len() < size_of::<T>() {
        return None;
    }
    let mut val: T = unsafe { zeroed() };
    unsafe {
        std::ptr::copy_nonoverlapping(buf.as_ptr(), (&raw mut val).cast::<u8>(), size_of::<T>());
    }
    Some(val)
}

pub fn as_bytes<T: WireType>(val: &T) -> &[u8] {
    unsafe { std::slice::from_raw_parts((val as *const T).cast::<u8>(), size_of::<T>()) }
}

pub fn cstr_from_slice(buf: &[u8]) -> Option<String> {
    let nul = buf.iter().position(|&b| b == 0)?;
    std::str::from_utf8(&buf[..nul]).ok().map(str::to_owned)
}

pub const fn align8(n: usize) -> usize {
    (n + 7) & !7
}

pub fn entry_out_for(ino: u64, attr: FuseAttr) -> FuseEntryOut {
    FuseEntryOut {
        nodeid: ino,
        generation: 1,
        entry_valid: 1,
        attr_valid: 1,
        entry_valid_nsec: 0,
        attr_valid_nsec: 0,
        attr,
    }
}

pub fn reply_err(dev: i32, unique: u64, errno: i32) {
    let hdr = FuseOutHeader {
        len: size_of::<FuseOutHeader>() as u32,
        error: -errno,
        unique,
    };
    let bytes = as_bytes(&hdr);
    // Kernel returns ENOENT when the caller already interrupted the request.
    let _ = unsafe { libc::write(dev, bytes.as_ptr().cast(), bytes.len()) };
}

pub fn reply_bytes(dev: i32, unique: u64, payload: &[u8]) -> io::Result<()> {
    let hdr = FuseOutHeader {
        len: (size_of::<FuseOutHeader>() + payload.len()) as u32,
        error: 0,
        unique,
    };
    let iov = [
        libc::iovec {
            iov_base: (&raw const hdr).cast_mut().cast(),
            iov_len: size_of::<FuseOutHeader>(),
        },
        libc::iovec {
            iov_base: payload.as_ptr().cast_mut().cast(),
            iov_len: payload.len(),
        },
    ];
    let count = if payload.is_empty() { 1 } else { 2 };
    let rc = unsafe { libc::writev(dev, iov.as_ptr(), count) };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

pub fn reply_two(dev: i32, unique: u64, p1: &[u8], p2: &[u8]) -> io::Result<()> {
    let hdr = FuseOutHeader {
        len: (size_of::<FuseOutHeader>() + p1.len() + p2.len()) as u32,
        error: 0,
        unique,
    };
    let iov = [
        libc::iovec {
            iov_base: (&raw const hdr).cast_mut().cast(),
            iov_len: size_of::<FuseOutHeader>(),
        },
        libc::iovec {
            iov_base: p1.as_ptr().cast_mut().cast(),
            iov_len: p1.len(),
        },
        libc::iovec {
            iov_base: p2.as_ptr().cast_mut().cast(),
            iov_len: p2.len(),
        },
    ];
    let rc = unsafe { libc::writev(dev, iov.as_ptr(), 3) };
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}
