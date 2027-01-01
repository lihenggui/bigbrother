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

//! Wire sandbox effects and serve commands off the recording loop.

use std::{
    collections::BTreeSet,
    path::Path,
    sync::{Arc, mpsc},
    time::Instant,
};

use anyhow::Context as _;
use tokio::{
    net::{UnixListener, UnixStream},
    sync::Notify,
};

use super::{Options, next_request, sleep_until};
use crate::{
    clock, control,
    log::{Limited, Policy, RECURRING_INTERVAL},
    packages::{PackageVersions, Packages},
    probes::{Probes, attach_feature, attach_listeners, attach_traffic},
    sandbox::{
        self, Sandbox,
        appops::AppOps,
        auto,
        destinations::Destinations,
        device::ports::Ports,
        gate::Storage,
        names::{self, Names, RefusedLookups, Serving},
        network::{
            LanFilter, LanTargetState, LocalServices, Network, RtnetlinkWatch, TopologySnapshot,
            merge_topology, read_interface_addrs,
        },
    },
    store::{SandboxStore, Writer},
    syscalls,
    tracer::Tracer,
};

/// Most command connections waiting to send their request at once. Only
/// root can connect; this only keeps a stuck client from piling them up.
const MAX_PENDING_COMMANDS: usize = 8;
/// Uids of new apps whose start the gate ended, waiting for the main loop.
/// One look at the package list deals with all of them; a uid that finds no
/// room is reported again by its next start.
const NEW_STARTS_QUEUE: usize = 16;

pub(super) fn start(
    opts: &Options<'_>,
    probes: &mut Probes,
    tracer: &mut Tracer,
    appops: AppOps,
    bridge: crate::helper::Bridge,
    gate_failed: Arc<Notify>,
) -> (
    Option<SandboxThread>,
    mpsc::Receiver<crate::store::net::Clear>,
) {
    // The sandbox (see `sandbox`). Like the optional probes, it costs only
    // itself where it cannot work: the daemon records regardless.
    let (new_starts_sender, new_starts) = tokio::sync::mpsc::channel(NEW_STARTS_QUEUE);
    // Woken when the app ops helper finds a permission changed by the user,
    // which is kept in its entry at once (`Sandbox::keep_found`, below).
    let found = Arc::new(Notify::new());
    let contacts_changed = bridge.contacts_changed();
    let networks_changed = bridge.networks_changed();
    let helper_restarted = Arc::new(Notify::new());
    let names_stopped = Arc::new(Notify::new());
    let storage_ready = Arc::new(Notify::new());
    let listeners_changed = Arc::new(Notify::new());
    tracer.listeners_changed = Some(listeners_changed.clone());
    let sandbox = if opts.sandbox {
        start_sandbox(SandboxStart {
            probes,
            tracer,
            db: opts.db,
            packages_list: opts.packages_list,
            new_starts: new_starts_sender,
            storage_ready: storage_ready.clone(),
            gate_failed,
            found: &found,
            helper_restarted: &helper_restarted,
            names_stopped: names_stopped.clone(),
            appops,
            bridge: bridge.clone(),
        })
    } else {
        release_orphaned_starts();
        None
    };
    // Commands from `bbd sandbox` (see `control`) are listened for on the
    // sandbox's thread, before the flush socket, which is what tells a
    // client that the daemon is up.
    let (net_cleared_sender, net_cleared) = mpsc::channel();
    let sandbox = sandbox.and_then(|(sandbox, mut store)| {
        store.tell_net_cleared(net_cleared_sender);
        SandboxThread::start(SandboxParts {
            sandbox,
            store,
            db: opts.db.to_owned(),
            packages_list: opts.packages_list.to_owned(),
            new_starts,
            found,
            helper_restarted,
            contacts_changed,
            networks_changed,
            bridge,
            names_stopped,
            storage_ready,
            listeners_changed,
        })
        .inspect_err(|e| eprintln!("bbd: warning: the sandbox is off: {e:#}"))
        .ok()
    });
    if opts.sandbox && sandbox.is_none() {
        // Clear any sandbox coverage left from an earlier daemon run when the
        // sandbox was enabled in config but did not come up in this session.
        tracer.write_coverage(&format!("coverage_{}", syscalls::GATE.name), 0);
        tracer.write_coverage("coverage_net_names", 0);
        tracer.write_coverage("coverage_net_traffic", 0);
    }
    (sandbox, net_cleared)
}

