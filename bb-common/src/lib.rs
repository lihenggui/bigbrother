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

//! Types shared between the eBPF programs and the userspace daemon.
//!
//! Everything here crosses the kernel/user boundary as raw bytes, so structs
//! are `repr(C)` with only 4-byte-aligned fields and no implicit padding.
//! Every event starts with an [`EventHeader`]; `EventHeader::kind` says which
//! struct the bytes are.

#![no_std]

pub mod filter;

/// An event that can cross the kernel/userspace boundary as bytes.
///
/// # Safety
///
/// The layout must be stable and have no padding, and every initialized
/// byte pattern of its size must be a valid value.
pub unsafe trait EventData: Copy {}

/// Read an event from a ring buffer record, which may be unaligned. A header
/// can also be read from the beginning of a larger event.
pub fn read_event<T: EventData>(bytes: &[u8]) -> Option<T> {
    let bytes = bytes.get(..core::mem::size_of::<T>())?;
    // SAFETY: the slice contains enough initialized bytes for T, and
    // EventData guarantees their interpretation as a T is valid.
    Some(unsafe { bytes.as_ptr().cast::<T>().read_unaligned() })
}

/// Read an event's fixed fields and the data that follows them in the same
/// record: as many bytes as `len` says, but at most `cap`.
fn read_with_data<T: EventData>(
    bytes: &[u8],
    len: impl FnOnce(&T) -> u32,
    cap: usize,
) -> Option<(T, &[u8])> {
    let event = read_event::<T>(bytes)?;
    let len = len(&event) as usize;
    if len > cap {
        return None;
    }
    let start = core::mem::size_of::<T>();
    Some((event, bytes.get(start..start + len)?))
}

/// Fails to compile unless `$t` is exactly as large as its fields together,
/// that is, has no padding. The fields must all be named: the pattern below
/// does not compile when one is left out, so a field added later is checked
/// too.
///
/// Padding is never written, and the verifier of kernels before 6.6 rejects
/// a program that passes a value with unwritten bytes from its stack to a
/// helper (`invalid indirect read from stack`): a map key or value, or an
/// event output in one go. So every struct that may be on an eBPF program's
/// stack has none, explicit filler fields included.
#[macro_export]
macro_rules! assert_no_padding {
    ($t:ident { $($field:ident),+ $(,)? }) => {
        const _: () = {
            #[allow(dead_code)]
            fn all_fields_named(value: $t) {
                let $t { $($field: _),+ } = value;
            }
            const fn pointee_size<P>(_: *const P) -> usize {
                core::mem::size_of::<P>()
            }
            let value = core::mem::MaybeUninit::<$t>::uninit();
            let base = value.as_ptr();
            // SAFETY: only field addresses are taken, nothing is read.
            let fields = 0 $(+ pointee_size(unsafe { &raw const (*base).$field }))+;
            assert!(core::mem::size_of::<$t>() == fields, "struct has padding");
        };
    };
}

// ---- kernel struct offsets --------------------------------------------------

