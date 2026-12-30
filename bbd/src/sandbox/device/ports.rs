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

//! Keeps apps from connecting to the TCP ports of adbd: the one debugging over
//! the network uses, the one of wireless debugging, which changes each time,
//! and those `adb reverse` opens.
//!
//! The packet filter refuses the connection (`adb_refused`, `network`), so that
//! the app finds what it would without debugging: a port nobody listens on.
//!
//! The kernel reports when a socket of the shell or of root begins or ceases to
//! listen. Only then are the ports looked up.

use std::{
    collections::BTreeSet,
    fs, io,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

use anyhow::Context as _;
use aya::maps::{HashMap as BpfHashMap, MapData};

use super::{Effect, Entry, Resumed, Settings, hides_debugging};
use crate::{
    log::{Limited, Policy, SANDBOX_INTERVAL},
    net::listening,
    proc::pids,
    sandbox::{Status, network::Listed},
};

const UID_ROOT: u32 = 0;
const UID_SHELL: u32 = 2000;

/// The TCP ports adbd listens on.
fn adbd_ports() -> io::Result<BTreeSet<u32>> {
    let mut sockets = listening()?;
    sockets.retain(|socket| matches!(socket.uid, UID_ROOT | UID_SHELL));
    if sockets.is_empty() {
        return Ok(BTreeSet::new());
    }
    let theirs = adbd_sockets()?;
    Ok(sockets
        .into_iter()
        .filter(|socket| theirs.contains(&socket.inode))
        .map(|socket| socket.port.into())
        .collect())
}

/// The inodes of the sockets adbd has open.
fn adbd_sockets() -> io::Result<BTreeSet<u64>> {
    let mut sockets = BTreeSet::new();
    for pid in pids()? {
        // A process that has ended has no name and no descriptors.
        let name = fs::read_to_string(format!("/proc/{pid}/comm")).unwrap_or_default();
        if name.trim_end() != "adbd" {
            continue;
        }
        let descriptors = match fs::read_dir(format!("/proc/{pid}/fd")) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            descriptors => descriptors?,
        };
        sockets.extend(
            descriptors
                .filter_map(|descriptor| fs::read_link(descriptor.ok()?.path()).ok())
                .filter_map(|target| socket_inode(target.to_str()?)),
        );
    }
    Ok(sockets)
}

/// The inode of a socket from the link of a descriptor, `socket:[1234]`.
fn socket_inode(link: &str) -> Option<u64> {
    let inode = link.strip_prefix("socket:[")?.strip_suffix(']')?;
    inode.parse().ok()
}

/// A list `adb_refused` goes by.
struct List {
    kernel: Box<dyn Listed>,
    /// What is on it.
    held: BTreeSet<u32>,
}

impl List {
    fn new(kernel: Box<dyn Listed>) -> Self {
        let held = BTreeSet::new();
        Self { kernel, held }
    }

    fn take(ebpf: &mut aya::Ebpf, name: &str) -> anyhow::Result<Self> {
        let map = ebpf.take_map(name).context("map missing")?;
        let map = BpfHashMap::<MapData, u32, u32>::try_from(map)?;
        Ok(Self::new(Box::new(map)))
    }

    /// Take off the list what is not `wanted`.
    fn keep(&mut self, wanted: &BTreeSet<u32>) -> anyhow::Result<()> {
        for id in &self.held - wanted {
            self.kernel.remove(id)?;
            self.held.remove(&id);
        }
        Ok(())
    }

    /// Make the list the same as `wanted`.
    fn hold(&mut self, wanted: &BTreeSet<u32>) -> anyhow::Result<()> {
        self.keep(wanted)?;
        for id in wanted - &self.held {
            self.kernel.insert(id)?;
            self.held.insert(id);
        }
        Ok(())
    }
}

struct Lists {
    uids: List,
    ports: List,
}

/// The effect that keeps apps from the ports of adbd.
pub struct Ports {
    lists: Option<Lists>,
    find: fn() -> io::Result<BTreeSet<u32>>,
    /// The uids debugging is hidden from.
    uids: BTreeSet<u32>,
    /// The ports adbd listens on, if they are to be refused to an app, or
    /// `None` if they could not be looked up.
    open: Option<BTreeSet<u32>>,
    /// Whether the kernel reports changes. The ports are looked up from time
    /// to time if not.
    watched: bool,
    /// Whether the packet filter needs its rules for this.
    needed: Arc<AtomicBool>,
    look_again: bool,
    errors: Limited,
}