struct SandboxStart<'a> {
    probes: &'a mut Probes,
    tracer: &'a mut Tracer,
    db: &'a Path,
    packages_list: &'a str,
    new_starts: tokio::sync::mpsc::Sender<u32>,
    found: &'a Arc<Notify>,
    helper_restarted: &'a Arc<Notify>,
    names_stopped: Arc<Notify>,
    storage_ready: Arc<Notify>,
    gate_failed: Arc<Notify>,
    appops: AppOps,
    bridge: crate::helper::Bridge,
}

/// Load the sandbox, attach its gate and put the apps that were sandboxed
/// back in. `None`, with a warning, if the sandbox's entries cannot be
/// read. A gate that cannot be attached leaves mount policies unavailable.
/// The gate sends `new_starts` the uid of each new app whose
/// start it ended (see `sandbox::auto`), and the app ops helper wakes
/// `found` when it finds a permission changed by the user.
fn open_loaded_sandbox(db: &Path) -> Option<(SandboxStore, Sandbox)> {
    let store = match SandboxStore::open(db) {
        Ok(store) => store,
        Err(e) => {
            eprintln!("bbd: warning: the sandbox is off: {e:#}");
            release_orphaned_starts();
            return None;
        }
    };
    let sandbox = match Sandbox::load(&store, Vec::new(), Some(crate::dir::user_de_root())) {
        Ok(sandbox) => sandbox,
        Err(e) => {
            eprintln!("bbd: warning: the sandbox is off: {e:#}");
            release_orphaned_starts();
            return None;
        }
    };
    Some((store, sandbox))
}

fn start_sandbox(context: SandboxStart<'_>) -> Option<(LiveSandbox, SandboxStore)> {
    let SandboxStart {
        probes,
        tracer,
        db,
        packages_list,
        new_starts,
        found,
        helper_restarted,
        names_stopped,
        storage_ready,
        gate_failed,
        appops,
        bridge,
    } = context;
    let (store, mut sandbox) = open_loaded_sandbox(db)?;
    let relay = Serving::default();
    let storage = attach_gate(
        probes,
        tracer,
        db,
        &sandbox,
        relay.clone(),
        storage_ready,
        gate_failed,
    );
    let restart = storage
        .as_ref()
        .map(|gate| {
            sandbox::sweep::Restart::new(gate.mount_readiness(), sandbox::mediafs::mediafs_root(db))
        })
        .unwrap_or_default();
    let others = sandbox::network::Others::default();
    // The filter uses the maps of those two as well, so it is loaded before they are taken.
    let network = Network::start(&mut probes.ebpf, others.clone());
    let destinations = Destinations::start(&mut probes.ebpf, sandbox.book(), others.destinations);
    let (names, recording_covers) = start_name_relay(
        &sandbox,
        tracer,
        storage.is_ok(),
        relay.clone(),
        names_stopped,
    );
    wire_appops_callbacks(&appops, found, helper_restarted);
    let (storage, new_apps) = build_storage_effect(
        &mut probes.ebpf,
        &sandbox,
        storage,
        &appops,
        network.is_ok(),
        new_starts,
    );
    sandbox.tell_libraries_with(Box::new(appops.librarian()));
    add_core_effects(&mut sandbox, bridge, appops);
    add_local_effects(
        &mut sandbox,
        probes,
        packages_list,
        network.as_ref().ok(),
        others.ports,
        others.local,
        others.lan,
    );
    build_net_effects(
        probes,
        tracer,
        &store,
        &mut sandbox,
        destinations,
        network,
        names,
    );
    finish_sandbox_startup(&mut sandbox, &store, tracer, db, storage, restart, new_apps);
    Some((
        LiveSandbox {
            sandbox,
            relay,
            recording_covers,
        },
        store,
    ))
}

