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

//! The network kept from a sandboxed app.
//!
//! The kernel's packet filter refuses what the sockets of the app's uid
//! send, for IPv4 and IPv6 alike. The `OUTPUT` chain jumps first to a chain
//! of the sandbox's own, whose last rule asks an eBPF program
//! (`network_refused` in bb-ebpf, pinned for the rule to name) whether the
//! packet's socket belongs to a uid listed in a map, and has a match
//! refused: with a TCP reset, or an ICMP error for anything else, so that
//! a connection fails at once rather than timing out. What the app sends
//! to the device itself, over the loopback interface, is left alone: apps
//! talk to their own processes that way. Only the ports of adbd are refused
//! there, to the apps USB debugging is hidden from (`adb_refused`,
//! `device::ports`).
//!
//! The uid of a socket is that of the process that made it, whichever
//! process sends on it later, and the filter is asked for every packet: a
//! change takes effect on the connections the app already has, and none of
//! its processes needs to be ended.
//!
//! One map lookup, whatever the number of apps: a rule for
//! each uid would be gone through, for every packet of every app, up to
//! the last. With no app kept from the network the chains and the jump
//! are removed, and the packets of the device pass no rule of the sandbox.
//! Taking the network from an app, or giving it back, changes the map
//! only; the rules are written when the first app is listed and removed
//! with the last.
//!
//! The rules stay when the daemon stops or dies, with the program and the
//! map they hold on to, and the daemon that starts next has them name its
//! own program, with the uids of the database. They are not kept across
//! a restart of the device: until the daemon has started, an app has the
//! network.
//!
//! netd, which owns the other chains `OUTPUT` jumps to, adds and removes
//! only its own jumps, also when it starts again.
//!
//! The rules are about the app's own sockets. A name it looks up through
//! the system's resolver is looked up by netd, on a socket of netd's own
//! uid, which they do not match: the resolver is taken from the app with
//! the network, and given back with it.

pub mod lan;
pub mod local;
mod rules;
#[cfg(test)]
mod tests;
pub mod topology;

pub use lan::LanFilter;
pub use local::LocalServices;
pub use rules::LanTargetState;
pub use topology::{RtnetlinkWatch, TopologySnapshot, merge_topology, read_interface_addrs};

use std::{
    cell::Cell,
    collections::BTreeSet,
    ffi::CString,
    path::Path,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use anyhow::Context as _;
use aya::maps::{HashMap as BpfHashMap, MapData, MapError};

use self::rules::{
    ChainFeatures, Family, LAN, LEAVING, LOCAL, MATCHES, Match, STAYING, System, TOOLS, Tools,
    both, chains, chains_intact, install, remove_pin, replace_lan_chain, uninstall, uninstall_all,
};
use super::{Effect, Entry, Resumed, Status, items::Settings};
use crate::{
    log::{Limited, Policy, SANDBOX_INTERVAL},
    probes::pin_filter,
    sync::lock,
};

/// How often active packet-filter jumps are checked for external removal.
const CHECK_INTERVAL: Duration = Duration::from_secs(60);

/// The uids, or the ports, a program goes by.
pub trait Listed: Send {
    fn insert(&mut self, id: u32) -> anyhow::Result<()>;
    fn contains(&self, id: u32) -> anyhow::Result<bool>;
    /// Does nothing for one that is not listed.
    fn remove(&mut self, id: u32) -> anyhow::Result<()>;
}

impl Listed for BpfHashMap<MapData, u32, u32> {
    fn insert(&mut self, id: u32) -> anyhow::Result<()> {
        BpfHashMap::insert(self, &id, &1, 0).context("adding to a list of the packet filter")
    }

    fn contains(&self, id: u32) -> anyhow::Result<bool> {
        match self.get(&id, 0) {
            Ok(_) => Ok(true),
            Err(MapError::KeyNotFound) => Ok(false),
            Err(e) => Err(e).context("reading a list of the packet filter"),
        }
    }

    fn remove(&mut self, id: u32) -> anyhow::Result<()> {
        // Only one known not to be listed is left at that: any other
        // failure to look it up may be of one that is.
        if matches!(self.get(&id, 0), Err(MapError::KeyNotFound)) {
            return Ok(());
        }
        BpfHashMap::remove(self, &id).context("taking off a list of the packet filter")
    }
}

pub fn remove_filter() -> anyhow::Result<()> {
    uninstall_all(&System)?;
    MATCHES.iter().try_for_each(|each| remove_pin(each.pin))
}

/// What is known of the sandbox's rules in the kernel.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Rules {
    /// Not written by this daemon yet, or not as meant.
    Unknown,
    Absent,
    Present,
}

