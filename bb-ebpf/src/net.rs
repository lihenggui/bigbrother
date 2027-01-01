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
    helpers::{bpf_get_current_pid_tgid, bpf_get_current_uid_gid, bpf_ktime_get_ns},
    macros::{kprobe, map, raw_tracepoint, socket_filter},
    maps::{HashMap, LruHashMap},
    programs::{ProbeContext, RawTracePointContext, SkBuffContext},
};
use bb_common::filter::{
    NET_PUBLIC, ipv4_class, ipv4_mapped, ipv6_class, is_unrecorded_destination, netlink_matters,
};
use bb_common::{
    AF_INET, AF_INET6, ConnectEvent, EV_CONNECT, EV_LISTENER, EV_NETLINK, EV_TRAFFIC, EventHeader,
    LocalAllowKey, LocalServiceKey, NOBODY, NetRuleKey, NetlinkEvent, OFF_SK_DADDR, OFF_SK_DPORT,
    OFF_SK_FAMILY, OFF_SK_UID, OFF_SK_V6_DADDR, OFF_SKB_DATA, OFF_SKB_LEN, OFF_SOCK_PROTOCOL,
    OFF_TCP_ACKED, OFF_TCP_RECEIVED, ProxyKey, TrafficEvent,
};

use crate::{
    common::{
        BPF_RB_FORCE_WAKEUP, EVENTS, OFFSETS, REPORT_INTERVAL_NS, arch, count_drop, header,
        read_at, read_user, should_trace, wakeup_flags,
    },
    paths::expect_result,
};

#[repr(C)]
#[derive(Clone, Copy)]
struct Destination {
    tgid: u32,
    port: u32,
    addr: [u8; 16],
}

bb_common::assert_no_padding!(Destination { tgid, port, addr });

/// Destinations reported recently, with the time of the report. An app
/// streaming to a device on the local network sends thousands of datagrams a
/// second to the same address; one report a second says as much.
#[map]
static RECENT_DESTINATIONS: LruHashMap<Destination, u64> = LruHashMap::with_max_entries(1024, 0);

// ---- connect / sendto -------------------------------------------------------

/// `sizeof(struct sockaddr_in)` and `sizeof(struct sockaddr_in6)`.
const SOCKADDR_IN_LEN: u64 = 16;
const SOCKADDR_IN6_LEN: u64 = 28;
/// Offset of `sin6_addr` in `struct sockaddr_in6`.
const SIN6_ADDR_OFFSET: u64 = 8;

/// Common body of the network probes. `addr_arg` and `len_arg` are the
/// indexes of the `struct sockaddr *` argument and its length.
///
/// Reported at entry and without the outcome: most connections are made
/// non-blocking, for which the return value says nothing, and this way the
/// (far more numerous) calls to internet addresses cost one probe each
/// rather than two. If the address is not in memory the call is missed.
#[inline(always)]
fn connect_enter(ctx: &ProbeContext, addr_arg: usize, len_arg: usize) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let regs: *const u8 = ctx.arg(0).ok_or(-1)?;
    let sockaddr = unsafe { read_at::<u64>(regs, arch::ARG_OFFSETS[addr_arg])? };
    let len = unsafe { read_at::<u64>(regs, arch::ARG_OFFSETS[len_arg])? } & 0xffff_ffff;
    report_destination(uid, sockaddr, len)
}

/// Body of the sendmsg probes: the destination is in the `struct msghdr`
/// the second argument points to (for sendmmsg, in the first message's).
#[inline(always)]
fn sendmsg_enter(ctx: &ProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let regs: *const u8 = ctx.arg(0).ok_or(-1)?;
    let msg = unsafe { read_at::<u64>(regs, arch::ARG_OFFSETS[1])? };
    // struct msghdr begins with `void *msg_name; int msg_namelen;`, which
    // a 32-bit process lays out with a 32-bit pointer.
    let (sockaddr, len) = if unsafe { arch::is_compat(regs) } {
        let head: [u32; 2] = unsafe { read_user(msg)? };
        (head[0] as u64, head[1] as u64)
    } else {
        let head: [u64; 2] = unsafe { read_user(msg)? };
        (head[0], head[1] & 0xffff_ffff)
    };
    report_destination(uid, sockaddr, len)
}

