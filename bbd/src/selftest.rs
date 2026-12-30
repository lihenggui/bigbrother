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

//! Whether the attached probes fire.
//!
//! A kprobe can attach to a function and never run: on the android13-5.15
//! kernels `security_file_open` is inlined into its callers, and a probe on
//! the symbol that is left attaches without error and sees nothing. So
//! after attaching, the daemon makes each kind of call once and looks for
//! the events.
//!
//! The calls are made by a child process that takes [`UID`], a uid the
//! kernel side traces and that no app has, and does one thing per check
//! ([`CHECKS`]). Its events are told apart by that uid and counted, never
//! recorded ([`Seen::claim`]). The child makes only raw system calls that
//! return at once, not through the C library, which may take another way
//! (bionic's `connect` asks netd first), and is killed if it has not ended
//! within [`CHILD_TIMEOUT`]; its events are in the ring buffer by the time
//! it has ended, as the programs run inside the calls. Events the kernel
//! side had to drop meanwhile may have been the child's, so silence then
//! decides nothing.
//!
//! An event counts only if it says what the call was. A program that reads a
//! kernel struct in the wrong place still produces one.
//!
//! `bbd selftest` runs the same checks on probes of its own and says which
//! features fire. It also checks the gate of the sandbox ([`gate`]), the
//! bytes of connections ([`traffic`]), whether results still arrive while
//! many opens wait ([`waiting`]), and whether an exec is reported with strings
//! that are not in memory when it is made ([`untouched`]).

use std::{
    ffi::CStr,
    fs::{File, OpenOptions},
    os::unix::fs::OpenOptionsExt as _,
    time::{Duration, Instant},
};

use anyhow::Context as _;
use aya::maps::{MapData, PerCpuArray, RingBuf};
use bb_common::{
    EV_CONNECT, EV_EXEC, EV_FILE, EV_NETLINK, EV_PATH, EV_PROCESS, EventHeader, FileEvent,
    NetlinkEvent, OFF_COUNT, OP_OPEN, OP_PROBE, PathEvent, filter::NETLINK_SOCK_DIAG, read_event,
};
use rustix::fs::{fcntl_getfl, fstat, fstatfs, major, minor};

use crate::{
    mounts::kernel_dev,
    packages::{FIRST_ISOLATED_APP_ID, app_id_of},
    probes::{self, Plan, Probes, dropped_events},
    proc::wait_for_child,
    syscalls::{self, Feature},
};

mod gate;
mod listeners;
mod traffic;
mod untouched;
mod waiting;

/// The uid the child takes: app id 70000 of user 0. The kernel side traces
/// every uid whose app id is 10000 or more (`should_trace`); Android gives
/// apps 10000 to 19999, SDK sandboxes and cache gids 20000 to 29999,
/// external storage and shared gids 30000 to 59999, `nobody` 65534 and
/// isolated processes 90000 to 99999. Nothing has 70000.
pub const UID: u32 = 70_000;

// Above the ranges Android hands out below the isolated processes', and so
// traced (from 10000 up), and below those.
const _: () = assert!(app_id_of(UID) >= 60_000 && app_id_of(UID) < FIRST_ISOLATED_APP_ID);

/// How long the child may take; it makes a handful of system calls that
/// do not wait for anything.
const CHILD_TIMEOUT: Duration = Duration::from_secs(1);

/// The `EV_PATH` events of a failed open and of a faccessat, told apart from
/// that of the statx.
const FAILED_OPEN: u32 = 31;
const ACCESS: u32 = 30;

/// One call the child makes, and the event that shows its probe fired.
struct Check {
    feature: &'static str,
    /// An `EV_*`, [`FAILED_OPEN`] or [`ACCESS`].
    event: u32,
    /// How the name of the kernel function the call goes through ends,
    /// to find it among the functions the feature is attached to. Empty for a
    /// feature attached to a single function.
    function: &'static str,
}

/// In the order the child makes them; bit `i` of its exit status is set
/// when it could not make the call of `CHECKS[i]`.
const CHECKS: &[Check] = &[
    // Opening a file below /proc/sys reaches the file_open hook.
    Check {
        feature: "files",
        event: EV_FILE,
        function: "file_open",
    },
    // statx on /proc/version: the entry probe and `sys_ret`, which reports it.
    Check {
        feature: "files",
        event: EV_PATH,
        function: "sys_statx",
    },
    // execve of "/", which fails.
    Check {
        feature: "exec",
        event: EV_EXEC,
        function: "sys_execve",
    },
    // connect of a UDP socket to the loopback address, which sends nothing.
    Check {
        feature: "network",
        event: EV_CONNECT,
        function: "sys_connect",
    },
    // process_vm_readv of nothing from the parent.
    Check {
        feature: "process",
        event: EV_PROCESS,
        function: "sys_process_vm_readv",
    },
    // A request about sockets, too short to be answered, and before it a
    // message without a type.
    Check {
        feature: "netlink",
        event: EV_NETLINK,
        function: "netlink_send",
    },
    // Opening /proc/version as a directory, which fails before `file_open`.
    Check {
        feature: "opens",
        event: FAILED_OPEN,
        function: syscalls::OPEN,
    },
    // faccessat on /proc/cpuinfo, recorded at its path lookup.
    Check {
        feature: "access",
        event: ACCESS,
        function: "",
    },
];