fn add_core_effects(sandbox: &mut Sandbox, bridge: crate::helper::Bridge, appops: AppOps) {
    // Publish the view before restoring a previously held READ_CONTACTS op.
    sandbox.add_effect(Box::new(sandbox::contacts::Contacts::new(bridge)));
    sandbox.add_effect(Box::new(appops));
    sandbox.add_effect(Box::new(sandbox::identity::Identity::new(
        &sandbox.snapshot(),
        &sandbox.global(),
    )));
}

fn wire_appops_callbacks(appops: &AppOps, found: &Arc<Notify>, helper_restarted: &Arc<Notify>) {
    let found = found.clone();
    appops.on_found(move || found.notify_one());
    let helper_restarted = helper_restarted.clone();
    appops.on_restart(move || helper_restarted.notify_one());
}

fn finish_sandbox_startup(
    sandbox: &mut Sandbox,
    store: &SandboxStore,
    tracer: &mut Tracer,
    db: &Path,
    storage: Box<dyn sandbox::Effect>,
    restart: sandbox::sweep::Restart,
    new_apps: Option<auto::Kernel>,
) {
    sandbox.add_effect(Box::new(sandbox::device::DeviceState::new()));
    // Pre-mount visual media FUSE views before adding UIDs to the storage gate.
    sandbox.add_effect(Box::new(sandbox::mediafs::MediaFs::new(
        db,
        tracer.mediafs_devs(),
    )));
    // Adding the UID to the storage gate lets a held start proceed. Its
    // other policies must already be in place at that point.
    sandbox.add_effect(storage);
    sandbox.add_effect(Box::new(restart));
    sandbox.resume(store, &mut tracer.packages);
    sandbox.note_recording(store);
    sandbox.resume_auto(new_apps, store, &mut tracer.packages);
}

/// Keep apps from the ports of adbd, hidden third-party local TCP services,
/// and physical local-network peers. Attaches `listener_changed` once before
/// reading `/proc/net/tcp*` so no new listening socket is missed.
#[allow(clippy::too_many_arguments)]
fn add_local_effects(
    sandbox: &mut Sandbox,
    probes: &mut Probes,
    packages_list: &str,
    network: Option<&Network>,
    ports_needed: Arc<std::sync::atomic::AtomicBool>,
    local_needed: Arc<std::sync::atomic::AtomicBool>,
    lan_targets: Arc<std::sync::Mutex<LanTargetState>>,
) {
    let watched = attach_listeners(&mut probes.ebpf, &probes.offsets)
        .inspect_err(|e| eprintln!("bbd: warning: new listening ports are noticed late: {e:#}"))
        .is_ok();
    let refuses_ports = network.is_some_and(Network::refuses_ports);
    let refuses_local = network.is_some_and(Network::refuses_local);
    let refuses_lan = network.is_some_and(Network::refuses_lan);
    let ports = match refuses_ports {
        true => Ports::start(&mut probes.ebpf, watched, ports_needed),
        false => Ports::unavailable(watched, ports_needed),
    };
    let local = match refuses_local {
        true => LocalServices::start(&mut probes.ebpf, packages_list, watched, local_needed),
        false => LocalServices::unavailable(packages_list, watched, local_needed),
    };
    let lan = match refuses_lan {
        true => LanFilter::start(&mut probes.ebpf, lan_targets),
        false => LanFilter::unavailable(lan_targets),
    };
    sandbox.add_effect(Box::new(ports));
    sandbox.add_effect(Box::new(local));
    sandbox.add_effect(Box::new(lan));
}

