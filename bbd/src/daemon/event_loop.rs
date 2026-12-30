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

//! Drain the kernel ring and write records on the daemon's runtime.

use std::{
    sync::mpsc::Receiver,
    time::{Duration, Instant},
};

use anyhow::Context as _;
use aya::maps::{MapData, PerCpuArray, RingBuf};
use tokio::{
    io::{Interest, unix::AsyncFd},
    net::{UnixListener, UnixStream},
    signal::unix::{SignalKind, signal},
    time::{MissedTickBehavior, interval},
};

use super::{BinderCatalog, COVERAGE_PENDING, FLUSH_INTERVAL, SensorCheck, next_request};
use crate::{
    appops,
    clock::now,
    control,
    helper::{Bridge, InitialUsage, Usage},
    probes::{dropped_events, missed_returns},
    proc::{boot_id, process_alive},
    screen,
    spool::Spool,
    store::{Counters, SandboxStore, Writer},
    tracer::Tracer,
};

const PRUNE_INTERVAL: Duration = Duration::from_secs(6 * 3600);
/// How long a write waits for the sensor list to be read, when what it
/// would write needs it: short, since the app's queries wait for the
/// write. What still waits is written with the next one.
const SENSOR_LIST_WAIT: Duration = Duration::from_millis(300);
const USAGE_QUERY_WAIT: Duration = Duration::from_millis(300);
const USAGE_SHUTDOWN_WAIT: Duration = Duration::from_millis(500);
const APPOPS_POLL_MIN_INTERVAL: Duration = Duration::from_secs(30);
/// How long an opened file waits for its syscall result before being
/// recorded as successful anyway (the result event can be lost).
const RESULT_TIMEOUT_SECS: i64 = 10;

pub(super) struct KernelEvents {
    pub(super) ring: AsyncFd<RingBuf<MapData>>,
    dropped: PerCpuArray<MapData, u64>,
}

impl KernelEvents {
    pub(super) fn open(ebpf: &mut aya::Ebpf) -> anyhow::Result<Self> {
        let dropped: PerCpuArray<MapData, u64> =
            PerCpuArray::try_from(ebpf.take_map("DROPPED").context("DROPPED map missing")?)?;
        let ring = RingBuf::try_from(ebpf.take_map("EVENTS").context("EVENTS map missing")?)?;
        // SAFETY: the RingBuf owns its fd, which stays open and unchanged for as
        // long as the AsyncFd owns the RingBuf.
        let ring = unsafe { AsyncFd::register_with_interest(ring, Interest::READABLE) }?;
        Ok(Self { ring, dropped })
    }

    /// Events the kernel side lost, summed over CPUs.
    pub(super) fn dropped(&self) -> u64 {
        dropped_events(&self.dropped)
    }

    fn count_lost(&self, counters: &mut Counters) {
        counters.dropped = self.dropped();
        counters.missed_returns = missed_returns(&self.dropped);
    }
}

pub(super) struct Recording {
    pub(super) tracer: Tracer,
    pub(super) events: KernelEvents,
    pub(super) permissions: PermissionUses,
    pub(super) net_cleared: Receiver<crate::store::net::Clear>,
    pub(super) sandbox_store: Option<SandboxStore>,
}