/// The child's exit status when it could not take [`UID`].
const NO_UID: i32 = 255;

/// The kinds of event a child's calls produced.
#[derive(Default, Clone, Copy, Debug, PartialEq, Eq)]
pub struct Seen {
    /// The child's process id; 0 before there is one.
    child: u32,
    kinds: u32,
    /// Those with an event that no call of the child explains.
    wrong: u32,
    /// The file it opens.
    file: Opened,
}

/// What the event of the child's open says besides the path.
#[derive(Default, Clone, Copy, Debug, PartialEq, Eq)]
struct Opened {
    flags: u32,
    magic: u32,
    dev: u32,
    mode: u32,
    ino_low: u32,
}

impl Opened {
    /// As the system calls tell it.
    fn of(file: &File) -> std::io::Result<Self> {
        let stat = fstat(file)?;
        Ok(Self {
            flags: fcntl_getfl(file)?.bits(),
            magic: fstatfs(file)?.f_type as u32,
            dev: kernel_dev(major(stat.st_dev), minor(stat.st_dev)),
            mode: stat.st_mode as u32,
            ino_low: stat.st_ino as u32,
        })
    }

    fn is_in(self, bytes: &[u8]) -> bool {
        FileEvent::read(bytes).is_some_and(|(event, path)| {
            let opened = Self {
                flags: event.flags,
                magic: event.magic,
                dev: event.dev,
                mode: event.mode,
                ino_low: event.ino_low,
            };
            opened == self && event.truncated == 0 && path == OSTYPE_COMPONENTS
        })
    }
}

impl Seen {
    /// For the events of the child with this process id, which opens `file`.
    fn of(child: u32, file: Opened) -> Self {
        Self {
            child,
            kinds: 0,
            wrong: 0,
            file,
        }
    }

    /// Takes an event of [`UID`] and returns true; returns false for any
    /// other uid's event, to be handled as usual. Only the child's events
    /// are counted. The others of the uid, such as those of the child of a
    /// `bbd selftest` run next to the daemon, are not recorded either: no
    /// app has the uid.
    pub fn claim(&mut self, bytes: &[u8]) -> bool {
        let Some(hdr) = read_event::<EventHeader>(bytes) else {
            return false;
        };
        if hdr.uid != UID {
            return false;
        }
        if hdr.pid != self.child || self.child == 0 || hdr.kind >= ACCESS {
            return true;
        }
        let kind = match hdr.kind {
            EV_PATH => path_kind(bytes),
            EV_FILE => self.file.is_in(bytes).then_some(EV_FILE),
            EV_NETLINK => {
                let is_request = read_event::<NetlinkEvent>(bytes).is_some_and(|event| {
                    (event.protocol, event.msg_type)
                        == (NETLINK_SOCK_DIAG, u32::from(SOCK_DIAG_BY_FAMILY))
                });
                // The message too short for a type must not be reported.
                if !is_request || self.has(EV_NETLINK) {
                    self.wrong |= 1 << EV_NETLINK;
                }
                Some(EV_NETLINK)
            }
            kind => Some(kind),
        };
        if let Some(kind) = kind {
            self.kinds |= 1 << kind;
        }
        true
    }

    fn has(self, kind: u32) -> bool {
        kind < 32 && self.kinds & !self.wrong & (1 << kind) != 0
    }
}

/// Which of the child's calls an `EV_PATH` reports.
fn path_kind(bytes: &[u8]) -> Option<u32> {
    let (event, path) = PathEvent::read(bytes)?;
    let version = path == PROC_VERSION.to_bytes_with_nul();
    match event.op {
        OP_PROBE if version => Some(EV_PATH),
        OP_PROBE if path == PROC_CPUINFO.to_bytes_with_nul() => Some(ACCESS),
        OP_OPEN if version && event.flags as i32 & libc::O_DIRECTORY != 0 => Some(FAILED_OPEN),
        _ => None,
    }
}

/// Which of [`CHECKS`] the child made: bit `i` for `CHECKS[i]`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Made(u32);

impl Made {
    const NONE: Self = Self(0);
    const ALL: Self = Self((1 << CHECKS.len()) - 1);
}