impl Ports {
    pub fn start(ebpf: &mut aya::Ebpf, watched: bool, needed: Arc<AtomicBool>) -> Self {
        let lists = List::take(ebpf, "ADB_HIDDEN")
            .and_then(|uids| {
                let ports = List::take(ebpf, "ADB_PORTS")?;
                Ok(Lists { uids, ports })
            })
            .inspect_err(|e| eprintln!("bbd: warning: the ports of adbd are not hidden: {e:#}"));
        Self::with(lists.ok(), adbd_ports, watched, needed)
    }

    /// Stands in where the packet filter cannot refuse them: an open port is
    /// reported as not hidden.
    pub fn unavailable(watched: bool, needed: Arc<AtomicBool>) -> Self {
        Self::with(None, adbd_ports, watched, needed)
    }

    fn with(
        lists: Option<Lists>,
        find: fn() -> io::Result<BTreeSet<u32>>,
        watched: bool,
        needed: Arc<AtomicBool>,
    ) -> Self {
        Self {
            lists,
            find,
            uids: BTreeSet::new(),
            open: Some(BTreeSet::new()),
            watched,
            needed,
            look_again: false,
            errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
        }
    }

    fn set(&mut self, uid: u32, hidden: bool) {
        // Changes are followed only while the ports are hidden from an app.
        let first = self.uids.is_empty();
        let changed = match hidden {
            true => self.uids.insert(uid),
            false => self.uids.remove(&uid),
        };
        match changed {
            true if first => self.look(),
            true => self.apply(),
            false => {}
        }
    }

    /// Look up the ports, and have the packet filter go by them.
    fn look(&mut self) {
        self.look_again = !self.watched && !self.uids.is_empty();
        self.open = match self.uids.is_empty() {
            true => Some(BTreeSet::new()),
            false => (self.find)()
                .inspect_err(|e| {
                    self.errors.log(format_args!(
                        "bbd: sandbox: looking for the ports of adbd: {e}"
                    ));
                })
                .ok(),
        };
        self.look_again |= self.open.is_none();
        self.apply();
    }

    /// Tell the packet filter the uids and ports that are known.
    fn apply(&mut self) {
        if let Err(e) = self.try_apply() {
            self.look_again = true;
            self.errors.log(format_args!(
                "bbd: sandbox: hiding the ports of adbd: {e:#}"
            ));
        }
        // Unknown ports leave the rules as they are.
        let open = match &self.open {
            Some(open) => !open.is_empty(),
            None => self.needed.load(Ordering::Relaxed),
        };
        let needed = self.lists.is_some() && open && !self.uids.is_empty();
        self.needed.store(needed, Ordering::Relaxed);
    }

    fn try_apply(&mut self) -> anyhow::Result<()> {
        let Some(lists) = &mut self.lists else {
            return Ok(());
        };
        // Whatever comes of the rest: the uid may go to another app.
        lists.uids.keep(&self.uids)?;
        let Some(open) = &self.open else {
            return Ok(());
        };
        lists.ports.hold(open)?;
        // Without a port the packets of no app are looked into.
        match open.is_empty() {
            true => lists.uids.hold(&BTreeSet::new()),
            false => lists.uids.hold(&self.uids),
        }
    }

    /// Whether the packet filter refuses the ports `open` to `uid`, as far as
    /// it has its rules.
    fn refuses(&self, open: &BTreeSet<u32>, uid: u32) -> bool {
        self.lists.as_ref().is_some_and(|lists| {
            lists.uids.held.contains(&uid) && lists.ports.held.is_superset(open)
        })
    }
}

