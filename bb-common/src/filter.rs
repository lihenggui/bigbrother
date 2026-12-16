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

//! Which procfs and sysfs entries, and which network destinations, matter.
//!
//! The daemon decides precisely what to record (`bbd/src/rules.rs`). These
//! checks are a coarse version of the same rules, applied in the kernel to
//! the first one or two path components so that the bulk of irrelevant opens
//! never leaves it. They may let through more than the daemon keeps, never
//! less; the daemon's tests check that against its own rules.
//!
//! They live here, rather than in the eBPF crate, so that those tests can
//! call them.

/// How much of a path component the eBPF side reads: the in-kernel string
/// copy always NUL-terminates, so an 8-byte buffer holds at most 7 characters.
pub const COMPONENT_CHARS: usize = 7;

/// True if `name` is `expected`. `name` holds the first [`COMPONENT_CHARS`]
/// characters of a path component, NUL padded; `expected` must be given
/// truncated to the same length.
#[inline(always)]
pub fn component_is<const N: usize>(name: &[u8; 8], expected: &[u8; N]) -> bool {
    const { assert!(N <= COMPONENT_CHARS) };
    // Each literal becomes a single word comparison in BPF. Branching on
    // each byte multiplies the verifier's work after the bounded path walk.
    let mut padded = [0; 8];
    padded[..N].copy_from_slice(expected);
    u64::from_le_bytes(*name) == u64::from_le_bytes(padded)
}

/// `top` is the first component below /proc of a system-wide entry.
#[inline(always)]
pub fn proc_entry_matters(top: &[u8; 8]) -> bool {
    component_is(top, b"net")
        || component_is(top, b"cpuinfo")
        || component_is(top, b"version")
        || component_is(top, b"mounts")
        || component_is(top, b"filesys") // filesystems
        || component_is(top, b"modules")
        || component_is(top, b"kallsym") // kallsyms
        || component_is(top, b"partiti") // partitions
        || component_is(top, b"sys")
        || component_is(top, b"bus")
}

/// `below_pid` is the component below a process's own `/proc/<pid>`.
///
/// `/proc/mounts` and `/proc/net` are symlinks into the calling process's
/// directory (`self/mounts`, `self/net`), so reading the mount table or the
/// network state arrives looking like a process inspecting itself. Those two
/// are information about the system, not about the process.
#[inline(always)]
pub fn own_proc_entry_matters(below_pid: &[u8; 8]) -> bool {
    component_is(below_pid, b"net")
        || component_is(below_pid, b"mounts")
        || component_is(below_pid, b"mountin") // mountinfo
}

/// `top` and `second` are the first two components below /sys.
#[inline(always)]
pub fn sysfs_entry_matters(top: &[u8; 8], second: &[u8; 8]) -> bool {
    if component_is(top, b"devices") {
        // /sys/devices/system holds CPU and memory topology and statistics.
        return !component_is(second, b"system");
    }
    if component_is(top, b"fs") {
        return component_is(second, b"selinux");
    }
    !(component_is(top, b"kernel")
        || component_is(top, b"module")
        || component_is(top, b"power")
        || component_is(top, b"firmwar")) // firmware
}

// ---- network destinations ---------------------------------------------------

/// Somewhere on the internet. Not recorded: where an app's traffic goes is a
/// firewall's subject, and there is far too much of it.
pub const NET_PUBLIC: u32 = 0;
/// This device: how an app finds out what else is listening on it.
pub const NET_LOOPBACK: u32 = 1;
/// A private or link-local address: another device on the local network.
pub const NET_LOCAL: u32 = 2;
/// Multicast or broadcast: how devices on the local network are discovered.
pub const NET_MULTICAST: u32 = 3;