/// Report a call's destination address, if it is one worth reporting.
#[inline(always)]
fn report_destination(uid: u32, sockaddr: u64, len: u64) -> Result<(), i32> {
    // A send on a connected socket has no address.
    if sockaddr == 0 {
        return Ok(());
    }
    if len < SOCKADDR_IN_LEN {
        return Ok(());
    }
    // Family, port and, for IPv4, the address.
    let head: [u8; 8] = unsafe { read_user(sockaddr)? };
    let family = u16::from_ne_bytes([head[0], head[1]]) as u32;
    let port = u16::from_be_bytes([head[2], head[3]]) as u32;
    if port == 0 {
        return Ok(());
    }
    let mut addr = [0u8; 16];
    let (class, key_addr) = if family == AF_INET {
        let v4 = [head[4], head[5], head[6], head[7]];
        addr[0] = v4[0];
        addr[1] = v4[1];
        addr[2] = v4[2];
        addr[3] = v4[3];
        (ipv4_class(v4), ipv4_mapped(v4))
    } else if family == AF_INET6 && len >= SOCKADDR_IN6_LEN {
        addr = unsafe { read_user(sockaddr + SIN6_ADDR_OFFSET)? };
        (ipv6_class(&addr), addr)
    } else {
        return Ok(());
    };
    if is_unrecorded_destination(class, port) {
        return Ok(());
    }
    // Destinations on the internet are those of the apps the user has the
    // connections recorded of, and of no other.
    if class == NET_PUBLIC && unsafe { NETWORK_RECORDED.get(&uid) }.is_none() {
        return Ok(());
    }

    let pid_tgid = bpf_get_current_pid_tgid();
    let destination = Destination {
        tgid: (pid_tgid >> 32) as u32,
        port,
        addr: key_addr,
    };
    let now = unsafe { bpf_ktime_get_ns() };
    if let Some(last) = unsafe { RECENT_DESTINATIONS.get(&destination) }
        && now.wrapping_sub(*last) < REPORT_INTERVAL_NS
    {
        return Ok(());
    }

    let Some(mut entry) = EVENTS.reserve::<ConnectEvent>(0) else {
        count_drop();
        return Err(-1);
    };
    let _ = RECENT_DESTINATIONS.insert(&destination, &now, 0);
    entry.write(ConnectEvent {
        hdr: header(EV_CONNECT, uid, pid_tgid),
        family,
        port,
        addr,
    });
    entry.submit(wakeup_flags());
    Ok(())
}

/// connect(fd, addr, addrlen)
#[kprobe]
pub fn enter_connect(ctx: ProbeContext) -> u32 {
    let _ = connect_enter(&ctx, 1, 2);
    0
}

/// sendto(fd, buf, len, flags, addr, addrlen)
#[kprobe]
pub fn enter_sendto(ctx: ProbeContext) -> u32 {
    let _ = connect_enter(&ctx, 4, 5);
    0
}

/// sendmsg(fd, msg, flags) and sendmmsg(fd, msgvec, vlen, flags)
#[kprobe]
pub fn enter_sendmsg(ctx: ProbeContext) -> u32 {
    let _ = sendmsg_enter(&ctx);
    0
}

// ---- netlink ----------------------------------------------------------------

/// Offset of `nlmsg_type` in `struct nlmsghdr` (UAPI): it follows the
/// 32-bit length.
const NLMSG_TYPE_OFFSET: u32 = 4;