/// The effect that keeps the apps with the network item on from the
/// network.
pub struct Network {
    tools: Box<dyn Tools>,
    listed: Box<dyn Listed>,
    rollback_errors: Limited,
    /// The uids the saved policy says to refuse.
    refused: BTreeSet<u32>,
    rules: Rules,
    /// The programs not yet pinned under the name the rules use.
    /// The kernel looks the name up whenever a process changes the table, netd
    /// included: from then on the rules of the daemon before go by the maps
    /// of this one, so the maps are filled first.
    unpublished: Vec<Match>,
    /// Whether [`STAYING`] could be loaded.
    refuses_ports: bool,
    /// Whether [`LOCAL`] could be loaded.
    refuses_local: bool,
    /// Whether [`LAN`] could be loaded.
    refuses_lan: bool,
    /// Version of [`Others::lan`] last written into `:bb_lan`.
    applied_lan_version: u64,
    /// Whether the rules could not be written and are needed for the ports of
    /// adbd alone. They are tried again later, not with each app.
    put_off: bool,
    repair: Cell<bool>,
    intact: Cell<bool>,
    next_check: Option<Instant>,
    pending_map: BTreeSet<u32>,
    /// Whether the apps sandboxed when the daemon started have been taken
    /// up again ([`Effect::resume`]). Until then the rules are left as the
    /// daemon before wrote them, with the uids it listed: written for the
    /// few this one has listed so far, or removed, they would let the
    /// others through.
    resumed: bool,
    others: Others,
}

/// Whether other effects need the rules, even when every app has the network
/// item off.
#[derive(Clone, Default)]
pub struct Others {
    /// An app is kept from single destinations.
    pub destinations: Arc<AtomicBool>,
    /// The ports of adbd are hidden from an app. It runs even if that fails.
    pub ports: Arc<AtomicBool>,
    /// Hidden user-app local TCP services are isolated. Runs even if it fails.
    pub local: Arc<AtomicBool>,
    /// Verified physical LAN targets for `nearby_devices`. Runs even if it fails.
    pub lan: Arc<Mutex<LanTargetState>>,
}

impl Network {
    /// Load the programs and take the list of uids. The rules a daemon before
    /// this one left go on naming its programs, with the uids it listed, until
    /// they are written again ([`Effect::resume`]).
    pub fn start(ebpf: &mut aya::Ebpf, others: Others) -> anyhow::Result<Self> {
        anyhow::ensure!(
            Family::BOTH
                .iter()
                .all(|family| Path::new(TOOLS).join(family.restore()).exists()),
            "this device has no packet filter tools"
        );
        let load = |each: &Match| {
            // Of a daemon that ended before it took the apps up again.
            remove_pin(each.new_pin)?;
            pin_filter(ebpf, each.program, &CString::new(each.new_pin)?)
                .with_context(|| format!("loading {}", each.program))
        };
        load(&LEAVING)?;
        let refuses_ports = load(&STAYING)
            .inspect_err(|e| eprintln!("bbd: warning: the ports of adbd are not hidden: {e:#}"))
            .is_ok();
        let refuses_local = load(&LOCAL)
            .inspect_err(|e| {
                eprintln!("bbd: warning: hidden local services are not isolated: {e:#}");
            })
            .is_ok();
        let refuses_lan = load(&LAN)
            .inspect_err(|e| {
                eprintln!("bbd: warning: local network isolation is unavailable: {e:#}");
            })
            .is_ok();
        let map = ebpf
            .take_map("NETWORK_REFUSED")
            .context("NETWORK_REFUSED map missing")?;
        let listed: BpfHashMap<MapData, u32, u32> = BpfHashMap::try_from(map)?;
        let (tools, listed) = (Box::new(System), Box::new(listed));
        Ok(Self::with(
            tools,
            listed,
            others,
            refuses_ports,
            refuses_local,
            refuses_lan,
        ))
    }

