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

//! Real-time network topology: kernel interface addresses (`rtnetlink` +
//! `getifaddrs`) merged with Android transport classes and explicit proxies.

use std::{
    collections::BTreeSet,
    ffi::CStr,
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
    os::fd::{AsRawFd as _, FromRawFd as _, OwnedFd},
};

use tokio::io::unix::AsyncFd;

use crate::helper::{NetworkKind, NetworkSnapshot};

/// One kernel interface address read from `getifaddrs`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct InterfaceAddr {
    pub name: String,
    pub up: bool,
    pub loopback: bool,
    pub point_to_point: bool,
    pub addr: IpAddr,
    pub prefix: u32,
}

/// One normalized on-link subnet on a verified physical LAN interface.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct LanPrefix {
    pub iface: String,
    pub network: IpAddr,
    pub prefix: u32,
}

/// Merged live topology used by loopback proxy allowlists and LAN isolation.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct TopologySnapshot {
    /// True when both kernel interface addresses and Android connectivity
    /// transport metadata were read cleanly.
    pub complete: bool,
    /// Verified physical LAN interfaces (`wifi` or `ethernet`, up, non-p2p).
    pub lan_interfaces: BTreeSet<String>,
    /// On-link subnets on verified physical LAN interfaces.
    pub lan_prefixes: Vec<LanPrefix>,
    /// Explicit numeric HTTP/SOCKS proxies targeting loopback.
    pub loopback_proxies: BTreeSet<SocketAddr>,
    /// Explicit numeric HTTP/SOCKS proxies targeting non-loopback hosts.
    pub lan_proxies: BTreeSet<SocketAddr>,
}

/// Merge kernel interface addresses with Android connectivity metadata.
///
/// Only interfaces that are up, non-loopback, non-point-to-point, and
/// classified by Android as Wi-Fi or Ethernet enter `lan_interfaces` and
/// `lan_prefixes`. When Android metadata is unavailable, `complete` is false
/// and LAN sets stay empty rather than guessing from interface names.
pub fn merge_topology(
    addrs: &[InterfaceAddr],
    helper: Option<&NetworkSnapshot>,
) -> TopologySnapshot {
    let Some(helper) = helper.filter(|snap| snap.available) else {
        return TopologySnapshot::default();
    };
    let mut lan_interfaces = BTreeSet::new();
    let mut prefixes = BTreeSet::new();
    for entry in addrs {
        if !entry.up || entry.loopback || entry.point_to_point {
            continue;
        }
        let is_lan = matches!(
            helper.interfaces.get(&entry.name),
            Some(NetworkKind::Wifi | NetworkKind::Ethernet)
        );
        if !is_lan {
            continue;
        }
        lan_interfaces.insert(entry.name.clone());
        if let Some(prefix) = normalize_lan_prefix(&entry.name, entry.addr, entry.prefix) {
            prefixes.insert(prefix);
        }
    }
    let mut loopback_proxies = BTreeSet::new();
    let mut lan_proxies = BTreeSet::new();
    for &proxy in &helper.proxies {
        if proxy.ip().is_loopback() {
            loopback_proxies.insert(proxy);
        } else {
            lan_proxies.insert(proxy);
        }
    }
    TopologySnapshot {
        complete: true,
        lan_interfaces,
        lan_prefixes: prefixes.into_iter().collect(),
        loopback_proxies,
        lan_proxies,
    }
}

fn normalize_lan_prefix(iface: &str, addr: IpAddr, prefix: u32) -> Option<LanPrefix> {
    match addr {
        IpAddr::V4(v4) => {
            if !(8..=32).contains(&prefix)
                || v4.is_loopback()
                || v4.is_link_local()
                || v4.is_multicast()
                || v4.is_unspecified()
            {
                return None;
            }
            let mask = u32::MAX.checked_shl(32 - prefix).unwrap_or(0);
            let network = Ipv4Addr::from(u32::from(v4) & mask);
            Some(LanPrefix {
                iface: iface.to_owned(),
                network: IpAddr::V4(network),
                prefix,
            })
        }
        IpAddr::V6(v6) => {
            if !(16..=128).contains(&prefix)
                || v6.is_loopback()
                || v6.is_unicast_link_local()
                || v6.is_multicast()
                || v6.is_unspecified()
            {
                return None;
            }
            let mask = u128::MAX.checked_shl(128 - prefix).unwrap_or(0);
            let network = Ipv6Addr::from(u128::from(v6) & mask);
            Some(LanPrefix {
                iface: iface.to_owned(),
                network: IpAddr::V6(network),
                prefix,
            })
        }
    }
}