/// selinux_netlink_send(struct sock *sk, struct sk_buff *skb), or
/// security_netlink_send with the same arguments.
///
/// The hook's return value is the verdict: Android's SELinux policy refuses
/// most of these requests to apps, and the attempt is recorded either way.
#[kprobe]
pub fn enter_netlink(ctx: ProbeContext) -> u32 {
    let _ = try_enter_netlink(&ctx);
    0
}

fn try_enter_netlink(ctx: &ProbeContext) -> Result<(), i32> {
    let uid = bpf_get_current_uid_gid() as u32;
    if !should_trace(uid) {
        return Ok(());
    }
    let off = OFFSETS.load();
    let sk: *const u8 = ctx.arg(0).ok_or(-1)?;
    let skb: *const u8 = ctx.arg(1).ok_or(-1)?;
    let protocol = unsafe { read_at::<u16>(sk, off[OFF_SOCK_PROTOCOL])? } as u32;
    let skb_len = unsafe { read_at::<u32>(skb, off[OFF_SKB_LEN])? };
    if skb_len < NLMSG_TYPE_OFFSET + 2 {
        return Ok(());
    }
    // The message starts at the buffer's data pointer.
    let data: *const u8 = unsafe { read_at(skb, off[OFF_SKB_DATA])? };
    let msg_type = unsafe { read_at::<u16>(data, NLMSG_TYPE_OFFSET)? } as u32;
    if !netlink_matters(protocol, msg_type) {
        return Ok(());
    }
    let pid_tgid = bpf_get_current_pid_tgid();
    let Some(mut entry) = EVENTS.reserve::<NetlinkEvent>(0) else {
        count_drop();
        return Err(-1);
    };
    let hdr = header(EV_NETLINK, uid, pid_tgid);
    entry.write(NetlinkEvent {
        hdr,
        protocol,
        msg_type,
    });
    entry.submit(wakeup_flags());
    expect_result(pid_tgid, hdr.boot_ns())
}

// ---- sandbox network --------------------------------------------------------

/// The uids the sandbox keeps from the network.
#[map]
static NETWORK_REFUSED: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// The uids of the sandboxed apps the user has the connections recorded of
/// (see `report_destination`).
#[map]
static NETWORK_RECORDED: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// The uids that have destinations they are kept from, so that the packets
/// of every other app are not looked into.
#[map]
static NETWORK_RULED: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// The destinations apps are kept from: an address with a port, or with
/// port 0 for every port.
#[map]
static NETWORK_RULES: HashMap<NetRuleKey, u32> = HashMap::with_max_entries(8192, 0);

/// `bpf_skb_load_bytes_relative`: offsets from the network header.
const BPF_HDR_START_NET: u32 = 1;
const IPPROTO_TCP: u8 = 6;
const IPPROTO_UDP: u8 = 17;
const IPV6_MAX_EXTENSIONS: u32 = 4;

/// Whether a packet is sent from a socket of an app kept from the network,
/// or to a destination the app is kept from: the match of a rule of the
/// packet filter (`-m bpf`), which refuses the packets it matches. Nonzero
/// is a match.
///
/// The rule exists only while an app is kept from the network or from a
/// destination. While it does, this runs for every packet that leaves the
/// device: a uid check, and for an app's packet two map lookups, however
/// many apps are listed. Only the packets of an app with destinations it
/// is kept from are looked into, for two more lookups.
#[socket_filter]
pub fn network_refused(ctx: SkBuffContext) -> i64 {
    // The uid of the socket's owner, whichever process is sending; the
    // overflow uid for a packet that comes from no socket.
    let uid = ctx.skb.get_socket_uid();
    if !should_trace(uid) {
        return 0;
    }
    if unsafe { NETWORK_REFUSED.get(&uid) }.is_some() {
        return 1;
    }
    if unsafe { NETWORK_RULED.get(&uid) }.is_none() {
        return 0;
    }
    i64::from(destination_refused(&ctx, uid).unwrap_or(false))
}

