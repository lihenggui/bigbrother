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

//! The gate: giving a starting app its sandbox before it runs.
//!
//! The kernel side (`gate_setresuid` in bb-ebpf) stops a child of zygote as
//! it is about to take a sandboxed uid, and reports it here. zygote has by
//! then given the child a mount namespace of its own and finished mounting
//! in it; none of the app's code has run. A thread enters that namespace,
//! makes the mounts of the sandbox (`mounts`), and lets the process go on.
//! An app is held for about a millisecond.
//!
//! The mount worker gives up sharing its root and working directory so it
//! can enter another mount namespace. A separate reader owns the stopped
//! starts and their deadlines, even if the mount worker stops responding.

use std::{
    collections::{BTreeSet, HashMap, HashSet, VecDeque},
    fs,
    os::unix::fs::PermissionsExt as _,
    path::Path,
    sync::{
        Arc, Mutex, RwLock,
        atomic::{AtomicBool, Ordering},
    },
};

use anyhow::Context as _;
use aya::maps::{Array, HashMap as BpfHashMap, MapData, MapError, RingBuf};

use super::{
    Effect, Entry, Resumed, Sandbox, Status,
    auto_admission::Admission,
    destinations::{Book, has_name_rules},
    device::{self, Unhidden},
    dirs::{self, MEDIA_RW},
    items::{Mounts, Settings},
    items_of, mounts,
    names::Serving,
    resolver::{self, Cover},
};
use crate::{
    log::{Limited, Policy, SANDBOX_INTERVAL},
    packages::app_id_of,
    sync::{lock, read, write},
};

mod admission;
mod health;
mod hold;
mod watchdog;

use health::{AdmissionHealth, MediaFsFallback};
pub(super) use hold::Resolver;
use hold::{
    Hold, NOT_HELD, adds_mounts, changes_allowed_when_closed, held, kind, recording_only, required,
};

/// Hold times kept for the 95th percentile `bbd sandbox status` reports.
const HOLDS_KEPT: usize = 256;

/// Called with the uid of an app that was let through.
type Told = Box<dyn Fn(u32) + Send>;

/// A uid held at the gate: what the thread needs to know to mount its
/// sandbox.
struct Gated {
    package: String,
    install_id: String,
    /// The packages that run under it.
    packages: Vec<String>,
    mounts: Mounts,
    /// What it finds at the socket of the system's resolver (`resolver`).
    resolver: Resolver,
    relay_failed: Option<Arc<AtomicBool>>,
    /// Live processes of a `storage=photos` app that fell back to isolated storage.
    mediafs_fallback: Arc<MediaFsFallback>,
    health: Mutex<AdmissionHealth>,
    /// Its processes that can still tell what is to be hidden from them.
    unhidden: Arc<Unhidden>,
}

/// What the gate thread and the daemon's main loop share. Each update
/// takes a single call, so the guards can be recovered after a panic.
struct Shared {
    /// The uids held at the gate.
    apps: RwLock<HashMap<u32, Arc<Gated>>>,
    auto: Arc<RwLock<Admission>>,
    stats: Mutex<Stats>,
    /// False once the thread has ended.
    open: AtomicBool,
    relay: Serving,
    /// Told the uid of each app let through.
    admitted: Mutex<Option<Told>>,
    /// Told the uid of each new app whose start was ended.
    unknown: Mutex<Option<Told>>,
}

/// Read whether a mount policy is ready and which starts it is holding.
#[derive(Clone)]
pub struct MountReadiness {
    shared: Arc<Shared>,
    journal: Option<Arc<Mutex<watchdog::Journal>>>,
}

impl MountReadiness {
    pub(super) fn ready(&self, entry: &Entry, mounts: Mounts) -> bool {
        self.shared.mounts_ready(entry, mounts)
    }

    pub(super) fn holds_process(&self, pid: i32, start: u64) -> bool {
        self.journal
            .as_ref()
            .is_some_and(|journal| watchdog::holds_process(&lock(journal), pid, start))
    }
}