fn release_orphaned_starts() {
    if let Err(e) = Storage::recover(None) {
        eprintln!("bbd: sandbox: cannot recover pending gate starts: {e:#}");
    }
}

fn attach_gate(
    probes: &mut Probes,
    tracer: &mut Tracer,
    db: &Path,
    sandbox: &Sandbox,
    relay: Serving,
    storage_ready: Arc<Notify>,
    gate_failed: Arc<Notify>,
) -> anyhow::Result<Storage> {
    // Attached while no uid is listed for it, so it holds nothing yet. The
    // uids are listed next, and what started in between is ended last
    // (`sweep`): no start falls between the two.
    let storage = Storage::recover(Some(sandbox))
        .and_then(|()| {
            attach_feature(
                &mut probes.ebpf,
                &mut probes.returns,
                &syscalls::GATE,
                &probes.symbols,
                probes.selinux,
                &probes.offsets,
            )
        })
        .and_then(|_| {
            Storage::start(
                &mut probes.ebpf,
                &db.with_file_name("scratch"),
                sandbox.book(),
                relay,
                storage_ready,
                gate_failed,
            )
        });
    if storage.is_ok()
        && let Err(e) = Storage::watch_unlock(&mut probes.ebpf)
    {
        eprintln!("bbd: sandbox: cannot watch for storage unlock: {e:#}");
    }
    tracer.write_coverage(
        &format!("coverage_{}", syscalls::GATE.name),
        i64::from(storage.is_ok()),
    );
    storage
}

fn start_name_relay(
    sandbox: &Sandbox,
    tracer: &mut Tracer,
    gate: bool,
    relay: Serving,
    stopped: Arc<Notify>,
) -> (Arc<Names>, bool) {
    // The names apps look up, heard by standing between them and netd.
    let names = Arc::new(Names::default());
    let (lookups_refused, refused_lookups) = RefusedLookups::channel();
    let (serves, refuses) = sandbox.name_policy();
    let started = gate
        && names::start(
            names.clone(),
            serves,
            refuses,
            lookups_refused,
            relay.clone(),
            stopped,
        )
        .inspect_err(|e| eprintln!("bbd: warning: the names apps look up are not known: {e:#}"))
        .is_ok();
    tracer.write_coverage("coverage_net_names", i64::from(relay.alive()));
    tracer.refused_lookups = started.then_some(refused_lookups);
    tracer.net = Some(sandbox::destinations::View {
        snapshot: sandbox.snapshot(),
        global: sandbox.global(),
        book: sandbox.book(),
        names: Some(names.clone()),
    });
    (names, started)
}

fn build_storage_effect(
    ebpf: &mut aya::Ebpf,
    sandbox: &Sandbox,
    storage: anyhow::Result<Storage>,
    appops: &AppOps,
    network_available: bool,
    new_starts: tokio::sync::mpsc::Sender<u32>,
) -> (Box<dyn sandbox::Effect>, Option<auto::Kernel>) {
    match storage {
        Ok(mut storage) => {
            storage.on_admitted(appops.verifier());
            // The resolver goes with the network, and stays without it.
            if network_available {
                storage.with_network();
            }
            // Not waited for: the gate thread waits for nothing.
            storage.on_unknown(move |uid| {
                let _ = new_starts.try_send(uid);
            });
            let new_apps = auto::Kernel::take(ebpf, &storage)
                .inspect_err(|e| eprintln!("bbd: warning: starts of new apps are not held: {e:#}"))
                .ok();
            (Box::new(storage), new_apps)
        }
        Err(e) => {
            eprintln!("bbd: warning: the sandbox is not available: {e:#}");
            (Box::new(sandbox::gate::Unavailable(sandbox.book())), None)
        }
    }
}