/// Whether a connection to a destination that is not on the internet says
/// nothing worth recording: a name lookup (port 53), and the device's own
/// ports 80 and 443, which an app reaches when a blocker answers a name
/// with 0.0.0.0. Other ports of the device, such as those debugging tools
/// listen on, are recorded.
#[inline(always)]
pub fn is_unrecorded_destination(class: u32, port: u32) -> bool {
    class != NET_PUBLIC && (port == 53 || (class == NET_LOOPBACK && (port == 80 || port == 443)))
}

/// Where an IPv4 address (network byte order) leads.
#[inline(always)]
pub fn ipv4_class(a: [u8; 4]) -> u32 {
    // 0.0.0.0 as a destination reaches the local host.
    if a[0] == 127 || (a[0] == 0 && a[1] == 0 && a[2] == 0 && a[3] == 0) {
        return NET_LOOPBACK;
    }
    if a[0] == 10
        || (a[0] == 172 && a[1] & 0xf0 == 16)
        || (a[0] == 192 && a[1] == 168)
        || (a[0] == 169 && a[1] == 254)
    {
        return NET_LOCAL;
    }
    // 224.0.0.0/4, and the limited broadcast address.
    if a[0] & 0xf0 == 224 || (a[0] == 255 && a[1] == 255 && a[2] == 255 && a[3] == 255) {
        return NET_MULTICAST;
    }
    NET_PUBLIC
}

/// Build an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`) so IPv4 and IPv6
/// addresses share one 16-byte key space without colliding.
#[inline(always)]
pub const fn ipv4_mapped(a: [u8; 4]) -> [u8; 16] {
    [
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, a[0], a[1], a[2], a[3],
    ]
}

/// The IPv4 address inside an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`).
/// Android's Java sockets are IPv6 sockets and reach IPv4 hosts this way.
#[inline(always)]
pub fn mapped_ipv4(a: &[u8; 16]) -> Option<[u8; 4]> {
    let mut i = 0;
    while i < 10 {
        if a[i] != 0 {
            return None;
        }
        i += 1;
    }
    if a[10] != 0xff || a[11] != 0xff {
        return None;
    }
    Some([a[12], a[13], a[14], a[15]])
}

/// Where an IPv6 address leads.
#[inline(always)]
pub fn ipv6_class(a: &[u8; 16]) -> u32 {
    if let Some(v4) = mapped_ipv4(a) {
        return ipv4_class(v4);
    }
    if a[0] == 0xff {
        return NET_MULTICAST;
    }
    // fe80::/10 link-local, fc00::/7 unique local.
    if (a[0] == 0xfe && a[1] & 0xc0 == 0x80) || a[0] & 0xfe == 0xfc {
        return NET_LOCAL;
    }
    // ::1, and :: which as a destination reaches the local host.
    let mut i = 0;
    while i < 15 {
        if a[i] != 0 {
            return NET_PUBLIC;
        }
        i += 1;
    }
    if a[15] <= 1 { NET_LOOPBACK } else { NET_PUBLIC }
}

// ---- netlink ----------------------------------------------------------------

pub const NETLINK_ROUTE: u32 = 0;
pub const NETLINK_SOCK_DIAG: u32 = 4;
pub const RTM_GETLINK: u32 = 18;
pub const RTM_GETADDR: u32 = 22;
pub const RTM_GETROUTE: u32 = 26;
pub const RTM_GETNEIGH: u32 = 30;

/// Netlink requests that read something about the device's network: its
/// interfaces and their hardware addresses, addresses, routes, neighbours
/// (the ARP table), and every socket on the device.
#[inline(always)]
pub fn netlink_matters(protocol: u32, msg_type: u32) -> bool {
    if protocol == NETLINK_ROUTE {
        return msg_type == RTM_GETLINK
            || msg_type == RTM_GETADDR
            || msg_type == RTM_GETROUTE
            || msg_type == RTM_GETNEIGH;
    }
    protocol == NETLINK_SOCK_DIAG
}

// ---- path strings -----------------------------------------------------------

/// Bytes of a path string inspected in-kernel to decide whether to emit an
/// event. The string copy always NUL-terminates, so prefixes compared against
/// it can be at most `HEAD_LEN - 1` characters long.
pub const HEAD_LEN: usize = 24;