    fn with(
        tools: Box<dyn Tools>,
        listed: Box<dyn Listed>,
        others: Others,
        refuses_ports: bool,
        refuses_local: bool,
        refuses_lan: bool,
    ) -> Self {
        let mut unpublished = vec![LEAVING];
        if refuses_ports {
            unpublished.push(STAYING);
        }
        if refuses_local {
            unpublished.push(LOCAL);
        }
        if refuses_lan {
            unpublished.push(LAN);
        }
        Self {
            tools,
            listed,
            rollback_errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
            refused: BTreeSet::new(),
            rules: Rules::Unknown,
            unpublished,
            refuses_ports,
            refuses_local,
            refuses_lan,
            applied_lan_version: 0,
            put_off: false,
            repair: Cell::new(false),
            intact: Cell::new(false),
            next_check: None,
            pending_map: BTreeSet::new(),
            resumed: false,
            others,
        }
    }

    /// Whether the rules can keep an app from the ports of adbd.
    pub fn refuses_ports(&self) -> bool {
        self.refuses_ports
    }

    /// Whether the rules can isolate hidden user-app local TCP services.
    pub fn refuses_local(&self) -> bool {
        self.refuses_local
    }

    /// Whether the rules can isolate physical local-network devices.
    pub fn refuses_lan(&self) -> bool {
        self.refuses_lan
    }

    /// Whether an app is to be kept from the network, or from a part of it.
    fn required(&self) -> bool {
        !self.refused.is_empty() || self.others.destinations.load(Ordering::Relaxed)
    }

    fn lan_active(&self) -> bool {
        self.refuses_lan && lock(&self.others.lan).active
    }

    /// Whether the rules are needed.
    fn wanted(&self) -> bool {
        self.required()
            || self.others.ports.load(Ordering::Relaxed)
            || self.others.local.load(Ordering::Relaxed)
            || self.lan_active()
    }

    /// Have the rules there or gone as they are needed now, once the apps
    /// have been taken up again.
    fn settle(&mut self) -> anyhow::Result<()> {
        if !self.resumed {
            return Ok(());
        }
        let optional = self.wanted() && !self.required();
        if optional && self.put_off {
            return Ok(());
        }
        let Err(e) = self.write_rules(self.wanted()) else {
            return Ok(());
        };
        if !optional {
            return Err(e);
        }
        // Those of a daemon before would go on refusing the apps it listed.
        self.write_rules(false)?;
        self.put_off = true;
        self.log_unsettled(&e);
        Ok(())
    }

    fn log_unsettled(&mut self, e: &anyhow::Error) {
        self.rollback_errors.log(format_args!(
            "bbd: sandbox: cannot reconcile the packet filter: {e:#}"
        ));
    }

    /// Have the rules there if `wanted`, and gone if not, for both
    /// families. A failure leaves them unknown.
    fn write_rules(&mut self, wanted: bool) -> anyhow::Result<()> {
        let as_wanted = if wanted {
            Rules::Present
        } else {
            Rules::Absent
        };
        let lan = lock(&self.others.lan).clone();
        if self.rules == as_wanted && !self.repair.get() {
            if wanted && self.refuses_lan && self.applied_lan_version != lan.version {
                both(|family| replace_lan_chain(self.tools.as_ref(), family, &lan))?;
                self.applied_lan_version = lan.version;
            }
            return Ok(());
        }
        self.rules = Rules::Unknown;
        self.repair.set(true);
        self.intact.set(false);
        self.next_check = None;
        while let Some(next) = self.unpublished.first() {
            self.tools.publish(next)?;
            self.unpublished.remove(0);
        }
        let features = ChainFeatures {
            adb: self.refuses_ports,
            local: self.refuses_local,
            lan: self.refuses_lan,
        };
        both(|family| {
            if wanted {
                let payload = chains(family, features, &lan);
                install(self.tools.as_ref(), family, &payload)
            } else {
                uninstall(self.tools.as_ref(), family)
            }
        })?;
        self.rules = as_wanted;
        self.applied_lan_version = lan.version;
        self.repair.set(false);
        self.intact.set(true);
        self.next_check = wanted.then(|| Instant::now() + CHECK_INTERVAL);
        self.put_off = false;
        Ok(())
    }

