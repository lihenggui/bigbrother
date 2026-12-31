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

mod changes;
mod dir;
mod file;
mod library;
mod metadata;
mod names;
mod own;
mod photos;
mod shared;
mod upper;

use std::{
    collections::HashMap,
    mem::size_of,
    os::fd::OwnedFd,
    path::PathBuf,
    sync::{Arc, Condvar, Mutex, RwLock, atomic::AtomicU64, mpsc},
    thread,
    time::{Duration, Instant},
};

use rustix::{
    fs::{FileType, OFlags, Stat, fstatvfs},
    io::Errno,
};

use super::{
    broker,
    protocol::{
        Device, FUSE_ACCESS, FUSE_AUTO_INVAL_DATA, FUSE_BATCH_FORGET, FUSE_BIG_WRITES, FUSE_CREATE,
        FUSE_DESTROY, FUSE_DO_READDIRPLUS, FUSE_FLUSH, FUSE_FORGET, FUSE_FSYNC, FUSE_FSYNCDIR,
        FUSE_GETATTR, FUSE_INIT, FUSE_KERNEL_MINOR_VERSION, FUSE_KERNEL_VERSION, FUSE_LOOKUP,
        FUSE_LSEEK, FUSE_MKDIR, FUSE_OPEN, FUSE_OPENDIR, FUSE_READ, FUSE_READDIR, FUSE_READDIRPLUS,
        FUSE_READDIRPLUS_AUTO, FUSE_RELEASE, FUSE_RELEASEDIR, FUSE_RENAME, FUSE_RENAME2,
        FUSE_RMDIR, FUSE_SETATTR, FUSE_STATFS, FUSE_UNLINK, FUSE_WRITE, FuseAttr,
        FuseBatchForgetIn, FuseForgetIn, FuseForgetOne, FuseInHeader, FuseInitIn, FuseInitOut,
        FuseKstatfs, FuseStatfsOut, as_bytes, read_struct, reply_bytes, reply_err,
    },
    tree::{FileId, MediaItem, MediaTree, Node, NodeKey, NodeTable, Origin},
};
use changes::Opened;
pub use names::Names;
pub use shared::Shared;

use crate::{
    dir::Dir,
    sandbox::dirs::MEDIA_RW,
    sync::{lock, read, write},
};

/// Minimum interval between MediaStore refreshes for cached snapshots.
const TREE_REFRESH_TTL: Duration = Duration::from_secs(2);
/// Coalescing interval when a non-root lookup misses so newly granted
/// permissions or newly created photos appear promptly without flooding IPC.
const MISS_REFRESH_COOLDOWN: Duration = Duration::from_millis(100);
/// Expire cached media metadata if the broker stays unreachable past this window.
const STALE_EXPIRY: Duration = Duration::from_secs(5);
/// Bounded wait for non-root lookups and directory opens when the snapshot is
/// uninitialized or stale; `mount-gate` (`uid == 0`) never waits.
const REFRESH_WAIT: Duration = Duration::from_millis(500);

/// Bounded lazy worker pool for broker `OPEN` calls so slow MediaProvider
/// IPC cannot saturate FUSE dispatch workers serving metadata/admission.
const OPEN_POOL_WORKERS: usize = 2;

pub(super) struct BrokerOpenJob {
    pub dev: Device,
    pub unique: u64,
    pub ino: u64,
    pub what: BrokerOpen,
}

pub(super) enum BrokerOpen {
    Media(MediaItem),
    /// A photo or video in a shared folder, and how the app opens it.
    Shared(OFlags),
}

pub(super) struct FileHandle {
    pub ino: u64,
    pub fd: OwnedFd,
    /// What the app reads in place of `fd`: a photo without its location.
    pub read_from: Option<OwnedFd>,
    pub origin: Origin,
    /// For a file in a shared folder that is written to or is a photo.
    pub shared: Option<Opened>,
    /// Written to, in a shared folder: the media library is told once the
    /// app closes it.
    pub changed: bool,
}

impl FileHandle {
    pub fn new(ino: u64, fd: OwnedFd, origin: Origin) -> Self {
        Self {
            ino,
            fd,
            read_from: None,
            origin,
            shared: None,
            changed: false,
        }
    }
}

pub(super) struct DirHandle {
    pub parent_rel: String,
    pub dir: Option<Dir>,
    pub names: Vec<String>,
}

#[derive(Default)]
struct RefreshState {
    requested: bool,
    stopped: bool,
    loaded_once: bool,
    completed_seq: u64,
    last_attempt: Option<Instant>,
    last_success: Option<Instant>,
}