/// What a feature's probes did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    /// Every check of it produced its event.
    Fires,
    /// Attached, but this call through this function produced nothing.
    Silent(&'static str),
    /// Not attached (`attach_feature` says why).
    NotAttached,
    /// Attached, and the call through the function ending in this could
    /// not be made: the child did not get to it, or no such function is
    /// among the attached ones on this kernel.
    Unchecked(&'static str),
}

impl State {
    /// What `coverage_<feature>` says. A check that could not be made
    /// leaves the attach to decide, as before there were checks.
    pub fn covered(self) -> bool {
        matches!(self, Self::Fires | Self::Unchecked(_))
    }
}

/// What each feature's probes did, given what they are attached to, what
/// the child made and what arrived from it. A feature without checks is
/// judged by its attach alone. When the kernel side dropped events while
/// the child ran (`lost`), a missing event may have been one of them: the
/// check then counts as not made.
pub fn judge(
    features: &[(&'static Feature, anyhow::Result<Plan>)],
    made: Made,
    seen: Seen,
    lost: bool,
) -> Vec<(&'static str, State)> {
    features
        .iter()
        .map(|(feature, attached)| {
            let Ok(plan) = attached else {
                return (feature.name, State::NotAttached);
            };
            let mut state = State::Fires;
            for (i, check) in CHECKS.iter().enumerate() {
                if check.feature != feature.name {
                    continue;
                }
                match check.through(plan) {
                    Some(function) if made.0 & (1 << i) != 0 && !seen.has(check.event) && !lost => {
                        // Silence outweighs a check that could not be made.
                        return (feature.name, State::Silent(function));
                    }
                    Some(_) if made.0 & (1 << i) != 0 && seen.has(check.event) => {}
                    _ if state == State::Fires => state = State::Unchecked(check.function),
                    _ => {}
                }
            }
            (feature.name, state)
        })
        .collect()
}

impl Check {
    /// The function of `plan` this check's call goes through, if attached.
    fn through(&self, plan: &Plan) -> Option<&'static str> {
        plan.iter()
            .map(|(_, function)| *function)
            .find(|function| function.ends_with(self.function))
    }
}

/// The attached functions the checks of `feature` go through.
fn checked(feature: &str, plan: &Plan) -> Vec<&'static str> {
    CHECKS
        .iter()
        .filter(|check| check.feature == feature)
        .filter_map(|check| check.through(plan))
        .collect()
}

/// Make the calls in a child process and wait for it to end. Returns which
/// calls it made, and what to look for in their events.
pub fn exercise() -> (Made, Seen) {
    // Everything the child uses is made before the fork: in the child of a
    // process that may have other threads, only system calls are safe.
    let calls = Calls::new();
    // Kept open until the child has ended: procfs makes the inode anew once
    // nothing uses it.
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(OPEN_FLAGS)
        .open(OSTYPE.to_string_lossy().as_ref());
    let opened = file.as_ref().ok().and_then(|file| Opened::of(file).ok());
    // SAFETY: the child only makes system calls and exits (`Calls::make`).
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return (Made::NONE, Seen::default());
    }
    if pid == 0 {
        // SAFETY: in the child, which never returns from this.
        unsafe { calls.make() }
    }
    let mut made = wait_for_child(pid, CHILD_TIMEOUT).map_or(Made::NONE, made);
    if opened.is_none() {
        // There is nothing to compare the first event with.
        made.0 &= !1;
    }
    (made, Seen::of(pid as u32, opened.unwrap_or_default()))
}

/// Which calls the child made, from its wait status.
fn made(status: i32) -> Made {
    if !libc::WIFEXITED(status) {
        return Made::NONE;
    }
    match libc::WEXITSTATUS(status) {
        NO_UID => Made::NONE,
        missed => Made(Made::ALL.0 & !(missed as u32)),
    }
}

/// `struct nlmsghdr`.
#[repr(C)]
struct NetlinkRequest {
    len: u32,
    kind: u16,
    flags: u16,
    seq: u32,
    pid: u32,
}

const SOCK_DIAG_BY_FAMILY: u16 = 20;
const NLM_F_REQUEST: u16 = 0x1;

/// What the child's calls take, made before the fork.
struct Calls {
    parent: libc::pid_t,
    loopback: libc::sockaddr_in,
    socket_request: NetlinkRequest,
}

const OSTYPE: &CStr = c"/proc/sys/kernel/ostype";
/// The path in a `FileEvent`.
const OSTYPE_COMPONENTS: &[u8] = b"ostype\0kernel\0sys\0";
/// `O_NONBLOCK` changes nothing here, and shows that the flags are read.
const OPEN_FLAGS: i32 = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NONBLOCK;

const PROC_VERSION: &CStr = c"/proc/version";
const PROC_CPUINFO: &CStr = c"/proc/cpuinfo";
const ROOT_DIR: &CStr = c"/";

