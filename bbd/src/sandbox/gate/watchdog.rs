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

//! Own the stop journal and process dispositions independently of mount work.

use std::{
    collections::{BTreeSet, VecDeque},
    fs, io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, atomic::Ordering},
    time::{Duration, Instant},
};

use anyhow::Context as _;
use aya::maps::{Array, HashMap, Map, MapData, RingBuf};
use bb_common::{
    GATE_MISSED, GATE_MISSED_NEW, GATE_NEW, GATE_OPTIONAL, GATE_RECORD, GATE_REQUIRED,
    GATE_STORAGE_READY, GATE_WAIT_NS, GateEvent, read_event,
};
use tokio::{
    io::{Interest, unix::AsyncFd},
    sync::{Notify, mpsc, oneshot},
};

use super::{
    Gated, Shared,
    admission::{Done, Held, Work, Worker, check_started_by_zygote, open_process, state_of},
    required,
};
use crate::{
    clock::clock_ns,
    log::{Limited, Policy, SANDBOX_INTERVAL},
    proc::{Process, start_ticks, uid_of_pid},
    sandbox::{Sandbox, items::Part, mounts::ViewMissing},
    sync::{lock, read},
};

pub(super) const PIN: &str = "/sys/fs/bpf/bb_gate_pending";
pub(super) type Journal = HashMap<MapData, [u32; 3], [u32; 4]>;

/// How long an already timed-out mount worker is given to return to its home
/// namespace before being replaced with a fresh thread.
const WORKER_HANG_LIMIT: Duration = Duration::from_secs(15);
const MAX_RESPAWNS: usize = 3;
const RESPAWN_WINDOW: Duration = Duration::from_secs(5 * 60);

pub(super) struct Running {
    pub(super) journal: Arc<Mutex<Journal>>,
    stop: Option<oneshot::Sender<()>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Drop for Running {
    fn drop(&mut self) {
        drop(self.stop.take());
        if let Some(thread) = self.thread.take()
            && thread.join().is_err()
        {
            eprintln!("bbd: sandbox: the gate watchdog panicked");
        }
    }
}

pub(super) struct GateMaps {
    pub ring: RingBuf<MapData>,
    pub open: Array<MapData, u32>,
    pub journal: Journal,
}

pub(super) fn start(
    mut maps: GateMaps,
    shared: &Arc<Shared>,
    scratch: &Path,
    worker: Worker,
    storage_ready: Arc<Notify>,
    gate_failed: Arc<Notify>,
) -> anyhow::Result<Running> {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()?;
    let ring = {
        let _entered = runtime.enter();
        // SAFETY: the ring owns its descriptor for the life of the registration.
        unsafe { AsyncFd::register_with_interest(maps.ring, Interest::READABLE) }
            .map_err(|e| e.into_parts().1)?
    };
    maps.open.set(0, &1, 0)?;
    let (stop, stopped) = oneshot::channel();
    let journal = Arc::new(Mutex::new(maps.journal));
    let mut watch = Watchdog {
        ring,
        open: maps.open,
        journal: journal.clone(),
        completion: Completion::new(shared.clone()),
        scratch: scratch.to_path_buf(),
        storage_ready,
        gate_failed,
        respawns: RespawnBudget::new(MAX_RESPAWNS, RESPAWN_WINDOW),
        next_work_id: 1,
        queued_timeouts: BTreeSet::new(),
    };
    let thread = std::thread::Builder::new()
        .name("gate".into())
        .spawn(move || runtime.block_on(watch.run(worker, stopped)))
        .context("starting the gate watchdog")?;
    Ok(Running {
        journal,
        stop: Some(stop),
        thread: Some(thread),
    })
}

struct Watchdog {
    ring: AsyncFd<RingBuf<MapData>>,
    open: Array<MapData, u32>,
    journal: Arc<Mutex<Journal>>,
    completion: Completion,
    scratch: PathBuf,
    storage_ready: Arc<Notify>,
    gate_failed: Arc<Notify>,
    respawns: RespawnBudget,
    next_work_id: u64,
    /// UIDs whose queued starts timed out while the worker was stuck, so they
    /// can retry once the worker recovers.
    queued_timeouts: BTreeSet<u32>,
}

enum Busy {
    Active(Work),
    /// The held start already timed out and was disposed of; wait briefly for
    /// the worker to return to its home namespace before replacing it.
    Abandoned {
        since: Instant,
        uid: u32,
    },
}

struct RespawnBudget {
    max: usize,
    window: Duration,
    recent: VecDeque<Instant>,
}

impl RespawnBudget {
    fn new(max: usize, window: Duration) -> Self {
        Self {
            max,
            window,
            recent: VecDeque::new(),
        }
    }