fn build_net_effects(
    probes: &mut Probes,
    tracer: &mut Tracer,
    store: &SandboxStore,
    sandbox: &mut Sandbox,
    destinations: anyhow::Result<Destinations>,
    network: anyhow::Result<Network>,
    names: Arc<Names>,
) {
    // What went over a connection is told by another program, which reads
    // the same list of apps.
    let traffic = destinations
        .as_ref()
        .map_err(|e| anyhow::anyhow!("{e:#}"))
        .and_then(|_| attach_traffic(&mut probes.ebpf, &probes.offsets));
    if let Err(e) = &traffic {
        eprintln!("bbd: warning: the bytes of connections are not counted: {e:#}");
    }
    tracer.write_coverage("coverage_net_traffic", i64::from(traffic.is_ok()));
    match destinations {
        Ok(mut destinations) => {
            destinations.with_traffic(traffic.is_ok());
            destinations.with_recording(matches!(
                tracer.writer.meta("coverage_network"),
                Ok(Some(1))
            ));
            destinations.with_names(names);
            if let Err(e) = destinations.load_addresses(store) {
                eprintln!("bbd: warning: cannot restore saved name addresses: {e:#}");
            }
            sandbox.add_effect(Box::new(destinations));
        }
        Err(e) => eprintln!("bbd: warning: connections are not recorded: {e:#}"),
    }
    let network: Box<dyn sandbox::Effect> = match network {
        Ok(network) => Box::new(network),
        Err(e) => {
            eprintln!("bbd: warning: apps cannot be kept from the network: {e:#}");
            Box::new(sandbox::network::Unavailable::new())
        }
    };
    sandbox.add_effect(network);
}

struct LiveSandbox {
    sandbox: Sandbox,
    relay: Serving,
    recording_covers: bool,
}

impl LiveSandbox {
    fn stop_relay(&mut self) {
        self.relay.stop();
        if std::mem::take(&mut self.recording_covers) {
            self.sandbox.uncover_recording_dns();
        }
    }
}

impl Drop for LiveSandbox {
    fn drop(&mut self) {
        self.stop_relay();
    }
}

/// What the sandbox's thread is started with.
struct SandboxParts {
    sandbox: LiveSandbox,
    store: SandboxStore,
    db: std::path::PathBuf,
    packages_list: String,
    /// Starts the gate ended for a new app or a stale entry.
    new_starts: tokio::sync::mpsc::Receiver<u32>,
    /// Woken when the app ops helper finds a permission changed by the
    /// user, which is kept in its entry at once (`Sandbox::keep_found`).
    found: Arc<Notify>,
    helper_restarted: Arc<Notify>,
    contacts_changed: Arc<Notify>,
    networks_changed: Arc<Notify>,
    bridge: crate::helper::Bridge,
    names_stopped: Arc<Notify>,
    storage_ready: Arc<Notify>,
    /// Woken when adbd may have begun or ceased to listen on a port.
    listeners_changed: Arc<Notify>,
}

/// The sandbox, run on a thread of its own. Carrying out a command waits
/// for the app ops helper's answer, which takes up to seconds; on the event
/// loop that would leave the kernel's events unread for as long, and lose
/// them once its buffer is full.
pub(super) struct SandboxThread {
    stop: tokio::sync::oneshot::Sender<()>,
    thread: std::thread::JoinHandle<()>,
}

impl SandboxThread {
    /// Start the thread, and return once it listens for commands.
    fn start(parts: SandboxParts) -> anyhow::Result<Self> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .context("starting the sandbox's runtime")?;
        let (stop, stopped) = tokio::sync::oneshot::channel();
        let (listening, listened) = mpsc::channel();
        let thread = std::thread::Builder::new()
            .name("sandbox".into())
            .spawn(move || runtime.block_on(run_sandbox(parts, stopped, listening)))
            .context("starting the sandbox's thread")?;
        // Sent once the command socket is bound or could not be.
        if listened.recv().is_err() {
            eprintln!("bbd: sandbox: thread ended before reporting command listener status");
        }
        Ok(Self { stop, thread })
    }

    /// Stop the sandbox, which keeps what it has learned first.
    pub(super) fn stop(self) {
        let _ = self.stop.send(());
        if self.thread.join().is_err() {
            eprintln!("bbd: warning: the sandbox's thread panicked");
        }
    }
}

