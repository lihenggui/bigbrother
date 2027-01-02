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

//! Network destinations worth recording, and what contacting one reveals.
//!
//! Only destinations on this device and on the local network are kept; the
//! kernel side drops the rest (`bb_common::filter`). Connecting to a port on
//! the device itself is how an app finds out which other apps and services
//! are running; connecting to private addresses, or sending to multicast
//! groups, is how it finds the other devices in the user's home.
//!
//! A destination is stored as `net://<address>:<port>`.

use std::{
    collections::HashMap,
    fs, io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
    time::{Duration, Instant},
};

use bb_common::{
    AF_INET, AF_INET6,
    filter::{
        NET_LOCAL, NET_LOOPBACK, NET_MULTICAST, NET_PUBLIC, NETLINK_ROUTE, NETLINK_SOCK_DIAG,
        RTM_GETADDR, RTM_GETLINK, RTM_GETNEIGH, RTM_GETROUTE, ipv4_class, ipv6_class,
    },
};

use crate::{
    log::{Limited, Policy, RECURRING_INTERVAL},
    topic,
};

/// Prefix of a stored destination.
pub const SCHEME: &str = "net://";

fn class_of(ip: IpAddr) -> u32 {
    match ip {
        IpAddr::V4(v4) => ipv4_class(v4.octets()),
        IpAddr::V6(v6) => ipv6_class(&v6.octets()),
    }
}

pub struct Destination {
    address: SocketAddr,
    class: u32,
}

/// The destination of a `ConnectEvent` if it is on the internet: reported
/// only of the sandboxed apps the user has the connections recorded of
/// (`sandbox::destinations`), and kept apart from the other records.
pub fn public(family: u32, port: u32, addr: &[u8; 16]) -> Option<SocketAddr> {
    let ip = match family {
        AF_INET => IpAddr::V4(Ipv4Addr::new(addr[0], addr[1], addr[2], addr[3])),
        AF_INET6 => Ipv6Addr::from(*addr).to_canonical(),
        _ => return None,
    };
    let port = u16::try_from(port).ok().filter(|p| *p != 0)?;
    (class_of(ip) == NET_PUBLIC).then(|| SocketAddr::new(ip, port))
}

impl Destination {
    /// From the fields of a `ConnectEvent`. `None` for an address family
    /// that isn't IP, a destination on the internet, or port 0.
    pub fn new(family: u32, port: u32, addr: &[u8; 16]) -> Option<Self> {
        let ip = match family {
            AF_INET => IpAddr::V4(Ipv4Addr::new(addr[0], addr[1], addr[2], addr[3])),
            // An IPv4 host reached through an IPv6 socket is that IPv4 host.
            AF_INET6 => Ipv6Addr::from(*addr).to_canonical(),
            _ => return None,
        };
        let class = class_of(ip);
        let port = u16::try_from(port).ok().filter(|p| *p != 0)?;
        (class != NET_PUBLIC).then(|| Self {
            address: SocketAddr::new(ip, port),
            class,
        })
    }

    pub fn is_loopback(&self) -> bool {
        self.class == NET_LOOPBACK
    }

    /// A private or link-local address, which may be a device near the user.
    pub fn is_local(&self) -> bool {
        self.class == NET_LOCAL
    }

    pub fn ip(&self) -> IpAddr {
        self.address.ip()
    }

    pub fn port(&self) -> u16 {
        self.address.port()
    }

    /// What to store: `net://192.168.1.1:80`, `net://[fe80::1]:80`.
    pub fn subject(&self) -> String {
        format!("{SCHEME}{}", self.address)
    }

    /// What to store once the app has tried too many ports of this address
    /// to list: `net://192.168.1.1:*`.
    fn any_port_subject(&self) -> String {
        match self.address.ip() {
            IpAddr::V4(ip) => format!("{SCHEME}{ip}:{ANY_PORT}"),
            IpAddr::V6(ip) => format!("{SCHEME}[{ip}]:{ANY_PORT}"),
        }
    }
}