impl Calls {
    fn new() -> Self {
        // SAFETY: sockaddr_in is plain data; all zeros is a valid value.
        let mut loopback: libc::sockaddr_in = unsafe { std::mem::zeroed() };
        loopback.sin_family = libc::AF_INET as libc::sa_family_t;
        // The discard port: nothing is sent to it, connecting UDP sends
        // nothing.
        loopback.sin_port = 9u16.to_be();
        loopback.sin_addr.s_addr = u32::from(std::net::Ipv4Addr::LOCALHOST).to_be();
        Self {
            // SAFETY: plain system call.
            parent: unsafe { libc::getpid() },
            loopback,
            socket_request: NetlinkRequest {
                len: size_of::<NetlinkRequest>() as u32,
                kind: SOCK_DIAG_BY_FAMILY,
                flags: NLM_F_REQUEST,
                seq: 1,
                pid: 0,
            },
        }
    }

    /// The child: take [`UID`], make each call of [`CHECKS`] and exit with
    /// the ones it could not make.
    ///
    /// # Safety
    ///
    /// Only in the child of `fork`. Makes system calls only: no allocation,
    /// no lock, no output.
    unsafe fn make(&self) -> ! {
        unsafe {
            let uid = UID as libc::uid_t;
            // Raw syscalls after fork: glibc wrappers can take internal locks.
            if libc::syscall(libc::SYS_setgroups, 0usize, std::ptr::null::<libc::gid_t>()) != 0
                || libc::syscall(libc::SYS_setresgid, uid, uid, uid) != 0
                || libc::syscall(libc::SYS_setresuid, uid, uid, uid) != 0
            {
                libc::_exit(NO_UID);
            }
            let mut missed = 0;

            let fd = libc::syscall(
                libc::SYS_openat,
                libc::AT_FDCWD,
                OSTYPE.as_ptr(),
                OPEN_FLAGS,
            );
            if fd < 0 {
                missed |= 1 << 0;
            } else {
                libc::close(fd as i32);
            }

            let mut stat = std::mem::MaybeUninit::<libc::statx>::uninit();
            libc::syscall(
                libc::SYS_statx,
                libc::AT_FDCWD,
                PROC_VERSION.as_ptr(),
                0,
                libc::STATX_BASIC_STATS,
                stat.as_mut_ptr(),
            );

            let argv = [ROOT_DIR.as_ptr(), std::ptr::null()];
            let envp: [*const libc::c_char; 1] = [std::ptr::null()];
            libc::syscall(
                libc::SYS_execve,
                ROOT_DIR.as_ptr(),
                argv.as_ptr(),
                envp.as_ptr(),
            );

            if !self.connect_loopback() {
                missed |= 1 << 3;
            }

            libc::syscall(
                libc::SYS_process_vm_readv,
                self.parent,
                std::ptr::null::<libc::iovec>(),
                0,
                std::ptr::null::<libc::iovec>(),
                0,
                0,
            );

            if !self.request_sockets() {
                missed |= 1 << 5;
            }

            libc::syscall(
                libc::SYS_openat,
                libc::AT_FDCWD,
                PROC_VERSION.as_ptr(),
                libc::O_RDONLY | libc::O_CLOEXEC | libc::O_DIRECTORY,
            );

            libc::syscall(
                libc::SYS_faccessat,
                libc::AT_FDCWD,
                PROC_CPUINFO.as_ptr(),
                libc::R_OK,
            );

            libc::_exit(missed)
        }
    }

    // Called by the forked child, where only system calls are safe.
    unsafe fn connect_loopback(&self) -> bool {
        unsafe {
            let udp = libc::syscall(
                libc::SYS_socket,
                libc::AF_INET,
                libc::SOCK_DGRAM | libc::SOCK_CLOEXEC,
                0,
            );
            if udp < 0 {
                return false;
            }
            libc::syscall(
                libc::SYS_connect,
                udp,
                &raw const self.loopback,
                size_of::<libc::sockaddr_in>(),
            );
            libc::close(udp as i32);
            true
        }
    }

    // Called by the forked child, where only system calls are safe.
    unsafe fn request_sockets(&self) -> bool {
        unsafe {
            let netlink = libc::syscall(
                libc::SYS_socket,
                libc::AF_NETLINK,
                libc::SOCK_RAW | libc::SOCK_CLOEXEC,
                NETLINK_SOCK_DIAG,
            );
            if netlink < 0 {
                return false;
            }
            for len in [size_of::<u32>(), size_of::<NetlinkRequest>()] {
                libc::syscall(
                    libc::SYS_sendto,
                    netlink,
                    &raw const self.socket_request,
                    len,
                    0,
                    std::ptr::null::<libc::sockaddr>(),
                    0,
                );
            }
            libc::close(netlink as i32);
            true
        }
    }
}

