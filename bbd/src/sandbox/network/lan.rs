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

//! Isolates physical local-network subnets, link-local addresses, mDNS, SSDP,
//! and broadcast for sandboxed apps with `nearby_devices` enabled.

use std::{
    collections::BTreeSet,
    sync::{Arc, Mutex},
};

use anyhow::Context as _;
use aya::maps::{HashMap as BpfHashMap, MapData};
use bb_common::ProxyKey;

use super::{
    Listed, TopologySnapshot,
    local::{HitsMap, ProxyMap, proxy_key},
    rules::LanTargetState,
};
use crate::{
    clock,
    log::{Limited, Policy, SANDBOX_INTERVAL},
    sandbox::{Effect, Entry, Resumed, Status, items::Settings},
    sandbox_item::{Item, Mode},
    sync::lock,
};

struct Maps {
    uids: Box<dyn Listed>,
    held_uids: BTreeSet<u32>,
    proxy: Box<dyn ProxyMap>,
    held_proxy: BTreeSet<ProxyKey>,
    hits: Box<dyn HitsMap>,
}

impl Maps {
    fn take(ebpf: &mut aya::Ebpf) -> anyhow::Result<Self> {
        let mut take_map = |name: &str| {
            ebpf.take_map(name)
                .with_context(|| format!("{name} map missing"))
        };
        let uids: BpfHashMap<MapData, u32, u32> = BpfHashMap::try_from(take_map("LAN_UIDS")?)?;
        let proxy: BpfHashMap<MapData, [u8; 20], u32> =
            BpfHashMap::try_from(take_map("LAN_PROXY")?)?;
        let hits: BpfHashMap<MapData, u32, u64> = BpfHashMap::try_from(take_map("LAN_HITS")?)?;
        Ok(Self::from_boxes(
            Box::new(uids),
            Box::new(proxy),
            Box::new(hits),
        ))
    }

    fn from_boxes(uids: Box<dyn Listed>, proxy: Box<dyn ProxyMap>, hits: Box<dyn HitsMap>) -> Self {
        Self {
            uids,
            held_uids: BTreeSet::new(),
            proxy,
            held_proxy: BTreeSet::new(),
            hits,
        }
    }

    fn keep_uids(&mut self, wanted: &BTreeSet<u32>) -> anyhow::Result<()> {
        for uid in &self.held_uids - wanted {
            self.uids.remove(uid)?;
            self.held_uids.remove(&uid);
        }
        Ok(())
    }

    fn hold_uids(&mut self, wanted: &BTreeSet<u32>) -> anyhow::Result<()> {
        self.keep_uids(wanted)?;
        for uid in wanted - &self.held_uids {
            self.uids.insert(uid)?;
            self.held_uids.insert(uid);
        }
        Ok(())
    }

    fn hold_proxies(&mut self, wanted: &BTreeSet<ProxyKey>) -> anyhow::Result<()> {
        for key in &self.held_proxy - wanted {
            self.proxy.remove(key)?;
            self.held_proxy.remove(&key);
        }
        for key in wanted - &self.held_proxy {
            self.proxy.insert(key)?;
            self.held_proxy.insert(key);
        }
        Ok(())
    }
}

/// The effect that blocks direct LAN peers and discovery for apps with
/// `nearby_devices` on.
pub struct LanFilter {
    maps: Option<Maps>,
    /// Sandboxed uids with `nearby_devices` on.
    monitored: BTreeSet<u32>,
    /// Latest merged live network topology.
    topology: TopologySnapshot,
    /// Shared target rules read by [`super::Network`] to render `:bb_lan`.
    targets: Arc<Mutex<LanTargetState>>,
    retry_pending: bool,
    errors: Limited,
}

impl LanFilter {
    pub fn start(ebpf: &mut aya::Ebpf, targets: Arc<Mutex<LanTargetState>>) -> Self {
        let maps = Maps::take(ebpf)
            .inspect_err(|e| {
                eprintln!("bbd: warning: local network isolation is unavailable: {e:#}");
            })
            .ok();
        Self::with(maps, targets)
    }

    pub fn unavailable(targets: Arc<Mutex<LanTargetState>>) -> Self {
        Self::with(None, targets)
    }

