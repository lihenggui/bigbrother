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

//! FUSE filesystem state, asynchronous MediaStore refresh worker, and dispatch.

mod dir;
mod file;
mod metadata;
mod upper;

use std::{
    collections::HashMap,
    mem::{size_of, zeroed},
    os::fd::{AsRawFd as _, OwnedFd},
    path::PathBuf,
    sync::{Arc, Condvar, Mutex, RwLock, atomic::AtomicU64, mpsc},
    thread,
    time::{Duration, Instant},
};

use super::{
    broker,
    protocol::{
        FUSE_ACCESS, FUSE_BATCH_FORGET, FUSE_BIG_WRITES, FUSE_CREATE, FUSE_DESTROY,
        FUSE_DO_READDIRPLUS, FUSE_FLUSH, FUSE_FORGET, FUSE_FSYNC, FUSE_FSYNCDIR, FUSE_GETATTR,
        FUSE_INIT, FUSE_KERNEL_MINOR_VERSION, FUSE_KERNEL_VERSION, FUSE_LOOKUP, FUSE_LSEEK,
        FUSE_MKDIR, FUSE_OPEN, FUSE_OPENDIR, FUSE_READ, FUSE_READDIR, FUSE_READDIRPLUS,
        FUSE_READDIRPLUS_AUTO, FUSE_RELEASE, FUSE_RELEASEDIR, FUSE_RENAME, FUSE_RENAME2,
        FUSE_RMDIR, FUSE_SETATTR, FUSE_STATFS, FUSE_UNLINK, FUSE_WRITE, FuseAttr,
        FuseBatchForgetIn, FuseForgetIn, FuseForgetOne, FuseInHeader, FuseInitIn, FuseInitOut,
        FuseKstatfs, FuseStatfsOut, as_bytes, read_struct, reply_bytes, reply_err,
    },
    tree::{MediaItem, MediaTree, Node, NodeKey, NodeTable, Origin},
};
use crate::{
    sandbox::dirs::MEDIA_RW,
    sync::{lock, read, write},
};

/// Minimum interval between asynchronous MediaStore refreshes.
const TREE_REFRESH_TTL: Duration = Duration::from_secs(5);
/// If the broker stays unreachable past this window, expire cached media metadata
/// rather than displaying stale entries indefinitely.
const STALE_EXPIRY: Duration = Duration::from_secs(30);
/// Bounded wait on the very first non-root directory listing before the initial
/// snapshot has arrived; `mount-gate` (uid 0) never waits.
const INITIAL_OPENDIR_WAIT: Duration = Duration::from_millis(500);

/// Bounded queue for asynchronous broker `OPEN` requests so slow MediaProvider
/// calls can never saturate the main FUSE metadata/I/O worker threads.
const OPEN_POOL_WORKERS: usize = 4;
const OPEN_POOL_QUEUE: usize = 32;

pub(super) struct BrokerOpenJob {
    pub dev: i32,
    pub unique: u64,
    pub ino: u64,
    pub item: MediaItem,
}

pub(super) struct FileHandle {
    pub ino: u64,
    pub fd: OwnedFd,
    pub origin: Origin,
}

pub(super) struct DirHandle {
    pub parent_rel: String,
    pub dir_fd: Option<OwnedFd>,
    pub names: Vec<String>,
}

struct RefreshState {
    requested: bool,
    stopped: bool,
    loaded_once: bool,
    last_attempt: Option<Instant>,
    last_success: Option<Instant>,
}

pub struct FsState {
    pub(super) pkg: String,
    pub(super) app_uid: u32,
    pub(super) broker_sock: PathBuf,
    pub(super) upper_fd: OwnedFd,
    pub(super) media: RwLock<MediaTree>,
    refresh_state: Mutex<RefreshState>,
    refresh_cv: Condvar,
    pub(super) nodes: Mutex<NodeTable>,
    pub(super) next_fh: AtomicU64,
    pub(super) handles: Mutex<HashMap<u64, FileHandle>>,
    pub(super) dir_handles: Mutex<HashMap<u64, DirHandle>>,
    pub(super) open_tx: Mutex<Option<mpsc::SyncSender<BrokerOpenJob>>>,
}

impl FsState {
    pub fn new(pkg: String, app_uid: u32, broker_sock: PathBuf, upper_fd: OwnedFd) -> Self {
        Self {
            pkg,
            app_uid,
            broker_sock,
            upper_fd,
            media: RwLock::new(MediaTree::default()),
            refresh_state: Mutex::new(RefreshState {
                requested: false,
                stopped: false,
                loaded_once: false,
                last_attempt: None,
                last_success: None,
            }),
            refresh_cv: Condvar::new(),
            nodes: Mutex::new(NodeTable::new()),
            next_fh: AtomicU64::new(1),
            handles: Mutex::new(HashMap::new()),
            dir_handles: Mutex::new(HashMap::new()),
            open_tx: Mutex::new(None),
        }
    }

