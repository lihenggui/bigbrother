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

//! Whether the bytes of a TCP connection are reported with where it went.

use std::{
    net::{Ipv4Addr, SocketAddr, TcpListener},
    os::fd::AsRawFd as _,
    thread,
    time::{Duration, Instant},
};

use anyhow::Context as _;
use aya::maps::{HashMap, MapData, RingBuf};
use bb_common::{AF_INET, AF_INET6, EV_TRAFFIC, EventHeader, NOBODY, TrafficEvent, read_event};

use crate::{
    probes::{Probes, attach_traffic},
    proc::wait_for_child,
};

/// How long the connection and its report may each take.
const TIMEOUT: Duration = Duration::from_secs(1);
const POLL: Duration = Duration::from_millis(2);

/// Not the address the connections come from, so that one is not taken for
/// the other.
const ADDRESS: Ipv4Addr = Ipv4Addr::new(127, 0, 0, 2);

/// Bytes the child sends and receives.
const SENT: usize = 3000;
const RECEIVED: usize = 500;

/// Attach the program and have a child connect to this process over an IPv4
/// and an IPv6 socket.
pub fn reports_connections(probes: &mut Probes, ring: &mut RingBuf<MapData>) -> anyhow::Result<()> {
    attach_traffic(&mut probes.ebpf, &probes.offsets)?;
    let recorded = probes
        .ebpf
        .map_mut("NETWORK_RECORDED")
        .context("no NETWORK_RECORDED map")?;
    HashMap::<_, u32, u32>::try_from(recorded)?.insert(&NOBODY, &1, 0)?;
    let listener = TcpListener::bind((ADDRESS, 0))?;
    let port = listener.local_addr()?.port();
    // An IPv6 socket reaches an IPv4 address by its mapped form, also on a
    // device with IPv6 turned off.
    for address in [ADDRESS.into(), ADDRESS.to_ipv6_mapped().into()] {
        let peer = Peer::new(SocketAddr::new(address, port));
        reports_connection(ring, &listener, &peer)
            .with_context(|| format!("connecting to {address}"))?;
    }
    Ok(())
}

fn reports_connection(
    ring: &mut RingBuf<MapData>,
    listener: &TcpListener,
    peer: &Peer,
) -> anyhow::Result<()> {
    while ring.next().is_some() {}
    // SAFETY: the child only makes system calls and exits.
    let child = unsafe { libc::fork() };
    anyhow::ensure!(child >= 0, "fork: {}", std::io::Error::last_os_error());
    if child == 0 {
        // SAFETY: in the child, which never returns from this.
        unsafe { peer.exchange(listener.as_raw_fd()) }
    }
    let status = wait_for_child(child, TIMEOUT).context("the connection did not end")?;
    anyhow::ensure!(status == 0, "the connection could not be made");
    // The last packets can still be on their way.
    let started = Instant::now();
    loop {
        while let Some(item) = ring.next() {
            if peer.is_reported(&item) {
                return Ok(());
            }
        }
        anyhow::ensure!(
            started.elapsed() < TIMEOUT,
            "what went over it was not reported as it was"
        );
        thread::sleep(POLL);
    }
}

/// The listener the child connects to.
struct Peer {
    family: u32,
    port: u16,
    /// As a `TrafficEvent` has it.
    address: [u8; 16],
    sockaddr: libc::sockaddr_storage,
    len: usize,
}

impl Peer {
    fn new(at: SocketAddr) -> Self {
        // SAFETY: plain data; all zeros is a valid value.
        let mut sockaddr: libc::sockaddr_storage = unsafe { std::mem::zeroed() };
        let to = &raw mut sockaddr;
        let mut address = [0; 16];
        let (family, len) = match at {
            SocketAddr::V4(at) => {
                address[..4].copy_from_slice(&at.ip().octets());
                // SAFETY: a sockaddr_storage has room for every kind.
                let to = unsafe { &mut *to.cast::<libc::sockaddr_in>() };
                to.sin_family = libc::AF_INET as libc::sa_family_t;
                to.sin_port = at.port().to_be();
                to.sin_addr.s_addr = u32::from(*at.ip()).to_be();
                (AF_INET, size_of::<libc::sockaddr_in>())
            }
            SocketAddr::V6(at) => {
                address = at.ip().octets();
                // SAFETY: as above.
                let to = unsafe { &mut *to.cast::<libc::sockaddr_in6>() };
                to.sin6_family = libc::AF_INET6 as libc::sa_family_t;
                to.sin6_port = at.port().to_be();
                to.sin6_addr.s6_addr = address;
                (AF_INET6, size_of::<libc::sockaddr_in6>())
            }
        };
        Self {
            family,
            port: at.port(),
            address,
            sockaddr,
            len,
        }
    }

