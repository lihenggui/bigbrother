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

use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use super::*;
use crate::sandbox::{Effect, Entry, items::Settings};

struct RecordingGate(Arc<AtomicUsize>);

impl Effect for RecordingGate {
    fn name(&self) -> &'static str {
        "recording gate"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn update(
        &mut self,
        _: &mut Entry,
        _: &[String],
        _: &Settings,
        _: &Settings,
    ) -> anyhow::Result<()> {
        Ok(())
    }

    fn relay_stopped(&mut self) {
        self.0.fetch_add(1, Ordering::Relaxed);
    }
}

#[test]
fn an_idle_sandbox_has_no_timer_to_arm() {
    let writer = SandboxStore::open(Path::new(":memory:")).unwrap();
    let mut sandbox = Sandbox::load(&writer, Vec::new(), None).unwrap();
    assert_eq!(
        maintenance_deadline(&mut sandbox, Instant::now(), 100),
        None
    );
}

#[test]
fn a_pending_appops_recovery_arms_the_timer_at_startup() {
    let writer = SandboxStore::open(Path::new(":memory:")).unwrap();
    writer
        .stage_appops(&crate::store::AppOpsUndo {
            uid: 10100,
            package: "com.example.app".into(),
            install_id: "installation".into(),
            preimage: "android:camera=default".into(),
            attempts: 0,
        })
        .unwrap();
    let mut sandbox = Sandbox::load(&writer, Vec::new(), None).unwrap();
    sandbox.resume(&writer, &mut Packages::new("/dev/null"));
    let now = Instant::now();
    let scheduled = maintenance_deadline(&mut sandbox, now, 100);
    assert_eq!(scheduled, sandbox.next_appops_recovery());
    assert!(scheduled.is_some_and(|due| due <= now));
}

struct ExpiringGate(Option<i64>);

impl Effect for ExpiringGate {
    fn name(&self) -> &'static str {
        "expiring gate"
    }

    fn enable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn disable(&mut self, _: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    fn update(
        &mut self,
        _: &mut Entry,
        _: &[String],
        _: &Settings,
        _: &Settings,
    ) -> anyhow::Result<()> {
        Ok(())
    }

    fn next_network_expiry(&self, at: Instant, wall: i64) -> Option<Instant> {
        self.0
            .map(|expiry| at + Duration::from_secs((expiry - wall).max(0) as u64))
    }

    fn expire_network(&mut self, _: &sandbox::Snapshot, _: Instant, _: i64) {
        self.0 = None;
    }
}

#[test]
fn a_network_expiry_arms_only_until_the_address_expires() {
    let writer = SandboxStore::open(Path::new(":memory:")).unwrap();
    let mut sandbox =
        Sandbox::load(&writer, vec![Box::new(ExpiringGate(Some(102)))], None).unwrap();
    let now = Instant::now();
    let deadline = now + Duration::from_secs(2);
    assert_eq!(maintenance_deadline(&mut sandbox, now, 100), Some(deadline));
    sandbox.run_network_work(now, 100);
    assert_eq!(maintenance_deadline(&mut sandbox, now, 100), Some(deadline));
    sandbox.run_network_work(deadline, 102);
    assert_eq!(maintenance_deadline(&mut sandbox, deadline, 102), None);
}

#[test]
fn relay_loss_and_shutdown_start_the_recording_cover_cleanup_once() {
    let writer = SandboxStore::open(Path::new(":memory:")).unwrap();
    let cleanups = Arc::new(AtomicUsize::new(0));
    let live = || LiveSandbox {
        sandbox: Sandbox::load(
            &writer,
            vec![Box::new(RecordingGate(cleanups.clone()))],
            None,
        )
        .unwrap(),
        relay: Serving::default(),
        recording_covers: true,
    };

    let mut after_loss = live();
    stop_relay(&mut after_loss, Path::new(":memory:"));
    assert_eq!(cleanups.load(Ordering::Relaxed), 1);
    drop(after_loss);
    assert_eq!(cleanups.load(Ordering::Relaxed), 1);

    drop(live());
    assert_eq!(cleanups.load(Ordering::Relaxed), 2);
}