    /// Spawn a dedicated worker pool for broker `OPEN` calls so slow MediaProvider
    /// IPC cannot saturate the FUSE dispatch workers serving metadata/admission.
    pub fn start_open_pool(self: &Arc<Self>) -> std::io::Result<Vec<thread::JoinHandle<()>>> {
        let (tx, rx) = mpsc::sync_channel::<BrokerOpenJob>(OPEN_POOL_QUEUE);
        let rx = Arc::new(Mutex::new(rx));
        *lock(&self.open_tx) = Some(tx);
        let mut handles = Vec::with_capacity(OPEN_POOL_WORKERS);
        for idx in 0..OPEN_POOL_WORKERS {
            let state = self.clone();
            let rx = rx.clone();
            let h = thread::Builder::new()
                .name(format!("mediafs-open-{idx}"))
                .spawn(move || {
                    loop {
                        let job = match lock(&rx).recv() {
                            Ok(job) => job,
                            Err(_) => break,
                        };
                        file::complete_media_open(&state, job);
                    }
                })?;
            handles.push(h);
        }
        Ok(handles)
    }

    pub fn stop_open_pool(&self) {
        *lock(&self.open_tx) = None;
    }

    /// Spawn the single event-driven background refresh thread. It sleeps on a
    /// condition variable when idle (zero periodic polling or timers) and keeps
    /// all broker I/O off the FUSE admission and lookup hot paths.
    pub fn start_refresh_worker(self: &Arc<Self>) -> std::io::Result<thread::JoinHandle<()>> {
        let state = self.clone();
        thread::Builder::new()
            .name("mediafs-refresh".into())
            .spawn(move || state.refresh_loop())
    }

    pub fn stop_refresh_worker(&self) {
        let mut st = lock(&self.refresh_state);
        st.stopped = true;
        self.refresh_cv.notify_all();
    }

    pub fn trigger_refresh_if_stale(&self) {
        let mut st = lock(&self.refresh_state);
        let due = st
            .last_attempt
            .is_none_or(|t| t.elapsed() >= TREE_REFRESH_TTL);
        if due && !st.requested && !st.stopped {
            st.requested = true;
            self.refresh_cv.notify_one();
        }
    }

    /// Non-blocking refresh trigger for root (`mount-gate`), or a brief bounded
    /// wait on the very first non-root directory open so galleries see media on
    /// first launch without ever stalling admission.
    pub(super) fn trigger_and_wait_initial(&self, caller_uid: u32) {
        self.trigger_refresh_if_stale();
        if caller_uid == 0 {
            return;
        }
        let mut st = lock(&self.refresh_state);
        if st.loaded_once || st.stopped {
            return;
        }
        let deadline = Instant::now() + INITIAL_OPENDIR_WAIT;
        while !st.loaded_once && !st.stopped {
            let Some(rem) = deadline.checked_duration_since(Instant::now()) else {
                break;
            };
            st = match self.refresh_cv.wait_timeout(st, rem) {
                Ok((guard, _)) => guard,
                Err(poisoned) => poisoned.into_inner().0,
            };
        }
    }

    fn refresh_loop(&self) {
        loop {
            {
                let mut st = lock(&self.refresh_state);
                while !st.requested && !st.stopped {
                    st = match self.refresh_cv.wait(st) {
                        Ok(guard) => guard,
                        Err(poisoned) => poisoned.into_inner(),
                    };
                }
                if st.stopped {
                    return;
                }
                st.requested = false;
                st.last_attempt = Some(Instant::now());
            }

            let fetched = broker::list(&self.broker_sock, self.app_uid, &self.pkg);
            match fetched {
                Ok(tree) => {
                    *write(&self.media) = tree.clone();
                    lock(&self.nodes).sync_with_media(&tree);
                    let mut st = lock(&self.refresh_state);
                    st.loaded_once = true;
                    st.last_success = Some(Instant::now());
                    self.refresh_cv.notify_all();
                }
                Err(_) => {
                    let expired = {
                        let mut st = lock(&self.refresh_state);
                        st.loaded_once = true;
                        let exp = st.last_success.is_some_and(|t| t.elapsed() >= STALE_EXPIRY);
                        self.refresh_cv.notify_all();
                        exp
                    };
                    if expired {
                        let empty = MediaTree::default();
                        *write(&self.media) = empty.clone();
                        lock(&self.nodes).sync_with_media(&empty);
                    }
                }
            }
        }
    }

    #[cfg(test)]
    pub(crate) fn set_media_for_test(&self, tree: MediaTree) {
        *write(&self.media) = tree.clone();
        lock(&self.nodes).sync_with_media(&tree);
        let mut st = lock(&self.refresh_state);
        st.loaded_once = true;
        st.last_attempt = Some(Instant::now());
        st.last_success = Some(Instant::now());
    }