#[inline(always)]
fn starts_with(head: &[u8; HEAD_LEN], prefix: &[u8]) -> bool {
    let mut i = 0;
    while i < prefix.len() && i < HEAD_LEN {
        if head[i] != prefix[i] {
            return false;
        }
        i += 1;
    }
    true
}

/// True for the caller's own proc entries that only describe its process.
#[inline(always)]
fn is_own_proc(head: &[u8; HEAD_LEN], tgid: u32, tid: u32) -> bool {
    let below = if starts_with(head, b"/proc/self/") {
        11
    } else if starts_with(head, b"/proc/thread-self/") {
        18
    } else {
        let mut pid = 0u32;
        let mut end = 6;
        // Linux pids fit in seven decimal digits.
        while end < 13 && head[end].is_ascii_digit() {
            pid = pid * 10 + u32::from(head[end] - b'0');
            end += 1;
        }
        if end == 6 || (pid != tgid && pid != tid) {
            return false;
        }
        match head[end] {
            0 => return true,
            b'/' => end + 1,
            _ => return false,
        }
    };
    // The mount table and network state are reached through the process's
    // own directory. The daemon can distinguish mounts from mountinfo.
    !(head[below] == b'n'
        && head[below + 1] == b'e'
        && head[below + 2] == b't'
        && matches!(head[below + 3], b'/' | 0)
        || head[below] == b'm'
            && head[below + 1] == b'o'
            && head[below + 2] == b'u'
            && head[below + 3] == b'n')
}