    fn take(&mut self, now: Instant) -> bool {
        while self
            .recent
            .front()
            .is_some_and(|at| now.saturating_duration_since(*at) >= self.window)
        {
            self.recent.pop_front();
        }
        if self.recent.len() >= self.max {
            return false;
        }
        self.recent.push_back(now);
        true
    }
}

impl Watchdog {
    async fn run(&mut self, mut worker: Worker, mut stopped: oneshot::Receiver<()>) {
        let mut queue = VecDeque::new();
        let mut busy: Option<Busy> = None;
        let mut storage_changed = false;
        let mut clean_stop = false;
        loop {
            // A worker that saw locked storage can still be placing its
            // stand-in when the key arrives. Check both before and after
            // advancing state so a worker replacement that clears `busy` with
            // an empty queue delivers the notification before sleeping.
            self.notify_storage_if_idle(&busy, &mut storage_changed);
            if !self.advance_state(&mut worker, &mut busy, &mut queue) {
                break;
            }
            self.notify_storage_if_idle(&busy, &mut storage_changed);
            let deadline = next_deadline(busy.as_ref(), &queue, WORKER_HANG_LIMIT);
            tokio::select! {
                biased;
                _ = &mut stopped => {
                    clean_stop = true;
                    break;
                }
                done = result_before_deadline(&mut worker.results, deadline) => {
                    if !self.handle_worker_poll(&mut worker, &mut busy, done) {
                        break;
                    }
                }
                ready = self.ring.readable_mut() => {
                    if !read_ring(ready, &self.open, &mut self.completion, &worker, &mut queue, &mut storage_changed) {
                        break;
                    }
                }
            }
        }
        self.close();
        drop(worker);
        self.dispose_journal();
        if !clean_stop {
            self.gate_failed.notify_one();
        }
    }

    fn notify_storage_if_idle(&self, busy: &Option<Busy>, storage_changed: &mut bool) {
        if busy.is_none() && std::mem::take(storage_changed) {
            self.storage_ready.notify_one();
        }
    }

    fn advance_state(
        &mut self,
        worker: &mut Worker,
        busy: &mut Option<Busy>,
        queue: &mut VecDeque<GateEvent>,
    ) -> bool {
        if !self.drain_expired_queue(queue) {
            return false;
        }
        if let Some(Busy::Active(_)) = busy {
            if busy
                .as_ref()
                .is_some_and(|b| matches!(b, Busy::Active(w) if remaining(&w.event).is_zero()))
                && let Some(Busy::Active(work)) = busy.take()
            {
                let sync_cancel = work.event.kind == GATE_OPTIONAL;
                // Cancel any further device-state mutation before disposing of
                // the process. If an optional start is still mid-write after
                // the brief sync bound, keep the journal entry and close gate.
                if !worker.cancel(work.id, sync_cancel)
                    || !self.abandon_work(&work.event, Part::MountTimedOut)
                {
                    return false;
                }
                *busy = Some(Busy::Abandoned {
                    since: Instant::now(),
                    uid: work.event.uid,
                });
            }
            return true;
        }
        if let Some(Busy::Abandoned { since, uid }) = *busy {
            if since.elapsed() >= WORKER_HANG_LIMIT {
                self.queued_timeouts.insert(uid);
                if !self.replace_worker(worker, "mount worker stayed unresponsive") {
                    return false;
                }
                *busy = None;
            } else {
                return true;
            }
        }
        while let Some(event) = queue.pop_front() {
            if remaining(&event).is_zero() {
                self.queued_timeouts.insert(event.uid);
                if !self.abandon_work(&event, Part::MountTimedOut) {
                    return false;
                }
                continue;
            }
            let id = self.next_work_id;
            self.next_work_id = self.next_work_id.wrapping_add(1).max(1);
            let work = self.completion.work(id, event);
            let sent = worker.starts.try_send(Work {
                id,
                event,
                policy: work.policy.clone(),
            });
            if sent.is_err() {
                self.queued_timeouts.insert(event.uid);
                if !self.abandon_work(&event, Part::MountStartFailed) {
                    return false;
                }
                if !self.replace_worker(worker, "mount worker stopped accepting starts") {
                    return false;
                }
                continue;
            }
            *busy = Some(Busy::Active(work));
            break;
        }
        // Re-arm any queued starts that expired while the worker was stuck or
        // starting its replacement once the worker is healthy again.
        if !self.queued_timeouts.is_empty() {
            self.rearm_queued_timeouts();
        }
        true
    }