/// Stands for "many ports" in a stored destination.
const ANY_PORT: &str = "*";
/// How many ports of one address an app may contact in an hour before they
/// stop being listed one by one.
const LISTED_PORTS: usize = 16;
const MAX_SCAN_KEYS: usize = 4096;

/// Keeps a port scan from filling the database.
///
/// An app that walks the ports of an address would otherwise leave a row
/// per port, tens of thousands of them, burying everything else it did.
/// Past [`LISTED_PORTS`] distinct ports of one address in an hour, further
/// ones are stored together as `<address>:*`.
#[derive(Default)]
pub struct Scans {
    hour: i64,
    /// Ports seen this hour, per app and address.
    ports: HashMap<(u32, IpAddr), Vec<u16>>,
}

impl Scans {
    /// What to store for `uid` contacting `destination` at time `ts`.
    /// Skip new addresses once the hour's tracking budget is exhausted.
    pub fn subject(&mut self, uid: u32, destination: &Destination, ts: i64) -> Option<String> {
        if ts / 3600 != self.hour {
            self.hour = ts / 3600;
            self.ports.clear();
        }
        let key = (uid, destination.address.ip());
        let ports = if self.ports.len() >= MAX_SCAN_KEYS {
            self.ports.get_mut(&key)?
        } else {
            self.ports.entry(key).or_default()
        };
        let port = destination.port();
        if ports.contains(&port) {
            return Some(destination.subject());
        }
        if ports.len() >= LISTED_PORTS {
            return Some(destination.any_port_subject());
        }
        ports.push(port);
        Some(destination.subject())
    }
}

/// What a stored destination reveals. `None` if `subject` is not one.
pub fn topic_of(subject: &str) -> Option<&'static str> {
    let address = subject.strip_prefix(SCHEME)?;
    // "Many ports" (see `Scans`) is as good as any one port here.
    let address = match address.strip_suffix(ANY_PORT) {
        Some(host) => format!("{host}1"),
        None => address.to_string(),
    };
    let address: SocketAddr = address.parse().ok()?;
    match class_of(address.ip()) {
        NET_LOOPBACK => Some(topic::LOCAL_PORTS),
        NET_LOCAL => Some(topic::LOCAL_NETWORK),
        NET_MULTICAST => Some(topic::DEVICE_DISCOVERY),
        _ => None,
    }
}

/// Netlink requests, stored as `netlink:<family>/<request>`:
/// (protocol, message type or `None` for any, what to store, topic).
const NETLINK_REQUESTS: &[(u32, Option<u32>, &str, &str)] = &[
    // The interface list carries each interface's hardware address.
    (
        NETLINK_ROUTE,
        Some(RTM_GETLINK),
        "netlink:route/RTM_GETLINK",
        topic::MAC_ADDRESS,
    ),
    (
        NETLINK_ROUTE,
        Some(RTM_GETADDR),
        "netlink:route/RTM_GETADDR",
        topic::NETWORK_INTERFACES,
    ),
    (
        NETLINK_ROUTE,
        Some(RTM_GETROUTE),
        "netlink:route/RTM_GETROUTE",
        topic::NETWORK_STATE,
    ),
    (
        NETLINK_ROUTE,
        Some(RTM_GETNEIGH),
        "netlink:route/RTM_GETNEIGH",
        topic::ARP_TABLE,
    ),
    // Every socket on the device, with the app that owns it.
    (
        NETLINK_SOCK_DIAG,
        None,
        "netlink:sock_diag",
        topic::NETWORK_STATE,
    ),
];

/// Prefix of a stored netlink request.
pub const NETLINK_SCHEME: &str = "netlink:";

/// What to store for a netlink request, from the fields of a `NetlinkEvent`.
pub fn netlink_subject(protocol: u32, msg_type: u32) -> Option<&'static str> {
    NETLINK_REQUESTS
        .iter()
        .find(|(p, t, ..)| *p == protocol && t.is_none_or(|t| t == msg_type))
        .map(|(_, _, subject, _)| *subject)
}