/// Prefilter path arguments for calls that produce no `struct file`.
/// Userspace performs the final classification.
#[inline(always)]
pub fn is_interesting(head: &[u8; HEAD_LEN], tgid: u32, tid: u32) -> bool {
    match head[0] {
        // Empty path: fstat-style call on an already-open fd.
        0 => return false,
        b'/' => {}
        // Relative path: only userspace can resolve it.
        _ => return true,
    }
    if starts_with(head, b"/proc/") {
        if is_own_proc(head, tgid, tid) {
            return false;
        }
        // Another process's entry, or one of the system-wide entries that
        // say something about the device (the same list as
        // `proc_entry_matters`, spelled as path prefixes).
        return head[6].is_ascii_digit()
            || starts_with(head, b"/proc/self/")
            || starts_with(head, b"/proc/thread-self/")
            || starts_with(head, b"/proc/net")
            || starts_with(head, b"/proc/cpuinfo")
            || starts_with(head, b"/proc/version")
            || starts_with(head, b"/proc/mounts")
            || starts_with(head, b"/proc/filesystems")
            || starts_with(head, b"/proc/modules")
            || starts_with(head, b"/proc/kallsyms")
            || starts_with(head, b"/proc/partitions")
            || starts_with(head, b"/proc/sys/")
            || starts_with(head, b"/proc/bus/");
    }
    if starts_with(head, b"/sys/") {
        // The same exclusions as `sysfs_entry_matters`.
        if starts_with(head, b"/sys/fs/") {
            return starts_with(head, b"/sys/fs/selinux");
        }
        return !((starts_with(head, b"/sys/devices/system") && matches!(head[19], b'/' | 0))
            || starts_with(head, b"/sys/kernel/")
            || starts_with(head, b"/sys/module/")
            || starts_with(head, b"/sys/power/")
            || starts_with(head, b"/sys/firmware/"));
    }
    if starts_with(head, b"/dev/") {
        // Only the handful of device nodes that reveal something.
        return starts_with(head, b"/dev/block")
            || starts_with(head, b"/dev/input")
            || starts_with(head, b"/dev/qemu")
            || starts_with(head, b"/dev/goldfish")
            || starts_with(head, b"/dev/socket/")
            || starts_with(head, b"/dev/vbox");
    }
    starts_with(head, b"/storage/")
        || starts_with(head, b"/sdcard")
        || starts_with(head, b"/mnt/")
        || starts_with(head, b"/data/media/")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn head(path: &str) -> [u8; HEAD_LEN] {
        let mut buf = [0u8; HEAD_LEN];
        let bytes = path.as_bytes();
        let n = bytes.len().min(HEAD_LEN - 1);
        buf[..n].copy_from_slice(&bytes[..n]);
        buf
    }

    #[test]
    fn ipv4_mapped_round_trips_and_classifies_like_ipv4() {
        let v4 = [203, 0, 113, 7];
        let mapped = ipv4_mapped(v4);
        assert_eq!(mapped_ipv4(&mapped), Some(v4));
        assert_eq!(ipv6_class(&mapped), NET_PUBLIC);

        let local = ipv4_mapped([192, 168, 1, 5]);
        assert_eq!(ipv6_class(&local), NET_LOCAL);

        let loop_v4 = ipv4_mapped([127, 0, 0, 1]);
        assert_eq!(ipv6_class(&loop_v4), NET_LOOPBACK);

        let multicast = ipv4_mapped([224, 0, 0, 251]);
        assert_eq!(ipv6_class(&multicast), NET_MULTICAST);

        // This IPv6 address collided with the old IPv4 encoding.
        let v6 = [203, 0, 113, 7, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        assert_ne!(mapped, v6);
        assert_eq!(mapped_ipv4(&v6), None);
    }

    #[test]
    fn ipv6_classes_cover_loopback_local_multicast_and_public() {
        let mut loopback = [0u8; 16];
        loopback[15] = 1;
        assert_eq!(ipv6_class(&loopback), NET_LOOPBACK);
        assert_eq!(ipv6_class(&[0u8; 16]), NET_LOOPBACK);

        let mut link_local = [0u8; 16];
        link_local[0] = 0xfe;
        link_local[1] = 0x80;
        assert_eq!(ipv6_class(&link_local), NET_LOCAL);

        let mut ula = [0u8; 16];
        ula[0] = 0xfd;
        assert_eq!(ipv6_class(&ula), NET_LOCAL);

        let mut mcast = [0u8; 16];
        mcast[0] = 0xff;
        assert_eq!(ipv6_class(&mcast), NET_MULTICAST);

        let mut public = [0u8; 16];
        public[0] = 0x26;
        public[1] = 0x06;
        assert_eq!(ipv6_class(&public), NET_PUBLIC);
    }

    #[test]
    fn path_string_filter_keeps_non_system_sys_devices_and_own_proc_mounts() {
        assert!(!is_interesting(&head(""), 100, 101));
        assert!(is_interesting(&head("relative/file"), 100, 101));

        // Own proc noise is dropped, except net and mounts/mountinfo.
        assert!(!is_interesting(&head("/proc/self/stat"), 100, 101));
        assert!(!is_interesting(&head("/proc/100/maps"), 100, 101));
        assert!(!is_interesting(&head("/proc/101/comm"), 100, 101));
        assert!(is_interesting(&head("/proc/self/net/tcp"), 100, 101));
        assert!(is_interesting(&head("/proc/100/mounts"), 100, 101));
        assert!(is_interesting(&head("/proc/100/mountinfo"), 100, 101));
        assert!(is_interesting(&head("/proc/200/cmdline"), 100, 101));

        // Only the exact /sys/devices/system component is excluded.
        assert!(!is_interesting(&head("/sys/devices/system"), 100, 101));
        assert!(!is_interesting(&head("/sys/devices/system/cpu"), 100, 101));
        assert!(is_interesting(
            &head("/sys/devices/system_ext/serial_number"),
            100,
            101
        ));
        assert!(is_interesting(&head("/sys/devices/synaptics/fw"), 100, 101));
        assert!(is_interesting(&head("/sys/devices/syscon/id"), 100, 101));
        assert!(is_interesting(&head("/proc/filesystems"), 100, 101));
        assert!(is_interesting(&head("/proc/partitions"), 100, 101));
    }
}