    fn with(maps: Option<Maps>, targets: Arc<Mutex<LanTargetState>>) -> Self {
        Self {
            maps,
            monitored: BTreeSet::new(),
            topology: TopologySnapshot::default(),
            targets,
            retry_pending: false,
            errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
        }
    }

    fn isolates_lan(items: &Settings) -> bool {
        items.mode(Item::NearbyDevices) == Mode::On
    }

    fn set(&mut self, uid: u32, active: bool) {
        let changed = if active {
            self.monitored.insert(uid)
        } else {
            self.monitored.remove(&uid)
        };
        if changed {
            self.apply();
        }
    }

    fn apply(&mut self) {
        self.retry_pending = false;
        if let Err(e) = self.try_apply() {
            self.retry_pending = true;
            self.errors.log(format_args!(
                "bbd: sandbox: updating local network filter: {e:#}"
            ));
        }
        self.publish_targets();
    }

    fn try_apply(&mut self) -> anyhow::Result<()> {
        let active = self.has_lan_targets();
        let Some(maps) = &mut self.maps else {
            return Ok(());
        };
        maps.keep_uids(&self.monitored)?;
        let proxies: BTreeSet<ProxyKey> = self
            .topology
            .lan_proxies
            .iter()
            .copied()
            .map(proxy_key)
            .collect();
        maps.hold_proxies(&proxies)?;
        if active {
            maps.hold_uids(&self.monitored)
        } else {
            maps.hold_uids(&BTreeSet::new())
        }
    }

    fn has_lan_targets(&self) -> bool {
        self.maps.is_some()
            && !self.monitored.is_empty()
            && self.topology.complete
            && !self.topology.lan_interfaces.is_empty()
    }

    fn publish_targets(&self) {
        let active = self.has_lan_targets();
        let mut shared = lock(&self.targets);
        let next_ifaces = if active {
            self.topology.lan_interfaces.clone()
        } else {
            BTreeSet::new()
        };
        let next_prefixes = if active {
            self.topology.lan_prefixes.clone()
        } else {
            Vec::new()
        };
        if shared.active != active
            || shared.interfaces != next_ifaces
            || shared.prefixes != next_prefixes
        {
            shared.active = active;
            shared.interfaces = next_ifaces;
            shared.prefixes = next_prefixes;
            shared.version = shared.version.wrapping_add(1);
        }
    }

    fn enforces(&self, uid: u32) -> bool {
        self.topology.complete
            && self
                .maps
                .as_ref()
                .is_some_and(|maps| maps.held_uids.contains(&uid))
    }
}