/// What probes that serve no daemon did.
pub struct Checked {
    states: Vec<(&'static str, State)>,
    gate: anyhow::Result<()>,
    traffic: anyhow::Result<()>,
    ring: RingBuf<MapData>,
    dropped: PerCpuArray<MapData, u64>,
    dropped_before: u64,
}

impl Checked {
    /// Whether everything that was looked for of the feature was there.
    pub fn confirms(&self, feature: &str) -> bool {
        if feature == syscalls::GATE.name {
            return self.gate.is_ok();
        }
        if feature == syscalls::TRAFFIC.name {
            return self.traffic.is_ok();
        }
        self.states.contains(&(feature, State::Fires))
    }

    /// Whether events were dropped, which may have been the ones looked for.
    pub fn lost(&self) -> bool {
        dropped_events(&self.dropped) > self.dropped_before
    }
}

/// Make the calls, with nothing else to read the events.
pub fn check(probes: &mut Probes) -> anyhow::Result<Checked> {
    let mut ring = RingBuf::try_from(
        probes
            .ebpf
            .take_map("EVENTS")
            .context("EVENTS map missing")?,
    )?;
    let dropped = PerCpuArray::try_from(
        probes
            .ebpf
            .take_map("DROPPED")
            .context("DROPPED map missing")?,
    )?;
    // What came before the child is not its.
    while ring.next().is_some() {}
    let dropped_before = dropped_events(&dropped);
    let (made, mut seen) = exercise();
    while let Some(item) = ring.next() {
        seen.claim(&item);
    }
    let lost = dropped_events(&dropped) > dropped_before;
    let states = judge(&probes.features, made, seen, lost);
    let gate = gate::reports_start(probes);
    let traffic = traffic::reports_connections(probes, &mut ring);
    Ok(Checked {
        states,
        gate,
        traffic,
        ring,
        dropped,
        dropped_before,
    })
}

/// `bbd selftest`: attach the probes, make the calls and print what fired.
/// Returns whether every feature fires.
pub fn command(backend: probes::Backend, offsets: [u32; OFF_COUNT]) -> anyhow::Result<bool> {
    let started = Instant::now();
    let mut probes = probes::load_probes_with(backend, offsets)?;
    let mut outcome = check(&mut probes)?;
    println!("kernel {}", kernel_release());
    for ((feature, attached), (_, state)) in probes.features.iter().zip(&outcome.states) {
        match (state, attached) {
            (State::Fires, Ok(plan)) => println!(
                "ok {}: fires ({})",
                feature.name,
                checked(feature.name, plan).join(", ")
            ),
            (State::Silent(function), _) => println!(
                "FAIL {}: attached to {function} but did not report the call as it was",
                feature.name
            ),
            (State::Unchecked(function), _) => println!(
                "FAIL {}: attached, but the call through *{function} could not be made",
                feature.name
            ),
            (_, Err(e)) => println!("FAIL {}: not attached: {e:#}", feature.name),
            (State::NotAttached, Ok(_)) => unreachable!("judged from the attach"),
        }
    }
    let listeners = listeners::are_reported(&mut probes, &mut outcome.ring);
    for (name, result) in [
        ("gate", &outcome.gate),
        ("traffic", &outcome.traffic),
        ("listeners", &listeners),
    ] {
        match result {
            Ok(()) => println!("ok {name}: reports what happened"),
            Err(e) => println!("FAIL {name}: {e:#}"),
        }
    }
    let results = waiting::result_arrives(&mut outcome.ring)?;
    println!(
        "{} results: an open's result {} while others wait",
        if results { "ok" } else { "FAIL" },
        if results { "arrives" } else { "is lost" }
    );
    let untouched = untouched::execs_reported(&mut outcome.ring)?;
    for (exec, reported) in untouched {
        println!(
            "{} strings: an exec that {exec} is {} with strings not in memory",
            if reported { "ok" } else { "FAIL" },
            if reported { "reported" } else { "lost" }
        );
    }
    let extra = probes::verify_unloaded_programs(&mut probes.ebpf, &probes.offsets);
    for (name, verified) in &extra {
        match verified {
            Ok(()) => println!("ok {name}: verified"),
            Err(e) => println!("FAIL {name}: {e:#}"),
        }
    }
    let firing = outcome
        .states
        .iter()
        .filter(|(_, s)| *s == State::Fires)
        .count();
    let extra_ok = extra.iter().filter(|(_, r)| r.is_ok()).count();
    let passed = results
        && outcome.gate.is_ok()
        && outcome.traffic.is_ok()
        && listeners.is_ok()
        && untouched.iter().all(|(_, reported)| *reported)
        && firing == outcome.states.len()
        && extra_ok == extra.len();
    println!(
        "selftest {}: {firing}/{} features fired, {extra_ok}/{} additional programs verified ({} ms)",
        if passed { "PASS" } else { "FAIL" },
        outcome.states.len(),
        extra.len(),
        started.elapsed().as_millis()
    );
    Ok(passed)
}

pub fn kernel_release() -> String {
    // SAFETY: utsname is plain data, filled in by uname.
    let mut name: libc::utsname = unsafe { std::mem::zeroed() };
    if unsafe { libc::uname(&mut name) } != 0 {
        return "unknown".into();
    }
    // SAFETY: uname NUL-terminates the field.
    unsafe { CStr::from_ptr(name.release.as_ptr()) }
        .to_string_lossy()
        .into_owned()
}

#[cfg(test)]
pub(crate) fn event_bytes<T: bb_common::EventData>(value: &T) -> &[u8] {
    // SAFETY: EventData guarantees an initialized, padding-free layout.
    unsafe { std::slice::from_raw_parts((value as *const T).cast::<u8>(), size_of::<T>()) }
}

#[cfg(test)]
mod tests {
    use super::*;