    /// Refuse `uid` the network from now on.
    fn refuse(&mut self, uid: u32) -> anyhow::Result<()> {
        self.listed.insert(uid)?;
        if self.resumed
            && let Err(e) = self.write_rules(true)
        {
            if !self.refused.contains(&uid)
                && let Err(rollback) = self.listed.remove(uid)
            {
                self.pending_map.insert(uid);
                self.rollback_errors.log(format_args!(
                    "bbd: sandbox: cannot roll back a network map entry: {rollback:#}"
                ));
            }
            return Err(e);
        }
        self.refused.insert(uid);
        self.pending_map.remove(&uid);
        Ok(())
    }

    /// A previous generation's rules may refer to a map we cannot change.
    fn allow(&mut self, uid: u32) -> anyhow::Result<()> {
        self.listed.remove(uid)?;
        let was_refused = self.refused.remove(&uid);
        if let Err(e) = self.settle() {
            if was_refused {
                // The enclosing settings change failed and keeps its old policy.
                self.refused.insert(uid);
                if self.listed.insert(uid).is_err() {
                    self.pending_map.insert(uid);
                }
            }
            return Err(e);
        }
        self.pending_map.remove(&uid);
        Ok(())
    }

    fn retry(&mut self) -> anyhow::Result<()> {
        for uid in std::mem::take(&mut self.pending_map) {
            let result = if self.refused.contains(&uid) {
                self.listed.insert(uid)
            } else {
                self.listed.remove(uid)
            };
            if result.is_err() {
                self.pending_map.insert(uid);
            }
        }
        self.put_off = false;
        self.settle()
    }

    fn check_jumps(&self) -> bool {
        let intact = chains_intact(self.tools.as_ref(), self.refuses_lan);
        self.intact.set(intact);
        self.repair.set(!intact);
        intact
    }
}