    pub(super) fn node_of(&self, ino: u64) -> Option<Node> {
        lock(&self.nodes).get(ino)
    }

    pub(super) fn attr_from_stat(&self, ino: u64, st: &libc::stat) -> FuseAttr {
        FuseAttr {
            ino,
            size: st.st_size.max(0) as u64,
            blocks: st.st_blocks.max(0) as u64,
            atime: st.st_atime.max(0) as u64,
            mtime: st.st_mtime.max(0) as u64,
            ctime: st.st_ctime.max(0) as u64,
            atimensec: st.st_atime_nsec as u32,
            mtimensec: st.st_mtime_nsec as u32,
            ctimensec: st.st_ctime_nsec as u32,
            mode: st.st_mode,
            nlink: st.st_nlink as u32,
            uid: self.app_uid,
            gid: MEDIA_RW,
            rdev: st.st_rdev as u32,
            blksize: 4096,
            flags: 0,
        }
    }

    pub(super) fn attr_for_media(&self, ino: u64, item: &MediaItem) -> FuseAttr {
        FuseAttr {
            ino,
            size: item.size,
            blocks: item.size.div_ceil(512),
            atime: item.mtime,
            mtime: item.mtime,
            ctime: item.mtime,
            atimensec: 0,
            mtimensec: 0,
            ctimensec: 0,
            mode: libc::S_IFREG | 0o444,
            nlink: 1,
            uid: self.app_uid,
            gid: MEDIA_RW,
            rdev: 0,
            blksize: 4096,
            flags: 0,
        }
    }

    pub(super) fn attr_for_synthetic_dir(&self, ino: u64) -> FuseAttr {
        FuseAttr {
            ino,
            size: 4096,
            blocks: 8,
            atime: 0,
            mtime: 0,
            ctime: 0,
            atimensec: 0,
            mtimensec: 0,
            ctimensec: 0,
            mode: libc::S_IFDIR | 0o2770,
            nlink: 2,
            uid: self.app_uid,
            gid: MEDIA_RW,
            rdev: 0,
            blksize: 4096,
            flags: 0,
        }
    }

    /// Resolve `rel` across upper (private) then lower (media/synthetic).
    /// Increments `nlookup` only when `inc_lookup` is true; plain `READDIR`
    /// (`inc_lookup == false`) never allocates unreferenced nodes into `NodeTable`.
    pub(super) fn resolve_rel(
        &self,
        rel: &str,
        inc_lookup: bool,
    ) -> Result<Option<(u64, FuseAttr)>, i32> {
        if let Some(st) = upper::stat_rel(self.upper_fd.as_raw_fd(), rel)? {
            let key = NodeKey::Private {
                dev: st.st_dev,
                ino: st.st_ino,
            };
            let ino = if inc_lookup {
                lock(&self.nodes).lookup_or_alloc(rel, Origin::Private, key)
            } else {
                lock(&self.nodes)
                    .peek_existing(rel, Origin::Private, key)
                    .unwrap_or(((st.st_ino & 0x3fff_ffff) << 2) | (Origin::Private as u64))
            };
            return Ok(Some((ino, self.attr_from_stat(ino, &st))));
        }
        let media = read(&self.media);
        if let Some(item) = media.files.get(rel) {
            let key = NodeKey::Media {
                kind: item.kind,
                id: item.id,
            };
            let ino = if inc_lookup {
                lock(&self.nodes).lookup_or_alloc(rel, Origin::Media, key)
            } else {
                lock(&self.nodes)
                    .peek_existing(rel, Origin::Media, key)
                    .unwrap_or(((item.id & 0x3fff_ffff) << 2) | (Origin::Media as u64))
            };
            return Ok(Some((ino, self.attr_for_media(ino, item))));
        }
        if media.dirs.contains_key(rel) {
            let ino = if inc_lookup {
                lock(&self.nodes).lookup_or_alloc(rel, Origin::Synthetic, NodeKey::Synthetic)
            } else {
                lock(&self.nodes)
                    .peek_existing(rel, Origin::Synthetic, NodeKey::Synthetic)
                    .unwrap_or(2 | (Origin::Synthetic as u64))
            };
            return Ok(Some((ino, self.attr_for_synthetic_dir(ino))));
        }
        Ok(None)
    }
}

