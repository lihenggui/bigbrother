// Copyright (C) 2026 Mercury Li
//
// This program is free software; you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation; either version 2 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.

use aya_ebpf::{
    helpers::{
        bpf_get_current_pid_tgid, bpf_get_current_uid_gid, bpf_probe_read_user,
        bpf_probe_read_user_str_bytes,
    },
    macros::{kprobe, kretprobe, map},
    maps::PerCpuArray,
    programs::{ProbeContext, RetProbeContext},
};
use bb_common::{
    EV_EXEC, EV_PATH, EV_RESULT, EXEC_ARG_CAP, EXEC_ARGS, EventHeader, ExecEvent,
    OFF_FILENAME_UPTR, OFF_OPEN_FLAGS, OP_EXEC, OP_OPEN, OP_PAIRED, OP_PROBE, OP_WATCH, PATH_CAP,
    PathEvent, ResultEvent,
    filter::{HEAD_LEN, is_interesting},
};

use crate::{
    common::{
        BPF_RB_NO_WAKEUP, EVENTS, OFFSETS, Scratch, arch, count_drop, current_syscall, header,
        read_at, should_trace, wakeup_flags,
    },
    pending::{self, Pending},
};

const AT_FDCWD: i32 = -100;
/// Set by the kernel on opens made by an exec. Userspace cannot set it.
const FMODE_EXEC: u32 = 0x20;
/// The largest errno the kernel encodes in a returned pointer.
const MAX_ERRNO: i64 = 4095;

type PathScratch = Scratch<PathEvent, PATH_CAP>;

bb_common::assert_no_padding!(PathScratch { event, data });

/// Where a return program assembles a path event: most paths are far shorter
/// than `PATH_CAP`, and only the bytes used go to the ring buffer.
#[map]
static PATH_SCRATCH: PerCpuArray<PathScratch> = PerCpuArray::with_max_entries(1, 0);

/// How a tracked syscall lays out its arguments.
#[derive(Clone, Copy)]
enum Shape {
    /// (path, ...)
    Path0,
    /// (dfd, path, ...)
    DfdPath1,
    /// (other fd, path, ...) with the path relative to the cwd
    CwdPath1,
}

/// Common body of the syscall-entry probes: remember the arguments until the
/// syscall returns.
///
/// Syscall entry functions take a single argument, the `struct pt_regs *`
/// holding the user-space registers, so the real arguments are read from it.
#[inline(always)]
fn syscall_enter(ctx: &ProbeContext, op: u32, shape: Shape) -> Result<(), i32> {
    if !should_trace(bpf_get_current_uid_gid() as u32) {
        return Ok(());
    }
    let regs: *const u8 = ctx.arg(0).ok_or(-1)?;
    let [a0, a1] = unsafe { arch::path_args(regs)? };

    let (dfd, path_ptr) = match shape {
        Shape::Path0 => (AT_FDCWD, a0),
        Shape::DfdPath1 => (a0 as i32, a1),
        Shape::CwdPath1 => (AT_FDCWD, a1),
    };
    let pending = Pending {
        path_ptr,
        dfd,
        flags: 0,
        op,
        nested: 0,
        call_ns: 0,
    };
    pending::remember(bpf_get_current_pid_tgid(), pending)
}

// One entry program per argument layout; the daemon attaches each to every
// function with that layout (see `bbd/src/syscalls.rs`).

/// `do_filp_open(int dfd, struct filename *pathname, const struct open_flags *op)`,
/// shared by the open syscalls. A return probe on `__arm64_sys_openat` makes
/// the lkm4ctr module recurse, and `do_sys_openat2` is inlined on arm64 6.18
/// kernels.
#[kprobe]
pub fn enter_open(ctx: ProbeContext) -> u32 {
    let _ = try_enter_open(&ctx);
    0
}

fn try_enter_open(ctx: &ProbeContext) -> Result<(), i32> {
    if !should_trace(bpf_get_current_uid_gid() as u32) {
        return Ok(());
    }
    let off = OFFSETS.load();
    let name: *const u8 = ctx.arg(1).ok_or(-1)?;
    let how: *const u8 = ctx.arg(2).ok_or(-1)?;
    let flags = unsafe { read_at::<u32>(how, off[OFF_OPEN_FLAGS])? };
    let path_ptr = unsafe { read_at::<u64>(name, off[OFF_FILENAME_UPTR])? };
    // Skip the program an exec opens, as the exec awaits its own result, and
    // opens by the kernel itself, which have no user pointer.
    if flags & FMODE_EXEC != 0 || path_ptr == 0 {
        pending::nest_open(bpf_get_current_pid_tgid());
        return Ok(());
    }
    let pending = Pending {
        path_ptr,
        dfd: ctx.arg(0).ok_or(-1)?,
        flags,
        op: OP_OPEN,
        nested: 0,
        call_ns: 0,
    };
    pending::remember(bpf_get_current_pid_tgid(), pending)
}