async fn run_sandbox(
    parts: SandboxParts,
    mut stopped: tokio::sync::oneshot::Receiver<()>,
    listening: mpsc::Sender<()>,
) {
    let SandboxParts {
        sandbox: mut live,
        store,
        db,
        packages_list,
        mut new_starts,
        found,
        helper_restarted,
        contacts_changed,
        networks_changed,
        bridge,
        names_stopped,
        storage_ready,
        listeners_changed,
    } = parts;
    let commands = listen_commands(&db);
    let _ = listening.send(());
    let mut state = SandboxLoopState::new(&packages_list, bridge);
    loop {
        watch_package_updates(
            &mut state.package_watch,
            &mut live.sandbox,
            &store,
            &mut state.packages,
            &mut state.package_versions,
        );
        state.topology.sync(&mut live.sandbox);
        let due = maintenance_deadline(&mut live.sandbox, Instant::now(), clock::now());
        let mut check_held = true;
        tokio::select! {
            _ = &mut stopped => break,
            _ = found.notified() => live.sandbox.keep_found(&store),
            _ = helper_restarted.notified() => live.sandbox.auto_helper_restarted(&store, &mut state.packages),
            _ = contacts_changed.notified() => live.sandbox.refresh_contacts(),
            _ = networks_changed.notified(), if live.sandbox.needs_topology() => state.topology.refresh(&mut live.sandbox),
            res = state.topology.changed(), if state.topology.rtnetlink_armed() => state.topology.on_rtnetlink(res, &mut live.sandbox),
            _ = names_stopped.notified() => stop_relay(&mut live, &db),
            _ = storage_ready.notified() => live.sandbox.storage_ready(&store, &mut state.packages),
            _ = listeners_changed.notified() => live.sandbox.listeners_changed(),
            _ = sleep_until(due), if due.is_some() => check_held = maintain(&mut live.sandbox, &store, &mut state.packages),
            _ = state.store_maintain.tick() => { maintain_store(&store); check_held = false; }
            stream = next_request(commands.as_ref()) => {
                if let Some(stream) = stream && state.command_reads.len() < MAX_PENDING_COMMANDS {
                    state.command_reads.spawn(control::read_request(stream));
                }
                continue;
            }
            Some(read) = state.command_reads.join_next(), if !state.command_reads.is_empty() => {
                respond_to_command(read, &mut live.sandbox, &store, &mut state.packages, &mut state.command_read_errors);
            }
            changed = state.package_watch.changed(), if state.package_watch.armed() => {
                handle_package_change(changed, &mut state.package_watch, &mut live.sandbox, &store, &mut state.packages, &mut state.package_versions);
            }
            Some(uid) = new_starts.recv() => handle_new_starts(uid, &mut new_starts, &mut live.sandbox, &store, &mut state.packages),
        }
        note_held_if_due(&mut live.sandbox, &store, &state.packages, check_held);
    }
    // Stop the relay and detach recording covers without marking `net_names`
    // unsupported on this device: the daemon is shutting down normally.
    live.stop_relay();
    control::unlisten_commands(&db);
    live.sandbox.keep_found(&store);
    live.sandbox.keep_held(&store);
}

struct SandboxLoopState {
    packages: Packages,
    command_reads: tokio::task::JoinSet<Option<(UnixStream, String)>>,
    command_read_errors: Limited,
    package_watch: auto::watch::Watch,
    package_versions: PackageVersions,
    topology: TopologyObserver,
    store_maintain: tokio::time::Interval,
}