    fn handle_worker_poll(
        &mut self,
        worker: &mut Worker,
        busy: &mut Option<Busy>,
        poll: Option<Option<Done>>,
    ) -> bool {
        let Some(received) = poll else {
            // Deadline elapsed; `advance_state` handles the expired item next.
            return true;
        };
        let Some(done) = received else {
            match busy.take() {
                Some(Busy::Active(work)) => {
                    let sync_cancel = work.event.kind == GATE_OPTIONAL;
                    if !worker.cancel(work.id, sync_cancel)
                        || !self.abandon_work(&work.event, Part::MountStartFailed)
                    {
                        return false;
                    }
                }
                Some(Busy::Abandoned { uid, .. }) => {
                    self.queued_timeouts.insert(uid);
                }
                None => {}
            }
            return self.replace_worker(worker, "mount worker exited unexpectedly");
        };
        let lost = done.lost;
        let abandoned_uid = match busy.take() {
            Some(Busy::Active(work)) => {
                if !self.finish_work(worker, work, done) {
                    return false;
                }
                None
            }
            Some(Busy::Abandoned { uid, .. }) => {
                self.queued_timeouts.insert(uid);
                Some(uid)
            }
            None => None,
        };
        if lost {
            return self.replace_worker(worker, "mount worker could not leave an app namespace");
        }
        if abandoned_uid.is_some() {
            self.rearm_queued_timeouts();
        }
        true
    }

    fn drain_expired_queue(&mut self, queue: &mut VecDeque<GateEvent>) -> bool {
        while queue
            .front()
            .is_some_and(|event| remaining(event).is_zero())
        {
            if let Some(event) = queue.pop_front() {
                self.queued_timeouts.insert(event.uid);
                if !self.abandon_work(&event, Part::MountTimedOut) {
                    return false;
                }
            }
        }
        true
    }

    fn abandon_work(&mut self, event: &GateEvent, cause: Part) -> bool {
        match self.completion.abandon(event, cause) {
            Ok(()) => {
                self.forget(event);
                true
            }
            Err(e) => {
                // Retain the journal entry so shutdown or restart can settle it.
                self.completion.log(event.uid, &e);
                false
            }
        }
    }

    fn rearm_queued_timeouts(&mut self) {
        for uid in std::mem::take(&mut self.queued_timeouts) {
            self.completion.shared.recover_uid(uid);
        }
    }

    fn replace_worker(&mut self, worker: &mut Worker, reason: &str) -> bool {
        if !self.respawns.take(Instant::now()) {
            eprintln!("bbd: sandbox: {reason}; respawn limit reached, closing gate");
            return false;
        }
        match worker.respawn(&self.completion.shared, &self.scratch) {
            Ok(()) => {
                eprintln!("bbd: sandbox: {reason}; started a replacement mount worker");
                self.rearm_queued_timeouts();
                true
            }
            Err(e) => {
                eprintln!("bbd: sandbox: {reason}; cannot start replacement worker: {e:#}");
                false
            }
        }
    }

    fn finish_work(&mut self, worker: &Worker, work: Work, done: Done) -> bool {
        let event = work.event;
        if let Err(e) = self.completion.complete_work(worker, work, done) {
            self.completion.log(event.uid, &e);
            return false;
        }
        self.forget(&event);
        true
    }

    fn dispose_journal(&mut self) {
        // Include starts reported after the last read, and ones reserved
        // by a probe just before the gate closed.
        let events = journal_events(&lock(&self.journal));
        match events {
            Ok(mut events) => {
                events.sort_unstable_by_key(GateEvent::at_ns);
                for event in events {
                    match self.completion.abandon(&event, Part::MountTimedOut) {
                        Ok(()) => self.forget(&event),
                        Err(e) => self.completion.log(event.uid, &e),
                    }
                }
            }
            Err(e) => eprintln!("bbd: sandbox: cannot read the gate journal: {e}"),
        }
        if lock(&self.journal).keys().next().is_none()
            && let Err(e) = fs::remove_file(PIN)
        {
            eprintln!("bbd: sandbox: cannot remove the empty gate journal: {e}");
        }
    }

    fn forget(&mut self, event: &GateEvent) {
        if let Err(e) = lock(&self.journal).remove(&event.process_key()) {
            self.completion.log(event.uid, &e.into());
        }
    }