#[derive(Default)]
struct OpenPool {
    enabled: bool,
    /// Not bounded: an app has no more opens under way than it has threads.
    tx: Option<mpsc::Sender<BrokerOpenJob>>,
    workers: Vec<thread::JoinHandle<()>>,
}

pub struct FsState {
    pub(super) pkg: String,
    pub(super) app_uid: u32,
    pub(super) broker_sock: PathBuf,
    pub(super) upper: Dir,
    pub(super) shared: Shared,
    library: library::Library,
    /// Whether the photos and videos Android lets the app read are shown.
    photos: bool,
    media: RwLock<Arc<MediaTree>>,
    refresh_state: Mutex<RefreshState>,
    refresh_cv: Condvar,
    pub(super) nodes: Mutex<NodeTable>,
    pub(super) next_fh: AtomicU64,
    pub(super) handles: Mutex<HashMap<u64, FileHandle>>,
    pub(super) dir_handles: Mutex<HashMap<u64, DirHandle>>,
    open_pool: Mutex<OpenPool>,
}

impl FsState {
    pub fn new(
        pkg: String,
        app_uid: u32,
        broker_sock: PathBuf,
        upper: Dir,
        photos: bool,
        shared: Shared,
    ) -> Self {
        Self {
            pkg,
            app_uid,
            broker_sock,
            upper,
            shared,
            library: library::Library::default(),
            photos,
            media: RwLock::new(Arc::new(MediaTree::default())),
            refresh_state: Mutex::default(),
            refresh_cv: Condvar::new(),
            nodes: Mutex::new(NodeTable::new()),
            next_fh: AtomicU64::new(1),
            handles: Mutex::new(HashMap::new()),
            dir_handles: Mutex::new(HashMap::new()),
            open_pool: Mutex::new(OpenPool::default()),
        }
    }

    pub fn enable_open_pool(&self) {
        lock(&self.open_pool).enabled = true;
    }

    pub fn shutdown_open_pool(&self) {
        let workers = {
            let mut pool = lock(&self.open_pool);
            pool.enabled = false;
            pool.tx = None;
            std::mem::take(&mut pool.workers)
        };
        for handle in workers {
            let _ = handle.join();
        }
    }

    /// Dispatch an `OPEN` that asks the broker onto the lazy worker pool when
    /// enabled, or run inline in unit tests.
    pub(super) fn dispatch_open(self: &Arc<Self>, job: BrokerOpenJob) {
        let sender = {
            let mut pool = lock(&self.open_pool);
            if !pool.enabled {
                None
            } else {
                if pool.tx.is_none() {
                    let (tx, rx) = mpsc::channel::<BrokerOpenJob>();
                    let rx = Arc::new(Mutex::new(rx));
                    let mut workers = Vec::with_capacity(OPEN_POOL_WORKERS);
                    for idx in 0..OPEN_POOL_WORKERS {
                        let state = self.clone();
                        let rx = rx.clone();
                        if let Ok(h) = thread::Builder::new()
                            .name(format!("mediafs-open-{idx}"))
                            .spawn(move || {
                                loop {
                                    let job = match lock(&rx).recv() {
                                        Ok(job) => job,
                                        Err(_) => break,
                                    };
                                    file::complete_open(&state, job);
                                }
                            })
                        {
                            workers.push(h);
                        }
                    }
                    if !workers.is_empty() {
                        pool.tx = Some(tx);
                        pool.workers = workers;
                    }
                }
                pool.tx.clone()
            }
        };
        if let Some(tx) = sender {
            let (dev, unique) = (job.dev.clone(), job.unique);
            if tx.send(job).is_err() {
                reply_err(&dev, unique, Errno::IO);
            }
        } else {
            file::complete_open(self, job);
        }
    }