impl Recording {
    pub(super) async fn run_loop(
        &mut self,
        requests: Option<&UnixListener>,
        retention_days: u32,
        binder: &mut BinderCatalog,
        gate_failed: &tokio::sync::Notify,
    ) -> anyhow::Result<()> {
        let mut flush_tick = interval(FLUSH_INTERVAL);
        flush_tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        let mut prune_tick = interval(PRUNE_INTERVAL);
        prune_tick.tick().await; // first tick fires immediately; already pruned above
        let mut sigint = signal(SignalKind::interrupt())?;
        let mut sigterm = signal(SignalKind::terminate())?;
        let mut sensor_check = SensorCheck::default();

        loop {
            sensor_check.arm(self.tracer.sensors.any_on());
            // Every branch that does not end in a flush continues the loop.
            let request = tokio::select! {
                _ = sigint.recv() => break,
                _ = sigterm.recv() => break,
                _ = gate_failed.notified() => {
                    anyhow::bail!("the sandbox gate stopped unexpectedly");
                }
                _ = flush_tick.tick() => None,
                // Sessions whose process has ended end now, and are written
                // with the next write. Sensors turned on since that did not
                // wake the daemon (the kernel side wakes it at most once a
                // second for them) are taken in first.
                _ = sensor_check.tick(), if sensor_check.armed() => {
                    self.tracer.drain_pending(self.events.ring.get_mut());
                    self.tracer.sensors.check_processes(now(), process_alive);
                    continue;
                }
                // The device's transaction codes are known: watch the services
                // that need them now, not at the next write.
                loaded = async { binder.loader.as_mut().expect("guarded").await },
                    if binder.loader.is_some() =>
                {
                    binder.catalog_loaded(&mut self.tracer, loaded);
                    continue;
                }
                Some(reading) = self.permissions.initial.recv() => {
                    self.permissions.ingest_initial(&mut self.tracer, reading);
                    continue;
                }
                request = next_request(requests) => match request {
                    Some(stream) => Some(stream),
                    None => continue,
                },
                _ = prune_tick.tick() => {
                    let current = now();
                    if let Some(store) = self.sandbox_store.as_ref() {
                        drain_pending_net_clears(&mut self.tracer, store);
                    }
                    if let Err(e) = self.tracer.writer.prune(retention_days, current) {
                        eprintln!("bbd: could not prune old records: {e:#}");
                    }
                    if let Err(e) = self.tracer.writer.reclaim_budget(current) {
                        eprintln!("bbd: could not reclaim storage budget: {e:#}");
                    }
                    self.tracer.writer.compact_if_legacy_vacuum();
                    continue;
                }
                // The kernel side's buffer is filling up.
                guard = self.events.ring.readable_mut() => {
                    let mut guard = guard?;
                    if self.tracer.drain_batch(guard.get_inner_mut()) { guard.clear_ready(); }
                    continue;
                }
            };

            self.on_flush(request).await;
        }
        Ok(())
    }

    async fn on_flush(&mut self, request: Option<UnixStream>) {
        self.tracer.drain_pending(self.events.ring.get_mut());
        self.events.count_lost(&mut self.tracer.counters);
        flush_records(
            &mut self.tracer,
            &mut self.permissions,
            &self.net_cleared,
            self.sandbox_store.as_ref(),
            request.is_some(),
            now,
        )
        .await;
        if let Some(stream) = request {
            control::answer(&stream);
        }
    }

    pub(super) async fn finish(&mut self) -> anyhow::Result<()> {
        let tracer = &mut self.tracer;
        tracer.drain_pending(self.events.ring.get_mut());
        tracer.ingest_provider_events(Spool::collect);
        tracer.take_refused_lookups();
        tracer.settle_sensors(Duration::from_secs(2));
        self.events.count_lost(&mut tracer.counters);
        tracer.expire(i64::MAX);
        while let Ok(reading) = self.permissions.initial.try_recv() {
            self.permissions.ingest_initial(tracer, reading);
        }
        self.permissions.read(tracer, FlushKind::Shutdown).await;
        drop_cleared_net(tracer, &self.net_cleared, self.sandbox_store.as_ref());
        tracer.flush(false, now())?;
        // Sensors still on when it stopped were on at least until now; the next
        // run ends them here if their apps have ended by then.
        tracer.writer.set_meta("stopped_at", now())?;
        let c = &tracer.counters;
        eprintln!(
            "bbd: stopped; seen={} kept={} unresolved={} dropped={} returns_missed={}",
            c.seen, c.kept, c.unresolved, c.dropped, c.missed_returns
        );
        Ok(())
    }
}