impl Effect for LanFilter {
    fn name(&self) -> &'static str {
        "local network"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.set(entry.uid, Self::isolates_lan(items));
        Ok(())
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.forget(entry.uid);
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        _: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        self.set(entry.uid, Self::isolates_lan(after));
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        self.monitored = apps
            .iter()
            .filter(|app| Self::isolates_lan(&app.items))
            .map(|app| app.entry.uid)
            .collect();
        self.apply();
    }

    fn forget(&mut self, uid: u32) {
        self.set(uid, false);
    }

    fn needs_topology(&self) -> bool {
        !self.monitored.is_empty()
    }

    fn topology_changed(&mut self, snapshot: &TopologySnapshot) {
        if &self.topology != snapshot {
            self.topology = snapshot.clone();
            self.apply();
        }
    }

    fn network_retry_pending(&self) -> bool {
        self.retry_pending
    }

    fn retry_network(&mut self) {
        self.apply();
    }

    fn drain_hits(&mut self) -> Vec<(u32, Item, i64)> {
        let Some(maps) = &mut self.maps else {
            return Vec::new();
        };
        let raw = maps.hits.drain();
        if raw.is_empty() {
            return Vec::new();
        }
        let wall = clock::now();
        let mono = clock::clock_ns(libc::CLOCK_MONOTONIC) as u64;
        raw.into_iter()
            .map(|(uid, at_ns)| {
                let age_secs = (mono.saturating_sub(at_ns) / 1_000_000_000) as i64;
                (uid, Item::NearbyDevices, wall.saturating_sub(age_secs))
            })
            .collect()
    }

    fn report(&self, status: &mut Status) {
        if self.monitored.is_empty() {
            return;
        }
        // On a device with no physical Wi-Fi/Ethernet active and complete
        // topology, there is no local network to block.
        if self.topology.complete && self.topology.lan_interfaces.is_empty() {
            return;
        }
        for &uid in &self.monitored {
            status.lan_filter.insert(uid, self.enforces(uid));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        sandbox::network::topology::LanPrefix,
        test_sync::{Rc, RefCell},
    };

    #[derive(Default)]
    struct Kernel {
        uids: BTreeSet<u32>,
        proxy: BTreeSet<ProxyKey>,
        hits: Vec<(u32, u64)>,
    }

    #[derive(Clone, Default)]
    struct Fake(Rc<RefCell<Kernel>>);

    impl Listed for Fake {
        fn insert(&mut self, id: u32) -> anyhow::Result<()> {
            self.0.borrow_mut().uids.insert(id);
            Ok(())
        }
        fn contains(&self, id: u32) -> anyhow::Result<bool> {
            Ok(self.0.borrow().uids.contains(&id))
        }
        fn remove(&mut self, id: u32) -> anyhow::Result<()> {
            self.0.borrow_mut().uids.remove(&id);
            Ok(())
        }
    }

    impl ProxyMap for Fake {
        fn insert(&mut self, key: ProxyKey) -> anyhow::Result<()> {
            self.0.borrow_mut().proxy.insert(key);
            Ok(())
        }
        fn remove(&mut self, key: ProxyKey) -> anyhow::Result<()> {
            self.0.borrow_mut().proxy.remove(&key);
            Ok(())
        }
    }

    impl HitsMap for Fake {
        fn drain(&mut self) -> Vec<(u32, u64)> {
            std::mem::take(&mut self.0.borrow_mut().hits)
        }
    }

    fn wifi_topology() -> TopologySnapshot {
        TopologySnapshot {
            complete: true,
            lan_interfaces: BTreeSet::from(["wlan0".into()]),
            lan_prefixes: vec![LanPrefix {
                iface: "wlan0".into(),
                network: "192.168.1.0".parse().unwrap(),
                prefix: 24,
            }],
            loopback_proxies: BTreeSet::new(),
            lan_proxies: BTreeSet::from(["192.168.1.5:8080".parse().unwrap()]),
        }
    }

    #[test]
    fn publishes_lan_targets_and_proxies_on_wifi_and_clears_when_left() {
        let fake = Fake::default();
        let targets = Arc::new(Mutex::new(LanTargetState::default()));
        let maps = Maps::from_boxes(
            Box::new(fake.clone()),
            Box::new(fake.clone()),
            Box::new(fake.clone()),
        );
        let mut effect = LanFilter::with(Some(maps), targets.clone());

        effect.set(10100, true);
        assert!(effect.needs_topology());
        // Incomplete topology reports not-in-force and publishes no rules.
        let mut status = Status::default();
        effect.report(&mut status);
        assert_eq!(status.lan_filter.get(&10100), Some(&false));
        assert!(!lock(&targets).active);

        // Wi-Fi comes up.
        effect.topology_changed(&wifi_topology());
        assert!(lock(&targets).active);
        assert!(fake.0.borrow().uids.contains(&10100));
        assert!(
            fake.0
                .borrow()
                .proxy
                .contains(&proxy_key("192.168.1.5:8080".parse().unwrap()))
        );
        let mut status = Status::default();
        effect.report(&mut status);
        assert_eq!(status.lan_filter.get(&10100), Some(&true));

        // Drain a hit -> NearbyDevices.
        let now_mono = clock::clock_ns(libc::CLOCK_MONOTONIC) as u64;
        fake.0.borrow_mut().hits.push((10100, now_mono));
        let hits = effect.drain_hits();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].0, 10100);
        assert_eq!(hits[0].1, Item::NearbyDevices);

        // Leaving Wi-Fi (cellular only, complete topology with no LAN interfaces).
        effect.topology_changed(&TopologySnapshot {
            complete: true,
            ..TopologySnapshot::default()
        });
        assert!(!lock(&targets).active);
        assert!(fake.0.borrow().uids.is_empty());
        let mut status = Status::default();
        effect.report(&mut status);
        assert!(status.lan_filter.is_empty());
    }
}