/// What a stored netlink request reveals.
pub fn netlink_topic_of(subject: &str) -> Option<&'static str> {
    NETLINK_REQUESTS
        .iter()
        .find(|(_, _, s, _)| *s == subject)
        .map(|(.., topic)| *topic)
}

/// Who is listening on which port of this device.
///
/// An app talking to a server of its own on localhost (a media proxy, a
/// debug bridge) is the app talking to itself, and is not recorded. Whose
/// port it is can only be told from the socket tables, which are read when
/// needed and kept for a moment.
pub struct Listeners {
    /// Uids with a listening TCP or bound UDP socket, by port.
    by_port: HashMap<u16, Vec<u32>>,
    loaded_at: Option<Instant>,
}

/// (file, whether only sockets in the LISTEN state count).
const SOCKET_TABLES: &[(&str, bool)] = &[
    ("/proc/net/tcp", true),
    ("/proc/net/tcp6", true),
    ("/proc/net/udp", false),
    ("/proc/net/udp6", false),
];
/// How long a table read from the system is trusted for what is in it.
const MAX_AGE: Duration = Duration::from_secs(2);
/// How soon it is read again for what is not: it may have come since.
const RECHECK_AFTER: Duration = Duration::from_millis(250);

/// Whether a table read `age` ago (never: `None`) must be read before a
/// lookup.
fn must_read(age: Option<Duration>) -> bool {
    age.is_none_or(|age| age > MAX_AGE)
}

/// Whether a table read `age` ago is read again for something not in it.
fn may_read_again(age: Option<Duration>) -> bool {
    age.is_some_and(|age| age > RECHECK_AFTER && age <= MAX_AGE)
}
/// `TCP_LISTEN`, as /proc/net/tcp prints it.
const STATE_LISTEN: &str = "0A";

impl Listeners {
    pub fn new() -> Self {
        Self {
            by_port: HashMap::new(),
            loaded_at: None,
        }
    }

    /// True if `uid` itself has a socket on `port`.
    pub fn owned_by(&mut self, port: u16, uid: u32) -> bool {
        let age = self.loaded_at.map(|at| at.elapsed());
        if must_read(age) {
            self.reload();
        }
        if self.has(port, uid) {
            return true;
        }
        if may_read_again(age) {
            self.reload();
            return self.has(port, uid);
        }
        false
    }

    fn has(&self, port: u16, uid: u32) -> bool {
        self.by_port
            .get(&port)
            .is_some_and(|uids| uids.contains(&uid))
    }

    fn reload(&mut self) {
        self.loaded_at = Some(Instant::now());
        self.by_port.clear();
        for (file, listening_only) in SOCKET_TABLES {
            // IPv6 may be compiled out; a missing table is an empty one.
            let Ok(text) = fs::read_to_string(file) else {
                continue;
            };
            for socket in parse_sockets(&text, *listening_only) {
                let uids = self.by_port.entry(socket.port).or_default();
                if !uids.contains(&socket.uid) {
                    uids.push(socket.uid);
                }
            }
        }
    }
}

/// A socket in the system's tables.
#[derive(Debug, PartialEq, Eq)]
pub struct Socket {
    pub addr: IpAddr,
    pub port: u16,
    pub uid: u32,
    /// What names it in the descriptors of a process.
    pub inode: u64,
}