    fn close(&mut self) {
        if self.completion.shared.open.swap(false, Ordering::AcqRel)
            && let Err(e) = self.open.set(0, &0, 0)
        {
            eprintln!("bbd: sandbox: cannot mark the gate closed in the kernel: {e:?}");
        }
    }
}

impl Drop for Watchdog {
    fn drop(&mut self) {
        self.close();
    }
}

fn read_ring(
    ready: io::Result<tokio::io::unix::AsyncFdReadyMutGuard<'_, RingBuf<MapData>>>,
    open: &Array<MapData, u32>,
    completion: &mut Completion,
    worker: &Worker,
    queue: &mut VecDeque<GateEvent>,
    storage_changed: &mut bool,
) -> bool {
    let mut ready = match ready {
        Ok(ready) => ready,
        Err(e) => {
            eprintln!("bbd: sandbox: cannot read gate events: {e}");
            return false;
        }
    };
    ready.clear_ready();
    let ring = ready.get_inner_mut();
    while let Some(item) = ring.next() {
        let Some(event) = read_event::<GateEvent>(&item) else {
            continue;
        };
        match event.kind {
            GATE_STORAGE_READY => *storage_changed = true,
            GATE_MISSED | GATE_MISSED_NEW => completion.missed(&event),
            GATE_RECORD => worker.record(completion.work(0, event)),
            _ => queue.push_back(event),
        }
    }
    match open.get(&0, 0) {
        Ok(1) => true,
        Ok(_) => false,
        Err(e) => {
            eprintln!("bbd: sandbox: cannot read the gate state: {e}");
            false
        }
    }
}

fn remaining(event: &GateEvent) -> Duration {
    let now = clock_ns(libc::CLOCK_MONOTONIC) as u64;
    Duration::from_nanos(
        event
            .at_ns()
            .saturating_add(GATE_WAIT_NS)
            .saturating_sub(now),
    )
}

fn next_deadline(
    busy: Option<&Busy>,
    queue: &VecDeque<GateEvent>,
    hang_limit: Duration,
) -> Option<Duration> {
    let busy_left = busy.map(|busy| match busy {
        Busy::Active(work) => remaining(&work.event),
        Busy::Abandoned { since, .. } => hang_limit.saturating_sub(since.elapsed()),
    });
    busy_left
        .into_iter()
        .chain(queue.front().map(remaining))
        .min()
}

async fn wait_until(remaining: Option<Duration>) {
    match remaining {
        Some(left) => tokio::time::sleep(left).await,
        None => std::future::pending().await,
    }
}

/// Returns `None` when the deadline elapsed, `Some(None)` when the worker
/// channel closed, and `Some(Some(done))` when a result arrived.
async fn result_before_deadline(
    results: &mut mpsc::UnboundedReceiver<Done>,
    deadline: Option<Duration>,
) -> Option<Option<Done>> {
    tokio::select! {
        biased;
        _ = wait_until(deadline) => None,
        done = results.recv() => Some(done),
    }
}

pub(super) struct Completion {
    shared: Arc<Shared>,
    failures: Limited,
}

impl Completion {
    pub(super) fn new(shared: Arc<Shared>) -> Self {
        Self {
            shared,
            failures: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
        }
    }

    fn work(&self, id: u64, event: GateEvent) -> Work {
        Work {
            id,
            policy: read(&self.shared.apps).get(&event.uid).cloned(),
            event,
        }
    }

    pub(super) fn complete_work(
        &mut self,
        worker: &Worker,
        work: Work,
        done: Done,
    ) -> anyhow::Result<()> {
        let may_record = matches!(done.held, Ok(Held::Sandboxed));
        if let Some(process) = done.process {
            self.finish(
                &work.event,
                work.policy.as_ref(),
                &process,
                done.held,
                done.cause,
            )?;
        } else {
            self.abandon(&work.event, done.cause)?;
        }
        if may_record {
            // Recording can have changed while the required mounts were prepared.
            worker.record(self.work(0, work.event));
        }
        Ok(())
    }

    fn missed(&mut self, event: &GateEvent) {
        let work = self.work(0, *event);
        if event.kind == GATE_MISSED_NEW {
            match work.policy {
                Some(policy) => policy.unhidden.started(event.pid, policy.mounts.hidden),
                None => self.tell_unknown(event.uid),
            }
            return;
        }
        if let Some(policy) = work
            .policy
            .as_ref()
            .filter(|app| required((app.mounts, app.resolver)))
        {
            lock(&policy.health).missed_stop();
            lock(&self.shared.stats).failed += 1;
            // Only the kernel can target a start whose generation it could
            // not read. A reused PID must never receive the fallback signal.
            if (event.start_low != 0 || event.start_high != 0)
                && let Err(e) = end_missed_start(event)
            {
                self.log(event.uid, &e);
            }
        }
    }

    fn abandon(&mut self, event: &GateEvent, cause: Part) -> anyhow::Result<()> {
        let work = self.work(0, *event);
        let Some(process) = open_process(event)? else {
            if event.kind == GATE_NEW && read(&self.shared.auto).ends_queued_start(event.uid) {
                self.tell_unknown(event.uid);
            }
            return Ok(());
        };
        if !remaining(event).is_zero() {
            // Closing can race a probe that has journaled its stop but
            // has yet to leave the syscall that delivers it.
            // Send the final disposition even if the stop was not observed.
            let _ = super::admission::wait_for_stop(event.pid as i32, remaining(event));
        }
        self.finish(
            event,
            work.policy.as_ref(),
            &process,
            Err(anyhow::anyhow!("admission unavailable")),
            cause,
        )
    }