fn run_sandbox_once(db: &Path, cleanups: &Arc<AtomicUsize>, lose_relay: bool) {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let store = SandboxStore::open(db).unwrap();
    let sandbox = Sandbox::load(
        &store,
        vec![Box::new(RecordingGate(cleanups.clone()))],
        None,
    )
    .unwrap();
    let names_stopped = Arc::new(Notify::new());
    let (_new_starts_tx, new_starts) = tokio::sync::mpsc::channel(1);
    let parts = SandboxParts {
        sandbox: LiveSandbox {
            sandbox,
            relay: Serving::default(),
            recording_covers: true,
        },
        store,
        db: db.to_path_buf(),
        packages_list: "/dev/null".into(),
        new_starts,
        found: Arc::new(Notify::new()),
        helper_restarted: Arc::new(Notify::new()),
        contacts_changed: Arc::new(Notify::new()),
        networks_changed: Arc::new(Notify::new()),
        bridge: crate::helper::Bridge::new(),
        names_stopped: names_stopped.clone(),
        storage_ready: Arc::new(Notify::new()),
        listeners_changed: Arc::new(Notify::new()),
    };
    let (stop_tx, stop_rx) = tokio::sync::oneshot::channel();
    let (listening_tx, listening_rx) = mpsc::channel();
    let seen = cleanups.clone();
    let local = tokio::task::LocalSet::new();
    rt.block_on(local.run_until(async move {
        let task = tokio::task::spawn_local(run_sandbox(parts, stop_rx, listening_tx));
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                match listening_rx.try_recv() {
                    Ok(()) => break,
                    Err(mpsc::TryRecvError::Empty) => tokio::task::yield_now().await,
                    Err(mpsc::TryRecvError::Disconnected) => {
                        panic!("sandbox stopped before signaling readiness")
                    }
                }
            }
        })
        .await
        .expect("timed out waiting for sandbox readiness");
        if lose_relay {
            let before = seen.load(Ordering::Relaxed);
            names_stopped.notify_one();
            tokio::time::timeout(Duration::from_secs(5), async {
                while seen.load(Ordering::Relaxed) == before {
                    tokio::task::yield_now().await;
                }
            })
            .await
            .expect("timed out waiting for relay-loss cleanup");
        }
        stop_tx.send(()).unwrap();
        tokio::time::timeout(Duration::from_secs(5), task)
            .await
            .expect("timed out waiting for sandbox shutdown")
            .unwrap();
    }));
}

#[test]
fn clean_shutdown_preserves_net_names_coverage_while_relay_loss_clears_it() {
    let dir =
        std::env::temp_dir().join(format!("bbd-sandbox-host-net-names-{}", std::process::id()));
    if dir.exists() {
        std::fs::remove_dir_all(&dir).unwrap();
    }
    std::fs::create_dir_all(&dir).unwrap();
    let db = dir.join("bb.db");
    let writer = crate::store::Writer::open(&db).unwrap();
    writer.set_meta("coverage_net_names", 1).unwrap();
    drop(writer);

    let cleanups = Arc::new(AtomicUsize::new(0));
    run_sandbox_once(&db, &cleanups, false);
    assert_eq!(cleanups.load(Ordering::Relaxed), 1);
    let reader = crate::store::Reader::open(&db).unwrap();
    assert_eq!(reader.meta().unwrap().get("coverage_net_names"), Some(&1));
    drop(reader);

    run_sandbox_once(&db, &cleanups, true);
    assert_eq!(cleanups.load(Ordering::Relaxed), 2);
    let reader = crate::store::Reader::open(&db).unwrap();
    assert_eq!(reader.meta().unwrap().get("coverage_net_names"), Some(&0));
    drop(reader);

    std::fs::remove_dir_all(&dir).unwrap();
}