/// The uids of the sandboxed apps that must not find USB debugging on.
#[map]
static ADB_HIDDEN: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// The TCP ports adbd listens on.
#[map]
static ADB_PORTS: HashMap<u32, u32> = HashMap::with_max_entries(64, 0);

/// Whether an app that must not find USB debugging on sends a packet to a port
/// of adbd: the match of a rule for the packets that stay on this device.
///
/// The rule exists only with the one of [`network_refused`], or while adbd
/// listens on a port and is hidden from an app. A uid is looked up for each
/// such packet, and only the packets of those apps are looked into.
#[socket_filter]
pub fn adb_refused(ctx: SkBuffContext) -> i64 {
    let uid = ctx.skb.get_socket_uid();
    if unsafe { ADB_HIDDEN.get(&uid) }.is_none() {
        return 0;
    }
    let to_adbd = |port: u16| unsafe { ADB_PORTS.get(&u32::from(port)) }.is_some();
    i64::from(tcp_port(&ctx).is_some_and(to_adbd))
}

/// The uids of sandboxed apps whose `installed_apps` isolation hides local
/// TCP services of hidden user apps.
#[map]
static LOCAL_UIDS: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// Listening local TCP sockets owned by third-party user apps:
/// `(port, addr) -> owner_uid`.
#[map]
static LOCAL_SERVICES: HashMap<LocalServiceKey, u32> = HashMap::with_max_entries(2048, 0);

/// `(caller_uid, owner_uid)` pairs allowed through `installed_apps=allow:...`.
#[map]
static LOCAL_ALLOW: HashMap<LocalAllowKey, u32> = HashMap::with_max_entries(4096, 0);

/// Explicit numeric loopback proxies always reachable from isolated apps.
#[map]
static LOCAL_PROXY: HashMap<ProxyKey, u32> = HashMap::with_max_entries(64, 0);

/// Last refusal timestamp (`bpf_ktime_get_ns`) per caller uid for
/// `installed_apps` local service hits.
#[map]
static LOCAL_HITS: HashMap<u32, u64> = HashMap::with_max_entries(1024, 0);

/// Present at key `0` while at least one app isolates local user-app services,
/// so `listener_changed` wakes the daemon for app listeners only when needed.
#[map]
static LOCAL_WATCH: HashMap<u32, u32> = HashMap::with_max_entries(1, 0);

/// Last `bpf_ktime_get_ns` when an app-listener wake event was sent.
#[map]
static LISTENER_WAKE: HashMap<u32, u64> = HashMap::with_max_entries(1, 0);

/// Minimum interval between user-app `EV_LISTENER` wakeups (200 ms).
const APP_LISTENER_COOLDOWN_NS: u64 = 200_000_000;

/// Whether a sandboxed app with `installed_apps` on is opening a new TCP
/// connection over loopback to a hidden third-party app's listening service.
///
/// Only `SYN && !ACK` packets are inspected so server replies and established
/// flows pass untouched without `xt_conntrack`.
#[socket_filter]
pub fn local_refused(ctx: SkBuffContext) -> i64 {
    let uid = ctx.skb.get_socket_uid();
    if unsafe { LOCAL_UIDS.get(&uid) }.is_none() {
        return 0;
    }
    let Some((dst_addr, dst_port, is_v4)) = tcp_syn_dest(&ctx) else {
        return 0;
    };
    let port = u32::from(dst_port);
    let proxy = ProxyKey {
        port,
        addr: dst_addr,
    };
    if unsafe { LOCAL_PROXY.get(&proxy) }.is_some() {
        return 0;
    }
    let owner = lookup_local_service(port, dst_addr, is_v4);
    if owner == 0 || owner == uid {
        return 0;
    }
    let allow = LocalAllowKey {
        caller_uid: uid,
        owner_uid: owner,
    };
    if unsafe { LOCAL_ALLOW.get(&allow) }.is_some() {
        return 0;
    }
    let now = unsafe { bpf_ktime_get_ns() };
    let _ = LOCAL_HITS.insert(&uid, &now, 0);
    1
}