#[derive(Default)]
struct Stats {
    admitted: u64,
    failed: u64,
    /// Starts of new apps ended.
    unknown: u64,
    /// The latest hold times, in microseconds.
    holds: VecDeque<u64>,
}

impl Stats {
    fn admit(&mut self, held_us: u64) {
        self.admitted += 1;
        if self.holds.len() == HOLDS_KEPT {
            self.holds.pop_front();
        }
        self.holds.push_back(held_us);
    }

    fn hold_p95_us(&self) -> u64 {
        let mut holds: Vec<u64> = self.holds.iter().copied().collect();
        holds.sort_unstable();
        holds
            .get(holds.len().saturating_sub(1) * 95 / 100)
            .copied()
            .unwrap_or(0)
    }
}

/// The effect that replaces what an app sees of storage and the kernel: it
/// tells the kernel side which uids to stop, and the gate thread what to
/// mount for each.
pub struct Storage {
    uids: BpfHashMap<MapData, u32, u32>,
    watchdog: watchdog::Running,
    release_errors: Limited,
    socket_errors: Limited,
    shared: Arc<Shared>,
    /// Whether the packet filter can enforce the Network item.
    network: bool,
    book: Book,
    /// Running processes whose resolver mounts may differ from the gate.
    resolver_unknown: HashSet<u32>,
}

impl Storage {
    /// Start the gate thread, on the maps of the already attached
    /// `gate_setresuid`. `scratch` is a directory of the daemon's own to
    /// assemble files in.
    pub fn start(
        ebpf: &mut aya::Ebpf,
        scratch: &Path,
        book: Book,
        relay: Serving,
        storage_ready: Arc<tokio::sync::Notify>,
        gate_failed: Arc<tokio::sync::Notify>,
    ) -> anyhow::Result<Self> {
        let mut map = |name: &str| {
            ebpf.take_map(name)
                .with_context(|| format!("{name} map missing"))
        };
        let uids = BpfHashMap::try_from(map("SANDBOX_UIDS")?)?;
        let open = Array::try_from(map("GATE_OPEN")?)?;
        let pending = map("GATE_PENDING")?;
        pending
            .pin(watchdog::PIN)
            .context("pinning pending gate starts")?;
        let pending = watchdog::Journal::try_from(pending)?;
        let ring = RingBuf::try_from(map("GATE")?)?;
        fs::create_dir_all(scratch)
            .and_then(|()| fs::set_permissions(scratch, fs::Permissions::from_mode(0o700)))
            .context("making the scratch directory")?;

        let shared = Arc::new(Shared {
            apps: RwLock::default(),
            auto: Arc::default(),
            stats: Mutex::default(),
            open: AtomicBool::new(true),
            relay,
            admitted: Mutex::new(None),
            unknown: Mutex::new(None),
        });
        let worker = admission::start(&shared, scratch)?;
        let maps = watchdog::GateMaps {
            ring,
            open,
            journal: pending,
        };
        let watchdog = watchdog::start(maps, &shared, scratch, worker, storage_ready, gate_failed)?;
        Ok(Self {
            uids,
            watchdog,
            release_errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
            socket_errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
            shared,
            network: false,
            book,
            resolver_unknown: HashSet::new(),
        })
    }

    pub fn recover(sandbox: Option<&Sandbox>) -> anyhow::Result<()> {
        watchdog::recover(sandbox)
    }

    /// Let go the starts a daemon that has ended held only for optional mounts.
    pub fn release_optional() -> anyhow::Result<()> {
        watchdog::release_optional()
    }

    pub fn watch_unlock(ebpf: &mut aya::Ebpf) -> anyhow::Result<()> {
        let probe: &mut aya::programs::KProbe = ebpf
            .program_mut("gate_storage_ready")
            .context("storage unlock program missing")?
            .try_into()?;
        probe.load()?;
        probe.attach("fscrypt_ioctl_add_key", 0)?;
        Ok(())
    }

