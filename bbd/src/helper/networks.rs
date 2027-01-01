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

//! Active network transport classification and explicit proxies from `FrameworkHelper`.

use std::{
    collections::{BTreeMap, BTreeSet},
    net::{IpAddr, SocketAddr},
    sync::{atomic::Ordering, mpsc},
    time::{Duration, Instant},
};

use super::Bridge;
use crate::sync::lock;

const MAX_ROWS: usize = 256;
const POLL_BUDGET: Duration = Duration::from_millis(750);

/// Transport class reported by `IConnectivityManager` for an active network.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub(crate) enum NetworkKind {
    Wifi,
    Ethernet,
    Cellular,
    Vpn,
    Other,
}

impl NetworkKind {
    fn parse(text: &str) -> Option<Self> {
        match text {
            "wifi" => Some(Self::Wifi),
            "ethernet" => Some(Self::Ethernet),
            "cellular" => Some(Self::Cellular),
            "vpn" => Some(Self::Vpn),
            "other" => Some(Self::Other),
            _ => None,
        }
    }
}

/// Snapshot of active network interfaces and explicit numeric proxies.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct NetworkSnapshot {
    pub(crate) available: bool,
    pub(crate) interfaces: BTreeMap<String, NetworkKind>,
    pub(crate) proxies: BTreeSet<SocketAddr>,
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Row {
    Status(bool),
    Interface(String, NetworkKind),
    Proxy(SocketAddr),
}

pub(crate) fn parse_row(line: &str) -> Option<Row> {
    let mut fields = line.split('\t');
    match fields.next()? {
        "status" => {
            let value = fields.next()?;
            if fields.next().is_some() {
                return None;
            }
            match value {
                "ok" => Some(Row::Status(true)),
                "unavailable" => Some(Row::Status(false)),
                _ => None,
            }
        }
        "if" => {
            let iface = fields.next()?;
            let kind = NetworkKind::parse(fields.next()?)?;
            if fields.next().is_some() || !valid_iface(iface) {
                return None;
            }
            Some(Row::Interface(iface.to_owned(), kind))
        }
        "proxy" => {
            let ip: IpAddr = fields.next()?.parse().ok()?;
            let port: u16 = fields.next()?.parse().ok()?;
            if fields.next().is_some() || port == 0 {
                return None;
            }
            Some(Row::Proxy(SocketAddr::new(ip, port)))
        }
        _ => None,
    }
}

fn valid_iface(name: &str) -> bool {
    !name.is_empty() && name.len() <= 64 && name.bytes().all(|b| b.is_ascii_graphic())
}

struct Pending {
    id: u64,
    snapshot: NetworkSnapshot,
    rows: usize,
    reply: mpsc::Sender<Option<NetworkSnapshot>>,
}

#[derive(Default)]
pub(super) struct Slot(Option<Pending>);

impl Slot {
    pub(super) fn receive(&mut self, line: &str) {
        let Some((id, body)) = line.split_once(' ') else {
            return;
        };
        let Some(pending) = self
            .0
            .as_mut()
            .filter(|pending| Some(pending.id) == id.parse().ok())
        else {
            return;
        };
        if let Some(row) = body.strip_prefix("row ") {
            if pending.rows < MAX_ROWS {
                pending.rows += 1;
                apply_row(&mut pending.snapshot, row);
            }
            return;
        }
        let result = match body {
            "end" => Some(pending.snapshot.clone()),
            _ if body.starts_with("err ") || body == "err" => None,
            _ => return,
        };
        if let Some(pending) = self.0.take() {
            // The caller may have timed out before the terminal frame arrived.
            let _ = pending.reply.send(result);
        }
    }
}

fn apply_row(snapshot: &mut NetworkSnapshot, line: &str) {
    match parse_row(line) {
        Some(Row::Status(available)) => snapshot.available = available,
        Some(Row::Interface(iface, kind)) => {
            if snapshot.interfaces.get(&iface) != Some(&NetworkKind::Vpn) {
                snapshot.interfaces.insert(iface, kind);
            }
        }
        Some(Row::Proxy(addr)) => {
            snapshot.proxies.insert(addr);
        }
        None => {}
    }
}