async fn flush_records(
    tracer: &mut Tracer,
    permissions: &mut PermissionUses,
    net_cleared: &Receiver<crate::store::net::Clear>,
    sandbox_store: Option<&SandboxStore>,
    query: bool,
    now: impl Fn() -> i64,
) {
    tracer.expire(now() - RESULT_TIMEOUT_SECS);
    tracer.prune_isolated_owners();
    tracer.ingest_provider_events(Spool::collect);
    tracer.take_refused_lookups();
    permissions
        .read(
            tracer,
            if query {
                FlushKind::Query
            } else {
                FlushKind::Periodic
            },
        )
        .await;
    tracer.settle_sensors(SENSOR_LIST_WAIT);
    drop_cleared_net(tracer, net_cleared, sandbox_store);

    // A failed write keeps the batch for the next attempt.
    if let Err(e) = tracer.flush(query, now()) {
        tracer
            .write_errors
            .log(format_args!("bbd: could not write records: {e:#}"));
    }
}

fn drop_cleared_net(
    tracer: &mut Tracer,
    net_cleared: &Receiver<crate::store::net::Clear>,
    sandbox_store: Option<&SandboxStore>,
) {
    // What the sandbox cleared of an app's network is not written from
    // what was held of it.
    let mut saw_clear = false;
    while let Ok((uid, cutoff)) = net_cleared.try_recv() {
        saw_clear = true;
        if let Err(e) = tracer.writer.net_clear(uid, cutoff) {
            tracer
                .write_errors
                .log(format_args!("bbd: could not clear network records: {e:#}"));
        }
    }
    if saw_clear && let Some(store) = sandbox_store {
        drain_pending_net_clears(tracer, store);
    }
}

pub(super) fn drain_pending_net_clears(tracer: &mut Tracer, store: &SandboxStore) {
    let pending = match store.pending_net_clears() {
        Ok(rows) => rows,
        Err(e) => {
            tracer.write_errors.log(format_args!(
                "bbd: could not read pending network clears: {e:#}"
            ));
            return;
        }
    };
    for (uid, before_ts) in pending {
        let cutoff = match store.sandbox_entry(uid) {
            Ok(Some(entry)) if entry.enabled => Some(before_ts),
            Ok(_) => None,
            Err(_) => Some(before_ts),
        };
        match tracer.writer.net_clear_durable(uid, cutoff) {
            Ok(true) => {}
            Ok(false) => continue,
            Err(e) => {
                tracer
                    .write_errors
                    .log(format_args!("bbd: could not clear network records: {e:#}"));
                continue;
            }
        }
        if let Err(e) = store.complete_net_clear(uid, before_ts) {
            tracer.write_errors.log(format_args!(
                "bbd: could not complete network clear for uid {uid}: {e:#}"
            ));
        }
    }
}

#[derive(Clone, Copy)]
enum FlushKind {
    Periodic,
    Query,
    Shutdown,
}

#[derive(Default)]
struct PollSchedule {
    last: Option<Instant>,
    activity: u64,
}

impl PollSchedule {
    fn wait(
        &mut self,
        kind: FlushKind,
        now: Instant,
        dirty: bool,
        activity: u64,
    ) -> Option<Duration> {
        let wait = match kind {
            FlushKind::Query => USAGE_QUERY_WAIT,
            FlushKind::Shutdown => USAGE_SHUTDOWN_WAIT,
            FlushKind::Periodic => {
                let active = activity != self.activity
                    && self
                        .last
                        .is_none_or(|last| now.duration_since(last) >= APPOPS_POLL_MIN_INTERVAL);
                if !dirty && !active {
                    return None;
                }
                USAGE_QUERY_WAIT
            }
        };
        self.last = Some(now);
        self.activity = activity;
        Some(wait)
    }
}

pub(super) struct PermissionUses {
    bridge: Bridge,
    initial: InitialUsage,
    tracker: appops::Tracker,
    screen: screen::Tracker,
    coverage: i64,
    screen_coverage: i64,
    schedule: PollSchedule,
}