/// Indexes into the `OFFSETS` global: byte offsets of kernel struct fields,
/// resolved by the daemon from the running kernel's BTF and handed to the
/// eBPF programs at load time. This is what lets one binary run on kernels
/// with different struct layouts.
pub const OFF_FILE_DENTRY: usize = 0; // struct file    -> f_path.dentry
pub const OFF_FILE_FLAGS: usize = 1; //  struct file    -> f_flags
pub const OFF_DENTRY_PARENT: usize = 2; // struct dentry -> d_parent
pub const OFF_DENTRY_NAME: usize = 3; //  struct dentry -> d_name.name
pub const OFF_DENTRY_SB: usize = 4; //    struct dentry -> d_sb
pub const OFF_DENTRY_INODE: usize = 5; // struct dentry -> d_inode
pub const OFF_INODE_MODE: usize = 6; //   struct inode  -> i_mode
pub const OFF_SB_MAGIC: usize = 7; //     struct super_block -> s_magic
pub const OFF_SB_DEV: usize = 8; //       struct super_block -> s_dev
pub const OFF_SOCK_PROTOCOL: usize = 9; // struct sock   -> sk_protocol
pub const OFF_SKB_DATA: usize = 10; //     struct sk_buff -> data
pub const OFF_TASK_START: usize = 11;
pub const OFF_SK_FAMILY: usize = 12; //   struct sock     -> __sk_common.skc_family
pub const OFF_SK_DADDR: usize = 13; //    struct sock     -> __sk_common.skc_daddr
pub const OFF_SK_DPORT: usize = 14; //    struct sock     -> __sk_common.skc_dport
pub const OFF_SK_V6_DADDR: usize = 15; // struct sock     -> __sk_common.skc_v6_daddr
pub const OFF_SK_UID: usize = 16; //      struct sock     -> sk_uid
pub const OFF_TCP_ACKED: usize = 17; //   struct tcp_sock -> bytes_acked
pub const OFF_TCP_RECEIVED: usize = 18; // struct tcp_sock -> bytes_received
pub const OFF_SKB_LEN: usize = 19; //     struct sk_buff  -> len
pub const OFF_INODE_INO: usize = 20; //   struct inode    -> i_ino
pub const OFF_FILENAME_UPTR: usize = 21; // struct filename -> uptr
pub const OFF_OPEN_FLAGS: usize = 22; //   struct open_flags -> open_flag
pub const OFF_TASK_STACK: usize = 23; //   struct task_struct -> stack
/// Kernel stack of a thread -> its saved user registers.
pub const OFF_USER_REGS: usize = 24;
/// struct pt_regs -> system call number.
pub const OFF_SYSCALL_NR: usize = 25;
pub const OFF_COUNT: usize = 26;

/// Stands in for an offset that is not known on the running kernel. Only the
/// offsets of optional probes may be missing; such a probe is not attached.
pub const OFF_MISSING: u32 = u32::MAX;

// ---- filesystem identification ---------------------------------------------

pub const FUSE_SUPER_MAGIC: u32 = 0x6573_5546;
pub const PROC_SUPER_MAGIC: u32 = 0x9fa0;
pub const SYSFS_MAGIC: u32 = 0x6265_6572;
/// selinuxfs, mounted at /sys/fs/selinux. A filesystem of its own, not part
/// of sysfs.
pub const SELINUX_MAGIC: u32 = 0xf97c_ff8c;

// ---- events -----------------------------------------------------------------

/// Slots of the `DROPPED` map: what the kernel side lost since it was loaded.
/// Events that found the ring buffer full.
pub const LOST_EVENTS: u32 = 0;
/// Calls whose return the kernel did not report to the return probe.
pub const LOST_RETURNS: u32 = 1;
pub const LOST_COUNT: u32 = 2;

/// A file the kernel actually opened (from the `file_open` security hook).
pub const EV_FILE: u32 = 1;
/// Return value of the syscall that produced the preceding `EV_FILE` events
/// on the same thread.
pub const EV_RESULT: u32 = 2;
/// A path string taken from syscall arguments: stat/access/inotify calls, and
/// opens that failed before reaching a file.
pub const EV_PATH: u32 = 3;

/// A program the app started (execve), reported when the call is made. An
/// `EV_RESULT` on the same thread follows with the outcome.
pub const EV_EXEC: u32 = 4;
/// A connection or datagram to an address on this device or the local
/// network (connect, sendto), reported when the call is made.
pub const EV_CONNECT: u32 = 5;

/// An attempt to trace another process or reach into its memory (ptrace,
/// process_vm_readv/writev). An `EV_RESULT` follows.
pub const EV_PROCESS: u32 = 6;
/// A netlink request for network configuration, seen at the security hook
/// that decides whether to allow it. An `EV_RESULT` follows.
pub const EV_NETLINK: u32 = 7;

/// A call to a watched method of a system service (see `BinderEvent`).
pub const EV_BINDER: u32 = 8;
/// A TCP connection of an app whose connections are recorded has ended
/// (see `TrafficEvent`).
pub const EV_TRAFFIC: u32 = 9;
/// A TCP socket of root or of the shell began or ceased to listen. Only the
/// header: the daemon reads the system's table of sockets.
pub const EV_LISTENER: u32 = 10;

/// What the app did with the path (`PathEvent::op`).
pub const OP_OPEN: u32 = 0;
/// stat / access / readlink: learns that a file exists and its metadata.
pub const OP_PROBE: u32 = 1;
/// inotify_add_watch: gets notified when the file or directory changes.
pub const OP_WATCH: u32 = 2;

