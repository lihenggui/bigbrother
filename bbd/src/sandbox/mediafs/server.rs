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

//! Independent `bbd mediafs` FUSE process entry point.
//!
//! Double-forks while single-threaded so the spawning daemon immediately reaps
//! the intermediate process (no zombies) while the grandchild is reparented to
//! PID 1 and survives `bbd run` restarts without disconnecting active mounts.

use std::{
    ffi::CString,
    fs::{self, File},
    io::{self, Write as _},
    os::fd::{AsRawFd as _, RawFd},
    path::{Path, PathBuf},
    sync::Arc,
    thread,
};

use anyhow::Context as _;
use rustix::{
    io::{Errno, read},
    mount::{MountFlags, MountPropagationFlags, UnmountFlags, mount, mount_change, unmount},
    process::setsid,
    stdio::{dup2_stdin, dup2_stdout},
    thread::{UnshareFlags, unshare_unsafe},
};

use super::{
    ops::{FsState, Names, Shared, handle_request},
    protocol::Device,
};
use crate::{
    packages::user_of,
    sandbox::{dirs, items::View, mounts},
};

const WORKER_THREADS: usize = 4;
const READ_BUFFER_BYTES: usize = 128 * 1024 + 4096;

#[derive(clap::Args, Debug)]
pub struct MediaFsArgs {
    /// Mount point under `<db_dir>/mediafs/<uid>-<install_id>`.
    #[arg(long)]
    pub mount_point: PathBuf,
    /// Sandbox generation directory name (`<uid>-<install_id>`).
    #[arg(long)]
    pub generation: String,
    /// Target application UID.
    #[arg(long)]
    pub uid: u32,
    /// Target package name (read from environment if omitted).
    #[arg(long, env = "BB_MEDIAFS_PACKAGE")]
    pub package: String,
    /// Root-only media broker Unix domain socket path.
    #[arg(long)]
    pub broker: PathBuf,
    /// What the storage shows of the device's (`View::to_text`), read from
    /// the environment, which other apps cannot see.
    #[arg(long, env = "BB_MEDIAFS_VIEW")]
    pub view: String,
}

pub fn run(args: MediaFsArgs) -> anyhow::Result<()> {
    // Double-fork before spawning any threads so the spawning daemon can reap
    // its direct child immediately while PID 1 adopts the serving grandchild.
    daemonize_to_init()?;
    // Isolate the FUSE mount in a private slave mount namespace so nothing under
    // `<db_dir>/mediafs` ever propagates to PID 1, zygote, or app mountinfo.
    isolate_mount_namespace()?;

    let media = mounts::media_of(args.uid);
    let sandbox = dirs::open_sandbox(Path::new(&media), args.uid, &args.generation)
        .context("opening the app sandbox directory")?;

    fs::create_dir_all(&args.mount_point).context("creating mediafs mount point")?;
    let dev = open_fuse_device()?;
    mount_fuse(&args.mount_point, dev.as_raw_fd())?;
    let mut mount_guard = MountGuard {
        path: &args.mount_point,
        active: true,
    };

    let view = View::parse(&args.view).context("reading what the storage shows")?;
    let names = (args.broker.parent().zip(args.mount_point.parent()))
        .map(|(data, mounts)| Names::new(data.to_owned(), mounts.to_owned()))
        .context("finding the directories to lock")?;
    let shared = Shared::of_user(view.folders, user_of(args.uid), names);
    let state = Arc::new(FsState::new(
        args.package,
        args.uid,
        args.broker,
        sandbox,
        view.photos,
        shared,
    ));
    state.enable_open_pool();
    let refresh_handle = state
        .start_refresh_worker()
        .context("starting mediafs refresh worker")?;
    state.trigger_refresh_if_stale();
    let library_handle = state
        .start_library_worker()
        .context("starting mediafs library worker")?;

    let workers = spawn_workers(&dev, &state)?;

    // Signal readiness only after the mount, refresh worker, and FUSE worker
    // pool are live. Any error or EPIPE before disarming detaches the mount.
    let signaled = {
        let mut stdout = io::stdout().lock();
        writeln!(stdout, "READY {}", std::process::id()).and_then(|()| stdout.flush())
    };
    if let Err(err) = signaled {
        state.shutdown_open_pool();
        state.stop_refresh_worker();
        state.stop_library_worker();
        drop(mount_guard);
        let _ = refresh_handle.join();
        let _ = library_handle.join();
        return Err(err).context("signaling mediafs readiness (spawner gone)");
    }
    mount_guard.active = false;
    redirect_stdio_to_null();

    for handle in workers {
        // Join all workers even if one panicked during shutdown.
        let _ = handle.join();
    }
    state.shutdown_open_pool();
    state.stop_refresh_worker();
    state.stop_library_worker();
    let _ = refresh_handle.join();
    let _ = library_handle.join();
    Ok(())
}