    const CHILD: u32 = 4321;
    const FILE: Opened = Opened {
        flags: OPEN_FLAGS as u32,
        magic: 0x9fa0,
        dev: 21,
        mode: 0o100_444,
        ino_low: 4_026_532,
    };

    fn header(kind: u32, uid: u32, pid: u32) -> EventHeader {
        EventHeader {
            kind,
            uid,
            pid,
            tid: pid,
            boot_ns_low: 0,
            boot_ns_high: 0,
        }
    }

    /// The event the child's call of this `kind` gives, from `pid`; an
    /// `EV_PATH` of operation `op` on /proc/version.
    fn event(kind: u32, uid: u32, pid: u32, op: u32) -> Vec<u8> {
        match kind {
            EV_PATH => path_event(uid, pid, op, PROC_VERSION),
            EV_FILE => file_event(uid, pid, FILE, OSTYPE_COMPONENTS),
            EV_NETLINK => {
                event_bytes(&netlink_event(uid, pid, u32::from(SOCK_DIAG_BY_FAMILY))).to_vec()
            }
            _ => event_bytes(&header(kind, uid, pid)).to_vec(),
        }
    }

    fn file_event(uid: u32, pid: u32, file: Opened, path: &[u8]) -> Vec<u8> {
        // SAFETY: FileEvent is plain data; all zeros is a valid value.
        let mut ev: FileEvent = unsafe { std::mem::zeroed() };
        ev.hdr = header(EV_FILE, uid, pid);
        ev.flags = file.flags;
        ev.magic = file.magic;
        ev.dev = file.dev;
        ev.mode = file.mode;
        ev.ino_low = file.ino_low;
        ev.data_len = path.len() as u32;
        [event_bytes(&ev), path].concat()
    }

    fn netlink_event(uid: u32, pid: u32, msg_type: u32) -> NetlinkEvent {
        NetlinkEvent {
            hdr: header(EV_NETLINK, uid, pid),
            protocol: NETLINK_SOCK_DIAG,
            msg_type,
        }
    }

    fn path_event(uid: u32, pid: u32, op: u32, path: &CStr) -> Vec<u8> {
        let hdr = header(EV_PATH, uid, pid);
        // SAFETY: PathEvent is plain data; all zeros is a valid value.
        let mut ev: PathEvent = unsafe { std::mem::zeroed() };
        let path = path.to_bytes_with_nul();
        ev.hdr = hdr;
        ev.op = op;
        if op == OP_OPEN {
            ev.flags = libc::O_DIRECTORY as u32;
        }
        ev.path_len = path.len() as u32;
        [event_bytes(&ev), path].concat()
    }

    fn seen(kinds: &[u32]) -> Seen {
        let mut seen = Seen::of(CHILD, FILE);
        for &kind in kinds {
            let event = match kind {
                FAILED_OPEN => event(EV_PATH, UID, CHILD, OP_OPEN),
                ACCESS => path_event(UID, CHILD, OP_PROBE, PROC_CPUINFO),
                _ => event(kind, UID, CHILD, OP_PROBE),
            };
            assert!(seen.claim(&event));
        }
        seen
    }

    fn feature(name: &str) -> &'static Feature {
        syscalls::FEATURES
            .iter()
            .chain([&syscalls::FILES])
            .find(|f| f.name == name)
            .unwrap()
    }

    fn files_attached() -> (&'static Feature, anyhow::Result<Plan>) {
        (
            feature("files"),
            Ok(vec![
                ("file_open", "selinux_file_open"),
                ("enter_probe_at", "__x64_sys_statx"),
                ("enter_probe_at", "__x64_sys_faccessat2"),
            ]),
        )
    }