    pub(super) fn finish(
        &mut self,
        event: &GateEvent,
        policy: Option<&Arc<Gated>>,
        process: &Process,
        held: anyhow::Result<Held>,
        cause: Part,
    ) -> anyhow::Result<()> {
        let shared = &self.shared;
        let mut rescan = false;
        let admitted = matches!(held, Ok(Held::Sandboxed));
        let signal = match held {
            Ok(Held::Sandboxed) => {
                let elapsed =
                    (clock_ns(libc::CLOCK_MONOTONIC) as u64).saturating_sub(event.at_ns());
                lock(&shared.stats).admit(elapsed / 1000);
                if let Some(policy) = policy {
                    lock(&policy.health).admitted();
                }
                libc::SIGCONT
            }
            Ok(Held::NotOurs) => libc::SIGCONT,
            Ok(Held::New) if read(&shared.auto).ends_queued_start(event.uid) => {
                rescan = true;
                lock(&shared.stats).unknown += 1;
                libc::SIGKILL
            }
            Ok(Held::New) => libc::SIGCONT,
            Ok(Held::Stale) if read(&shared.auto).releases(event.uid) => libc::SIGCONT,
            Ok(Held::Stale) => {
                rescan = true;
                lock(&shared.stats).failed += 1;
                self.failure_signal(event, policy, Some(Part::MountSetupFailed), |_| true)
            }
            Ok(Held::Refused) => {
                lock(&shared.stats).failed += 1;
                self.failure_signal(event, policy, None, |_| true)
            }
            Err(e) => {
                let signal = self.failure_signal(event, policy, Some(cause), verified_child);
                if let Some(policy) = policy.filter(|app| app.mounts.hidden.any()) {
                    policy.unhidden.started(event.pid, policy.mounts.hidden);
                }
                let lacks_view = e.is::<ViewMissing>();
                if lacks_view && let Some(policy) = policy {
                    lock(&policy.health).lacks_view();
                }
                // The file system with its shared folders may be started again.
                rescan = lacks_view
                    || event.kind == GATE_NEW && read(&shared.auto).ends_queued_start(event.uid);
                lock(&shared.stats).failed += 1;
                self.log(event.uid, &e);
                signal
            }
        };
        signal_process(process, signal)?;
        if rescan {
            self.tell_unknown(event.uid);
        }
        if admitted && let Some(told) = lock(&self.shared.admitted).as_ref() {
            told(event.uid);
        }
        Ok(())
    }

    fn failure_signal(
        &self,
        event: &GateEvent,
        policy: Option<&Arc<Gated>>,
        cause: Option<Part>,
        verified: impl FnOnce(&GateEvent) -> bool,
    ) -> i32 {
        if policy
            .is_some_and(|policy| verified(event) && self.shared.refuse(event.uid, policy, cause))
        {
            libc::SIGKILL
        } else {
            libc::SIGCONT
        }
    }

    fn tell_unknown(&self, uid: u32) {
        if let Some(told) = lock(&self.shared.unknown).as_ref() {
            told(uid);
        }
    }

    fn log(&mut self, uid: u32, e: &anyhow::Error) {
        self.failures.log(format_args!(
            "bbd: sandbox: admission of uid {uid} failed: {e:#}"
        ));
    }
}

fn end_missed_start(event: &GateEvent) -> anyhow::Result<()> {
    if let Some(process) = open_process(event)? {
        signal_process(&process, libc::SIGKILL)?;
    }
    Ok(())
}

fn signal_process(process: &Process, signal: i32) -> anyhow::Result<()> {
    match process.signal(signal) {
        Ok(()) => Ok(()),
        Err(e) if e.raw_os_error() == Some(libc::ESRCH) => Ok(()),
        Err(e) => Err(e).context("disposing of a held start"),
    }
}

fn verified_child(event: &GateEvent) -> bool {
    uid_of_pid(event.pid) == Some(event.uid)
        && matches!(check_started_by_zygote(event.pid as i32), Ok(Some(_)))
}

pub(super) fn holds_process(journal: &Journal, pid: i32, start: u64) -> bool {
    // /proc exposes ticks rather than nanoseconds. The watchdog retains
    // the journal entry while a start is queued or with the worker, and
    // the lock prevents watchdog deletion from restarting the iterator.
    journal.keys().any(|key| {
        // A failed lookup cannot establish that the gate holds this PID.
        key.is_ok_and(|[held, low, high]| held == pid as u32 && start_ticks(low, high) == start)
    })
}

fn journal_events(journal: &Journal) -> Result<Vec<GateEvent>, aya::maps::MapError> {
    journal
        .iter()
        .map(|row| {
            let ([pid, start_low, start_high], [uid, at_ns_low, at_ns_high, kind]) = row?;
            Ok(GateEvent {
                pid,
                start_low,
                start_high,
                uid,
                at_ns_low,
                at_ns_high,
                kind,
            })
        })
        .collect()
}

/// The journal of a daemon that has ended, if it left one.
fn left_journal() -> anyhow::Result<Option<Journal>> {
    match fs::symlink_metadata(PIN) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        result => {
            result.context("locating the gate journal")?;
        }
    }
    let map = Map::from_map_data(MapData::from_pin(PIN)?)?;
    Ok(Some(Journal::try_from(map)?))
}