    pub fn mount_readiness(&self) -> MountReadiness {
        MountReadiness {
            shared: self.shared.clone(),
            journal: Some(self.watchdog.journal.clone()),
        }
    }

    pub(super) fn auto_admission(&self) -> Arc<RwLock<Admission>> {
        self.shared.auto.clone()
    }

    /// Cover the resolver's socket from now on in the starting processes
    /// of the apps kept from the network: the packet filter is in place.
    pub fn with_network(&mut self) {
        self.network = true;
    }

    /// What a start of the app of `uid`, with `items`, is held for.
    fn held_for(&self, uid: u32, items: &Settings) -> Hold {
        let cover = resolver_cover(
            items,
            self.network,
            has_name_rules(&self.book, uid),
            self.shared.relay.alive(),
        );
        (items.mounts(), cover)
    }

    /// What the starts of `uid` are held for now.
    fn holding(&self, uid: u32) -> Hold {
        read(&self.shared.apps)
            .get(&uid)
            .map_or(NOT_HELD, |gated| (gated.mounts, gated.resolver))
    }

    fn check_change(&self, was: Hold, wanted: Hold) -> anyhow::Result<()> {
        anyhow::ensure!(
            self.shared.open.load(Ordering::Acquire) || changes_allowed_when_closed(was, wanted),
            "the gate has stopped; restart the daemon"
        );
        Ok(())
    }

    /// Stop holding starts of `uid`, if they were held.
    fn release(&mut self, uid: u32) -> Result<(), MapError> {
        let mut apps = write(&self.shared.apps);
        if let Err(e) = self.uids.remove(&uid)
            && !missing_gate_key(&e)
        {
            return Err(e);
        }
        apps.remove(&uid);
        Ok(())
    }

    fn release_or_log(&mut self, uid: u32) {
        if let Err(e) = self.release(uid) {
            self.release_errors.log(format_args!(
                "bbd: sandbox: cannot remove uid {uid} from the gate: {e:?}"
            ));
        }
    }

    /// Have `told` called, on the gate thread, with the uid of each app
    /// that was let through with its sandbox. It must not block.
    pub fn on_admitted(&self, told: impl Fn(u32) + Send + 'static) {
        *lock(&self.shared.admitted) = Some(Box::new(told));
    }

    /// Have `told` called, on the gate thread, with the uid of each new app
    /// whose start was ended (see `auto`). It must not block.
    pub fn on_unknown(&self, told: impl Fn(u32) + Send + 'static) {
        *lock(&self.shared.unknown) = Some(Box::new(told));
    }

    /// From now on, hold starts of `uid` and give them `mounts`, and
    /// `resolver` at the resolver's socket. The gate thread is told first:
    /// a start it knows nothing of is let through.
    fn hold(
        &mut self,
        entry: &Entry,
        packages: &[String],
        mounts: Mounts,
        resolver: Resolver,
    ) -> anyhow::Result<()> {
        let uid = entry.uid;
        let mut apps = write(&self.shared.apps);
        if apps.get(&uid).is_some_and(|app| {
            app.package == entry.package
                && app.install_id == entry.install_id
                && app.packages == packages
                && app.mounts == mounts
                && app.resolver == resolver
        }) {
            return Ok(());
        }
        // The current policy, if the new one requires the same mounts.
        let before = apps.get(&uid).filter(|app| {
            app.install_id == entry.install_id
                && app.package == entry.package
                && app.packages == packages
                && app.mounts.requires_same(mounts)
        });
        let health = before
            .filter(|app| mounts.required() || app.resolver == resolver)
            .map_or_else(AdmissionHealth::default, |app| *lock(&app.health));
        let relay_failed = before
            .filter(|app| app.resolver == resolver)
            .and_then(|app| app.relay_failed.clone())
            .or_else(|| (resolver.cover() == Cover::Relay).then(Arc::default));
        let unhidden = apps
            .get(&uid)
            .filter(|app| mounts.hidden.any() && app.mounts.hidden.any())
            .map_or_else(Arc::default, |app| app.unhidden.clone());
        let mediafs_fallback = before
            .filter(|app| mounts.storage.is_photos() && app.mounts.storage.is_photos())
            .map_or_else(Arc::default, |app| app.mediafs_fallback.clone());
        let gated = Gated {
            package: entry.package.clone(),
            install_id: entry.install_id.clone(),
            packages: packages.to_vec(),
            mounts,
            resolver,
            relay_failed,
            mediafs_fallback,
            health: Mutex::new(health),
            unhidden,
        };
        self.uids
            .insert(&uid, &kind((mounts, resolver)), 0)
            .context("adding the uid to the gate")?;
        apps.insert(uid, Arc::new(gated));
        Ok(())
    }
}