/// stat(path, ...), access(path, ...), readlink(path, ...)
#[kprobe]
pub fn enter_probe(ctx: ProbeContext) -> u32 {
    let _ = syscall_enter(&ctx, OP_PROBE, Shape::Path0);
    0
}

/// newfstatat / statx / faccessat2 / readlinkat (dfd, path, ...)
#[kprobe]
pub fn enter_probe_at(ctx: ProbeContext) -> u32 {
    let _ = syscall_enter(&ctx, OP_PROBE, Shape::DfdPath1);
    0
}

/// inotify_add_watch(inotify_fd, path, mask)
#[kprobe]
pub fn enter_watch(ctx: ProbeContext) -> u32 {
    let _ = syscall_enter(&ctx, OP_WATCH, Shape::CwdPath1);
    0
}

/// Have `sys_ret` send the return value of the call this thread is in,
/// which has just been reported.
#[inline(always)]
pub(super) fn expect_result(pid_tgid: u64, call_ns: u64) -> Result<(), i32> {
    let pending = Pending {
        path_ptr: 0,
        dfd: AT_FDCWD,
        flags: 0,
        op: OP_PAIRED,
        nested: 0,
        call_ns,
    };
    pending::remember(pid_tgid, pending)
}

// ---- execve -----------------------------------------------------------------

/// Common body of the exec probes. `first` is the index of the path
/// argument; the argument vector follows it.
///
/// The exec is reported here if its strings are in memory. One the caller has
/// not used yet, such as a constant of its program, may not be, and BPF can't
/// fault it in. `enter_creds_for_exec` or `exec_ret` then reports the exec.
#[inline(always)]
fn exec_enter(ctx: &ProbeContext, first: u32) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let regs: *const u8 = ctx.arg(0).ok_or(-1)?;
    let pid_tgid = bpf_get_current_pid_tgid();
    let hdr = header(EV_EXEC, uid, pid_tgid);
    if report_exec(hdr, regs, first, true)? {
        return expect_result(pid_tgid, hdr.boot_ns());
    }
    let pending = Pending {
        path_ptr: regs as u64,
        dfd: first as i32,
        flags: 0,
        op: OP_EXEC,
        nested: 0,
        call_ns: 0,
    };
    pending::remember(pid_tgid, pending)
}

/// Report an exec that `exec_enter` left out, once the kernel has read its
/// strings.
#[inline(always)]
fn report_late_exec(uid: u32, pid_tgid: u64, pending: &mut Pending) -> Result<(), i32> {
    let mut hdr = header(EV_EXEC, uid, pid_tgid);
    // The daemon matches the result by the time of the first report, which
    // can be that of the program's file.
    if pending.call_ns != 0 {
        hdr.boot_ns_low = pending.call_ns as u32;
        hdr.boot_ns_high = (pending.call_ns >> 32) as u32;
    }
    let regs = pending.path_ptr as *const u8;
    if report_exec(hdr, regs, pending.dfd as u32, false)? {
        pending.call_ns = hdr.boot_ns();
        pending.op = OP_PAIRED;
    }
    Ok(())
}