#[inline(always)]
fn lookup_local_service(port: u32, dst_addr: [u8; 16], is_v4: bool) -> u32 {
    let exact = LocalServiceKey {
        port,
        addr: dst_addr,
    };
    if let Some(&owner) = unsafe { LOCAL_SERVICES.get(&exact) } {
        return owner;
    }
    if is_v4 {
        let any_v4 = LocalServiceKey {
            port,
            addr: ipv4_mapped([0, 0, 0, 0]),
        };
        if let Some(&owner) = unsafe { LOCAL_SERVICES.get(&any_v4) } {
            return owner;
        }
    }
    let any_v6 = LocalServiceKey {
        port,
        addr: [0; 16],
    };
    unsafe { LOCAL_SERVICES.get(&any_v6) }.copied().unwrap_or(0)
}

/// The uids of sandboxed apps whose `nearby_devices` item blocks direct LAN
/// traffic on verified physical Wi-Fi and Ethernet interfaces.
#[map]
static LAN_UIDS: HashMap<u32, u32> = HashMap::with_max_entries(1024, 0);

/// Explicit numeric non-loopback proxies always reachable despite LAN blocking.
#[map]
static LAN_PROXY: HashMap<ProxyKey, u32> = HashMap::with_max_entries(64, 0);

/// Last refusal timestamp (`bpf_ktime_get_ns`) per caller uid for
/// `nearby_devices` local-network hits.
#[map]
static LAN_HITS: HashMap<u32, u64> = HashMap::with_max_entries(1024, 0);

/// Whether a packet matched by `:bb_lan` (already restricted to verified
/// physical Wi-Fi/Ethernet interfaces and LAN destinations) belongs to a
/// sandboxed app with `nearby_devices` on, excluding explicit LAN proxies.
#[socket_filter]
pub fn lan_refused(ctx: SkBuffContext) -> i64 {
    let uid = ctx.skb.get_socket_uid();
    if unsafe { LAN_UIDS.get(&uid) }.is_none() {
        return 0;
    }
    if let Some((addr, port)) = transport_dest(&ctx) {
        let proxy = ProxyKey {
            port: u32::from(port),
            addr,
        };
        if unsafe { LAN_PROXY.get(&proxy) }.is_some() {
            return 0;
        }
    }
    let now = unsafe { bpf_ktime_get_ns() };
    let _ = LAN_HITS.insert(&uid, &now, 0);
    1
}

const UID_ROOT: u32 = 0;
const UID_SHELL: u32 = 2000;
/// The state of a socket that listens (`TCP_LISTEN`).
const TCP_LISTEN: u64 = 10;

/// A socket has changed state. Reports that one of root or of the shell, as
/// adbd's are, began or ceased to listen, or a user app's socket did while
/// local-service isolation is active.
///
/// Runs for every state change of every socket. It makes two comparisons, and
/// reads the owner of a socket that listens.
#[raw_tracepoint(tracepoint = "inet_sock_set_state")]
pub fn listener_changed(ctx: RawTracePointContext) -> i32 {
    let _ = try_listener_changed(&ctx);
    0
}