pub(super) fn resolver_cover(
    items: &Settings,
    network: bool,
    name_rules: bool,
    relay: bool,
) -> Resolver {
    if (network || name_rules) && items.network_refused() {
        return Resolver::Block;
    }
    match (name_rules, relay) {
        (true, true) => Resolver::Names,
        (true, false) => Resolver::Block,
        (false, true) if items.network_recorded() && !items.network_refused() => Resolver::Record,
        (false, _) => Resolver::None,
    }
}

fn recording_cover_applies(items: &Settings, book: &Book, uid: u32) -> bool {
    resolver::optional_cover(items, has_name_rules(book, uid))
}

fn remove_recording_covers(entries: impl Iterator<Item = Entry>) {
    if let Err(e) = resolver::remove_old_relays(entries) {
        eprintln!("bbd: sandbox: cannot remove recording relay covers: {e:#}");
    }
}

impl Sandbox {
    pub fn uncover_recording_dns(&mut self) {
        for effect in &mut self.effects {
            effect.relay_stopped();
        }
        let entries: Vec<_> = {
            let global = self.global_read().clone();
            self.snapshot_read()
                .values()
                .filter(|entry| {
                    recording_cover_applies(&items_of(entry, &global), &self.book, entry.uid)
                })
                .cloned()
                .collect()
        };
        remove_recording_covers(entries.into_iter());
    }
}

fn missing_gate_key(error: &MapError) -> bool {
    // Aya's hash-map delete passes the kernel's ENOENT through as a syscall error.
    matches!(error, MapError::KeyNotFound)
        || matches!(error, MapError::SyscallError(e) if e.io_error.raw_os_error() == Some(libc::ENOENT))
}

impl Storage {
    /// Hold the starts of the app of `entry` as `held` says, or none.
    fn gate(&mut self, entry: &Entry, packages: &[String], held: Hold) -> anyhow::Result<()> {
        let (mounts, resolver) = held;
        if !self::held(held) {
            return self
                .release(entry.uid)
                .context("removing the uid from the gate");
        }
        if mounts.storage.is_active() {
            dirs::prepare(
                Path::new(&mounts::media_of(entry.uid)),
                entry.uid,
                MEDIA_RW,
                &format!("{}-{}", entry.uid, entry.install_id),
            )
            .context("making the sandbox directory")?;
        }
        self.hold(entry, packages, mounts, resolver)
    }

    /// Bring the app of `entry` from what its starts were held for to
    /// what they are to be held for, and the processes it has to the
    /// same as far as they can be without being ended: the resolver's
    /// socket is covered in them, or uncovered (`resolver`).
    ///
    /// The gate first, either way: a process that starts in between is
    /// then as the others are about to be. Both, or neither.
    fn change(
        &mut self,
        entry: &Entry,
        packages: &[String],
        was: Hold,
        wanted: Hold,
    ) -> anyhow::Result<()> {
        if let Err(e) = self.gate(entry, packages, wanted) {
            if !required(wanted) && was == NOT_HELD {
                eprintln!("bbd: sandbox: cannot hold starts: {e:#}");
                return Ok(());
            }
            return Err(e);
        }
        if was.1 == wanted.1 && !self.resolver_unknown.contains(&entry.uid) {
            return Ok(());
        }
        let e = match self.set_resolver(entry, wanted.1) {
            Ok(covered) => {
                self.note_resolver(entry.uid, covered);
                return Ok(());
            }
            Err(e) => e.context("changing what the app's processes find at the resolver's socket"),
        };
        if wanted.1 == Resolver::Record && matches!(was.1, Resolver::None | Resolver::Record) {
            self.resolver_unknown.insert(entry.uid);
            eprintln!("bbd: sandbox: recording could not cover the resolver: {e:#}");
            return Ok(());
        }
        if let Err(undo) = self.gate(entry, packages, was) {
            eprintln!(
                "bbd: sandbox: uid {} is not held at the gate as it was: {undo:#}",
                entry.uid
            );
        }
        // The processes gone through before it failed, back as they were.
        let restored = self.set_resolver(entry, was.1).unwrap_or(false);
        self.note_resolver(entry.uid, restored);
        Err(e)
    }