/// Report the exec called with the user registers `regs`. Returns false, with
/// nothing reported, if its path can't be read. With `all`, the same goes for
/// its arguments.
#[inline(always)]
fn report_exec(hdr: EventHeader, regs: *const u8, first: u32, all: bool) -> Result<bool, i32> {
    let args = arch::ARG_OFFSETS;
    let [path_at, argv_at] = if first == 0 {
        [args[0], args[1]]
    } else {
        [args[1], args[2]]
    };
    let path_ptr = unsafe { read_at::<u64>(regs, path_at)? };
    let argv = unsafe { read_at::<u64>(regs, argv_at)? };
    let compat = unsafe { arch::is_compat(regs) };

    let Some(mut entry) = EVENTS.reserve::<ExecEvent>(0) else {
        count_drop();
        return Err(-1);
    };
    let ev = entry.as_mut_ptr();
    let mut unread = false;
    let mut argc = 0u32;
    // An empty argument vector has no argv[1] to read.
    let mut ended = argv == 0
        || unsafe { user_pointer(argv, 0, compat) }.unwrap_or_else(|_| {
            unread = true;
            0
        }) == 0;
    let path_len = unsafe {
        (*ev).hdr = hdr;
        let mut i = 0;
        while i < EXEC_ARGS {
            let slot = core::slice::from_raw_parts_mut(
                (&raw mut (*ev).args).cast::<u8>().add(i * EXEC_ARG_CAP),
                EXEC_ARG_CAP,
            );
            // The buffer is not zeroed; an unused slot must read as empty.
            slot[0] = 0;
            if !ended {
                let arg = user_pointer(argv, i as u64 + 1, compat).unwrap_or_else(|_| {
                    unread = true;
                    0
                });
                if arg == 0 {
                    ended = true;
                } else {
                    if bpf_probe_read_user_str_bytes(arg as *const u8, slot).is_err() {
                        unread = true;
                        slot[0] = 0;
                    }
                    argc = i as u32 + 1;
                }
            }
            i += 1;
        }
        (*ev).argc = argc;
        let path_len = match bpf_probe_read_user_str_bytes(path_ptr as *const u8, &mut (*ev).path) {
            Ok(s) => s.len() as u32 + 1,
            Err(_) => 0,
        };
        (*ev).path_len = path_len;
        path_len
    };
    if path_len == 0 || (all && unread) {
        entry.discard(BPF_RB_NO_WAKEUP);
        return Ok(false);
    }
    entry.submit(wakeup_flags());
    Ok(true)
}

/// Element `i` of the vector of pointers at `at` in user memory. A 32-bit
/// process passes 32-bit pointers.
#[inline(always)]
unsafe fn user_pointer(at: u64, i: u64, compat: bool) -> Result<u64, i32> {
    unsafe {
        if compat {
            bpf_probe_read_user((at + i * 4) as *const u32).map(u64::from)
        } else {
            bpf_probe_read_user((at + i * 8) as *const u64)
        }
    }
}

/// execve(path, argv, envp)
#[kprobe]
pub fn enter_execve(ctx: ProbeContext) -> u32 {
    let _ = exec_enter(&ctx, 0);
    0
}

/// execveat(dfd, path, argv, envp, flags)
#[kprobe]
pub fn enter_execveat(ctx: ProbeContext) -> u32 {
    let _ = exec_enter(&ctx, 1);
    0
}

/// selinux_bprm_creds_for_exec(struct linux_binprm *bprm), or
/// security_bprm_creds_for_exec with the same argument.
///
/// The kernel calls it once per exec, after it has copied the strings and
/// before it replaces the memory they are in. An exec that fails earlier is
/// left to `exec_ret`.
#[kprobe]
pub fn enter_creds_for_exec(_ctx: ProbeContext) -> u32 {
    let _ = try_enter_creds_for_exec();
    0
}

fn try_enter_creds_for_exec() -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let pid_tgid = bpf_get_current_pid_tgid();
    if let Some(pending) = pending::unreported_exec(pid_tgid) {
        report_late_exec(uid, pid_tgid, unsafe { &mut *pending })?;
    }
    Ok(())
}

/// Return of an exec.
#[kretprobe]
pub fn exec_ret(ctx: RetProbeContext) -> u32 {
    let _ = try_exec_ret(&ctx);
    0
}

fn try_exec_ret(ctx: &RetProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let pid_tgid = bpf_get_current_pid_tgid();
    let Some(mut pending) = pending::take_call(pid_tgid) else {
        return Ok(());
    };
    let ret = ctx.ret::<i64>() as i32;
    // After an exec that succeeded, the memory of the caller is gone.
    if pending.op == OP_EXEC && ret < 0 {
        // The program's file can still have been reported.
        let _ = report_late_exec(uid, pid_tgid, &mut pending);
    }
    if pending.call_ns == 0 {
        return Ok(());
    }
    report_result(uid, pid_tgid, pending.call_ns, ret)
}

/// Return of any other tracked syscall, and of the `netlink_send` security hook.
#[kretprobe]
pub fn sys_ret(ctx: RetProbeContext) -> u32 {
    let _ = try_sys_ret(&ctx);
    0
}

fn try_sys_ret(ctx: &RetProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let pid_tgid = bpf_get_current_pid_tgid();
    let Some(pending) = pending::take_call(pid_tgid) else {
        return Ok(());
    };
    report_call(uid, pid_tgid, &pending, ctx.ret::<i64>() as i32)
}

/// Return of `do_filp_open`: a `struct file *`, or a negative errno.
#[kretprobe]
pub fn open_ret(ctx: RetProbeContext) -> u32 {
    let _ = try_open_ret(&ctx);
    0
}