struct MountGuard<'a> {
    path: &'a Path,
    active: bool,
}

impl Drop for MountGuard<'_> {
    fn drop(&mut self) {
        if self.active {
            // The mount ends with the namespace of this process at the latest.
            let _ = unmount(self.path, UnmountFlags::DETACH);
        }
    }
}

fn daemonize_to_init() -> anyhow::Result<()> {
    // Detach into a new session so signals to `bbd run` do not reach mediafs.
    match setsid() {
        Ok(_) | Err(Errno::PERM) => {}
        Err(e) => return Err(e).context("setsid failed"),
    }
    // SAFETY: no thread was started yet, so the child finds no lock held by one.
    let pid = unsafe { libc::fork() };
    anyhow::ensure!(pid >= 0, "fork failed: {}", io::Error::last_os_error());
    if pid > 0 {
        // Exit immediately without flushing or closing the child's stdout pipe.
        // SAFETY: `_exit` has no preconditions.
        unsafe { libc::_exit(0) };
    }
    Ok(())
}

fn isolate_mount_namespace() -> anyhow::Result<()> {
    // SAFETY: only unsharing the descriptor table (`UnshareFlags::FILES`) is unsafe.
    unsafe { unshare_unsafe(UnshareFlags::NEWNS) }.context("unshare(CLONE_NEWNS) failed")?;
    mount_change(
        "/",
        MountPropagationFlags::REC | MountPropagationFlags::DOWNSTREAM,
    )
    .context("making mediafs mount namespace slave failed")
}

fn open_fuse_device() -> anyhow::Result<Device> {
    let dev = File::options()
        .read(true)
        .write(true)
        .open("/dev/fuse")
        .context("open /dev/fuse failed")?;
    Ok(Arc::new(dev.into()))
}

fn mount_fuse(mount_point: &Path, fuse_raw_fd: RawFd) -> anyhow::Result<()> {
    // Do NOT pass `context=`: Android SELinux MLS requires genfscon default
    // labeling so untrusted apps inherit their own MLS categories on file create.
    let opts = format!(
        "fd={fuse_raw_fd},rootmode=40000,user_id=0,group_id=0,allow_other,default_permissions"
    );
    let c_opts = CString::new(opts).context("invalid fuse mount options")?;
    mount(
        "fuse",
        mount_point,
        "fuse",
        MountFlags::NOSUID | MountFlags::NODEV,
        c_opts.as_c_str(),
    )
    .context("mounting fuse failed")
}

fn spawn_workers(
    dev: &Device,
    state: &Arc<FsState>,
) -> anyhow::Result<Vec<thread::JoinHandle<()>>> {
    let mut threads = Vec::with_capacity(WORKER_THREADS);
    for idx in 0..WORKER_THREADS {
        let (dev, st) = (dev.clone(), state.clone());
        let handle = thread::Builder::new()
            .name(format!("mediafs-{idx}"))
            .spawn(move || worker_loop(&dev, &st))
            .context("spawning mediafs worker thread")?;
        threads.push(handle);
    }
    Ok(threads)
}

fn worker_loop(dev: &Device, state: &Arc<FsState>) {
    let mut buf = vec![0u8; READ_BUFFER_BYTES];
    loop {
        match read(dev, &mut buf) {
            Ok(0) => break,
            Ok(n) => handle_request(dev, state, &buf[..n]),
            Err(Errno::INTR | Errno::NOENT | Errno::AGAIN) => {}
            // `ENODEV` once the file system is unmounted.
            Err(_) => break,
        }
    }
}

fn redirect_stdio_to_null() {
    // Best effort: neither is used once the server is ready.
    if let Ok(null) = File::options().read(true).write(true).open("/dev/null") {
        let _ = dup2_stdin(&null);
        let _ = dup2_stdout(&null);
    }
}