/// A call that was reported when it was made; only its return value is
/// still wanted.
pub const OP_PAIRED: u32 = 3;
/// An exec that is not reported yet, as its strings were not in memory when
/// it was made.
pub const OP_EXEC: u32 = 4;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct EventHeader {
    pub kind: u32,
    pub uid: u32,
    pub pid: u32,
    pub tid: u32,
    /// When it happened, in nanoseconds since boot, time suspended included
    /// (`bpf_ktime_get_boot_ns`). Two halves, low first, to keep to 4-byte
    /// fields; see [`EventHeader::boot_ns`].
    pub boot_ns_low: u32,
    pub boot_ns_high: u32,
}

assert_no_padding!(EventHeader {
    kind,
    uid,
    pid,
    tid,
    boot_ns_low,
    boot_ns_high
});

impl EventHeader {
    pub fn boot_ns(&self) -> u64 {
        u64::from(self.boot_ns_high) << 32 | u64::from(self.boot_ns_low)
    }
}

/// Boot time of the first report in a call. All its files share this
/// stamp even when their event timestamps differ. Zero means unpaired.
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
pub struct CallId {
    low: u32,
    high: u32,
}

assert_no_padding!(CallId { low, high });

impl CallId {
    #[inline(always)]
    pub fn new(ns: u64) -> Self {
        Self {
            low: ns as u32,
            high: (ns >> 32) as u32,
        }
    }
}

/// Longest single path component (NAME_MAX + NUL).
pub const NAME_CAP: usize = 256;
/// A new component may start anywhere below this offset in the path payload.
/// Must be a power of two: the eBPF side bounds the offset with a bit mask.
pub const DATA_START_LIMIT: usize = 2048;
/// Space for the components of one path: every allowed start offset leaves
/// room for a full-length component.
pub const DATA_CAP: usize = DATA_START_LIMIT + NAME_CAP;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct FileEvent {
    pub hdr: EventHeader,
    /// `file->f_flags`: O_* flags as the kernel recorded them.
    pub flags: u32,
    /// Filesystem magic of the file's superblock.
    pub magic: u32,
    /// Kernel `dev_t` of the superblock (`major << 20 | minor`).
    pub dev: u32,
    /// `inode->i_mode`.
    pub mode: u32,
    /// Low 32 bits of `inode->i_ino` (used to distinguish mediafs inode origin).
    pub ino_low: u32,
    pub call: CallId,
    /// 1 if the path was too deep or too long and `data` is incomplete.
    pub truncated: u32,
    /// Bytes following the fixed fields: leaf-first, NUL-terminated path components.
    pub data_len: u32,
}

assert_no_padding!(FileEvent {
    hdr,
    flags,
    magic,
    dev,
    mode,
    ino_low,
    call,
    truncated,
    data_len
});