fn try_open_ret(ctx: &RetProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let pid_tgid = bpf_get_current_pid_tgid();
    let Some(pending) = pending::take_open(pid_tgid) else {
        return Ok(());
    };
    let file = ctx.ret::<i64>();
    let ret = if (-MAX_ERRNO..0).contains(&file) {
        file as i32
    } else {
        0
    };
    report_call(uid, pid_tgid, &pending, ret)
}

/// Return of the path lookup inside faccessat(dfd, path, mode). Calls with
/// invalid arguments, which apps time to detect a probe, fail before it.
/// A file that exists counts as found, even if `mode` is denied.
#[kretprobe]
pub fn access_ret(ctx: RetProbeContext) -> u32 {
    let _ = try_access_ret(&ctx);
    0
}

fn try_access_ret(ctx: &RetProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    // Other system calls share this function.
    let (number, regs) = unsafe { current_syscall()? };
    if !arch::FACCESSAT.contains(&number) {
        return Ok(());
    }
    let [dfd, path_ptr] = unsafe { arch::path_args(regs)? };
    let call = Pending {
        path_ptr,
        dfd: dfd as i32,
        flags: 0,
        op: OP_PROBE,
        nested: 0,
        call_ns: 0,
    };
    report_path(
        uid,
        bpf_get_current_pid_tgid(),
        &call,
        ctx.ret::<i64>() as i32,
    )
}

/// Report a tracked call and its result `ret`.
#[inline(always)]
fn report_call(uid: u32, pid_tgid: u64, pending: &Pending, ret: i32) -> Result<(), i32> {
    // `file_open` already reported the real file; just attach the result.
    if pending.call_ns != 0 {
        return report_result(uid, pid_tgid, pending.call_ns, ret);
    }
    // A successful open that `file_open` did not report was on a filesystem
    // it does not cover. A failed one never reached a file, so the string is
    // all there is.
    if pending.op == OP_OPEN && ret >= 0 {
        return Ok(());
    }
    report_path(uid, pid_tgid, pending, ret)
}

/// Report the result of a call first reported at `call_ns`.
#[inline(always)]
fn report_result(uid: u32, pid_tgid: u64, call_ns: u64, ret: i32) -> Result<(), i32> {
    let Some(mut entry) = EVENTS.reserve::<ResultEvent>(0) else {
        count_drop();
        return Err(-1);
    };
    entry.write(ResultEvent {
        hdr: header(EV_RESULT, uid, pid_tgid),
        call: bb_common::CallId::new(call_ns),
        ret,
    });
    entry.submit(wakeup_flags());
    Ok(())
}

/// Report the path of a call, if it is of interest.
#[inline(always)]
fn report_path(uid: u32, pid_tgid: u64, pending: &Pending, ret: i32) -> Result<(), i32> {
    // The path is read here rather than at entry: BPF can't fault user pages
    // in, and by now the kernel has touched the string.
    let mut head = [0u8; HEAD_LEN];
    if unsafe { bpf_probe_read_user_str_bytes(pending.path_ptr as *const u8, &mut head) }.is_err() {
        return Ok(());
    }
    if !is_interesting(&head, (pid_tgid >> 32) as u32, pid_tgid as u32) {
        return Ok(());
    }
    // A relative path has to be resolved by the daemon through /proc, which
    // costs far more than the event is worth for a mere existence check.
    // stat-style calls relative to a directory are also extremely common
    // (every directory scan makes one per entry), and the scan itself is
    // already recorded when the directory is opened.
    if head[0] != b'/' && pending.op == OP_PROBE {
        return Ok(());
    }

    // Per CPU, and a kretprobe program does not run nested on its own CPU, so
    // nothing else writes to it meanwhile.
    let ev = PATH_SCRATCH.get_ptr_mut(0).ok_or(-1)?;
    unsafe {
        (*ev).event.hdr = header(EV_PATH, uid, pid_tgid);
        (*ev).event.op = pending.op;
        (*ev).event.ret = ret;
        (*ev).event.dfd = pending.dfd;
        (*ev).event.flags = pending.flags;
        (*ev).event.path_len =
            match bpf_probe_read_user_str_bytes(pending.path_ptr as *const u8, &mut (*ev).data) {
                // The helper's slice excludes the NUL; count it so userspace
                // can tell "empty path" from "unreadable".
                Ok(s) => s.len() as u32 + 1,
                Err(_) => 0,
            };
        PathScratch::output(ev, &raw const (*ev).event.path_len, wakeup_flags())
    }
}