fn try_listener_changed(ctx: &RawTracePointContext) -> Result<(), i32> {
    // (sk, oldstate, newstate)
    let old_state: u64 = ctx.arg(1);
    let new_state: u64 = ctx.arg(2);
    if old_state != TCP_LISTEN && new_state != TCP_LISTEN {
        return Ok(());
    }
    let sk: *const u8 = ctx.arg(0);
    let uid = unsafe { read_at::<u32>(sk, OFFSETS.load()[OFF_SK_UID])? };
    if uid != UID_ROOT && uid != UID_SHELL {
        if !should_trace(uid) {
            return Ok(());
        }
        let zero = 0u32;
        if unsafe { LOCAL_WATCH.get(&zero) }.is_none() {
            return Ok(());
        }
        let now = unsafe { bpf_ktime_get_ns() };
        if let Some(&last) = unsafe { LISTENER_WAKE.get(&zero) }
            && now.wrapping_sub(last) < APP_LISTENER_COOLDOWN_NS
        {
            return Ok(());
        }
        let _ = LISTENER_WAKE.insert(&zero, &now, 0);
    }
    let Some(mut entry) = EVENTS.reserve::<EventHeader>(0) else {
        count_drop();
        return Err(-1);
    };
    entry.write(header(EV_LISTENER, uid, 0));
    // Not left for the next batch: until the daemon has the port, an app can
    // connect to it.
    entry.submit(BPF_RB_FORCE_WAKEUP);
    Ok(())
}

/// The state a TCP socket ends in (`TCP_CLOSE`).
const TCP_CLOSE: u64 = 7;

/// A socket has changed state. For a TCP connection that has ended, of an
/// app whose connections are recorded, reports what the kernel counted
/// over it: nothing is counted here, packet by packet.
///
/// Runs for every state change of every socket: a comparison, and for a
/// socket that ends, its owner looked up among the apps recorded.
#[raw_tracepoint(tracepoint = "inet_sock_set_state")]
pub fn inet_sock_set_state(ctx: RawTracePointContext) -> i32 {
    let _ = try_sock_state(&ctx);
    0
}

fn try_sock_state(ctx: &RawTracePointContext) -> Result<(), i32> {
    // (sk, oldstate, newstate)
    let old_state: u64 = ctx.arg(1);
    let new_state: u64 = ctx.arg(2);
    if new_state != TCP_CLOSE || old_state == TCP_CLOSE {
        return Ok(());
    }
    let sk: *const u8 = ctx.arg(0);
    let off = OFFSETS.load();
    let uid = unsafe { read_at::<u32>(sk, off[OFF_SK_UID])? };
    if unsafe { NETWORK_RECORDED.get(&uid) }.is_none() {
        return Ok(());
    }
    // The tracepoint is that of other protocols too; the counts are TCP's.
    if unsafe { read_at::<u16>(sk, off[OFF_SOCK_PROTOCOL])? } != u16::from(IPPROTO_TCP) {
        return Ok(());
    }
    let family = u32::from(unsafe { read_at::<u16>(sk, off[OFF_SK_FAMILY])? });
    let mut addr = [0u8; 16];
    let class = if family == AF_INET {
        let v4: [u8; 4] = unsafe { read_at(sk, off[OFF_SK_DADDR])? };
        addr[0] = v4[0];
        addr[1] = v4[1];
        addr[2] = v4[2];
        addr[3] = v4[3];
        ipv4_class(v4)
    } else if family == AF_INET6 {
        addr = unsafe { read_at(sk, off[OFF_SK_V6_DADDR])? };
        ipv6_class(&addr)
    } else {
        return Ok(());
    };
    // Only what went to the internet is kept, as of the connections: an
    // app talking to itself or to the local network fills no buffer. The
    // self-test has only this device to talk to.
    if class != NET_PUBLIC && uid != NOBODY {
        return Ok(());
    }
    let port = u16::from_be(unsafe { read_at::<u16>(sk, off[OFF_SK_DPORT])? });
    let sent = unsafe { read_at::<u64>(sk, off[OFF_TCP_ACKED])? };
    let received = unsafe { read_at::<u64>(sk, off[OFF_TCP_RECEIVED])? };
    // A socket that never connected, or carried nothing.
    if port == 0 || (sent == 0 && received == 0) {
        return Ok(());
    }
    let Some(mut entry) = EVENTS.reserve::<TrafficEvent>(0) else {
        count_drop();
        return Err(-1);
    };
    entry.write(TrafficEvent {
        hdr: header(EV_TRAFFIC, uid, 0),
        family,
        port: u32::from(port),
        addr,
        sent_low: sent as u32,
        sent_high: (sent >> 32) as u32,
        recv_low: received as u32,
        recv_high: (received >> 32) as u32,
    });
    entry.submit(wakeup_flags());
    Ok(())
}

