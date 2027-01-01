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

//! Keeps isolated apps with `installed_apps` enabled from connecting to TCP
//! services listening on loopback that belong to hidden third-party apps.
//!
//! System services, system apps, the caller's own UID, apps allowed through
//! `installed_apps=allow:<pkg>`, and explicit numeric loopback proxies stay
//! reachable. `adbd` continues to be governed separately by `DebugState`.

use std::{
    collections::{BTreeMap, BTreeSet},
    io,
    net::{IpAddr, SocketAddr},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

use anyhow::Context as _;
use aya::maps::{HashMap as BpfHashMap, MapData, MapError};
use bb_common::{
    FIRST_APPLICATION_UID, LocalAllowKey, LocalServiceKey, PER_USER_RANGE, ProxyKey,
    filter::ipv4_mapped,
};

use super::{Listed, TopologySnapshot};
use crate::{
    clock,
    log::{Limited, Policy, SANDBOX_INTERVAL},
    net::{Socket, listening},
    packages::{Packages, app_id_of, user_of},
    sandbox::{Effect, Entry, Resumed, Status, items::Settings},
    sandbox_item::{Item, Mode},
};

/// Key for the `LOCAL_WATCH` flag map.
const WATCH_KEY: u32 = 0;

pub trait ServiceMap: Send {
    fn insert(&mut self, key: LocalServiceKey, owner_uid: u32) -> anyhow::Result<()>;
    fn remove(&mut self, key: LocalServiceKey) -> anyhow::Result<()>;
}

pub trait AllowMap: Send {
    fn insert(&mut self, key: LocalAllowKey) -> anyhow::Result<()>;
    fn remove(&mut self, key: LocalAllowKey) -> anyhow::Result<()>;
}

pub trait ProxyMap: Send {
    fn insert(&mut self, key: ProxyKey) -> anyhow::Result<()>;
    fn remove(&mut self, key: ProxyKey) -> anyhow::Result<()>;
}

pub trait HitsMap: Send {
    fn drain(&mut self) -> Vec<(u32, u64)>;
}

impl ServiceMap for BpfHashMap<MapData, [u8; 20], u32> {
    fn insert(&mut self, key: LocalServiceKey, owner_uid: u32) -> anyhow::Result<()> {
        BpfHashMap::insert(self, &key.to_bytes(), &owner_uid, 0).context("listing local service")
    }

    fn remove(&mut self, key: LocalServiceKey) -> anyhow::Result<()> {
        let bytes = key.to_bytes();
        if matches!(self.get(&bytes, 0), Err(MapError::KeyNotFound)) {
            return Ok(());
        }
        BpfHashMap::remove(self, &bytes).context("removing local service")
    }
}

impl AllowMap for BpfHashMap<MapData, [u8; 8], u32> {
    fn insert(&mut self, key: LocalAllowKey) -> anyhow::Result<()> {
        BpfHashMap::insert(self, &key.to_bytes(), &1, 0).context("listing allowed local peer")
    }

    fn remove(&mut self, key: LocalAllowKey) -> anyhow::Result<()> {
        let bytes = key.to_bytes();
        if matches!(self.get(&bytes, 0), Err(MapError::KeyNotFound)) {
            return Ok(());
        }
        BpfHashMap::remove(self, &bytes).context("removing allowed local peer")
    }
}

impl ProxyMap for BpfHashMap<MapData, [u8; 20], u32> {
    fn insert(&mut self, key: ProxyKey) -> anyhow::Result<()> {
        BpfHashMap::insert(self, &key.to_bytes(), &1, 0).context("listing loopback proxy")
    }

    fn remove(&mut self, key: ProxyKey) -> anyhow::Result<()> {
        let bytes = key.to_bytes();
        if matches!(self.get(&bytes, 0), Err(MapError::KeyNotFound)) {
            return Ok(());
        }
        BpfHashMap::remove(self, &bytes).context("removing loopback proxy")
    }
}

impl HitsMap for BpfHashMap<MapData, u32, u64> {
    fn drain(&mut self) -> Vec<(u32, u64)> {
        let entries: Vec<(u32, u64)> = self.iter().filter_map(Result::ok).collect();
        for &(uid, _) in &entries {
            // Entry may already be replaced or removed concurrently.
            let _ = self.remove(&uid);
        }
        entries
    }
}

pub(crate) fn ip_to_bytes(ip: IpAddr) -> [u8; 16] {
    match ip.to_canonical() {
        IpAddr::V4(v4) => ipv4_mapped(v4.octets()),
        IpAddr::V6(v6) => v6.octets(),
    }
}

pub(crate) fn proxy_key(addr: SocketAddr) -> ProxyKey {
    ProxyKey {
        port: u32::from(addr.port()),
        addr: ip_to_bytes(addr.ip()),
    }
}

fn service_key(addr: IpAddr, port: u16) -> LocalServiceKey {
    LocalServiceKey {
        port: u32::from(port),
        addr: ip_to_bytes(addr),
    }
}

struct Maps {
    uids: Box<dyn Listed>,
    held_uids: BTreeSet<u32>,
    watch: Box<dyn Listed>,
    watching: bool,
    services: Box<dyn ServiceMap>,
    held_services: BTreeMap<LocalServiceKey, u32>,
    allow: Box<dyn AllowMap>,
    held_allow: BTreeSet<LocalAllowKey>,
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
        let uids: BpfHashMap<MapData, u32, u32> = BpfHashMap::try_from(take_map("LOCAL_UIDS")?)?;
        let watch: BpfHashMap<MapData, u32, u32> = BpfHashMap::try_from(take_map("LOCAL_WATCH")?)?;
        let services: BpfHashMap<MapData, [u8; 20], u32> =
            BpfHashMap::try_from(take_map("LOCAL_SERVICES")?)?;
        let allow: BpfHashMap<MapData, [u8; 8], u32> =
            BpfHashMap::try_from(take_map("LOCAL_ALLOW")?)?;
        let proxy: BpfHashMap<MapData, [u8; 20], u32> =
            BpfHashMap::try_from(take_map("LOCAL_PROXY")?)?;
        let hits: BpfHashMap<MapData, u32, u64> = BpfHashMap::try_from(take_map("LOCAL_HITS")?)?;
        Ok(Self::from_boxes(
            Box::new(uids),
            Box::new(watch),
            Box::new(services),
            Box::new(allow),
            Box::new(proxy),
            Box::new(hits),
        ))
    }

    fn from_boxes(
        uids: Box<dyn Listed>,
        watch: Box<dyn Listed>,
        services: Box<dyn ServiceMap>,
        allow: Box<dyn AllowMap>,
        proxy: Box<dyn ProxyMap>,
        hits: Box<dyn HitsMap>,
    ) -> Self {
        Self {
            uids,
            held_uids: BTreeSet::new(),
            watch,
            watching: false,
            services,
            held_services: BTreeMap::new(),
            allow,
            held_allow: BTreeSet::new(),
            proxy,
            held_proxy: BTreeSet::new(),
            hits,
        }
    }

    fn sync_watch(&mut self, active: bool) -> anyhow::Result<()> {
        if active == self.watching {
            return Ok(());
        }
        if active {
            self.watch.insert(WATCH_KEY)?;
        } else {
            self.watch.remove(WATCH_KEY)?;
        }
        self.watching = active;
        Ok(())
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

    fn hold_services(&mut self, wanted: &BTreeMap<LocalServiceKey, u32>) -> anyhow::Result<()> {
        let remove: Vec<LocalServiceKey> = self
            .held_services
            .keys()
            .filter(|key| !wanted.contains_key(*key))
            .copied()
            .collect();
        for key in remove {
            self.services.remove(key)?;
            self.held_services.remove(&key);
        }
        for (&key, &owner) in wanted {
            if self.held_services.get(&key) != Some(&owner) {
                self.services.insert(key, owner)?;
                self.held_services.insert(key, owner);
            }
        }
        Ok(())
    }

    fn hold_allow(&mut self, wanted: &BTreeSet<LocalAllowKey>) -> anyhow::Result<()> {
        for key in &self.held_allow - wanted {
            self.allow.remove(key)?;
            self.held_allow.remove(&key);
        }
        for key in wanted - &self.held_allow {
            self.allow.insert(key)?;
            self.held_allow.insert(key);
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

/// The effect that isolates hidden third-party apps' loopback TCP services.
pub struct LocalServices {
    maps: Option<Maps>,
    find: fn() -> io::Result<Vec<Socket>>,
    packages: Packages,
    /// Sandboxed uids with `installed_apps` active -> allowed package names.
    monitored: BTreeMap<u32, BTreeSet<String>>,
    /// Loopback-reachable third-party TCP listeners, or `None` when unreadable.
    open: Option<BTreeMap<LocalServiceKey, u32>>,
    /// Explicit numeric loopback proxies allowed for every monitored app.
    proxies: BTreeSet<ProxyKey>,
    watched: bool,
    needed: Arc<AtomicBool>,
    look_again: bool,
    errors: Limited,
}

impl LocalServices {
    pub fn start(
        ebpf: &mut aya::Ebpf,
        packages_list: &str,
        watched: bool,
        needed: Arc<AtomicBool>,
    ) -> Self {
        let maps = Maps::take(ebpf)
            .inspect_err(|e| {
                eprintln!("bbd: warning: hidden local services are not isolated: {e:#}");
            })
            .ok();
        Self::with(
            maps,
            listening,
            Packages::new(packages_list),
            watched,
            needed,
        )
    }

    pub fn unavailable(packages_list: &str, watched: bool, needed: Arc<AtomicBool>) -> Self {
        Self::with(
            None,
            listening,
            Packages::new(packages_list),
            watched,
            needed,
        )
    }

    fn with(
        maps: Option<Maps>,
        find: fn() -> io::Result<Vec<Socket>>,
        packages: Packages,
        watched: bool,
        needed: Arc<AtomicBool>,
    ) -> Self {
        Self {
            maps,
            find,
            packages,
            monitored: BTreeMap::new(),
            open: Some(BTreeMap::new()),
            proxies: BTreeSet::new(),
            watched,
            needed,
            look_again: false,
            errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
        }
    }

    fn allowed_packages(items: &Settings) -> Option<BTreeSet<String>> {
        match items.mode(Item::InstalledApps) {
            Mode::On => Some(BTreeSet::new()),
            Mode::Allow(apps) => Some(apps.names().split('+').map(str::to_owned).collect()),
            _ => None,
        }
    }

    fn set(&mut self, uid: u32, allowed: Option<BTreeSet<String>>) {
        let was_empty = self.monitored.is_empty();
        let changed = match allowed {
            Some(pkgs) => self.monitored.insert(uid, pkgs).as_ref() != Some(&self.monitored[&uid]),
            None => self.monitored.remove(&uid).is_some(),
        };
        if !changed {
            return;
        }
        if was_empty && !self.monitored.is_empty() {
            self.look();
        } else {
            self.apply();
        }
    }

    fn look(&mut self) {
        self.look_again = !self.watched && !self.monitored.is_empty();
        if self.monitored.is_empty() {
            self.open = Some(BTreeMap::new());
            self.apply();
            return;
        }
        if self.packages.is_empty() {
            self.packages.refresh();
        }
        if self.packages.is_empty() {
            self.open = None;
            self.look_again = true;
            self.apply();
            return;
        }
        self.open = (self.find)()
            .inspect_err(|e| {
                self.errors.log(format_args!(
                    "bbd: sandbox: reading local TCP listeners: {e}"
                ));
            })
            .ok()
            .map(|sockets| self.classify_listeners(sockets));
        self.look_again |= self.open.is_none();
        self.apply();
    }

    fn classify_listeners(&mut self, sockets: Vec<Socket>) -> BTreeMap<LocalServiceKey, u32> {
        let mut by_key: BTreeMap<LocalServiceKey, Option<u32>> = BTreeMap::new();
        for socket in sockets {
            let app_id = app_id_of(socket.uid);
            if app_id < FIRST_APPLICATION_UID || self.packages.is_system(app_id) {
                continue;
            }
            if !socket.addr.is_loopback() && !socket.addr.is_unspecified() {
                continue;
            }
            let key = service_key(socket.addr, socket.port);
            by_key
                .entry(key)
                .and_modify(|owner| {
                    // Omit ambiguous multi-owner endpoints rather than risking blocking self.
                    if *owner != Some(socket.uid) {
                        *owner = None;
                    }
                })
                .or_insert(Some(socket.uid));
        }
        by_key
            .into_iter()
            .filter_map(|(key, owner)| Some((key, owner?)))
            .collect()
    }

    fn resolve_allow(&mut self) -> BTreeSet<LocalAllowKey> {
        let mut allow = BTreeSet::new();
        for (&caller_uid, names) in &self.monitored {
            let user = user_of(caller_uid);
            for name in names {
                if let Some(app_id) = self.packages.app_id_of(name) {
                    let owner_uid = user * PER_USER_RANGE + app_id;
                    if owner_uid != caller_uid {
                        allow.insert(LocalAllowKey {
                            caller_uid,
                            owner_uid,
                        });
                    }
                }
            }
        }
        allow
    }

    fn apply(&mut self) {
        if let Err(e) = self.try_apply() {
            self.look_again = true;
            self.errors.log(format_args!(
                "bbd: sandbox: isolating hidden local services: {e:#}"
            ));
        }
        let open = match &self.open {
            Some(open) => !open.is_empty(),
            None => self.needed.load(Ordering::Relaxed),
        };
        let needed = self.maps.is_some() && open && !self.monitored.is_empty();
        self.needed.store(needed, Ordering::Relaxed);
    }

    fn try_apply(&mut self) -> anyhow::Result<()> {
        let allow = self.resolve_allow();
        let wanted_uids: BTreeSet<u32> = self.monitored.keys().copied().collect();
        let Some(maps) = &mut self.maps else {
            return Ok(());
        };
        maps.sync_watch(!wanted_uids.is_empty())?;
        // Remove retired UIDs before touching anything else.
        maps.keep_uids(&wanted_uids)?;
        maps.hold_proxies(&self.proxies)?;
        maps.hold_allow(&allow)?;
        let Some(open) = &self.open else {
            return Ok(());
        };
        maps.hold_services(open)?;
        if open.is_empty() {
            maps.hold_uids(&BTreeSet::new())
        } else {
            maps.hold_uids(&wanted_uids)
        }
    }

    fn refuses(&self, open: &BTreeMap<LocalServiceKey, u32>, uid: u32) -> bool {
        self.maps.as_ref().is_some_and(|maps| {
            maps.held_uids.contains(&uid)
                && open
                    .iter()
                    .all(|(k, v)| maps.held_services.get(k) == Some(v))
        })
    }
}

impl Effect for LocalServices {
    fn name(&self) -> &'static str {
        "local services"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.set(entry.uid, Self::allowed_packages(items));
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
        self.set(entry.uid, Self::allowed_packages(after));
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        self.monitored = apps
            .iter()
            .filter_map(|app| Some((app.entry.uid, Self::allowed_packages(&app.items)?)))
            .collect();
        self.look();
    }

    fn watches_package_updates(&self) -> bool {
        !self.monitored.is_empty()
    }

    fn packages_updated(&mut self, _: &BTreeSet<u32>) {
        self.packages.refresh();
        self.look();
    }

    fn forget(&mut self, uid: u32) {
        self.set(uid, None);
    }

    fn listeners_changed(&mut self) {
        self.look();
        // The tracepoint fires just before the socket appears in /proc/net/tcp.
        self.look_again |= !self.monitored.is_empty();
    }

    fn needs_topology(&self) -> bool {
        !self.monitored.is_empty()
    }

    fn topology_changed(&mut self, snapshot: &TopologySnapshot) {
        let next: BTreeSet<ProxyKey> = snapshot
            .loopback_proxies
            .iter()
            .copied()
            .map(proxy_key)
            .collect();
        if next != self.proxies {
            self.proxies = next;
            self.apply();
        }
    }

    fn network_retry_pending(&self) -> bool {
        self.look_again
    }

    fn retry_network(&mut self) {
        self.look();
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
                (uid, Item::InstalledApps, wall.saturating_sub(age_secs))
            })
            .collect()
    }

    fn report(&self, status: &mut Status) {
        let refused = |uid: u32| match &self.open {
            Some(open) if open.is_empty() => None,
            Some(open) => Some((uid, self.refuses(open, uid))),
            None => Some((uid, false)),
        };
        status
            .local_services
            .extend(self.monitored.keys().filter_map(|&uid| refused(uid)));
    }
}

#[cfg(test)]
mod tests {
    use std::net::Ipv4Addr;

    use super::*;
    use crate::test_sync::{Rc, RefCell};

    #[derive(Default)]
    struct Kernel {
        uids: BTreeSet<u32>,
        watch: BTreeSet<u32>,
        services: BTreeMap<LocalServiceKey, u32>,
        allow: BTreeSet<LocalAllowKey>,
        proxy: BTreeSet<ProxyKey>,
        hits: Vec<(u32, u64)>,
        fails: bool,
    }

    #[derive(Clone, Default)]
    struct Fake(Rc<RefCell<Kernel>>);

    struct FakeWatch(Rc<RefCell<Kernel>>);

    impl Listed for Fake {
        fn insert(&mut self, id: u32) -> anyhow::Result<()> {
            let mut k = self.0.borrow_mut();
            anyhow::ensure!(!k.fails, "full");
            k.uids.insert(id);
            Ok(())
        }
        fn contains(&self, id: u32) -> anyhow::Result<bool> {
            Ok(self.0.borrow().uids.contains(&id))
        }
        fn remove(&mut self, id: u32) -> anyhow::Result<()> {
            let mut k = self.0.borrow_mut();
            anyhow::ensure!(!k.fails, "busy");
            k.uids.remove(&id);
            Ok(())
        }
    }

    impl Listed for FakeWatch {
        fn insert(&mut self, id: u32) -> anyhow::Result<()> {
            self.0.borrow_mut().watch.insert(id);
            Ok(())
        }
        fn contains(&self, id: u32) -> anyhow::Result<bool> {
            Ok(self.0.borrow().watch.contains(&id))
        }
        fn remove(&mut self, id: u32) -> anyhow::Result<()> {
            self.0.borrow_mut().watch.remove(&id);
            Ok(())
        }
    }

    impl ServiceMap for Fake {
        fn insert(&mut self, key: LocalServiceKey, owner_uid: u32) -> anyhow::Result<()> {
            let mut k = self.0.borrow_mut();
            anyhow::ensure!(!k.fails, "full");
            k.services.insert(key, owner_uid);
            Ok(())
        }
        fn remove(&mut self, key: LocalServiceKey) -> anyhow::Result<()> {
            let mut k = self.0.borrow_mut();
            anyhow::ensure!(!k.fails, "busy");
            k.services.remove(&key);
            Ok(())
        }
    }

    impl AllowMap for Fake {
        fn insert(&mut self, key: LocalAllowKey) -> anyhow::Result<()> {
            self.0.borrow_mut().allow.insert(key);
            Ok(())
        }
        fn remove(&mut self, key: LocalAllowKey) -> anyhow::Result<()> {
            self.0.borrow_mut().allow.remove(&key);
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

    fn packages_fixture(name: &str) -> (std::path::PathBuf, Packages) {
        let dir = std::env::temp_dir().join(format!("bbd-local-svc-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("packages.list");
        std::fs::write(
            &file,
            "com.android.systemapp 10050 0 /data/user/0/com.android.systemapp platform:privapp:targetSdkVersion=35:partition=system none 0 1\n\
             com.example.caller 10100 0 /data/user/0/com.example.caller default:targetSdkVersion=35 none 0 1\n\
             com.example.hidden 10200 0 /data/user/0/com.example.hidden default:targetSdkVersion=35 none 0 1\n\
             com.example.visible 10300 0 /data/user/0/com.example.visible default:targetSdkVersion=35 none 0 1\n",
        )
        .unwrap();
        let pkgs = Packages::new(file.to_str().unwrap());
        (dir, pkgs)
    }

    fn fixture(
        name: &str,
        find: fn() -> io::Result<Vec<Socket>>,
    ) -> (std::path::PathBuf, Fake, Arc<AtomicBool>, LocalServices) {
        let (dir, pkgs) = packages_fixture(name);
        let fake = Fake::default();
        let needed = Arc::new(AtomicBool::new(false));
        let maps = Maps::from_boxes(
            Box::new(fake.clone()),
            Box::new(FakeWatch(fake.0.clone())),
            Box::new(fake.clone()),
            Box::new(fake.clone()),
            Box::new(fake.clone()),
            Box::new(fake.clone()),
        );
        let effect = LocalServices::with(Some(maps), find, pkgs, true, needed.clone());
        (dir, fake, needed, effect)
    }

    #[test]
    fn isolates_third_party_loopback_listeners_and_skips_system_and_non_loopback() {
        let find = || {
            Ok(vec![
                // System daemon
                Socket {
                    addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
                    port: 5555,
                    uid: 2000,
                    inode: 1,
                },
                // System app (privapp)
                Socket {
                    addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
                    port: 8000,
                    uid: 10050,
                    inode: 2,
                },
                // Third-party hidden app on 127.0.0.1
                Socket {
                    addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
                    port: 7890,
                    uid: 10200,
                    inode: 3,
                },
                // Third-party hidden app on 0.0.0.0
                Socket {
                    addr: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
                    port: 9090,
                    uid: 10200,
                    inode: 4,
                },
                // Non-loopback-only listener (e.g. Wi-Fi IP)
                Socket {
                    addr: IpAddr::V4(Ipv4Addr::new(192, 168, 1, 5)),
                    port: 8080,
                    uid: 10200,
                    inode: 5,
                },
            ])
        };
        let (dir, fake, needed, mut effect) = fixture("classify", find);
        assert!(!needed.load(Ordering::Relaxed));
        assert!(!effect.needs_topology());

        effect.set(10100, Some(BTreeSet::from(["com.example.visible".into()])));
        assert!(needed.load(Ordering::Relaxed));
        assert!(effect.needs_topology());
        assert!(fake.0.borrow().watch.contains(&WATCH_KEY));
        assert!(fake.0.borrow().uids.contains(&10100));
        assert_eq!(fake.0.borrow().services.len(), 2);
        assert_eq!(
            fake.0
                .borrow()
                .services
                .get(&service_key(IpAddr::V4(Ipv4Addr::LOCALHOST), 7890)),
            Some(&10200)
        );
        assert_eq!(
            fake.0
                .borrow()
                .services
                .get(&service_key(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 9090)),
            Some(&10200)
        );
        assert!(fake.0.borrow().allow.contains(&LocalAllowKey {
            caller_uid: 10100,
            owner_uid: 10300,
        }));

        // Removing the app clears watch, uids, and needed flag.
        effect.forget(10100);
        assert!(!needed.load(Ordering::Relaxed));
        assert!(!effect.needs_topology());
        assert!(fake.0.borrow().watch.is_empty());
        assert!(fake.0.borrow().uids.is_empty());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn exempts_loopback_proxies_and_drains_refusal_hits() {
        let find = || {
            Ok(vec![Socket {
                addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
                port: 7890,
                uid: 10200,
                inode: 3,
            }])
        };
        let (dir, fake, _, mut effect) = fixture("proxy-hits", find);
        effect.set(10100, Some(BTreeSet::new()));

        let mut topo = TopologySnapshot::default();
        topo.loopback_proxies
            .insert("127.0.0.1:7890".parse().unwrap());
        effect.topology_changed(&topo);
        assert!(
            fake.0
                .borrow()
                .proxy
                .contains(&proxy_key("127.0.0.1:7890".parse().unwrap()))
        );

        let now_mono = clock::clock_ns(libc::CLOCK_MONOTONIC) as u64;
        fake.0.borrow_mut().hits.push((10100, now_mono));
        let hits = effect.drain_hits();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].0, 10100);
        assert_eq!(hits[0].1, Item::InstalledApps);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