    /// Find the processes that started while no daemon hid anything from them.
    fn note_running(&self) {
        let apps = read(&self.shared.apps);
        if apps.values().any(|app| app.mounts.hidden.any()) {
            device::note_running(|uid| {
                let app = apps.get(&uid).filter(|app| app.mounts.hidden.any())?;
                Some((app.mounts.hidden, &app.unhidden))
            });
        }
    }

    fn note_resolver(&mut self, uid: u32, covered: bool) {
        if covered {
            self.resolver_unknown.remove(&uid);
        } else {
            self.resolver_unknown.insert(uid);
        }
    }

    fn set_resolver(&mut self, entry: &Entry, policy: Resolver) -> anyhow::Result<bool> {
        // An app with the shared directory of sockets looks for the relay there.
        if policy.cover() == Cover::Relay
            && let Err(e) = device::sockets::sync_if_used()
        {
            self.socket_errors.log(format_args!(
                "bbd: sandbox: cannot update the directory of sockets: {e}"
            ));
        }
        match policy {
            Resolver::Record => resolver::record(entry, &self.shared.relay),
            Resolver::Names => resolver::serve_names(entry, &self.shared.relay),
            _ => resolver::set(entry, policy.cover()).map(|()| true),
        }
    }
}

impl Effect for Storage {
    fn name(&self) -> &'static str {
        "storage"
    }

    fn prepare_change(
        &mut self,
        entry: &mut Entry,
        _: Option<&Settings>,
        after: Option<&Settings>,
    ) -> anyhow::Result<Option<String>> {
        let wanted = after.map_or(NOT_HELD, |items| self.held_for(entry.uid, items));
        // Only new requests are checked. A rollback must be able to
        // restore a registered policy even if its watchdog has closed.
        self.check_change(self.holding(entry.uid), wanted)?;
        Ok(None)
    }

    fn enable(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        items: &Settings,
    ) -> anyhow::Result<()> {
        self.change(entry, packages, NOT_HELD, self.held_for(entry.uid, items))
    }

    fn disable(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        _: &Settings,
    ) -> anyhow::Result<()> {
        self.change(entry, packages, self.holding(entry.uid), NOT_HELD)
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        _: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        let (was, wanted) = (self.holding(entry.uid), self.held_for(entry.uid, after));
        if was == wanted {
            return Ok(());
        }
        self.change(entry, packages, was, wanted)
    }

    fn refresh(&mut self, entry: &Entry, items: &Settings) -> anyhow::Result<()> {
        // A rule on a name added or removed changes what the app is given
        // at the resolver's socket.
        let (was, wanted) = (self.holding(entry.uid), self.held_for(entry.uid, items));
        if was == wanted && !self.resolver_unknown.contains(&entry.uid) {
            return Ok(());
        }
        let packages = read(&self.shared.apps)
            .get(&entry.uid)
            .map(|gated| gated.packages.clone());
        // Not held so far: the packages are needed for the storage mounts
        // only, which such an app has none of.
        let result = self
            .check_change(was, wanted)
            .and_then(|()| self.change(entry, &packages.unwrap_or_default(), was, wanted));
        if let Err(e) = &result
            && !items.network_refused()
            && has_name_rules(&self.book, entry.uid)
        {
            self.resolver_unknown.insert(entry.uid);
            eprintln!("bbd: sandbox: could not cover the resolver for name rules: {e:#}");
            return Ok(());
        }
        result
    }

    fn resume(&mut self, apps: &[Resumed]) {
        // The directories are left alone: they were made when the app was
        // enabled, and cannot be reached before the user unlocks the device,
        // which is when the daemon usually starts.
        for app in apps {
            let (mounts, resolver) = self.held_for(app.entry.uid, &app.items);
            if held((mounts, resolver))
                && let Err(e) = self.hold(&app.entry, &app.packages, mounts, resolver)
            {
                eprintln!(
                    "bbd: sandbox: uid {} is not held at the gate: {e:#}",
                    app.entry.uid
                );
            }
            // In the processes that started while there was no daemon to
            // hold them, and in those that have the socket of the daemon
            // before, which nothing listens on any more.
            if resolver != Resolver::None {
                match self.set_resolver(&app.entry, resolver) {
                    Ok(covered) => self.note_resolver(app.entry.uid, covered),
                    Err(e) => {
                        self.resolver_unknown.insert(app.entry.uid);
                        eprintln!(
                            "bbd: sandbox: could not refresh the resolver cover for uid {}: {e:#}",
                            app.entry.uid
                        );
                    }
                }
            }
        }
        self.note_running();
        let serving = self.shared.relay.alive();
        remove_recording_covers(
            apps.iter()
                .filter(|app| {
                    (!serving || !app.items.network_recorded())
                        && recording_cover_applies(&app.items, &self.book, app.entry.uid)
                })
                .map(|app| app.entry.clone()),
        );
    }

    fn watches_package_updates(&self) -> bool {
        // A closed gate still refuses required starts until the uid is removed.
        read(&self.shared.apps)
            .values()
            .any(|app| required((app.mounts, app.resolver)))
    }

    fn packages_updated(&mut self, app_ids: &BTreeSet<u32>) {
        for (&uid, policy) in read(&self.shared.apps).iter() {
            if app_ids.contains(&app_id_of(uid)) {
                lock(&policy.health).recover();
            }
        }
    }

    fn storage_ready(&mut self, apps: &[Resumed]) {
        for app in apps {
            let uid = app.entry.uid;
            let policy = read(&self.shared.apps).get(&uid).cloned();
            let Some(policy) = policy.filter(|policy| lock(&policy.health).refuses_start()) else {
                continue;
            };
            if !policy.mounts.storage.is_active()
                || dirs::open_sandbox(
                    Path::new(&mounts::media_of(uid)),
                    uid,
                    &format!("{uid}-{}", app.entry.install_id),
                )
                .is_ok()
            {
                lock(&policy.health).recover();
            }
        }
    }

    fn mediafs_ready(&mut self, apps: &[Resumed]) {
        let gated = read(&self.shared.apps);
        for app in apps {
            if let Some(policy) = gated.get(&app.entry.uid) {
                policy.mediafs_fallback.clear_failed();
            }
        }
    }

    fn relay_stopped(&mut self) {
        let only_recorded: Vec<_> = read(&self.shared.apps)
            .iter()
            .filter_map(|(&uid, app)| recording_only((app.mounts, app.resolver)).then_some(uid))
            .collect();
        for uid in only_recorded {
            self.release_or_log(uid);
        }
    }

    fn forget(&mut self, uid: u32) {
        self.release_or_log(uid);
        self.resolver_unknown.remove(&uid);
    }

    fn report(&self, status: &mut Status) {
        self.shared.report_gate(status);
        if status.gate {
            status
                .hidden
                .extend(read(&self.shared.apps).iter().filter_map(|(&uid, app)| {
                    let wanted = app.mounts.hidden;
                    wanted
                        .any()
                        .then(|| (uid, wanted.without(app.unhidden.shown())))
                }));
            status
                .network_dns_uids
                .extend(read(&self.shared.apps).iter().filter_map(|(&uid, app)| {
                    (app.resolver == Resolver::Block && !self.resolver_unknown.contains(&uid))
                        .then_some(uid)
                }));
        }
        if status.dns_names {
            status
                .dns_uids
                .extend(read(&self.shared.apps).iter().filter_map(|(uid, app)| {
                    let failed = app.relay_failed.as_ref()?;
                    (!failed.load(Ordering::Relaxed)
                        && !self.resolver_unknown.contains(uid)
                        && lock(&app.health).cause().is_none())
                    .then_some(*uid)
                }));
        }
        let stats = lock(&self.shared.stats);
        status.admitted = stats.admitted;
        status.failed = stats.failed;
        status.new_apps_stopped = stats.unknown;
        status.hold_p95_us = stats.hold_p95_us();
    }
}