    /// Whether this is the report of the child's end of the connection.
    fn is_reported(&self, bytes: &[u8]) -> bool {
        let is_traffic = read_event::<EventHeader>(bytes)
            .is_some_and(|hdr| hdr.kind == EV_TRAFFIC && hdr.uid == NOBODY);
        let Some(event) = read_event::<TrafficEvent>(bytes).filter(|_| is_traffic) else {
            return false;
        };
        let count = |low: u32, high: u32| u64::from(high) << 32 | u64::from(low);
        // The kernel also counts the packets that open and close a connection.
        // The one that opened it has always been acknowledged; the field next
        // to it, of the bytes sent, leaves it out.
        let above = |count: u64, bytes: usize| count.wrapping_sub(bytes as u64);
        event.family == self.family
            && event.port == u32::from(self.port)
            && event.addr == self.address
            && (1..=2).contains(&above(count(event.sent_low, event.sent_high), SENT))
            && (0..=2).contains(&above(count(event.recv_low, event.recv_high), RECEIVED))
    }

    /// The child: connect to `listener`, which it also has, and send the bytes
    /// both ways. Exits with 0 if it could.
    ///
    /// # Safety
    ///
    /// Only in the child of `fork`. Makes system calls only.
    unsafe fn exchange(&self, listener: i32) -> ! {
        unsafe {
            // Android's firewall lets the system connect while it saves power,
            // but no uid that it does not know.
            let uid = NOBODY as libc::uid_t;
            if libc::syscall(libc::SYS_setresuid, uid, uid, uid) != 0 {
                libc::_exit(1);
            }
            let kind = libc::SOCK_STREAM | libc::SOCK_CLOEXEC;
            let client = libc::syscall(libc::SYS_socket, self.family, kind, 0) as i32;
            let to = &raw const self.sockaddr;
            if libc::syscall(libc::SYS_connect, client, to, self.len) != 0 {
                libc::_exit(1);
            }
            let none = std::ptr::null_mut::<libc::c_void>();
            let server = libc::syscall(libc::SYS_accept4, listener, none, none, 0) as i32;
            let exchanged =
                transfer::<SENT>(client, server) && transfer::<RECEIVED>(server, client);
            libc::syscall(libc::SYS_close, client);
            libc::syscall(libc::SYS_close, server);
            libc::_exit(i32::from(!exchanged))
        }
    }
}

/// Send `N` bytes from one socket and wait until the other has them.
unsafe fn transfer<const N: usize>(from: i32, to: i32) -> bool {
    let mut bytes = [0u8; N];
    let at = bytes.as_mut_ptr();
    let none = std::ptr::null_mut::<libc::c_void>();
    unsafe {
        libc::syscall(libc::SYS_sendto, from, at, N, 0, none, 0) == N as libc::c_long
            && libc::syscall(libc::SYS_recvfrom, to, at, N, libc::MSG_WAITALL, none, none)
                == N as libc::c_long
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::selftest::event_bytes;

    fn report(peer: &Peer) -> TrafficEvent {
        TrafficEvent {
            hdr: EventHeader {
                kind: EV_TRAFFIC,
                uid: NOBODY,
                pid: 0,
                tid: 0,
                boot_ns_low: 0,
                boot_ns_high: 0,
            },
            family: peer.family,
            port: u32::from(peer.port),
            addr: peer.address,
            sent_low: SENT as u32 + 2,
            sent_high: 0,
            recv_low: RECEIVED as u32,
            recv_high: 0,
        }
    }

    #[test]
    fn a_connection_counts_only_as_it_was() {
        for at in ["127.0.0.1:4660", "[::ffff:127.0.0.1]:4660"] {
            let peer = Peer::new(at.parse().unwrap());
            let right = report(&peer);
            assert!(peer.is_reported(event_bytes(&right)), "{at}");
            let mut wrong = [right; 5];
            wrong[0].family += 1;
            wrong[1].port = 0x3412;
            wrong[2].addr[0] ^= 1;
            wrong[3].sent_low -= 2;
            wrong[4].recv_high = 1;
            for event in &wrong {
                assert!(!peer.is_reported(event_bytes(event)), "{at}");
            }
        }
    }
}