#[cfg(test)]
mod tests;

impl PermissionUses {
    pub(super) fn start(
        writer: &Writer,
        bridge: Bridge,
        initial: InitialUsage,
    ) -> anyhow::Result<Self> {
        let boot = boot_id()
            .inspect_err(|_| eprintln!("bbd: could not read boot ID for screen periods"))
            .ok();
        Self::start_on_boot(writer, bridge, initial, boot.as_deref())
    }

    fn start_on_boot(
        writer: &Writer,
        bridge: Bridge,
        initial: InitialUsage,
        boot: Option<&str>,
    ) -> anyhow::Result<Self> {
        writer.set_meta("coverage_appops", COVERAGE_PENDING)?;
        writer.set_meta("coverage_screen", COVERAGE_PENDING)?;
        // Periods the previous run saw begin and not end. When it was last
        // up: when it stopped or, if it did not get to say so, last wrote.
        let last_up = writer
            .meta("stopped_at")?
            .max(writer.meta("last_flush")?)
            .unwrap_or(0);
        if let Some(boot) = boot {
            writer.reconcile_screen_boot(boot, last_up)?;
        }
        let mut sessions = writer.open_screen_sessions()?;
        let readings =
            writer.recent_screen_readings(last_up.saturating_sub(screen::READING_PAUSE))?;
        let mut tracker = appops::Tracker::new(now());
        for row in &readings {
            if let Some(last) = row.end_ts {
                tracker.resume_allowed(row.uid, screen::READING_OP, last);
            }
        }
        sessions.extend(readings);
        Ok(Self {
            bridge,
            initial,
            coverage: COVERAGE_PENDING,
            screen_coverage: COVERAGE_PENDING,
            tracker,
            screen: screen::Tracker::adopt(sessions, last_up),
            schedule: PollSchedule::default(),
        })
    }

    async fn read(&mut self, tracer: &mut Tracer, kind: FlushKind) {
        self.ingest_late(tracer);
        let wait = self.schedule.wait(
            kind,
            Instant::now(),
            self.bridge.dirty(),
            tracer.user_activity,
        );
        if let Some(wait) = wait {
            let result = self.bridge.poll(wait).await;
            self.ingest_poll(tracer, result);
        }
    }

    fn ingest_late(&mut self, tracer: &mut Tracer) {
        if let Some(reading) = self.bridge.take_late_usage() {
            self.ingest(tracer, Some(reading));
        }
    }

    fn ingest_poll(&mut self, tracer: &mut Tracer, result: anyhow::Result<Usage>) {
        // A prior reply can land after the first drain, before the fresh
        // request reaches the pipe. Its screen state must be applied first.
        self.ingest_late(tracer);
        // A timed-out reply can still arrive and be taken at the next flush.
        if let Ok(reading) = result {
            self.ingest(tracer, Some(reading));
        }
    }

    fn ingest_initial(&mut self, tracer: &mut Tracer, reading: Option<Usage>) {
        if reading.is_some() {
            self.schedule.last = Some(Instant::now());
        }
        self.ingest(tracer, reading);
    }

    fn ingest(&mut self, tracer: &mut Tracer, reading: Option<Usage>) {
        let covered = i64::from(reading.is_some());
        if covered != self.coverage && tracer.write_coverage("coverage_appops", covered) {
            self.coverage = covered;
        }
        let screen = reading.as_ref().and_then(|usage| usage.screen.as_ref());
        let covered = i64::from(screen.is_some_and(screen::Snapshot::complete));
        if covered != self.screen_coverage && tracer.write_coverage("coverage_screen", covered) {
            self.screen_coverage = covered;
        }
        let Some(usage) = reading else {
            return;
        };
        let uses = self.tracker.update(&usage.permissions);
        tracer.record_permission_uses(uses, &mut self.screen);
        if let Some(snapshot) = usage.screen {
            tracer.record_screen(self.screen.take(&snapshot, now()));
        }
    }
}