    /// Spawn the background refresh thread. It waits on a condition variable when
    /// idle (no polling timers) and keeps broker I/O off lookup and admission paths.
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
        if !self.photos {
            return;
        }
        let mut st = lock(&self.refresh_state);
        let due = st
            .last_attempt
            .is_none_or(|t| t.elapsed() >= TREE_REFRESH_TTL);
        if due && !st.requested && !st.stopped {
            st.requested = true;
            self.refresh_cv.notify_one();
        }
    }

    /// Return the current media tree, expiring it immediately if `last_success`
    /// is older than `STALE_EXPIRY` so stale metadata is never served.
    pub(super) fn current_media(&self) -> Arc<MediaTree> {
        let expired = {
            let st = lock(&self.refresh_state);
            st.last_success.is_some_and(|t| t.elapsed() >= STALE_EXPIRY)
        };
        if expired && !read(&self.media).files.is_empty() {
            let empty = Arc::new(MediaTree::default());
            *write(&self.media) = empty.clone();
            self.sync_nodes(&empty);
            return empty;
        }
        Arc::clone(&*read(&self.media))
    }

    /// Refresh the media tree when uninitialized or stale. Root (`mount-gate`)
    /// never waits; non-root callers wait up to `REFRESH_WAIT` for the in-flight
    /// broker listing to finish so first direct-path opens and revocations take
    /// effect immediately.
    pub(super) fn ensure_fresh(&self, caller_uid: u32, on_miss: bool) {
        if !self.photos {
            return;
        }
        if caller_uid == 0 {
            self.trigger_refresh_if_stale();
            return;
        }
        let ttl = if on_miss {
            MISS_REFRESH_COOLDOWN
        } else {
            TREE_REFRESH_TTL
        };
        let mut st = lock(&self.refresh_state);
        if st.stopped {
            return;
        }
        let due = !st.loaded_once || st.last_attempt.is_none_or(|t| t.elapsed() >= ttl);
        if !due {
            return;
        }
        let target_seq = st.completed_seq.saturating_add(1);
        if !st.requested {
            st.requested = true;
            self.refresh_cv.notify_one();
        }
        let deadline = Instant::now() + REFRESH_WAIT;
        while st.completed_seq < target_seq && !st.stopped {
            let Some(rem) = deadline.checked_duration_since(Instant::now()) else {
                break;
            };
            st = match self.refresh_cv.wait_timeout(st, rem) {
                Ok((guard, _)) => guard,
                Err(poisoned) => poisoned.into_inner().0,
            };
        }
    }

    fn sync_nodes(&self, media: &MediaTree) {
        lock(&self.nodes).sync_with_media(media, |rel| self.shared.leads(rel));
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
                    let tree = Arc::new(tree);
                    *write(&self.media) = tree.clone();
                    self.sync_nodes(&tree);
                    let mut st = lock(&self.refresh_state);
                    st.loaded_once = true;
                    st.completed_seq = st.completed_seq.saturating_add(1);
                    st.last_success = Some(Instant::now());
                    self.refresh_cv.notify_all();
                }
                Err(_) => {
                    let expired = {
                        let mut st = lock(&self.refresh_state);
                        st.completed_seq = st.completed_seq.saturating_add(1);
                        let exp = st.last_success.is_some_and(|t| t.elapsed() >= STALE_EXPIRY);
                        self.refresh_cv.notify_all();
                        exp
                    };
                    if expired {
                        let empty = Arc::new(MediaTree::default());
                        *write(&self.media) = empty.clone();
                        self.sync_nodes(&empty);
                    }
                }
            }
        }
    }

    #[cfg(test)]
    pub(crate) fn set_media_for_test(&self, tree: MediaTree) {
        let tree = Arc::new(tree);
        *write(&self.media) = tree.clone();
        self.sync_nodes(&tree);
        let mut st = lock(&self.refresh_state);
        st.loaded_once = true;
        st.last_attempt = Some(Instant::now());
        st.last_success = Some(Instant::now());
    }

    #[cfg(test)]
    pub(crate) fn age_media_for_test(&self, age: Duration) {
        let past = Instant::now().checked_sub(age).unwrap_or_else(Instant::now);
        let mut st = lock(&self.refresh_state);
        st.last_attempt = Some(past);
        st.last_success = Some(past);
    }

    #[cfg(test)]
    pub(crate) fn refresh_requested_for_test(&self) -> bool {
        lock(&self.refresh_state).requested
    }

    pub(super) fn node_of(&self, ino: u64) -> Option<Node> {
        lock(&self.nodes).get(ino)
    }

    pub(super) fn attr_from_stat(&self, ino: u64, st: &Stat) -> FuseAttr {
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
            nlink: st.st_nlink as _,
            uid: self.app_uid,
            gid: MEDIA_RW,
            rdev: st.st_rdev as u32,
            blksize: 4096,
            flags: 0,
        }
    }

    /// As the app's own: the system lets it in by its folder.
    pub(super) fn attr_for_shared(&self, ino: u64, st: &Stat) -> FuseAttr {
        let dir = FileType::from_raw_mode(st.st_mode) == FileType::Directory;
        FuseAttr {
            mode: if dir {
                libc::S_IFDIR | 0o2770
            } else {
                libc::S_IFREG | 0o660
            },
            ..self.attr_from_stat(ino, st)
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

    /// Resolve `rel` in the upper (private) layer only. `inc_lookup` is that
    /// of `resolve_rel`.
    pub(super) fn resolve_private(
        &self,
        rel: &str,
        inc_lookup: bool,
    ) -> rustix::io::Result<Option<(u64, FuseAttr)>> {
        let Some(st) = upper::stat_rel(&self.upper, rel)? else {
            return Ok(None);
        };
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
        Ok(Some((ino, self.attr_from_stat(ino, &st))))
    }

    /// Resolve `rel` in a shared folder, where only the device's own files
    /// are. `inc_lookup` is that of `resolve_rel`.
    fn resolve_shared(
        &self,
        rel: &str,
        inc_lookup: bool,
    ) -> rustix::io::Result<Option<(u64, FuseAttr)>> {
        let Some(st) = self.shared.stat(rel)? else {
            return Ok(None);
        };
        let key = NodeKey::Shared(FileId::of(&st));
        let mut nodes = lock(&self.nodes);
        let ino = if inc_lookup {
            nodes.lookup_or_alloc(rel, Origin::Shared, key)
        } else {
            nodes
                .peek_existing(rel, Origin::Shared, key)
                .unwrap_or(((st.st_ino & 0x3fff_ffff) << 2) | (Origin::Shared as u64))
        };
        Ok(Some((ino, self.attr_for_shared(ino, &st))))
    }

    /// Resolve `rel` in a shared folder, or else across upper (private) then
    /// lower (media/synthetic).
    /// Increments `nlookup` only when `inc_lookup` is true; plain `READDIR`
    /// (`inc_lookup == false`) never allocates unreferenced nodes into `NodeTable`.
    pub(super) fn resolve_rel(
        &self,
        rel: &str,
        inc_lookup: bool,
    ) -> rustix::io::Result<Option<(u64, FuseAttr)>> {
        if self.shared.holds(rel) {
            return self.resolve_shared(rel, inc_lookup);
        }
        if let Some(found) = self.resolve_private(rel, inc_lookup)? {
            return Ok(Some(found));
        }
        let media = self.current_media();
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
        if media.dirs.contains_key(rel) || self.shared.leads(rel) {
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

pub fn handle_request(dev: &Device, state: &Arc<FsState>, buf: &[u8]) {
    let Some(hdr) = read_struct::<FuseInHeader>(buf) else {
        return;
    };
    let declared = hdr.len as usize;
    if declared < size_of::<FuseInHeader>() || declared > buf.len() {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    }
    let body = &buf[size_of::<FuseInHeader>()..declared];
    match hdr.opcode {
        FUSE_INIT => handle_init(dev, state, &hdr, body),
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
        FUSE_FLUSH => file::handle_flush(dev, state, &hdr, body),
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
        _ => reply_err(dev, hdr.unique, Errno::NOSYS),
    }
}

fn handle_init(dev: &Device, state: &FsState, hdr: &FuseInHeader, body: &[u8]) {
    let Some(inp) = read_struct::<FuseInitIn>(body) else {
        reply_err(dev, hdr.unique, Errno::INVAL);
        return;
    };
    let mut wanted = FUSE_DO_READDIRPLUS | FUSE_READDIRPLUS_AUTO | FUSE_BIG_WRITES;
    if state.shared.folders().next().is_some() {
        // Another app can write to a file this one has open.
        wanted |= FUSE_AUTO_INVAL_DATA;
    }
    let flags = inp.flags & wanted;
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

fn handle_statfs(dev: &Device, state: &FsState, hdr: &FuseInHeader) {
    let Ok(vfs) = fstatvfs(&state.upper) else {
        reply_err(dev, hdr.unique, Errno::IO);
        return;
    };
    let out = FuseStatfsOut {
        st: FuseKstatfs {
            blocks: vfs.f_blocks,
            bfree: vfs.f_bfree,
            bavail: vfs.f_bavail,
            files: vfs.f_files,
            ffree: vfs.f_ffree,
            bsize: vfs.f_bsize as u32,
            namelen: vfs.f_namemax as u32,
            frsize: vfs.f_frsize as u32,
            padding: 0,
            spare: [0; 6],
        },
    };
    let _ = reply_bytes(dev, hdr.unique, as_bytes(&out));
}