/// Read `N` bytes of the packet at `offset` from its network header.
#[inline(always)]
fn packet_bytes<const N: usize>(ctx: &SkBuffContext, offset: u32) -> Option<[u8; N]> {
    let mut bytes = [0u8; N];
    let rc = unsafe {
        aya_ebpf::helpers::generated::bpf_skb_load_bytes_relative(
            aya_ebpf::EbpfContext::as_ptr(ctx) as *const _,
            offset,
            bytes.as_mut_ptr() as *mut _,
            N as u32,
            BPF_HDR_START_NET,
        )
    };
    (rc == 0).then_some(bytes)
}

/// Destination address and TCP/UDP port of a packet, or `None` for other
/// protocols or non-first fragments.
#[inline(always)]
fn transport_dest(ctx: &SkBuffContext) -> Option<([u8; 16], u16)> {
    let first: [u8; 1] = packet_bytes(ctx, 0)?;
    let (addr, transport, protocol) = match first[0] >> 4 {
        4 => {
            let hdr: [u8; 20] = packet_bytes(ctx, 0)?;
            let ihl = u32::from(hdr[0] & 0xf);
            if ihl < 5 || u16::from_be_bytes([hdr[6], hdr[7]]) & 0x1fff != 0 {
                return None;
            }
            (
                ipv4_mapped([hdr[16], hdr[17], hdr[18], hdr[19]]),
                ihl * 4,
                hdr[9],
            )
        }
        6 => {
            let addr: [u8; 16] = packet_bytes(ctx, 24)?;
            let next: [u8; 1] = packet_bytes(ctx, 6)?;
            let (transport, protocol) = ipv6_transport(ctx, next[0])?;
            (addr, transport, protocol)
        }
        _ => return None,
    };
    if protocol != IPPROTO_TCP && protocol != IPPROTO_UDP {
        return None;
    }
    let port = u16::from_be_bytes(packet_bytes(ctx, transport + 2)?);
    (port != 0).then_some((addr, port))
}

/// Destination address, port, and IPv4 flag of an outgoing TCP `SYN && !ACK`
/// packet, or `None` for any other packet.
#[inline(always)]
fn tcp_syn_dest(ctx: &SkBuffContext) -> Option<([u8; 16], u16, bool)> {
    let first: [u8; 1] = packet_bytes(ctx, 0)?;
    let (addr, transport, protocol, is_v4) = match first[0] >> 4 {
        4 => {
            let hdr: [u8; 20] = packet_bytes(ctx, 0)?;
            let ihl = u32::from(hdr[0] & 0xf);
            if ihl < 5 || u16::from_be_bytes([hdr[6], hdr[7]]) & 0x1fff != 0 {
                return None;
            }
            (
                ipv4_mapped([hdr[16], hdr[17], hdr[18], hdr[19]]),
                ihl * 4,
                hdr[9],
                true,
            )
        }
        6 => {
            let addr: [u8; 16] = packet_bytes(ctx, 24)?;
            let next: [u8; 1] = packet_bytes(ctx, 6)?;
            let (transport, protocol) = ipv6_transport(ctx, next[0])?;
            (addr, transport, protocol, false)
        }
        _ => return None,
    };
    if protocol != IPPROTO_TCP {
        return None;
    }
    // TCP header bytes 0..14 contain src port, dst port, seq, ack, data offset, flags.
    let tcp: [u8; 14] = packet_bytes(ctx, transport)?;
    // SYN (0x02) set and ACK (0x10) clear.
    if tcp[13] & 0x12 != 0x02 {
        return None;
    }
    let port = u16::from_be_bytes([tcp[2], tcp[3]]);
    (port != 0).then_some((addr, port, is_v4))
}