impl Bridge {
    pub(crate) fn networks_changed(&self) -> std::sync::Arc<tokio::sync::Notify> {
        self.0.networks_changed.clone()
    }

    /// Arm or disarm ConnectivityManager callbacks in the helper.
    pub(crate) fn set_networks_watch(&self, enabled: bool) {
        let previous = self.0.watch_networks.swap(enabled, Ordering::AcqRel);
        if previous == enabled {
            return;
        }
        let input = {
            let ready = *self.0.ready.borrow();
            if !ready.networks {
                return;
            }
            lock(&self.0.queries).input.clone()
        };
        if let Some(input) = input {
            // Re-sent on helper restart when ready v1 networks arrives.
            let _ = input.send(if enabled {
                "networks watch 1"
            } else {
                "networks watch 0"
            });
        }
    }

    /// Poll the active network snapshot from the helper. Returns `None` if
    /// the helper is unavailable or does not reply within [`POLL_BUDGET`].
    pub(crate) fn poll_networks(&self) -> Option<NetworkSnapshot> {
        if !self.0.ready.borrow().networks {
            return None;
        }
        let (send, receive) = mpsc::channel();
        let (id, input) = {
            let mut queries = lock(&self.0.queries);
            let input = queries.input.clone()?;
            let id = queries.next_id;
            queries.next_id += 1;
            queries.networks.0 = Some(Pending {
                id,
                snapshot: NetworkSnapshot::default(),
                rows: 0,
                reply: send,
            });
            (id, input)
        };
        let start = Instant::now();
        if input.send(&format!("networks {id} poll")).is_err() {
            let mut queries = lock(&self.0.queries);
            if queries.networks.0.as_ref().is_some_and(|p| p.id == id) {
                queries.networks.0 = None;
            }
            return None;
        }
        receive
            .recv_timeout(POLL_BUDGET.saturating_sub(start.elapsed()))
            .ok()?
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol_cases::{self, of};

    #[test]
    fn network_rows_match_shared_protocol_cases() {
        let cases = protocol_cases::networks();
        for case in of(&cases, &["row"]) {
            let row = parse_row(&case.line)
                .unwrap_or_else(|| panic!("expected valid row: {:?}", case.line));
            if let Some(status) = case.get("status") {
                assert_eq!(row, Row::Status(status == "ok"));
            } else if let Some(iface) = case.get("iface") {
                let kind = NetworkKind::parse(case.get("kind").unwrap()).unwrap();
                assert_eq!(row, Row::Interface(iface.to_owned(), kind));
            } else if let Some(proxy) = case.get("proxy") {
                assert_eq!(row, Row::Proxy(proxy.parse().unwrap()));
            } else {
                panic!("unexpected case {:?}", case.line);
            }
        }
        for case in of(&cases, &["row-bad"]) {
            assert_eq!(parse_row(&case.line), None, "accepted {:?}", case.line);
        }
    }

    #[test]
    fn vpn_classification_is_not_overwritten_by_physical_transport() {
        let mut snapshot = NetworkSnapshot::default();
        apply_row(&mut snapshot, "status\tok");
        apply_row(&mut snapshot, "if\twlan0\twifi");
        apply_row(&mut snapshot, "if\ttun0\tvpn");
        apply_row(&mut snapshot, "if\ttun0\twifi");
        apply_row(&mut snapshot, "proxy\t127.0.0.1\t7890");
        assert!(snapshot.available);
        assert_eq!(snapshot.interfaces.get("wlan0"), Some(&NetworkKind::Wifi));
        assert_eq!(snapshot.interfaces.get("tun0"), Some(&NetworkKind::Vpn));
        assert!(
            snapshot
                .proxies
                .contains(&"127.0.0.1:7890".parse().unwrap())
        );
    }
}