    fn access_attached() -> (&'static Feature, anyhow::Result<Plan>) {
        (
            feature("access"),
            Ok(vec![("access_ret", "filename_lookup")]),
        )
    }

    fn opens_attached() -> (&'static Feature, anyhow::Result<Plan>) {
        (feature("opens"), Ok(vec![("enter_open", syscalls::OPEN)]))
    }

    fn netlink_attached() -> (&'static Feature, anyhow::Result<Plan>) {
        (
            feature("netlink"),
            Ok(vec![("enter_netlink", "security_netlink_send")]),
        )
    }

    #[test]
    fn events_of_other_uids_are_left_to_be_recorded() {
        let mut seen = Seen::of(CHILD, FILE);
        assert!(!seen.claim(&event(EV_FILE, 10_123, CHILD, 0)));
        assert!(!seen.claim(&event(EV_FILE, 0, CHILD, 0)));
        assert_eq!(seen, Seen::of(CHILD, FILE));
    }

    #[test]
    fn only_the_childs_events_are_counted_and_none_of_the_uid_recorded() {
        let mut seen = Seen::of(CHILD, FILE);
        assert!(seen.claim(&event(EV_FILE, UID, CHILD + 1, 0)));
        assert!(!seen.has(EV_FILE));
        assert!(seen.claim(&event(EV_FILE, UID, CHILD, 0)));
        assert!(seen.has(EV_FILE));
        // Before and after the check.
        assert!(Seen::default().claim(&event(EV_FILE, UID, CHILD, 0)));
    }

    #[test]
    fn an_open_counts_only_as_it_was() {
        let claims = |file: Opened, path: &[u8]| {
            let mut seen = Seen::of(CHILD, FILE);
            assert!(seen.claim(&file_event(UID, CHILD, file, path)));
            seen.has(EV_FILE)
        };
        assert!(claims(FILE, OSTYPE_COMPONENTS));
        assert!(!claims(FILE, b"osrelease\0kernel\0sys\0"));
        assert!(!claims(FILE, b""));
        let mut wrong = [FILE; 5];
        wrong[0].flags ^= libc::O_NONBLOCK as u32;
        wrong[1].magic = 0;
        wrong[2].dev += 1;
        wrong[3].mode = 0;
        wrong[4].ino_low += 1;
        for file in wrong {
            assert!(!claims(file, OSTYPE_COMPONENTS), "{file:?}");
        }
    }

    #[test]
    fn a_netlink_request_of_another_type_does_not_count() {
        let mut seen = Seen::of(CHILD, FILE);
        assert!(seen.claim(event_bytes(&netlink_event(UID, CHILD, 18))));
        assert!(!seen.has(EV_NETLINK));
    }

    #[test]
    fn a_netlink_message_too_short_for_a_type_must_not_be_reported() {
        let mut seen = seen(&[EV_NETLINK]);
        assert!(seen.has(EV_NETLINK));
        assert!(seen.claim(&event(EV_NETLINK, UID, CHILD, 0)));
        assert!(!seen.has(EV_NETLINK));
    }

    #[test]
    fn a_failed_open_does_not_stand_for_the_stat_probe() {
        let states = judge(
            &[files_attached(), opens_attached()],
            Made::ALL,
            seen(&[EV_FILE, FAILED_OPEN]),
            false,
        );
        assert_eq!(
            states,
            [
                ("files", State::Silent("__x64_sys_statx")),
                ("opens", State::Fires),
            ]
        );
    }

    #[test]
    fn a_probe_event_without_its_path_does_not_count() {
        let mut seen = Seen::of(CHILD, FILE);
        let mut bytes = event(EV_PATH, UID, CHILD, OP_PROBE);
        assert!(seen.claim(&bytes[..size_of::<PathEvent>()]));
        assert!(!seen.has(EV_PATH));
        let last = bytes.len() - 2;
        bytes[last] ^= 1;
        assert!(seen.claim(&bytes));
        assert!(!seen.has(EV_PATH));
    }

    #[test]
    fn silence_while_events_were_dropped_leaves_the_attach_to_decide() {
        let states = judge(
            &[files_attached(), netlink_attached()],
            Made::ALL,
            seen(&[EV_FILE, EV_PATH]),
            true,
        );
        assert_eq!(
            states,
            [
                ("files", State::Fires),
                ("netlink", State::Unchecked("netlink_send")),
            ]
        );
        assert!(State::Unchecked("netlink_send").covered());
    }

    #[test]
    fn a_feature_whose_calls_produced_their_events_fires() {
        let states = judge(
            &[files_attached(), netlink_attached()],
            Made::ALL,
            seen(&[EV_FILE, EV_PATH, EV_NETLINK]),
            false,
        );
        assert_eq!(states, [("files", State::Fires), ("netlink", State::Fires)]);
        assert!(State::Fires.covered());
    }