impl SandboxLoopState {
    fn new(packages_list: &str, bridge: crate::helper::Bridge) -> Self {
        let packages = Packages::new(packages_list);
        let mut package_versions = PackageVersions::default();
        packages.updated_app_ids(&mut package_versions);
        let hour = std::time::Duration::from_secs(3600);
        let mut store_maintain = tokio::time::interval_at(tokio::time::Instant::now() + hour, hour);
        store_maintain.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        Self {
            packages,
            command_reads: tokio::task::JoinSet::new(),
            command_read_errors: Limited::new(RECURRING_INTERVAL, Policy::ResetOnChange),
            package_watch: auto::watch::Watch::default(),
            package_versions,
            topology: TopologyObserver::new(bridge),
            store_maintain,
        }
    }
}

struct TopologyObserver {
    bridge: crate::helper::Bridge,
    watch: Option<RtnetlinkWatch>,
    armed: bool,
    errors: Limited,
}

impl TopologyObserver {
    fn new(bridge: crate::helper::Bridge) -> Self {
        Self {
            bridge,
            watch: None,
            armed: false,
            errors: Limited::new(RECURRING_INTERVAL, Policy::ResetOnChange),
        }
    }

    fn sync(&mut self, sandbox: &mut Sandbox) {
        let wanted = sandbox.needs_topology();
        if wanted == self.armed {
            return;
        }
        self.armed = wanted;
        self.bridge.set_networks_watch(wanted);
        if wanted {
            self.watch = RtnetlinkWatch::open()
                .inspect_err(|e| {
                    self.errors.log(format_args!(
                        "bbd: sandbox: cannot watch rtnetlink network changes: {e}"
                    ));
                })
                .ok();
            self.refresh(sandbox);
        } else {
            self.watch = None;
        }
    }

    fn rtnetlink_armed(&self) -> bool {
        self.watch.is_some()
    }

    async fn changed(&mut self) -> std::io::Result<()> {
        self.watch
            .as_mut()
            .expect("guarded by rtnetlink_armed")
            .changed()
            .await
    }

    fn on_rtnetlink(&mut self, result: std::io::Result<()>, sandbox: &mut Sandbox) {
        if let Err(e) = result {
            self.errors
                .log(format_args!("bbd: sandbox: rtnetlink watcher stopped: {e}"));
            self.watch = None;
        }
        self.refresh(sandbox);
    }

    fn refresh(&mut self, sandbox: &mut Sandbox) {
        let snapshot = match read_interface_addrs() {
            Ok(addrs) => {
                let helper = self.bridge.poll_networks();
                merge_topology(&addrs, helper.as_ref())
            }
            Err(e) => {
                self.errors.log(format_args!(
                    "bbd: sandbox: cannot read interface addresses: {e}"
                ));
                TopologySnapshot::default()
            }
        };
        sandbox.topology_changed(&snapshot);
    }
}

fn maintain_store(store: &SandboxStore) {
    if let Err(e) = store.maintain(clock::now()) {
        eprintln!("bbd: warning: sandbox store maintenance failed: {e:#}");
    }
}

fn note_held_if_due(sandbox: &mut Sandbox, store: &SandboxStore, packages: &Packages, force: bool) {
    if force
        || sandbox
            .next_held_look()
            .is_some_and(|at| at <= Instant::now())
    {
        sandbox.note_held(store, packages, clock::now());
    }
}

fn maintenance_deadline(sandbox: &mut Sandbox, at: Instant, wall: i64) -> Option<Instant> {
    [
        sandbox.auto_next_look(),
        sandbox.next_appops_recovery(),
        sandbox.next_found_save(),
        sandbox.next_settle(),
        sandbox.next_contacts_renewal(),
        sandbox.next_network_work(at, wall),
        sandbox.next_mediafs_check(),
        sandbox.next_held_look(),
    ]
    .into_iter()
    .flatten()
    .min()
}