impl FileEvent {
    /// The fixed fields and the path components.
    pub fn read(bytes: &[u8]) -> Option<(Self, &[u8])> {
        read_with_data(bytes, |event: &Self| event.data_len, DATA_CAP)
    }
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ResultEvent {
    pub hdr: EventHeader,
    pub call: CallId,
    /// Negative errno on failure.
    pub ret: i32,
}

assert_no_padding!(ResultEvent { hdr, call, ret });

/// Bytes of path captured per `PathEvent`, at most. Longer paths are
/// truncated.
pub const PATH_CAP: usize = 512;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct PathEvent {
    pub hdr: EventHeader,
    pub op: u32,
    /// Negative errno on failure. For faccessat, the result of its path lookup.
    pub ret: i32,
    /// Directory fd the path is relative to (AT_FDCWD = -100).
    pub dfd: i32,
    /// O_* flags for opens, 0 otherwise.
    pub flags: u32,
    /// Bytes following the fixed fields: the path with its trailing NUL. 0
    /// if it could not be read.
    pub path_len: u32,
}

assert_no_padding!(PathEvent {
    hdr,
    op,
    ret,
    dfd,
    flags,
    path_len
});

impl PathEvent {
    /// The fixed fields and the path.
    pub fn read(bytes: &[u8]) -> Option<(Self, &[u8])> {
        read_with_data(bytes, |event: &Self| event.path_len, PATH_CAP)
    }
}

/// Bytes of the program path captured per `ExecEvent`.
pub const EXEC_PATH_CAP: usize = 256;
/// Arguments captured per `ExecEvent`, not counting `argv[0]`.
pub const EXEC_ARGS: usize = 6;
/// Bytes captured per argument, including the NUL. Longer ones are cut.
pub const EXEC_ARG_CAP: usize = 64;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ExecEvent {
    pub hdr: EventHeader,
    /// Bytes written to `path`, including the trailing NUL. 0 if unreadable.
    pub path_len: u32,
    /// How many slots of `args` are filled.
    pub argc: u32,
    pub path: [u8; EXEC_PATH_CAP],
    /// `argv[1..]`, one NUL-terminated string per fixed-size slot.
    pub args: [[u8; EXEC_ARG_CAP]; EXEC_ARGS],
}

assert_no_padding!(ExecEvent {
    hdr,
    path_len,
    argc,
    path,
    args
});

pub const AF_INET: u32 = 2;
pub const AF_INET6: u32 = 10;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ConnectEvent {
    pub hdr: EventHeader,
    /// `AF_INET` or `AF_INET6`.
    pub family: u32,
    /// Destination port, host byte order.
    pub port: u32,
    /// Destination address in network order; IPv4 uses the first 4 bytes.
    pub addr: [u8; 16],
}

assert_no_padding!(ConnectEvent {
    hdr,
    family,
    port,
    addr
});

/// How a process went after another one (`ProcessEvent::how`).
pub const PROCESS_TRACE: u32 = 0;
pub const PROCESS_READ: u32 = 1;
pub const PROCESS_WRITE: u32 = 2;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ProcessEvent {
    pub hdr: EventHeader,
    pub how: u32,
    /// Pid of the process it went after.
    pub target: u32,
}

assert_no_padding!(ProcessEvent { hdr, how, target });

#[repr(C)]
#[derive(Clone, Copy)]
pub struct NetlinkEvent {
    pub hdr: EventHeader,
    /// Netlink protocol of the socket (`NETLINK_ROUTE`...).
    pub protocol: u32,
    /// `nlmsghdr::nlmsg_type` of the request.
    pub msg_type: u32,
}

assert_no_padding!(NetlinkEvent {
    hdr,
    protocol,
    msg_type
});

// ---- binder -----------------------------------------------------------------
//
// Apps reach system services through binder. The kernel side reads, from the
// caller's memory, the transaction it is about to send: the interface name
// at the start of the parcel and the method's code. Which of them are worth
// reporting is in a map the daemon fills, keyed by a fingerprint of the
// interface name.

/// Fingerprint of an interface name: its length in UTF-16 code units (u32,
/// native endian), its first `BINDER_KEY_HEAD` bytes and its last
/// `BINDER_KEY_TAIL` bytes as UTF-16LE. Fixed-size pieces from known places,
/// so the kernel side can build it without loops.
pub const BINDER_KEY_HEAD: usize = 16;
pub const BINDER_KEY_TAIL: usize = 32;
pub const BINDER_KEY_LEN: usize = 4 + BINDER_KEY_HEAD + BINDER_KEY_TAIL;
pub type BinderKey = [u8; BINDER_KEY_LEN];

/// Shortest interface name that can be watched, in code units: head and tail
/// must both lie inside the name.
pub const BINDER_MIN_NAME: u32 = (BINDER_KEY_TAIL / 2) as u32;
/// Longest interface name the kernel side accepts.
pub const BINDER_MAX_NAME: u32 = 512;

/// Transaction codes below this can be watched.
pub const BINDER_CODES: u32 = 512;
/// Map value: `[0]` is an id the daemon chose for the interface, the rest a
/// bitmap of the watched transaction codes.
pub const BINDER_VALUE_WORDS: usize = 1 + (BINDER_CODES / 64) as usize;
pub type BinderValue = [u64; BINDER_VALUE_WORDS];
/// Set in `[0]` next to the id: calls to the interface wake the daemon at
/// once instead of waiting for its next read. Turning a sensor on starts a
/// session the daemon must know of while the app's process still runs.
/// Such calls are rare, and the kernel side wakes the daemon for them at
/// most once a second; other calls never wake it early.
pub const BINDER_WAKE: u64 = 1 << 32;

/// Calls that carry no interface name, which some native interfaces make
/// (`ISensorEventConnection::destroy` sends an empty parcel), are looked up
/// under this key: no name has length 0. Only calls without any arguments
/// are looked up this way, and the daemon tells them apart by the binder
/// handle they went to (`BinderEvent::target`).
pub const BINDER_UNNAMED_KEY: BinderKey = [0; BINDER_KEY_LEN];

/// Bytes of the call's arguments captured per `BinderEvent`, at most:
/// enough to reach the strings that follow the caller's identity in a
/// provider call. A power of two.
pub const BINDER_ARGS_CAP: usize = 512;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct BinderEvent {
    pub hdr: EventHeader,
    /// The id from the map value.
    pub interface: u32,
    pub code: u32,
    /// The caller's handle for the object called: within one process, it
    /// tells apart two objects of the same interface, such as two sensor
    /// connections, for as long as the caller holds them.
    pub target: u32,
    /// Bytes following the fixed fields: the parcel from the first argument
    /// on. 0 if it could not be read.
    pub args_len: u32,
}

assert_no_padding!(BinderEvent {
    hdr,
    interface,
    code,
    target,
    args_len
});

impl BinderEvent {
    /// The fixed fields and the arguments.
    pub fn read(bytes: &[u8]) -> Option<(Self, &[u8])> {
        read_with_data(bytes, |event: &Self| event.args_len, BINDER_ARGS_CAP)
    }
}

// ---- sandbox gate -----------------------------------------------------------
//
// Not a record: the gate holds a starting app until the daemon has replaced
// what it sees (see `gate_setresuid` in bb-ebpf). It has a ring buffer of its
// own, read by a thread that does nothing else.

/// An app start reported by the kernel gate. A recording-only event leaves
/// the process running so that recording cannot delay the launch.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct GateEvent {
    pub start_low: u32,
    pub start_high: u32,
    pub pid: u32,
    /// The uid it is taking.
    pub uid: u32,
    /// When it was reported, `CLOCK_MONOTONIC` nanoseconds (`bpf_ktime_get_ns`),
    /// low half first.
    pub at_ns_low: u32,
    pub at_ns_high: u32,
    /// The policy the kernel used when reporting this start.
    pub kind: u32,
}