/// The port a TCP packet goes to, or `None` for any other packet.
#[inline(always)]
fn tcp_port(ctx: &SkBuffContext) -> Option<u16> {
    let first: [u8; 1] = packet_bytes(ctx, 0)?;
    let (transport, protocol) = match first[0] >> 4 {
        4 => {
            let header: [u8; 10] = packet_bytes(ctx, 0)?;
            // Only the first fragment has a transport header.
            if u16::from_be_bytes([header[6], header[7]]) & 0x1fff != 0 {
                return None;
            }
            (u32::from(header[0] & 0xf) * 4, header[9])
        }
        6 => {
            let next: [u8; 1] = packet_bytes(ctx, 6)?;
            ipv6_transport(ctx, next[0])?
        }
        _ => return None,
    };
    if protocol != IPPROTO_TCP {
        return None;
    }
    Some(u16::from_be_bytes(packet_bytes(ctx, transport + 2)?))
}

/// Whether the packet goes to a destination `uid` is kept from. A packet
/// that cannot be read is let through: the rules are about destinations,
/// and one without is not a connection to any.
#[inline(always)]
fn destination_refused(ctx: &SkBuffContext, uid: u32) -> Option<bool> {
    let first: [u8; 1] = packet_bytes(ctx, 0)?;
    let mut key = NetRuleKey {
        uid,
        port: 0,
        addr: [0; 16],
    };
    // Where the transport header starts, its protocol, and whether it is a
    // non-first IPv4 fragment (which carries no transport header).
    let ipv6 = first[0] >> 4 == 6;
    let mut ipv4_non_first_fragment = false;
    let (mut transport, mut protocol) = if first[0] >> 4 == 4 {
        let hdr: [u8; 20] = packet_bytes(ctx, 0)?;
        let ihl = u32::from(hdr[0] & 0xf);
        if ihl < 5 {
            return Some(false);
        }
        key.addr = ipv4_mapped([hdr[16], hdr[17], hdr[18], hdr[19]]);
        ipv4_non_first_fragment = u16::from_be_bytes([hdr[6], hdr[7]]) & 0x1fff != 0;
        (ihl * 4, hdr[9])
    } else if ipv6 {
        key.addr = packet_bytes(ctx, 24)?;
        let next: [u8; 1] = packet_bytes(ctx, 6)?;
        (40, next[0])
    } else {
        return Some(false);
    };
    // Every port of the address first: the port need not be read then.
    if unsafe { NETWORK_RULES.get(&key) }.is_some() {
        return Some(true);
    }
    if ipv4_non_first_fragment {
        return Some(false);
    }
    if ipv6 {
        (transport, protocol) = ipv6_transport(ctx, protocol)?;
    }
    if protocol != IPPROTO_TCP && protocol != IPPROTO_UDP {
        return Some(false);
    }
    let port: [u8; 2] = packet_bytes(ctx, transport + 2)?;
    key.port = u32::from(u16::from_be_bytes(port));
    Some(unsafe { NETWORK_RULES.get(&key) }.is_some())
}

#[inline(always)]
fn ipv6_transport(ctx: &SkBuffContext, mut protocol: u8) -> Option<(u32, u8)> {
    let mut offset = 40;
    for _ in 0..IPV6_MAX_EXTENSIONS {
        match protocol {
            0 | 43 | 60 => {
                let header: [u8; 2] = packet_bytes(ctx, offset)?;
                protocol = header[0];
                offset += (u32::from(header[1]) + 1) * 8;
            }
            44 => {
                let header: [u8; 4] = packet_bytes(ctx, offset)?;
                // Only the first fragment has a transport header.
                if header[2] != 0 || header[3] & 0xf8 != 0 {
                    return None;
                }
                protocol = header[0];
                offset += 8;
            }
            _ => break,
        }
    }
    Some((offset, protocol))
}