fn maintain(sandbox: &mut Sandbox, store: &SandboxStore, packages: &mut Packages) -> bool {
    let at = Instant::now();
    let due = |time: Option<Instant>| time.is_some_and(|time| time <= at);
    let mut changed = false;
    if due(sandbox.next_appops_recovery()) {
        sandbox.recover_appops(store, packages);
        changed = true;
    }
    if due(sandbox.next_found_save()) {
        sandbox.keep_found(store);
    }
    if due(sandbox.next_settle()) {
        sandbox.settle_modes(store, packages);
        changed = true;
    }
    if due(sandbox.auto_next_look()) {
        sandbox.isolate_new(store, packages);
        changed = true;
    }
    sandbox.renew_contacts(at);
    sandbox.run_network_work(Instant::now(), clock::now());
    if due(sandbox.next_mediafs_check()) {
        sandbox.check_mediafs();
    }
    changed
}

fn watch_package_updates(
    watch: &mut auto::watch::Watch,
    sandbox: &mut Sandbox,
    store: &SandboxStore,
    packages: &mut Packages,
    versions: &mut PackageVersions,
) {
    let auto = sandbox.auto_on();
    if watch.arm(
        auto || sandbox.watches_package_updates(),
        Path::new(auto::watch::PACKAGE_DIR),
        auto.then(crate::dir::user_de_root),
    ) {
        // Read changes that happened before inotify could report them.
        sandbox.package_list_changed(store, packages, versions);
        sandbox.isolate_new(store, packages);
    }
}

fn handle_package_change(
    changed: std::io::Result<auto::watch::Change>,
    watch: &mut auto::watch::Watch,
    sandbox: &mut Sandbox,
    store: &SandboxStore,
    packages: &mut Packages,
    versions: &mut PackageVersions,
) {
    match changed {
        Ok(change) => {
            if change.packages {
                sandbox.package_list_changed(store, packages, versions);
            }
            sandbox.auto_packages_changed(store, packages);
        }
        Err(e) => watch.give_up(&e),
    }
}

fn handle_new_starts(
    uid: u32,
    new_starts: &mut tokio::sync::mpsc::Receiver<u32>,
    sandbox: &mut Sandbox,
    store: &SandboxStore,
    packages: &mut Packages,
) {
    let mut starts = BTreeSet::from([uid]);
    while let Ok(uid) = new_starts.try_recv() {
        starts.insert(uid);
    }
    // A stale installed UID can be reported before the package-list event.
    sandbox.release_reassigned(store, packages);
    sandbox.auto_started(store, packages, starts);
    // An app is not started without its shared folders.
    sandbox.check_mediafs();
}

fn stop_relay(live: &mut LiveSandbox, db: &Path) {
    live.stop_relay();
    if let Err(e) = Writer::try_set_meta_at(db, "coverage_net_names", 0) {
        eprintln!("bbd: warning: could not update resolver coverage: {e:#}");
    }
}

fn listen_commands(db: &Path) -> Option<UnixListener> {
    match control::listen_commands(db) {
        Ok(listener) => Some(listener),
        Err(e) => {
            eprintln!("bbd: warning: not taking sandbox commands: {e:#}");
            None
        }
    }
}

fn respond_to_command(
    read: Result<Option<(UnixStream, String)>, tokio::task::JoinError>,
    sandbox: &mut Sandbox,
    store: &SandboxStore,
    packages: &mut Packages,
    command_read_errors: &mut Limited,
) {
    match read {
        Ok(Some((stream, line))) => {
            let answer = sandbox.answer(&line, store, packages);
            control::send_answer(stream, answer);
        }
        Ok(None) => {}
        Err(e) => {
            // Panic payloads can include command data.
            let outcome = if e.is_panic() {
                "panicked"
            } else {
                "was cancelled"
            };
            command_read_errors.log(format_args!("bbd: sandbox: command read task {outcome}"));
        }
    }
}

#[cfg(test)]
mod tests;