assert_no_padding!(GateEvent {
    start_low,
    start_high,
    pid,
    uid,
    at_ns_low,
    at_ns_high,
    kind
});

impl GateEvent {
    pub fn process_key(&self) -> [u32; 3] {
        [self.pid, self.start_low, self.start_high]
    }

    pub fn at_ns(&self) -> u64 {
        u64::from(self.at_ns_high) << 32 | u64::from(self.at_ns_low)
    }
}

macro_rules! event_data {
    ($($event:ty),+ $(,)?) => {
        $(
            // SAFETY: repr(C), checked for padding, and made only of
            // integers, byte arrays and the same kind of event header.
            unsafe impl EventData for $event {}
        )+
    };
}

event_data!(
    EventHeader,
    FileEvent,
    ResultEvent,
    PathEvent,
    ExecEvent,
    ConnectEvent,
    ProcessEvent,
    NetlinkEvent,
    BinderEvent,
    GateEvent,
    TrafficEvent,
);

/// Required mounts must be placed before the app starts.
pub const GATE_REQUIRED: u32 = 0;
/// The app must be registered before being allowed to start.
pub const GATE_NEW: u32 = 1;
/// A recording cover can be placed while the app is already running.
pub const GATE_RECORD: u32 = 2;

/// Credential-encrypted storage may have become accessible.
pub const GATE_STORAGE_READY: u32 = 3;
/// The kernel could not hold a start that needed required mounts.
pub const GATE_MISSED: u32 = 4;
/// The kernel could not hold a start for auto-isolation or optional mounts.
pub const GATE_MISSED_NEW: u32 = 5;
/// Mounts are made before the app starts, but it may start without them.
pub const GATE_OPTIONAL: u32 = 6;
/// For the self-test: as `GATE_RECORD`, with the field after the start time.
pub const GATE_AFTER_START: u32 = 7;

pub const GATE_WAIT_NS: u64 = 3_000_000_000;

/// Android multi-user layout: uid = user_id * PER_USER_RANGE + app_id.
pub const PER_USER_RANGE: u32 = 100_000;

/// Android's `nobody`, as which the daemon's self-test makes connections.
pub const NOBODY: u32 = 9_999;