    #[test]
    fn a_probe_that_attached_and_did_not_fire_is_not_covered() {
        let states = judge(
            &[files_attached(), netlink_attached()],
            Made::ALL,
            seen(&[EV_PATH]),
            false,
        );
        assert_eq!(
            states,
            [
                ("files", State::Silent("selinux_file_open")),
                ("netlink", State::Silent("security_netlink_send")),
            ]
        );
        assert!(!State::Silent("selinux_file_open").covered());
    }

    #[test]
    fn the_silent_function_is_the_one_the_call_goes_through() {
        let states = judge(&[files_attached()], Made::ALL, seen(&[EV_FILE]), false);
        assert_eq!(states, [("files", State::Silent("__x64_sys_statx"))]);
    }

    #[test]
    fn opens_seen_only_when_they_succeed_are_silent() {
        let states = judge(
            &[files_attached(), opens_attached()],
            Made::ALL,
            seen(&[EV_FILE, EV_PATH]),
            false,
        );
        assert_eq!(
            states,
            [
                ("files", State::Fires),
                ("opens", State::Silent(syscalls::OPEN)),
            ]
        );
    }

    #[test]
    fn the_stat_and_the_faccessat_are_told_apart() {
        let states = |kinds| {
            judge(
                &[files_attached(), access_attached()],
                Made::ALL,
                seen(kinds),
                false,
            )
        };
        assert_eq!(
            states(&[EV_FILE, EV_PATH]),
            [
                ("files", State::Fires),
                ("access", State::Silent("filename_lookup")),
            ]
        );
        assert_eq!(
            states(&[EV_FILE, ACCESS]),
            [
                ("files", State::Silent("__x64_sys_statx")),
                ("access", State::Fires),
            ]
        );
    }

    #[test]
    fn a_failed_open_with_other_flags_does_not_count() {
        let mut bytes = event(EV_PATH, UID, CHILD, OP_OPEN);
        let mut seen = Seen::of(CHILD, FILE);
        assert!(seen.claim(&bytes));
        assert!(seen.has(FAILED_OPEN));
        bytes[std::mem::offset_of!(PathEvent, flags)..][..4].fill(0);
        let mut seen = Seen::of(CHILD, FILE);
        assert!(seen.claim(&bytes));
        assert!(!seen.has(FAILED_OPEN));
    }

    #[test]
    fn a_feature_that_did_not_attach_is_not_covered() {
        let failed = (feature("exec"), Err(anyhow::anyhow!("verifier rejected")));
        let states = judge(&[failed], Made::ALL, seen(&[EV_EXEC]), false);
        assert_eq!(states, [("exec", State::NotAttached)]);
        assert!(!State::NotAttached.covered());
    }

    #[test]
    fn a_call_the_child_did_not_make_leaves_the_attach_to_decide() {
        let states = judge(
            &[files_attached(), netlink_attached()],
            Made::NONE,
            Seen::default(),
            false,
        );
        assert_eq!(
            states,
            [
                ("files", State::Unchecked("file_open")),
                ("netlink", State::Unchecked("netlink_send")),
            ]
        );
        assert!(State::Unchecked("file_open").covered());
    }

    #[test]
    fn silence_outweighs_a_call_that_was_not_made() {
        // The open failed, so the file_open hook is unchecked; statx
        // was made and nothing arrived.
        let made = Made(Made::ALL.0 & !1);
        let states = judge(&[files_attached()], made, Seen::default(), false);
        assert_eq!(states, [("files", State::Silent("__x64_sys_statx"))]);
    }

    #[test]
    fn a_call_through_a_function_not_attached_is_not_judged() {
        // Only faccessat2 is attached: the child's statx reaches no probe.
        let files = (
            feature("files"),
            Ok(vec![
                ("file_open", "selinux_file_open"),
                ("enter_probe_at", "__x64_sys_faccessat2"),
            ]),
        );
        let states = judge(&[files], Made::ALL, seen(&[EV_FILE]), false);
        assert_eq!(states, [("files", State::Unchecked("sys_statx"))]);
    }

    #[test]
    fn the_child_reports_the_calls_it_could_not_make() {
        let exited = |code: i32| code << 8;
        assert_eq!(made(exited(0)), Made::ALL);
        assert_eq!(made(exited(1 << 3)), Made(Made::ALL.0 & !(1 << 3)));
        assert_eq!(made(exited(NO_UID)), Made::NONE);
        // Killed by a signal.
        assert_eq!(made(libc::SIGKILL), Made::NONE);
    }

    #[test]
    fn every_check_belongs_to_a_feature_with_probes() {
        for check in CHECKS {
            feature(check.feature);
        }
        // With all eight bits set, the status is `NO_UID`: no call was made.
        assert!(CHECKS.len() <= 8, "the exit status holds one bit per check");
    }
}