/// Only an exact, still-stopped generation in the previous daemon's
/// journal belongs to this recovery. Debugger and app stops are untouched.
pub(super) fn recover(sandbox: Option<&Sandbox>) -> anyhow::Result<()> {
    let Some(mut journal) = left_journal()? else {
        return Ok(());
    };
    for event in journal_events(&journal)? {
        settle(&mut journal, &event, || {
            event.kind == GATE_REQUIRED
                && sandbox.is_some_and(|sandbox| {
                    sandbox
                        .snapshot_read()
                        .get(&event.uid)
                        .is_some_and(|entry| {
                            sandbox.items(entry).mounts().required() && sandbox.owns(entry)
                        })
                })
                && verified_child(&event)
        })?;
    }
    fs::remove_file(PIN).context("removing the old gate journal")
}

/// Let go the starts a daemon that has ended held only for optional mounts. The
/// next daemon sees to the others, but can be minutes away.
pub(super) fn release_optional() -> anyhow::Result<()> {
    let Some(mut journal) = left_journal()? else {
        return Ok(());
    };
    for event in journal_events(&journal)? {
        if event.kind == GATE_OPTIONAL {
            settle(&mut journal, &event, || false)?;
        }
    }
    Ok(())
}

/// End the process of `event` if it is `still_required` to have its mounts, or
/// let it go. Its entry is then removed from the journal.
fn settle(
    journal: &mut Journal,
    event: &GateEvent,
    still_required: impl FnOnce() -> bool,
) -> anyhow::Result<()> {
    // No signal may be sent without observing the old stop.
    if let Some(process) = open_process(event)?
        && state_of(event.pid as i32) == Some('T')
    {
        let signal = if still_required() {
            libc::SIGKILL
        } else {
            libc::SIGCONT
        };
        signal_process(&process, signal)?;
    }
    journal.remove(&event.process_key()).map_err(Into::into)
}

#[cfg(test)]
mod tests {
    use super::super::{
        Resolver,
        admission::tests::{keeper, new_app_start},
    };
    use super::*;
    use crate::sandbox::{Entry, Resumed, Status, items::Settings, sweep::Restart};
    use crate::sync::write;
    use std::path::Path;

    #[tokio::test]
    async fn a_stopped_start_is_resumed_when_the_worker_exits_or_misses_the_deadline() {
        for worker_exits in [true, false] {
            let (_, shared, _) = keeper(Path::new("/unused"));
            let mut child = std::process::Command::new("sleep")
                .arg("30")
                .spawn()
                .unwrap();
            let process = Process::open_proc(child.id()).unwrap();
            process.signal(libc::SIGSTOP).unwrap();
            super::super::admission::wait_stopped(child.id() as i32).unwrap();
            let mut event = new_app_start(child.id());
            let now = clock_ns(libc::CLOCK_MONOTONIC) as u64;
            let at = now.saturating_sub(GATE_WAIT_NS - 20_000_000);
            event.at_ns_low = at as u32;
            event.at_ns_high = (at >> 32) as u32;

            let mut stale = event;
            stale.start_low = stale.start_low.wrapping_add(1_000_000_000);
            assert!(open_process(&stale).unwrap().is_none());
            let (send, mut receive) = mpsc::unbounded_channel();
            let _worker = (!worker_exits).then_some(send);
            let mut completion = Completion::new(shared);
            let busy = Busy::Active(completion.work(1, event));
            let deadline = next_deadline(Some(&busy), &VecDeque::new(), WORKER_HANG_LIMIT);
            let poll = result_before_deadline(&mut receive, deadline).await;
            assert_eq!(poll.is_some(), worker_exits);
            if let Some(done) = poll {
                assert!(done.is_none());
            }
            let resumed = completion.abandon(&event, Part::MountTimedOut).is_ok()
                && !still_stopped(child.id())
                && child.try_wait().unwrap().is_none();
            let _ = child.kill();
            let _ = child.wait();
            assert!(resumed);
        }
    }

    fn still_stopped(pid: u32) -> bool {
        let deadline = std::time::Instant::now() + Duration::from_secs(1);
        loop {
            let stopped = state_of(pid as i32) == Some('T');
            if !stopped || std::time::Instant::now() >= deadline {
                return stopped;
            }
            std::thread::sleep(Duration::from_millis(1));
        }
    }