/// App ids below this belong to the system.
pub const FIRST_APPLICATION_UID: u32 = 10_000;
/// Exclusive end of the installed app range (`LAST_APPLICATION_UID` is 19999).
/// Above it are SDK sandboxes and isolated processes, which are not packages.
pub const APP_ID_END: u32 = 20_000;

/// Words in the bitmap of known app ids, one bit per app id from
/// `FIRST_APPLICATION_UID` (see `known_app_bit`).
pub const KNOWN_APP_WORDS: u32 = (APP_ID_END - FIRST_APPLICATION_UID).div_ceil(64);

/// Where `app_id` is in the bitmap of known app ids: the word, and the bit
/// in it. `None` for an app id that is not an installed app's.
#[inline(always)]
pub const fn known_app_bit(app_id: u32) -> Option<(u32, u64)> {
    if app_id < FIRST_APPLICATION_UID || app_id >= APP_ID_END {
        return None;
    }
    let index = app_id - FIRST_APPLICATION_UID;
    Some((index / 64, 1 << (index % 64)))
}

/// A destination an app is kept from: the key of the map the packet filter's
/// program looks packets up in.
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct NetRuleKey {
    /// The uid of the socket the packet is sent from.
    pub uid: u32,
    /// The destination port, host byte order; 0 for every port.
    pub port: u32,
    /// The destination address in network order; IPv4 is encoded as
    /// IPv4-mapped IPv6 (`::ffff:a.b.c.d`) so it never collides with IPv6.
    pub addr: [u8; 16],
}

assert_no_padding!(NetRuleKey { uid, port, addr });

/// A listening local TCP service owned by a user app (`LOCAL_SERVICES`).
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Debug)]
pub struct LocalServiceKey {
    /// Listening TCP port in host byte order.
    pub port: u32,
    /// Bound address in network byte order: IPv4-mapped (`::ffff:a.b.c.d`) for
    /// IPv4 listeners, IPv6 bytes for IPv6 listeners, or all-zeros (`::`) for a
    /// wildcard IPv6 listener.
    pub addr: [u8; 16],
}

assert_no_padding!(LocalServiceKey { port, addr });

impl LocalServiceKey {
    pub fn to_bytes(self) -> [u8; 20] {
        const _: () = assert!(size_of::<LocalServiceKey>() == 20);
        let mut out = [0u8; 20];
        out[..4].copy_from_slice(&self.port.to_ne_bytes());
        out[4..].copy_from_slice(&self.addr);
        out
    }
}

/// An explicit `installed_apps=allow:<pkg>` pair (`LOCAL_ALLOW`).
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Debug)]
pub struct LocalAllowKey {
    pub caller_uid: u32,
    pub owner_uid: u32,
}

assert_no_padding!(LocalAllowKey {
    caller_uid,
    owner_uid
});

impl LocalAllowKey {
    pub fn to_bytes(self) -> [u8; 8] {
        const _: () = assert!(size_of::<LocalAllowKey>() == 8);
        let mut out = [0u8; 8];
        out[..4].copy_from_slice(&self.caller_uid.to_ne_bytes());
        out[4..].copy_from_slice(&self.owner_uid.to_ne_bytes());
        out
    }
}

/// An explicit numeric proxy endpoint exempted from local/LAN blocking.
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Debug)]
pub struct ProxyKey {
    /// Proxy TCP port in host byte order.
    pub port: u32,
    /// Proxy address in network byte order (IPv4-mapped or IPv6).
    pub addr: [u8; 16],
}

assert_no_padding!(ProxyKey { port, addr });

impl ProxyKey {
    pub fn to_bytes(self) -> [u8; 20] {
        const _: () = assert!(size_of::<ProxyKey>() == 20);
        let mut out = [0u8; 20];
        out[..4].copy_from_slice(&self.port.to_ne_bytes());
        out[4..].copy_from_slice(&self.addr);
        out
    }
}