/// Read current kernel interface addresses and flags via `getifaddrs`.
pub fn read_interface_addrs() -> io::Result<Vec<InterfaceAddr>> {
    let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
    // SAFETY: getifaddrs allocates a linked list freed below.
    if unsafe { libc::getifaddrs(&raw mut head) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let mut out = Vec::new();
    let mut entry = head;
    while !entry.is_null() {
        // SAFETY: node returned by getifaddrs, valid until freeifaddrs.
        let ifa = unsafe { &*entry };
        if !ifa.ifa_name.is_null() {
            let name = unsafe { CStr::from_ptr(ifa.ifa_name) }
                .to_string_lossy()
                .into_owned();
            let flags = ifa.ifa_flags;
            let up = flags & libc::IFF_UP as libc::c_uint != 0;
            let loopback = flags & libc::IFF_LOOPBACK as libc::c_uint != 0;
            let point_to_point = flags & libc::IFF_POINTOPOINT as libc::c_uint != 0;
            let (addr, mask) = unsafe { (ip_of(ifa.ifa_addr), ip_of(ifa.ifa_netmask)) };
            if let (Some(addr), Some(mask)) = (addr, mask) {
                out.push(InterfaceAddr {
                    name,
                    up,
                    loopback,
                    point_to_point,
                    addr,
                    prefix: prefix_len(mask),
                });
            }
        }
        entry = ifa.ifa_next;
    }
    // SAFETY: frees the list returned by getifaddrs once.
    unsafe { libc::freeifaddrs(head) };
    Ok(out)
}

unsafe fn ip_of(sa: *const libc::sockaddr) -> Option<IpAddr> {
    if sa.is_null() {
        return None;
    }
    match i32::from(unsafe { (*sa).sa_family }) {
        libc::AF_INET => {
            let sin = unsafe { &*sa.cast::<libc::sockaddr_in>() };
            Some(IpAddr::V4(Ipv4Addr::from(u32::from_be(
                sin.sin_addr.s_addr,
            ))))
        }
        libc::AF_INET6 => {
            let sin6 = unsafe { &*sa.cast::<libc::sockaddr_in6>() };
            Some(IpAddr::V6(Ipv6Addr::from(sin6.sin6_addr.s6_addr)))
        }
        _ => None,
    }
}

fn prefix_len(mask: IpAddr) -> u32 {
    match mask {
        IpAddr::V4(mask) => u32::from(mask).count_ones(),
        IpAddr::V6(mask) => u128::from(mask).count_ones(),
    }
}

/// Linux UAPI `rtnetlink` multicast groups (`<linux/rtnetlink.h>`).
const RTMGRP_LINK: u32 = 1;
const RTMGRP_IPV4_IFADDR: u32 = 0x10;
const RTMGRP_IPV4_ROUTE: u32 = 0x40;
const RTMGRP_IPV6_IFADDR: u32 = 0x100;
const RTMGRP_IPV6_ROUTE: u32 = 0x400;

/// Async `NETLINK_ROUTE` multicast watcher that wakes on link, address, or
/// route changes without polling.
pub struct RtnetlinkWatch {
    fd: AsyncFd<OwnedFd>,
}

impl RtnetlinkWatch {
    pub fn open() -> io::Result<Self> {
        // SAFETY: standard netlink socket creation and bind.
        let raw = unsafe {
            libc::socket(
                libc::AF_NETLINK,
                libc::SOCK_RAW | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                libc::NETLINK_ROUTE,
            )
        };
        if raw < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `raw` is a fresh open socket descriptor owned here.
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        let groups = RTMGRP_LINK
            | RTMGRP_IPV4_IFADDR
            | RTMGRP_IPV6_IFADDR
            | RTMGRP_IPV4_ROUTE
            | RTMGRP_IPV6_ROUTE;
        let mut addr: libc::sockaddr_nl = unsafe { std::mem::zeroed() };
        addr.nl_family = libc::AF_NETLINK as libc::sa_family_t;
        addr.nl_groups = groups;
        let rc = unsafe {
            libc::bind(
                fd.as_raw_fd(),
                (&raw const addr).cast::<libc::sockaddr>(),
                size_of::<libc::sockaddr_nl>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self {
            // SAFETY: `fd` is an owned non-blocking netlink socket valid for `AsyncFd`'s lifetime.
            fd: unsafe { AsyncFd::register(fd) }?,
        })
    }

    /// Wait until the kernel emits at least one link, address, or route event
    /// and drain all currently queued messages.
    pub async fn changed(&mut self) -> io::Result<()> {
        let mut guard = self.fd.readable().await?;
        let mut buf = [0u8; 4096];
        loop {
            let n = unsafe {
                libc::recv(
                    self.fd.as_raw_fd(),
                    buf.as_mut_ptr().cast(),
                    buf.len(),
                    libc::MSG_DONTWAIT,
                )
            };
            if n > 0 {
                continue;
            }
            if n == 0 {
                guard.clear_ready();
                return Ok(());
            }
            let err = io::Error::last_os_error();
            match err.raw_os_error() {
                Some(libc::EAGAIN) => {
                    guard.clear_ready();
                    return Ok(());
                }
                // Buffer overflow still means topology changed; caller re-reads live state.
                Some(libc::ENOBUFS) => {
                    guard.clear_ready();
                    return Ok(());
                }
                Some(libc::EINTR) => continue,
                _ => return Err(err),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;

    use super::*;

    fn iface(name: &str, addr: &str, prefix: u32, p2p: bool) -> InterfaceAddr {
        InterfaceAddr {
            name: name.to_owned(),
            up: true,
            loopback: name == "lo",
            point_to_point: p2p,
            addr: addr.parse().unwrap(),
            prefix,
        }
    }

    #[test]
    fn merges_physical_lan_and_excludes_vpn_and_cellular() {
        let addrs = vec![
            iface("lo", "127.0.0.1", 8, false),
            iface("wlan0", "192.168.1.42", 24, false),
            iface("wlan0", "fe80::1234", 64, false),
            iface("wlan0", "2001:db8:1::42", 64, false),
            iface("tun0", "10.0.0.2", 24, true),
            iface("wg0", "10.8.0.2", 24, false),
            iface("rmnet_data0", "10.20.30.40", 30, false),
        ];
        let helper = NetworkSnapshot {
            available: true,
            interfaces: BTreeMap::from([
                ("wlan0".into(), NetworkKind::Wifi),
                ("tun0".into(), NetworkKind::Vpn),
                ("wg0".into(), NetworkKind::Vpn),
                ("rmnet_data0".into(), NetworkKind::Cellular),
            ]),
            proxies: BTreeSet::from([
                "127.0.0.1:7890".parse().unwrap(),
                "[::1]:7890".parse().unwrap(),
                "192.168.1.5:8080".parse().unwrap(),
            ]),
        };

        let merged = merge_topology(&addrs, Some(&helper));
        assert!(merged.complete);
        assert_eq!(merged.lan_interfaces, BTreeSet::from(["wlan0".to_owned()]));
        assert_eq!(
            merged.lan_prefixes,
            vec![
                LanPrefix {
                    iface: "wlan0".into(),
                    network: "192.168.1.0".parse().unwrap(),
                    prefix: 24,
                },
                LanPrefix {
                    iface: "wlan0".into(),
                    network: "2001:db8:1::".parse().unwrap(),
                    prefix: 64,
                },
            ]
        );
        assert_eq!(
            merged.loopback_proxies,
            BTreeSet::from([
                "127.0.0.1:7890".parse().unwrap(),
                "[::1]:7890".parse().unwrap(),
            ])
        );
        assert_eq!(
            merged.lan_proxies,
            BTreeSet::from(["192.168.1.5:8080".parse().unwrap()])
        );
    }

    #[test]
    fn unavailable_helper_leaves_topology_incomplete_and_empty() {
        let addrs = vec![iface("wlan0", "192.168.1.42", 24, false)];
        assert_eq!(merge_topology(&addrs, None), TopologySnapshot::default());
        let unavailable = NetworkSnapshot {
            available: false,
            interfaces: BTreeMap::from([("wlan0".into(), NetworkKind::Wifi)]),
            proxies: BTreeSet::new(),
        };
        assert_eq!(
            merge_topology(&addrs, Some(&unavailable)),
            TopologySnapshot::default()
        );
    }

    #[test]
    fn rejects_broad_or_non_unicast_prefixes() {
        let addrs = vec![
            iface("wlan0", "0.0.0.0", 0, false),
            iface("wlan0", "10.0.0.1", 4, false),
            iface("wlan0", "224.0.0.1", 24, false),
            iface("wlan0", "::", 0, false),
        ];
        let helper = NetworkSnapshot {
            available: true,
            interfaces: BTreeMap::from([("wlan0".into(), NetworkKind::Wifi)]),
            proxies: BTreeSet::new(),
        };
        let merged = merge_topology(&addrs, Some(&helper));
        assert!(merged.complete);
        assert_eq!(merged.lan_interfaces, BTreeSet::from(["wlan0".to_owned()]));
        assert!(merged.lan_prefixes.is_empty());
    }
}