/// The TCP sockets that listen.
pub fn listening() -> io::Result<Vec<Socket>> {
    let mut sockets = Vec::new();
    for (file, _) in SOCKET_TABLES.iter().filter(|(_, tcp)| *tcp) {
        match fs::read_to_string(file) {
            Ok(text) => sockets.extend(parse_sockets(&text, true)),
            // IPv6 may be compiled out.
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    Ok(sockets)
}

/// The sockets in a /proc/net/{tcp,udp}[6] table:
///   `sl local_address rem_address st tx:rx tr:when retrnsmt uid timeout inode ...`
fn parse_sockets(text: &str, listening_only: bool) -> impl Iterator<Item = Socket> + '_ {
    text.lines().filter_map(move |line| {
        let fields: Vec<&str> = line.split_ascii_whitespace().collect();
        let (local, state, uid) = (fields.get(1)?, fields.get(3)?, fields.get(7)?);
        if listening_only && *state != STATE_LISTEN {
            return None;
        }
        let (addr_hex, port_hex) = local.rsplit_once(':')?;
        let addr = parse_proc_ip(addr_hex)?;
        let port = u16::from_str_radix(port_hex, 16).ok()?;
        (port != 0).then_some(Socket {
            addr,
            port,
            uid: uid.parse().ok()?,
            inode: fields.get(9)?.parse().ok()?,
        })
    })
}

/// Parse the hex IP field of `/proc/net/{tcp,udp}[6]` into an [`IpAddr`].
fn parse_proc_ip(hex: &str) -> Option<IpAddr> {
    match hex.len() {
        8 => {
            let word = u32::from_str_radix(hex, 16).ok()?;
            Some(IpAddr::V4(Ipv4Addr::from(word.to_ne_bytes())))
        }
        32 => {
            let mut bytes = [0u8; 16];
            for i in 0..4 {
                let word = u32::from_str_radix(&hex[i * 8..(i + 1) * 8], 16).ok()?;
                bytes[i * 4..(i + 1) * 4].copy_from_slice(&word.to_ne_bytes());
            }
            Some(IpAddr::V6(Ipv6Addr::from(bytes)).to_canonical())
        }
        _ => None,
    }
}

/// A network the device is on: an interface's address and prefix length.
pub type Subnet = (IpAddr, u32);

/// The networks the device is on.
///
/// A private address outside them is no device near the user but one on
/// another network: the candidates a mesh VPN, a video stream's peers or a
/// call try for a peer on the other side of the internet. An app that
/// walks the addresses of the network it is on stays within it.
pub struct Subnets {
    read: fn() -> io::Result<Vec<Subnet>>,
    /// `None` while they cannot be read.
    nets: Option<Vec<Subnet>>,
    /// Networks the device was on until the given time.
    left: Vec<(Subnet, Instant)>,
    loaded_at: Option<Instant>,
    errors: Limited,
}

/// How long a network the device left still counts. An event waits in the
/// kernel's buffer for up to a flush interval before it is read, so a
/// connection made just before the device changed networks is judged by
/// the network it was made on.
const LEFT_FOR: Duration = Duration::from_secs(120);

impl Subnets {
    pub fn new(read: fn() -> io::Result<Vec<Subnet>>) -> Self {
        Self {
            read,
            nets: None,
            left: Vec::new(),
            loaded_at: None,
            errors: Limited::new(RECURRING_INTERVAL, Policy::ResetOnChange),
        }
    }

    /// Whether `ip` may be a device near the user: link-local, on a network
    /// the device is or was just on, or the networks cannot be read, in
    /// which case nothing is left out.
    pub fn may_reach(&mut self, ip: IpAddr) -> bool {
        if is_link_local(ip) {
            return true;
        }
        let age = self.loaded_at.map(|at| at.elapsed());
        if must_read(age) {
            self.reload();
        }
        if self.contain(ip) {
            return true;
        }
        if may_read_again(age) {
            self.reload();
            return self.contain(ip);
        }
        false
    }

    fn contain(&self, ip: IpAddr) -> bool {
        self.nets
            .as_ref()
            .is_none_or(|nets| nets.iter().any(|net| on_subnet(ip, *net)))
            || self.left.iter().any(|(net, _)| on_subnet(ip, *net))
    }

    fn reload(&mut self) {
        let now = Instant::now();
        self.loaded_at = Some(now);
        let nets = match (self.read)() {
            Ok(nets) => Some(nets),
            Err(e) => {
                self.errors
                    .log(format_args!("bbd: cannot read the network interfaces: {e}"));
                None
            }
        };
        if let (Some(old), Some(new)) = (&self.nets, &nets) {
            let gone = old.iter().filter(|net| !new.contains(net));
            self.left.extend(gone.map(|net| (*net, now)));
        }
        self.left
            .retain(|(_, until)| now.duration_since(*until) < LEFT_FOR);
        self.nets = nets;
    }
}

fn is_link_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => ip.is_link_local(),
        IpAddr::V6(ip) => ip.is_unicast_link_local(),
    }
}