/// What went over a TCP connection, reported when it ends: the kernel's own
/// counts for the socket, read once.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct TrafficEvent {
    /// The uid is that of the socket; the pid and tid are whatever ran when
    /// it ended, and mean nothing.
    pub hdr: EventHeader,
    /// `AF_INET` or `AF_INET6`.
    pub family: u32,
    /// The peer's port, host byte order.
    pub port: u32,
    /// The peer's address in network order; IPv4 uses the first 4 bytes.
    pub addr: [u8; 16],
    /// Bytes the peer acknowledged, low half first.
    pub sent_low: u32,
    pub sent_high: u32,
    /// Bytes received, low half first.
    pub recv_low: u32,
    pub recv_high: u32,
}

assert_no_padding!(TrafficEvent {
    hdr,
    family,
    port,
    addr,
    sent_low,
    sent_high,
    recv_low,
    recv_high
});

#[cfg(test)]
mod event_data_tests {
    use super::*;
    use core::mem::{offset_of, size_of};

    /// `read` finds `T`'s data after its fixed fields, `len_at` being where
    /// they hold its length.
    fn assert_reads_only_the_declared_data<T>(
        read: impl Fn(&[u8]) -> Option<(T, &[u8])>,
        len_at: usize,
        cap: usize,
    ) {
        let start = size_of::<T>();
        // Room for one byte too many, so that only `cap` can refuse it.
        let mut buffer = [0u8; size_of::<FileEvent>() + DATA_CAP + 1];
        let bytes = &mut buffer[..start + cap + 1];
        assert!(read(&bytes[..start - 1]).is_none());
        assert_eq!(read(&bytes[..start]).unwrap().1, b"");
        bytes[len_at..len_at + 4].copy_from_slice(&2u32.to_ne_bytes());
        bytes[start..start + 2].copy_from_slice(b"x\0");
        assert!(read(&bytes[..start + 1]).is_none());
        assert_eq!(read(&bytes[..start + 2]).unwrap().1, b"x\0");
        assert_eq!(read(bytes).unwrap().1, b"x\0");
        bytes[len_at..len_at + 4].copy_from_slice(&(cap as u32).to_ne_bytes());
        assert_eq!(read(bytes).unwrap().1.len(), cap);
        bytes[len_at..len_at + 4].copy_from_slice(&(cap as u32 + 1).to_ne_bytes());
        assert!(read(bytes).is_none());
    }

    #[test]
    fn events_are_read_with_only_the_data_they_declare() {
        assert_reads_only_the_declared_data(
            FileEvent::read,
            offset_of!(FileEvent, data_len),
            DATA_CAP,
        );
        assert_reads_only_the_declared_data(
            PathEvent::read,
            offset_of!(PathEvent, path_len),
            PATH_CAP,
        );
        assert_reads_only_the_declared_data(
            BinderEvent::read,
            offset_of!(BinderEvent, args_len),
            BINDER_ARGS_CAP,
        );
    }
}

#[cfg(test)]
mod layout_tests {
    use super::*;

    #[test]
    fn known_app_bit_bounds_installed_app_range() {
        assert_eq!(known_app_bit(FIRST_APPLICATION_UID - 1), None);
        assert_eq!(known_app_bit(FIRST_APPLICATION_UID), Some((0, 1)));
        assert_eq!(
            known_app_bit(FIRST_APPLICATION_UID + 63),
            Some((0, 1 << 63))
        );
        assert_eq!(known_app_bit(FIRST_APPLICATION_UID + 64), Some((1, 1)));
        let (last_word, last_bit) = known_app_bit(APP_ID_END - 1).unwrap();
        assert!(last_word < KNOWN_APP_WORDS);
        assert_ne!(last_bit, 0);
        assert_eq!(known_app_bit(APP_ID_END), None);
    }

    #[test]
    fn event_header_and_gate_event_reconstruct_u64_timestamps() {
        let hdr = EventHeader {
            kind: EV_FILE,
            uid: 10_001,
            pid: 42,
            tid: 43,
            boot_ns_low: 0x89ab_cdef,
            boot_ns_high: 0x0123_4567,
        };
        assert_eq!(hdr.boot_ns(), 0x0123_4567_89ab_cdef);

        let gate = GateEvent {
            start_low: 11,
            start_high: 22,
            pid: 99,
            uid: 10_002,
            at_ns_low: 0xfeed_face,
            at_ns_high: 0x0000_cafe,
            kind: GATE_REQUIRED,
        };
        assert_eq!(gate.process_key(), [99, 11, 22]);
        assert_eq!(gate.at_ns(), 0x0000_cafe_feed_face);
    }
}