/// Stands in for [`Storage`] on a kernel where the gate cannot be attached:
/// the mount policies remain unavailable.
pub struct Unavailable(pub Book);

impl Effect for Unavailable {
    fn name(&self) -> &'static str {
        "storage"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        anyhow::ensure!(
            !items.mounts().required(),
            "this kernel cannot hold starting apps; storage and CPU information cannot be sandboxed"
        );
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn update(
        &mut self,
        _: &mut Entry,
        _: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        anyhow::ensure!(
            !adds_mounts(before.mounts(), after.mounts()),
            "this kernel cannot hold starting apps; storage and CPU information cannot be sandboxed"
        );
        Ok(())
    }

    fn resume(&mut self, apps: &[Resumed]) {
        remove_recording_covers(
            apps.iter()
                .filter(|app| recording_cover_applies(&app.items, &self.0, app.entry.uid))
                .map(|app| app.entry.clone()),
        );
        let mounted = apps
            .iter()
            .filter(|app| app.items.mounts().required())
            .count();
        if mounted > 0 {
            eprintln!(
                "bbd: warning: {mounted} sandboxed apps see the real storage: the gate is not available"
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use std::io;

    use super::*;
    use crate::sandbox_item::{Item, Mode};

    #[test]
    fn only_a_missing_gate_key_is_ignored() {
        let delete_error = |errno| {
            MapError::from(aya::sys::SyscallError {
                call: "bpf_map_delete_elem",
                io_error: io::Error::from_raw_os_error(errno),
            })
        };
        assert!(missing_gate_key(&MapError::KeyNotFound));
        assert!(missing_gate_key(&delete_error(libc::ENOENT)));
        assert!(!missing_gate_key(&delete_error(libc::EPERM)));
        assert!(!missing_gate_key(&delete_error(libc::EINVAL)));
    }

    #[test]
    fn the_hold_time_reported_is_the_95th_percentile_of_the_latest() {
        let mut stats = Stats::default();
        assert_eq!(stats.hold_p95_us(), 0);
        for held in 1..=100 {
            stats.admit(held);
        }
        assert_eq!((stats.admitted, stats.hold_p95_us()), (100, 95));
        // Older ones drop out.
        for _ in 0..HOLDS_KEPT {
            stats.admit(7);
        }
        assert_eq!(stats.hold_p95_us(), 7);
        assert_eq!(stats.admitted, 100 + HOLDS_KEPT as u64);
    }

    #[test]
    fn covers_recording_apps_only_while_the_relay_serves() {
        let mut items = Settings::default();
        items.set(Item::NetworkRecord, Some(Mode::On)).unwrap();
        assert_eq!(resolver_cover(&items, true, false, true), Resolver::Record);
        assert_eq!(resolver_cover(&items, true, false, false), Resolver::None);
        assert_eq!(resolver_cover(&items, true, true, true), Resolver::Names);
        assert_eq!(resolver_cover(&items, true, true, false), Resolver::Block);
        items.set(Item::Network, Some(Mode::On)).unwrap();
        assert_eq!(resolver_cover(&items, true, true, true), Resolver::Block);
    }
}