    #[test]
    fn worker_respawn_budget_caps_bursts_and_recovers_after_window() {
        let mut budget = RespawnBudget::new(2, Duration::from_secs(60));
        let start = Instant::now();
        assert!(budget.take(start));
        assert!(budget.take(start + Duration::from_secs(10)));
        assert!(!budget.take(start + Duration::from_secs(59)));
        assert!(budget.take(start + Duration::from_secs(60)));
        assert!(!budget.take(start + Duration::from_secs(61)));
        assert!(budget.take(start + Duration::from_secs(70)));
    }

    #[test]
    fn abandoned_worker_deadline_caps_wait_and_respects_queued_starts() {
        let since = Instant::now() - Duration::from_secs(10);
        let busy = Busy::Abandoned { since, uid: 10100 };
        let no_queue = next_deadline(Some(&busy), &VecDeque::new(), WORKER_HANG_LIMIT).unwrap();
        assert!(no_queue <= Duration::from_secs(5));

        let mut queued = new_app_start(0);
        let now = clock_ns(libc::CLOCK_MONOTONIC) as u64;
        let at = now.saturating_sub(GATE_WAIT_NS - 50_000_000);
        queued.at_ns_low = at as u32;
        queued.at_ns_high = (at >> 32) as u32;
        let with_queue =
            next_deadline(Some(&busy), &VecDeque::from([queued]), WORKER_HANG_LIMIT).unwrap();
        assert!(with_queue <= Duration::from_millis(100));
    }

    #[test]
    fn a_missed_required_start_is_ended_and_its_cause_is_reported() {
        use std::os::unix::process::ExitStatusExt as _;

        let (_, shared, _) = keeper(Path::new("/unused"));
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .unwrap();
        let process = Process::open(child.id() as i32).unwrap();
        let mut event = new_app_start(child.id());
        event.kind = GATE_MISSED;
        let (_, gated) = register_mount_policy(&shared, event.uid);
        let mut completion = Completion::new(shared.clone());
        let mut new = event;
        new.kind = GATE_MISSED_NEW;
        completion.missed(&new);
        let mut stale = event;
        stale.start_low = stale.start_low.wrapping_add(1_000_000_000);
        completion.missed(&stale);
        let stale_left_running = !process.exited(20).unwrap();
        completion.missed(&event);
        let exited = process.exited(1000).unwrap();
        if !exited {
            child.kill().unwrap();
        }
        let status = child.wait().unwrap();
        assert!(stale_left_running);
        assert!(exited);
        assert_eq!(status.signal(), Some(libc::SIGKILL));
        assert_eq!(lock(&gated.health).cause(), Some(Part::MountStartFailed));
        assert_eq!(lock(&shared.stats).failed, 2);
    }

    fn register_mount_policy(shared: &Shared, uid: u32) -> (Resumed, Arc<Gated>) {
        let app = Resumed {
            entry: Entry {
                uid,
                package: "com.example.app".into(),
                install_id: "install".into(),
                enabled: true,
                android_id: String::new(),
                saved_ops: String::new(),
                saved_permissions: String::new(),
                created: 0,
                settings: String::new(),
            },
            items: Settings::default(),
            packages: Vec::new(),
        };
        let gated = Arc::new(Gated {
            package: app.entry.package.clone(),
            install_id: app.entry.install_id.clone(),
            packages: Vec::new(),
            mounts: app.items.mounts(),
            resolver: Resolver::None,
            health: Default::default(),
            relay_failed: None,
            unhidden: Arc::default(),
        });
        write(&shared.apps).insert(uid, gated.clone());
        (app, gated)
    }

    #[test]
    fn a_mount_policy_is_resumed_only_after_a_complete_sweep() {
        let (_, shared, _) = keeper(Path::new("/unused"));
        let (app, _) = register_mount_policy(&shared, new_app_start(0).uid);
        let mut restart = Restart::new(
            super::super::MountReadiness {
                shared,
                journal: None,
            },
            std::path::PathBuf::from("/unused"),
        );
        let mut sweeps = 0;
        for complete in [false, true, true] {
            restart.resume_with(std::slice::from_ref(&app), |_, _| {
                sweeps += 1;
                complete
            });
        }
        assert_eq!(sweeps, 2);
    }

    fn hiding_policy() -> Arc<Gated> {
        Arc::new(Gated {
            package: "com.example.app".into(),
            install_id: "install".into(),
            packages: Vec::new(),
            mounts: crate::sandbox::items::Mounts {
                hidden: crate::sandbox::items::Hidden::DEBUGGING,
                ..Default::default()
            },
            resolver: Resolver::Record,
            health: Default::default(),
            relay_failed: None,
            unhidden: Arc::default(),
        })
    }