impl Effect for Network {
    fn name(&self) -> &'static str {
        "network"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        if items.network_refused() {
            self.refuse(entry.uid)?;
        } else if self.refused.contains(&entry.uid) || self.pending_map.contains(&entry.uid) {
            // Retry a removal that failed while retiring the previous
            // installation before admitting its successor.
            self.allow(entry.uid)?;
        }
        // An app kept from single destinations needs the rules too.
        self.settle()
    }

    fn refresh(&mut self, _: &Entry, _: &Settings) -> anyhow::Result<()> {
        self.settle()
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.allow(entry.uid)
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        match (before.network_refused(), after.network_refused()) {
            (false, true) => self.refuse(entry.uid),
            (true, false) => self.allow(entry.uid),
            _ => self.settle(),
        }
    }

    fn resume(&mut self, apps: &[Resumed]) {
        self.resumed = true;
        for app in apps.iter().filter(|app| app.items.network_refused()) {
            let uid = app.entry.uid;
            self.refused.insert(uid);
            if let Err(e) = self.listed.insert(uid) {
                self.pending_map.insert(uid);
                eprintln!("bbd: warning: uid {uid} has the network: {e:#}");
            } else {
                self.pending_map.remove(&uid);
            }
        }
        // Written also where they are: the rules of the daemon before
        // name its program. With no app listed, what it left is removed.
        if let Err(e) = self.write_rules(self.wanted()) {
            eprintln!(
                "bbd: warning: {} sandboxed apps may have the network: {e:#}",
                self.refused.len()
            );
        }
    }

    fn forget(&mut self, uid: u32) {
        self.refused.remove(&uid);
        self.pending_map.remove(&uid);
        if let Err(e) = self.listed.remove(uid) {
            self.pending_map.insert(uid);
            eprintln!("bbd: sandbox: cannot clear the retired uid {uid}'s network rule: {e:#}");
        }
        // The destinations it was kept from went before this: without any
        // left, the rules go too.
        if let Err(e) = self.settle() {
            eprintln!("bbd: warning: the packet filter's rules are not as meant: {e:#}");
        }
    }

    fn network_retry_pending(&self) -> bool {
        let wanted = if self.wanted() {
            Rules::Present
        } else {
            Rules::Absent
        };
        let lan_stale = self.rules == Rules::Present
            && self.refuses_lan
            && self.applied_lan_version != lock(&self.others.lan).version;
        self.resumed
            && (self.repair.get()
                || !self.pending_map.is_empty()
                || self.rules != wanted
                || lan_stale)
    }

    /// Another effect may need the rules now, or no longer.
    fn listeners_changed(&mut self) {
        self.retry_network();
    }

    fn topology_changed(&mut self, _: &TopologySnapshot) {
        self.retry_network();
    }

    fn retry_network(&mut self) {
        if let Err(e) = self.retry() {
            self.log_unsettled(&e);
        }
    }

    fn next_network_check(&self) -> Option<Instant> {
        (self.resumed && self.rules == Rules::Present)
            .then_some(self.next_check)
            .flatten()
    }

    fn check_network(&mut self) {
        if !self.resumed || self.rules != Rules::Present {
            self.next_check = None;
            return;
        }
        if self.check_jumps() {
            self.next_check = Some(Instant::now() + CHECK_INTERVAL);
        } else {
            self.next_check = None;
            self.retry_network();
        }
    }

    fn report(&self, status: &mut Status) {
        status.network = match self.rules {
            Rules::Absent => !self.wanted(),
            Rules::Unknown => false,
            Rules::Present => self.intact.get(),
        };
        if self.rules == Rules::Present && status.network {
            status.network_uids.extend(
                self.refused
                    .iter()
                    .copied()
                    .filter(|uid| matches!(self.listed.contains(*uid), Ok(true))),
            );
        }
    }

    fn report_live(&self, status: &mut Status) {
        if self.rules == Rules::Present {
            self.check_jumps();
        }
        self.report(status);
    }
}

/// Stands in for [`Network`] where the program cannot be loaded or the
/// device has no tools for the packet filter: no app can be kept from the
/// network there.
pub struct Unavailable {
    tools: Box<dyn Tools>,
    cleanup_pending: bool,
    cleanup_errors: Limited,
}

impl Unavailable {
    pub fn new() -> Self {
        Self {
            tools: Box::new(System),
            cleanup_pending: true,
            cleanup_errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
        }
    }
}

impl Effect for Unavailable {
    fn name(&self) -> &'static str {
        "network"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        anyhow::ensure!(
            !items.network_refused(),
            "the packet filter is not available; the network cannot be sandboxed"
        );
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.cleanup()
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        // Only turning the item on is refused: an app that had it on when
        // the packet filter went can still have its other items changed.
        match (before.network_refused(), after.network_refused()) {
            (true, false) => self.cleanup(),
            (true, true) => Ok(()),
            _ => self.enable(entry, packages, after),
        }
    }

    fn resume(&mut self, apps: &[Resumed]) {
        // What a daemon before left would go on refusing the apps it
        // listed, with no way to give one the network back.
        self.retry_cleanup();
        let refused = apps
            .iter()
            .filter(|app| app.items.network_refused())
            .count();
        if refused > 0 {
            eprintln!(
                "bbd: warning: {refused} sandboxed apps have the network: the packet filter is not available"
            );
        }
    }

    fn network_retry_pending(&self) -> bool {
        self.cleanup_pending
    }

    fn retry_network(&mut self) {
        self.retry_cleanup();
    }
}

impl Unavailable {
    fn retry_cleanup(&mut self) {
        if let Err(e) = self.cleanup() {
            self.cleanup_errors.log(format_args!(
                "bbd: warning: the packet filter's rules were not removed: {e:#}"
            ));
        }
    }

    fn cleanup(&mut self) -> anyhow::Result<()> {
        if self.cleanup_pending {
            uninstall_all(self.tools.as_ref())?;
            self.cleanup_pending = false;
        }
        Ok(())
    }
}