fn on_subnet(ip: IpAddr, (net, prefix): Subnet) -> bool {
    match (ip, net) {
        (IpAddr::V4(ip), IpAddr::V4(net)) => {
            let mask = u32::MAX.checked_shl(32 - prefix.min(32)).unwrap_or(0);
            u32::from(ip) & mask == u32::from(net) & mask
        }
        (IpAddr::V6(ip), IpAddr::V6(net)) => {
            let mask = u128::MAX.checked_shl(128 - prefix.min(128)).unwrap_or(0);
            u128::from(ip) & mask == u128::from(net) & mask
        }
        _ => false,
    }
}

/// The networks of the device's interfaces.
pub fn interface_subnets() -> io::Result<Vec<Subnet>> {
    let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
    // SAFETY: getifaddrs sets `head` to a list that is freed below.
    if unsafe { libc::getifaddrs(&raw mut head) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let mut nets = Vec::new();
    let mut entry = head;
    while !entry.is_null() {
        // SAFETY: a node of the list getifaddrs returned, not yet freed;
        // its address and mask are null or of the size their family has.
        let ifa = unsafe { &*entry };
        // A point-to-point link's prefix is its peer's, which is where it
        // leads.
        let point_to_point = ifa.ifa_flags & libc::IFF_POINTOPOINT as libc::c_uint != 0;
        let (address, mask) = unsafe {
            let address = if point_to_point {
                ifa.ifa_ifu
            } else {
                ifa.ifa_addr
            };
            (ip_of(address), ip_of(ifa.ifa_netmask))
        };
        if let (Some(address), Some(mask)) = (address, mask) {
            nets.push((address, prefix_len(mask)));
        }
        entry = ifa.ifa_next;
    }
    // SAFETY: the list getifaddrs returned, freed once.
    unsafe { libc::freeifaddrs(head) };
    Ok(nets)
}

/// The address in `sa`, if it is an IP one.
///
/// # Safety
/// `sa` is null or points to a socket address of the size its family has.
unsafe fn ip_of(sa: *const libc::sockaddr) -> Option<IpAddr> {
    if sa.is_null() {
        return None;
    }
    // SAFETY: see the function's safety section.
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

#[cfg(test)]
mod tests {
    use super::*;

    fn v4(a: [u8; 4], port: u32) -> Option<String> {
        let mut addr = [0u8; 16];
        addr[..4].copy_from_slice(&a);
        Destination::new(AF_INET, port, &addr).map(|d| d.subject())
    }

    fn v6(text: &str, port: u32) -> Option<String> {
        let addr = text.parse::<Ipv6Addr>().unwrap().octets();
        Destination::new(AF_INET6, port, &addr).map(|d| d.subject())
    }

    #[test]
    fn local_destinations_are_kept_and_named() {
        for (subject, want, topic) in [
            (
                v4([127, 0, 0, 1], 5555),
                "net://127.0.0.1:5555",
                topic::LOCAL_PORTS,
            ),
            (v4([0, 0, 0, 0], 80), "net://0.0.0.0:80", topic::LOCAL_PORTS),
            (v6("::1", 27042), "net://[::1]:27042", topic::LOCAL_PORTS),
            (
                v4([192, 168, 1, 1], 80),
                "net://192.168.1.1:80",
                topic::LOCAL_NETWORK,
            ),
            (
                v4([10, 0, 0, 7], 22),
                "net://10.0.0.7:22",
                topic::LOCAL_NETWORK,
            ),
            (
                v4([172, 31, 255, 1], 1),
                "net://172.31.255.1:1",
                topic::LOCAL_NETWORK,
            ),
            (
                v4([169, 254, 1, 1], 1),
                "net://169.254.1.1:1",
                topic::LOCAL_NETWORK,
            ),
            (
                v6("fe80::1", 80),
                "net://[fe80::1]:80",
                topic::LOCAL_NETWORK,
            ),
            (
                v6("fd12::5", 80),
                "net://[fd12::5]:80",
                topic::LOCAL_NETWORK,
            ),
            // How Java sockets spell an IPv4 address.
            (
                v6("::ffff:192.168.1.1", 80),
                "net://192.168.1.1:80",
                topic::LOCAL_NETWORK,
            ),
            (
                v6("::ffff:127.0.0.1", 80),
                "net://127.0.0.1:80",
                topic::LOCAL_PORTS,
            ),
            (
                v4([239, 255, 255, 250], 1900),
                "net://239.255.255.250:1900",
                topic::DEVICE_DISCOVERY,
            ),
            (
                v4([224, 0, 0, 251], 5353),
                "net://224.0.0.251:5353",
                topic::DEVICE_DISCOVERY,
            ),
            (
                v4([255, 255, 255, 255], 67),
                "net://255.255.255.255:67",
                topic::DEVICE_DISCOVERY,
            ),
            (
                v6("ff02::fb", 5353),
                "net://[ff02::fb]:5353",
                topic::DEVICE_DISCOVERY,
            ),
        ] {
            assert_eq!(subject.as_deref(), Some(want));
            assert_eq!(topic_of(want), Some(topic), "{want}");
        }
    }

    #[test]
    fn the_internet_is_not_recorded() {
        assert_eq!(v4([8, 8, 8, 8], 53), None);
        assert_eq!(v4([172, 32, 0, 1], 80), None);
        assert_eq!(v4([192, 169, 0, 1], 80), None);
        assert_eq!(v6("2001:4860:4860::8888", 53), None);
        assert_eq!(v6("::ffff:8.8.8.8", 53), None);
        // No port: not a destination.
        assert_eq!(v4([127, 0, 0, 1], 0), None);
        assert_eq!(Destination::new(1, 80, &[0; 16]).map(|d| d.subject()), None);
        assert_eq!(topic_of("net://8.8.8.8:53"), None);
        assert_eq!(topic_of("net://nonsense"), None);
        assert_eq!(topic_of("/proc/net/arp"), None);
    }

    #[test]
    fn a_port_scan_is_stored_as_one_destination() {
        let mut scans = Scans::default();
        let at = |ip: [u8; 4], port: u32| {
            let mut addr = [0u8; 16];
            addr[..4].copy_from_slice(&ip);
            Destination::new(AF_INET, port, &addr).unwrap()
        };
        let local = [127, 0, 0, 1];
        let hour = 500 * 3600;
        // The first ports are listed, a repeat of one of them too.
        for port in 1..=LISTED_PORTS as u32 {
            let subject = scans.subject(10100, &at(local, port), hour);
            assert_eq!(subject, Some(format!("net://127.0.0.1:{port}")));
        }
        assert_eq!(
            scans.subject(10100, &at(local, 3), hour).as_deref(),
            Some("net://127.0.0.1:3")
        );
        // Further ones are not.
        for port in 1000..1100 {
            assert_eq!(
                scans.subject(10100, &at(local, port), hour).as_deref(),
                Some("net://127.0.0.1:*")
            );
        }
        assert_eq!(topic_of("net://127.0.0.1:*"), Some(topic::LOCAL_PORTS));
        // Another app, another address and the next hour start afresh.
        assert_eq!(
            scans.subject(10200, &at(local, 2000), hour).as_deref(),
            Some("net://127.0.0.1:2000")
        );
        assert_eq!(
            scans
                .subject(10100, &at([192, 168, 1, 9], 80), hour)
                .as_deref(),
            Some("net://192.168.1.9:80")
        );
        assert_eq!(
            scans
                .subject(10100, &at(local, 3000), hour + 3600)
                .as_deref(),
            Some("net://127.0.0.1:3000")
        );
        let v6 = Destination::new(
            AF_INET6,
            80,
            &"fe80::1".parse::<Ipv6Addr>().unwrap().octets(),
        );
        assert_eq!(v6.unwrap().any_port_subject(), "net://[fe80::1]:*");
        assert_eq!(topic_of("net://[fe80::1]:*"), Some(topic::LOCAL_NETWORK));
    }

    #[test]
    fn an_ip_flood_cannot_displace_tracked_addresses_within_the_hour() {
        let mut scans = Scans::default();
        let destination = |offset: usize, port| Destination {
            address: SocketAddr::new(Ipv4Addr::from(0x7f00_0000 + offset as u32).into(), port),
            class: NET_LOOPBACK,
        };
        for offset in 0..MAX_SCAN_KEYS * 2 {
            assert_eq!(
                scans.subject(10100, &destination(offset, 80), 1).is_some(),
                offset < MAX_SCAN_KEYS
            );
        }
        assert_eq!(scans.ports.len(), MAX_SCAN_KEYS);
        assert_eq!(
            scans.subject(10100, &destination(1, 443), 2).as_deref(),
            Some("net://127.0.0.1:443")
        );
        assert!(scans.subject(10200, &destination(1, 80), 2).is_none());
        assert!(
            scans
                .subject(10100, &destination(MAX_SCAN_KEYS, 80), 3600)
                .is_some()
        );
        assert_eq!(scans.ports.len(), 1);
    }

    #[test]
    fn only_netlink_reads_of_network_state_are_recorded() {
        use bb_common::filter::netlink_matters;

        assert_eq!(
            netlink_subject(NETLINK_ROUTE, RTM_GETNEIGH),
            Some("netlink:route/RTM_GETNEIGH")
        );
        assert_eq!(
            netlink_topic_of("netlink:route/RTM_GETNEIGH"),
            Some(topic::ARP_TABLE)
        );
        assert_eq!(
            netlink_subject(NETLINK_SOCK_DIAG, 20),
            Some("netlink:sock_diag")
        );
        // RTM_NEWLINK changes something rather than reads it; uevents are
        // not about the network.
        assert_eq!(netlink_subject(NETLINK_ROUTE, 16), None);
        assert_eq!(netlink_subject(15, 0), None);
        assert_eq!(netlink_topic_of("netlink:other"), None);
        // The kernel side passes exactly what is stored.
        for protocol in 0..32 {
            for msg_type in 0..64 {
                assert_eq!(
                    netlink_matters(protocol, msg_type),
                    netlink_subject(protocol, msg_type).is_some(),
                    "{protocol}/{msg_type}"
                );
            }
        }
    }

    #[test]
    fn listening_ports_are_read_from_socket_tables() {
        let tcp = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123        0 4242 1 0000000000000000 100 0 0 10 0
   1: 0100007F:9C40 0100007F:1F90 01 00000000:00000000 00:00000000 00000000 10200        0 4243 1 0000000000000000 20 4 30 10 -1
   2: 00000000000000000000000000000000:15B3 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 77 1 0000000000000000 100 0 0 10 0
";
        assert_eq!(
            parse_sockets(tcp, true)
                .map(|socket| (socket.addr, socket.port, socket.uid))
                .collect::<Vec<_>>(),
            [
                (IpAddr::V4(Ipv4Addr::LOCALHOST), 8080, 10123),
                (IpAddr::V6(Ipv6Addr::UNSPECIFIED), 5555, 2000),
            ]
        );
        assert_eq!(
            parse_proc_ip("00000000000000000000000001000000"),
            Some(IpAddr::V6(Ipv6Addr::LOCALHOST))
        );
        assert_eq!(
            parse_proc_ip("0000000000000000FFFF00000100007F"),
            Some(IpAddr::V4(Ipv4Addr::LOCALHOST))
        );
        let udp = "   sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode ref pointer drops
  510: 00000000:14E9 00000000:0000 07 00000000:00000000 00:00000000 00000000 10300        0 99 2 0000000000000000 0
  511: 00000000:0000 00000000:0000 07 00000000:00000000 00:00000000 00000000 10300        0 98 2 0000000000000000 0
";
        assert_eq!(
            parse_sockets(udp, false).collect::<Vec<_>>(),
            [Socket {
                addr: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
                port: 5353,
                uid: 10300,
                inode: 99
            }]
        );

        let mut listeners = Listeners {
            by_port: HashMap::from([(8080, vec![10123])]),
            loaded_at: Some(Instant::now()),
        };
        assert!(listeners.owned_by(8080, 10123));
        assert!(!listeners.owned_by(8080, 10200));
        assert!(!listeners.owned_by(9, 10123));
    }

    #[test]
    fn lookups_and_blocked_names_are_left_in_the_kernel() {
        use bb_common::filter::is_unrecorded_destination;
        for (class, port) in [
            (NET_LOCAL, 53),
            (NET_LOOPBACK, 53),
            (NET_LOOPBACK, 443),
            (NET_LOOPBACK, 80),
        ] {
            assert!(is_unrecorded_destination(class, port), "{class} {port}");
        }
        for (class, port) in [
            (NET_PUBLIC, 53),
            (NET_LOOPBACK, 27042),
            (NET_LOCAL, 443),
            (NET_MULTICAST, 5353),
        ] {
            assert!(!is_unrecorded_destination(class, port), "{class} {port}");
        }
    }

    fn home_and_vpn() -> io::Result<Vec<Subnet>> {
        Ok(vec![
            (Ipv4Addr::new(192, 168, 1, 183).into(), 24),
            (Ipv4Addr::new(100, 92, 4, 7).into(), 16),
            ("fd00:976a::1c".parse::<Ipv6Addr>().unwrap().into(), 64),
        ])
    }

    #[test]
    fn only_private_addresses_on_the_devices_networks_or_link_local_are_near() {
        let mut subnets = Subnets::new(home_and_vpn);
        for near in [
            "192.168.1.1",
            "192.168.1.254",
            "169.254.3.4",
            "fd00:976a::9",
            "fe80::1",
        ] {
            assert!(subnets.may_reach(near.parse().unwrap()), "{near}");
        }
        for far in ["192.168.2.1", "10.0.0.35", "172.16.0.113", "fd00:976b::9"] {
            assert!(!subnets.may_reach(far.parse().unwrap()), "{far}");
        }
    }

    #[test]
    fn a_network_the_device_just_left_still_counts() {
        use std::sync::atomic::{AtomicBool, Ordering};
        static MOVED: AtomicBool = AtomicBool::new(false);
        fn read() -> io::Result<Vec<Subnet>> {
            let net = if MOVED.load(Ordering::Relaxed) {
                [10, 64, 0, 9]
            } else {
                [192, 168, 1, 183]
            };
            Ok(vec![(Ipv4Addr::from(net).into(), 24)])
        }
        let mut subnets = Subnets::new(read);
        assert!(subnets.may_reach("192.168.1.20".parse().unwrap()));
        MOVED.store(true, Ordering::Relaxed);
        subnets.reload();
        assert!(subnets.contain("192.168.1.20".parse().unwrap()));
        assert!(subnets.contain("10.64.0.1".parse().unwrap()));
        assert!(!subnets.contain("172.16.0.1".parse().unwrap()));
    }

    #[test]
    fn every_address_is_near_while_the_networks_cannot_be_read() {
        let mut subnets = Subnets::new(|| Err(io::Error::from(io::ErrorKind::PermissionDenied)));
        assert!(subnets.may_reach("10.0.0.35".parse().unwrap()));
    }

    #[test]
    fn interface_subnets_include_loopback() {
        let nets = interface_subnets().unwrap();
        assert!(nets.contains(&(Ipv4Addr::LOCALHOST.into(), 8)), "{nets:?}");
    }
}
