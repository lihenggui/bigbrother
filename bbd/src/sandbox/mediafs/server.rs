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
    fs,
    io::{self, Write as _},
    os::fd::{AsFd as _, AsRawFd as _, FromRawFd as _, OwnedFd},
    path::{Path, PathBuf},
    sync::Arc,
    thread,
};

use anyhow::Context as _;

use super::ops::{FsState, handle_request};
use crate::sandbox::{dirs, mounts};

const WORKER_THREADS: usize = 2;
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
    let upper_fd = sandbox
        .as_fd()
        .try_clone_to_owned()
        .context("cloning sandbox directory descriptor")?;

    fs::create_dir_all(&args.mount_point).context("creating mediafs mount point")?;
    let fuse_fd = open_fuse_device()?;
    mount_fuse(&args.mount_point, fuse_fd.as_raw_fd())?;
    let mut mount_guard = MountGuard {
        path: &args.mount_point,
        active: true,
    };

    let state = Arc::new(FsState::new(args.package, args.uid, args.broker, upper_fd));
    state.enable_open_pool();
    let refresh_handle = state
        .start_refresh_worker()
        .context("starting mediafs refresh worker")?;
    state.trigger_refresh_if_stale();

    let dev = fuse_fd.as_raw_fd();
    let workers = spawn_workers(dev, &state)?;

    // Signal readiness only after the mount, refresh worker, and FUSE worker
    // pool are live. Any error or EPIPE before disarming detaches the mount.
    let signaled = {
        let mut stdout = io::stdout().lock();
        writeln!(stdout, "READY {}", std::process::id()).and_then(|()| stdout.flush())
    };
    if let Err(err) = signaled {
        state.shutdown_open_pool();
        state.stop_refresh_worker();
        drop(mount_guard);
        drop(fuse_fd);
        let _ = refresh_handle.join();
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
    let _ = refresh_handle.join();
    drop(fuse_fd);
    Ok(())
}

struct MountGuard<'a> {
    path: &'a Path,
    active: bool,
}

impl Drop for MountGuard<'_> {
    fn drop(&mut self) {
        if self.active {
            detach_self(self.path);
        }
    }
}

fn detach_self(mount_point: &Path) {
    if let Ok(c_path) = CString::new(mount_point.as_os_str().as_encoded_bytes()) {
        let _ = unsafe { libc::umount2(c_path.as_ptr(), libc::MNT_DETACH) };
    }
}

fn daemonize_to_init() -> anyhow::Result<()> {
    // Detach into a new session so signals to `bbd run` do not reach mediafs.
    let rc = unsafe { libc::setsid() };
    if rc < 0 {
        let err = io::Error::last_os_error();
        if err.raw_os_error() != Some(libc::EPERM) {
            return Err(err).context("setsid failed");
        }
    }
    let pid = unsafe { libc::fork() };
    anyhow::ensure!(pid >= 0, "fork failed: {}", io::Error::last_os_error());
    if pid > 0 {
        // Exit immediately without flushing or closing the child's stdout pipe.
        unsafe { libc::_exit(0) };
    }
    Ok(())
}

fn isolate_mount_namespace() -> anyhow::Result<()> {
    let rc = unsafe { libc::unshare(libc::CLONE_NEWNS) };
    anyhow::ensure!(
        rc == 0,
        "unshare(CLONE_NEWNS) failed: {}",
        io::Error::last_os_error()
    );
    let rc = unsafe {
        libc::mount(
            std::ptr::null(),
            c"/".as_ptr(),
            std::ptr::null(),
            (libc::MS_REC | libc::MS_SLAVE) as libc::c_ulong,
            std::ptr::null(),
        )
    };
    anyhow::ensure!(
        rc == 0,
        "making mediafs mount namespace slave failed: {}",
        io::Error::last_os_error()
    );
    Ok(())
}

fn open_fuse_device() -> anyhow::Result<OwnedFd> {
    let raw = unsafe { libc::open(c"/dev/fuse".as_ptr(), libc::O_RDWR | libc::O_CLOEXEC) };
    anyhow::ensure!(
        raw >= 0,
        "open /dev/fuse failed: {}",
        io::Error::last_os_error()
    );
    Ok(unsafe { OwnedFd::from_raw_fd(raw) })
}

fn mount_fuse(mount_point: &Path, fuse_raw_fd: i32) -> anyhow::Result<()> {
    let target = CString::new(mount_point.as_os_str().as_encoded_bytes())
        .context("invalid mount point path")?;
    // Do NOT pass `context=`: Android SELinux MLS requires genfscon default
    // labeling so untrusted apps inherit their own MLS categories on file create.
    let opts = format!(
        "fd={fuse_raw_fd},rootmode=40000,user_id=0,group_id=0,allow_other,default_permissions"
    );
    let c_opts = CString::new(opts).context("invalid fuse mount options")?;
    let rc = unsafe {
        libc::mount(
            c"fuse".as_ptr(),
            target.as_ptr(),
            c"fuse".as_ptr(),
            (libc::MS_NOSUID | libc::MS_NODEV) as libc::c_ulong,
            c_opts.as_ptr().cast(),
        )
    };
    anyhow::ensure!(
        rc == 0,
        "mounting fuse failed: {}",
        io::Error::last_os_error()
    );
    Ok(())
}

fn spawn_workers(dev: i32, state: &Arc<FsState>) -> anyhow::Result<Vec<thread::JoinHandle<()>>> {
    let mut threads = Vec::with_capacity(WORKER_THREADS);
    for idx in 0..WORKER_THREADS {
        let st = state.clone();
        let handle = thread::Builder::new()
            .name(format!("mediafs-{idx}"))
            .spawn(move || worker_loop(dev, &st))
            .context("spawning mediafs worker thread")?;
        threads.push(handle);
    }
    Ok(threads)
}

fn worker_loop(dev: i32, state: &Arc<FsState>) {
    let mut buf = vec![0u8; READ_BUFFER_BYTES];
    loop {
        let n = unsafe { libc::read(dev, buf.as_mut_ptr().cast(), buf.len()) };
        if n < 0 {
            let err = io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if matches!(err, libc::EINTR | libc::ENOENT | libc::EAGAIN) {
                continue;
            }
            break;
        }
        if n == 0 {
            break;
        }
        handle_request(dev, state, &buf[..n as usize]);
    }
}

fn redirect_stdio_to_null() {
    let null_fd = unsafe { libc::open(c"/dev/null".as_ptr(), libc::O_RDWR) };
    if null_fd >= 0 {
        let _ = unsafe { libc::dup2(null_fd, libc::STDIN_FILENO) };
        let _ = unsafe { libc::dup2(null_fd, libc::STDOUT_FILENO) };
        if null_fd > 2 {
            unsafe { libc::close(null_fd) };
        }
    }
}