    #[test]
    fn a_start_the_kernel_could_not_stop_is_reported() {
        let (_, shared, _) = keeper(Path::new("/unused"));
        let event = GateEvent {
            kind: GATE_MISSED_NEW,
            ..new_app_start(std::process::id())
        };
        let policy = hiding_policy();
        write(&shared.apps).insert(event.uid, policy.clone());
        assert!(!policy.unhidden.shown().any());
        Completion::new(shared.clone()).missed(&event);
        assert!(policy.unhidden.shown().any());
    }

    #[test]
    fn a_start_whose_optional_mounts_fail_goes_on_and_is_reported() {
        let (_, shared, _) = keeper(Path::new("/unused"));
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .unwrap();
        let process = Process::open_proc(child.id()).unwrap();
        process.signal(libc::SIGSTOP).unwrap();
        super::super::admission::wait_stopped(child.id() as i32).unwrap();
        let mut event = new_app_start(child.id());
        event.kind = GATE_OPTIONAL;
        let policy = hiding_policy();
        write(&shared.apps).insert(event.uid, policy.clone());
        assert!(!policy.unhidden.shown().any());
        let mut completion = Completion::new(shared.clone());
        let cause = Some(Part::MountSetupFailed);
        let signal = completion.failure_signal(&event, Some(&policy), cause, |_| true);
        assert_eq!(signal, libc::SIGCONT);
        completion
            .finish(
                &event,
                Some(&policy),
                &process,
                Err(anyhow::anyhow!("no mounts")),
                Part::MountSetupFailed,
            )
            .unwrap();
        assert!(!still_stopped(child.id()));
        assert!(child.try_wait().unwrap().is_none());
        assert!(policy.unhidden.shown().any());
        assert!(lock(&policy.health).cause().is_none());
        let mut status = Status::default();
        shared.report_gate(&mut status);
        assert!(status.mount_failures.is_empty());
        assert!(status.mount_launch_refused.is_empty());
        child.kill().unwrap();
        child.wait().unwrap();
    }

    #[test]
    fn a_closed_gate_reports_registered_required_mounts_as_refusing_launches() {
        let (_, shared, _) = keeper(Path::new("/unused"));
        let event = new_app_start(0);
        register_mount_policy(&shared, event.uid);
        shared.open.store(false, Ordering::Release);
        let mut closed = Status::default();
        shared.report_gate(&mut closed);
        assert_eq!(closed.mount_failures[&event.uid], Part::MountStartFailed);
        assert!(closed.mount_launch_refused.contains(&event.uid));
    }

    #[test]
    fn repeated_mount_failures_refuse_starts_report_the_cause_and_skip_sweeps() {
        let (_, shared, _) = keeper(Path::new("/unused"));
        let event = new_app_start(0);
        let (app, gated) = register_mount_policy(&shared, event.uid);
        let completion = Completion::new(shared.clone());
        let mut restart = Restart::new(
            super::super::MountReadiness {
                shared: shared.clone(),
                journal: None,
            },
            std::path::PathBuf::from("/unused"),
        );
        let mut sweeps = 0;
        let apps = std::slice::from_ref(&app);
        let decision = |cause| {
            let work = completion.work(1, event);
            completion.failure_signal(&event, work.policy.as_ref(), cause, |_| true)
        };
        let status = || {
            let mut status = Status {
                gate: true,
                ..Status::default()
            };
            shared.report_mounts(&mut status);
            status
        };

        assert_eq!(decision(Some(Part::MountSetupFailed)), libc::SIGKILL);
        for _ in 0..5 {
            assert!(lock(&gated.health).refuses_start());
            assert_eq!(decision(None), libc::SIGKILL);
            let status = status();
            assert_eq!(status.mount_failures[&event.uid], Part::MountSetupFailed);
            assert!(status.mount_launch_refused.contains(&event.uid));
            assert!(!status.gated_uids.contains(&event.uid));
            restart.resume_with(apps, |_, _| {
                sweeps += 1;
                true
            });
        }
        assert_eq!(sweeps, 0);

        lock(&gated.health).recover();
        assert!(!lock(&gated.health).refuses_start());
        assert_eq!(status().mount_failures[&event.uid], Part::MountSetupFailed);
        restart.resume_with(apps, |_, _| {
            sweeps += 1;
            true
        });
        assert_eq!(sweeps, 0);

        assert_eq!(decision(Some(Part::MountTimedOut)), libc::SIGKILL);
        assert!(lock(&gated.health).refuses_start());
        assert_eq!(status().mount_failures[&event.uid], Part::MountTimedOut);

        write(&shared.apps).remove(&event.uid);
        assert_eq!(decision(None), libc::SIGCONT);
    }
}