pub fn handle_request(dev: i32, state: &FsState, buf: &[u8]) {
    let Some(hdr) = read_struct::<FuseInHeader>(buf) else {
        return;
    };
    let declared = hdr.len as usize;
    if declared < size_of::<FuseInHeader>() || declared > buf.len() {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    }
    let body = &buf[size_of::<FuseInHeader>()..declared];
    match hdr.opcode {
        FUSE_INIT => handle_init(dev, &hdr, body),
        FUSE_DESTROY => {
            let _ = reply_bytes(dev, hdr.unique, &[]);
        }
        FUSE_FORGET => handle_forget(state, &hdr, body),
        FUSE_BATCH_FORGET => handle_batch_forget(state, body),
        FUSE_LOOKUP => metadata::handle_lookup(dev, state, &hdr, body),
        FUSE_GETATTR => metadata::handle_getattr(dev, state, &hdr, body),
        FUSE_SETATTR => metadata::handle_setattr(dev, state, &hdr, body),
        FUSE_ACCESS => {
            let _ = reply_bytes(dev, hdr.unique, &[]);
        }
        FUSE_OPEN => file::handle_open(dev, state, &hdr, body),
        FUSE_CREATE => file::handle_create(dev, state, &hdr, body),
        FUSE_READ => file::handle_read(dev, state, &hdr, body),
        FUSE_WRITE => file::handle_write(dev, state, &hdr, body),
        FUSE_LSEEK => file::handle_lseek(dev, state, &hdr, body),
        FUSE_FSYNC => file::handle_fsync(dev, state, &hdr, body),
        FUSE_FLUSH => {
            let _ = reply_bytes(dev, hdr.unique, &[]);
        }
        FUSE_RELEASE => file::handle_release(dev, state, &hdr, body),
        FUSE_MKDIR => dir::handle_mkdir(dev, state, &hdr, body),
        FUSE_UNLINK => dir::handle_unlink(dev, state, &hdr, body),
        FUSE_RMDIR => dir::handle_rmdir(dev, state, &hdr, body),
        FUSE_RENAME | FUSE_RENAME2 => dir::handle_rename(dev, state, &hdr, body),
        FUSE_OPENDIR => dir::handle_opendir(dev, state, &hdr),
        FUSE_READDIR | FUSE_READDIRPLUS => dir::handle_readdir(dev, state, &hdr, body),
        FUSE_FSYNCDIR => dir::handle_fsyncdir(dev, state, &hdr, body),
        FUSE_RELEASEDIR => dir::handle_releasedir(dev, state, &hdr, body),
        FUSE_STATFS => handle_statfs(dev, state, &hdr),
        _ => reply_err(dev, hdr.unique, libc::ENOSYS),
    }
}

fn handle_init(dev: i32, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseInitIn>(body) else {
        reply_err(dev, hdr.unique, libc::EINVAL);
        return;
    };
    let flags = inp.flags & (FUSE_DO_READDIRPLUS | FUSE_READDIRPLUS_AUTO | FUSE_BIG_WRITES);
    let out = FuseInitOut {
        major: FUSE_KERNEL_VERSION,
        minor: FUSE_KERNEL_MINOR_VERSION.min(inp.minor),
        max_readahead: inp.max_readahead.min(131_072),
        flags,
        max_background: 16,
        congestion_threshold: 12,
        max_write: 131_072,
        time_gran: 1,
        max_pages: 32,
        map_alignment: 0,
        flags2: 0,
        unused: [0; 7],
    };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}

fn handle_forget(state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    if let Some(inp) = read_struct::<FuseForgetIn>(body) {
        lock(&state.nodes).forget(hdr.nodeid, inp.nlookup);
    }
}

fn handle_batch_forget(state: &FsState, body: &[u8]) {
    let Some(inp) = read_struct::<FuseBatchForgetIn>(body) else {
        return;
    };
    let rest = &body[size_of::<FuseBatchForgetIn>()..];
    let item_size = size_of::<FuseForgetOne>();
    let max_items = rest.len() / item_size;
    let count = (inp.count as usize).min(max_items);
    let mut nodes = lock(&state.nodes);
    for i in 0..count {
        if let Some(one) = read_struct::<FuseForgetOne>(&rest[i * item_size..]) {
            nodes.forget(one.nodeid, one.nlookup);
        }
    }
}

fn handle_statfs(dev: i32, state: &FsState, hdr: &FuseInHeader) {
    let mut vfs: libc::statvfs = unsafe { zeroed() };
    if unsafe { libc::fstatvfs(state.upper_fd.as_raw_fd(), &raw mut vfs) } != 0 {
        reply_err(dev, hdr.unique, libc::EIO);
        return;
    }
    let out = FuseStatfsOut {
        st: FuseKstatfs {
            blocks: vfs.f_blocks as u64,
            bfree: vfs.f_bfree as u64,
            bavail: vfs.f_bavail as u64,
            files: vfs.f_files as u64,
            ffree: vfs.f_ffree as u64,
            bsize: vfs.f_bsize as u32,
            namelen: vfs.f_namemax as u32,
            frsize: vfs.f_frsize as u32,
            padding: 0,
            spare: [0; 6],
        },
    };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}