impl Effect for Ports {
    fn name(&self) -> &'static str {
        "ports of adbd"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.set(entry.uid, hides_debugging(items));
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
        self.set(entry.uid, hides_debugging(after));
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        let hidden = apps.iter().filter(|app| hides_debugging(&app.items));
        self.uids = hidden.map(|app| app.entry.uid).collect();
        self.look();
    }

    fn forget(&mut self, uid: u32) {
        self.set(uid, false);
    }

    fn listeners_changed(&mut self) {
        self.look();
        // The kernel reports a socket just before it is in the table.
        self.look_again |= !self.uids.is_empty();
    }

    fn network_retry_pending(&self) -> bool {
        self.look_again
    }

    fn retry_network(&mut self) {
        self.look();
    }

    fn report(&self, status: &mut Status) {
        let refused = |uid: u32| match &self.open {
            // There is nothing to refuse.
            Some(open) if open.is_empty() => None,
            Some(open) => Some((uid, self.refuses(open, uid))),
            None => Some((uid, false)),
        };
        status
            .adb_ports
            .extend(self.uids.iter().filter_map(|&uid| refused(uid)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        sandbox::items::Hidden,
        sandbox_item::{Item, Mode},
        test_sync::{Rc, RefCell},
    };

    #[derive(Default)]
    struct Kernel {
        listed: BTreeSet<u32>,
        changes: u32,
        fails: bool,
    }

    #[derive(Clone, Default)]
    struct Fake(Rc<RefCell<Kernel>>);

    impl Listed for Fake {
        fn insert(&mut self, id: u32) -> anyhow::Result<()> {
            let mut kernel = self.0.borrow_mut();
            anyhow::ensure!(!kernel.fails, "full");
            kernel.changes += 1;
            assert!(kernel.listed.insert(id));
            Ok(())
        }

        fn contains(&self, id: u32) -> anyhow::Result<bool> {
            Ok(self.0.borrow().listed.contains(&id))
        }

        fn remove(&mut self, id: u32) -> anyhow::Result<()> {
            let mut kernel = self.0.borrow_mut();
            anyhow::ensure!(!kernel.fails, "busy");
            kernel.changes += 1;
            assert!(kernel.listed.remove(&id));
            Ok(())
        }
    }

    impl Fake {
        fn listed(&self) -> Vec<u32> {
            self.0.borrow().listed.iter().copied().collect()
        }
    }

    struct Fixture {
        uids: Fake,
        ports: Fake,
        needed: Arc<AtomicBool>,
        effect: Ports,
    }

    fn fixture(find: fn() -> io::Result<BTreeSet<u32>>) -> Fixture {
        let (uids, ports) = (Fake::default(), Fake::default());
        let needed = Arc::new(AtomicBool::new(false));
        let lists = Lists {
            uids: List::new(Box::new(uids.clone())),
            ports: List::new(Box::new(ports.clone())),
        };
        let effect = Ports::with(Some(lists), find, true, needed.clone());
        Fixture {
            uids,
            ports,
            needed,
            effect,
        }
    }

    impl Fixture {
        fn needed(&self) -> bool {
            self.needed.load(Ordering::Relaxed)
        }

        fn reported(&self) -> Vec<(u32, bool)> {
            let mut status = Status::default();
            self.effect.report(&mut status);
            status.adb_ports.into_iter().collect()
        }
    }

    #[test]
    fn the_filter_is_needed_only_while_a_port_is_open_and_hidden_from_an_app() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.listeners_changed();
        assert!(!fixture.needed() && fixture.ports.listed().is_empty());

        fixture.effect.set(10200, true);
        assert!(fixture.needed());
        assert_eq!(fixture.uids.listed(), [10200]);
        assert_eq!(fixture.ports.listed(), [5555]);
        assert_eq!(fixture.reported(), [(10200, true)]);

        // Debugging over the network is turned off, and wireless debugging on.
        fixture.effect.find = || Ok(BTreeSet::new());
        fixture.effect.listeners_changed();
        assert!(!fixture.needed());
        assert!(fixture.uids.listed().is_empty() && fixture.ports.listed().is_empty());
        assert!(fixture.reported().is_empty());
        fixture.effect.find = || Ok([37123].into());
        fixture.effect.listeners_changed();
        assert_eq!(fixture.ports.listed(), [37123]);

        fixture.effect.set(10200, false);
        assert!(!fixture.needed() && fixture.uids.listed().is_empty());
    }

    #[test]
    fn a_change_of_another_socket_changes_nothing() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.set(10200, true);
        let changes = |fixture: &Fixture| {
            (
                fixture.uids.0.borrow().changes,
                fixture.ports.0.borrow().changes,
            )
        };
        let before = changes(&fixture);
        fixture.effect.listeners_changed();
        assert_eq!(changes(&fixture), before);
        // Looked at once more, as the socket may not have been listed yet.
        assert!(fixture.effect.network_retry_pending());
        fixture.effect.retry_network();
        assert!(!fixture.effect.network_retry_pending());
        assert_eq!(changes(&fixture), before);
    }

    #[test]
    fn what_could_not_be_listed_is_reported_and_tried_again() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.ports.0.borrow_mut().fails = true;
        fixture.effect.set(10200, true);
        assert_eq!(fixture.reported(), [(10200, false)]);
        assert!(fixture.effect.network_retry_pending());
        fixture.ports.0.borrow_mut().fails = false;
        fixture.effect.retry_network();
        assert_eq!(fixture.reported(), [(10200, true)]);
        assert!(!fixture.effect.network_retry_pending());

        // An app taken out stays on no list.
        fixture.uids.0.borrow_mut().fails = true;
        fixture.effect.set(10200, false);
        assert!(fixture.effect.network_retry_pending());
        fixture.uids.0.borrow_mut().fails = false;
        fixture.effect.retry_network();
        assert!(fixture.uids.listed().is_empty());
    }

    #[test]
    fn an_app_taken_out_is_let_through_even_if_a_port_cannot_be_listed() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.set(10200, true);
        fixture.effect.set(10201, true);
        fixture.ports.0.borrow_mut().fails = true;
        fixture.effect.find = || Ok([5555, 37123].into());
        fixture.effect.listeners_changed();
        fixture.effect.set(10200, false);
        assert_eq!(fixture.uids.listed(), [10201]);
        assert_eq!(fixture.reported(), [(10201, false)]);
    }

    #[test]
    fn ports_that_cannot_be_looked_up_are_reported_as_not_hidden() {
        let mut fixture = fixture(|| Err(io::ErrorKind::PermissionDenied.into()));
        fixture.effect.set(10200, true);
        assert_eq!(fixture.reported(), [(10200, false)]);
        assert!(fixture.effect.network_retry_pending());
        fixture.effect.find = || Ok(BTreeSet::new());
        fixture.effect.retry_network();
        assert!(fixture.reported().is_empty() && !fixture.effect.network_retry_pending());
    }

    #[test]
    fn a_failed_look_leaves_the_ports_refused() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.set(10200, true);
        fixture.effect.find = || Err(io::ErrorKind::PermissionDenied.into());
        fixture.effect.listeners_changed();
        assert!(fixture.needed());
        assert_eq!(fixture.uids.listed(), [10200]);
        assert_eq!(fixture.reported(), [(10200, false)]);
    }

    #[test]
    fn the_ports_are_looked_up_from_time_to_time_if_the_kernel_reports_no_change() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.watched = false;
        fixture.effect.set(10200, true);
        fixture.effect.retry_network();
        assert!(fixture.effect.network_retry_pending());
        fixture.effect.set(10200, false);
        fixture.effect.retry_network();
        assert!(!fixture.effect.network_retry_pending());
    }

    #[test]
    fn without_the_filter_an_open_port_is_reported() {
        let mut fixture = fixture(|| Ok([5555].into()));
        fixture.effect.lists = None;
        fixture.effect.set(10200, true);
        assert_eq!(fixture.reported(), [(10200, false)]);
        fixture.effect.find = || Ok(BTreeSet::new());
        fixture.effect.listeners_changed();
        assert!(fixture.reported().is_empty());
    }

    #[test]
    fn an_app_that_sees_debugging_reaches_the_ports() {
        let mut shown = Settings::all_on();
        assert!(hides_debugging(&shown));
        shown.set(Item::DebugState, Some(Mode::Off)).unwrap();
        assert!(!hides_debugging(&shown) && shown.mounts().hidden.has(Hidden::ROOT));
    }

    #[test]
    fn a_descriptor_of_a_socket_is_told_by_its_link() {
        assert_eq!(socket_inode("socket:[8147]"), Some(8147));
        for other in [
            "pipe:[8147]",
            "/dev/null",
            "anon_inode:[eventfd]",
            "socket:[]",
        ] {
            assert_eq!(socket_inode(other), None, "{other}");
        }
    }
}
