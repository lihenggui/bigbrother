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

//! One optional writer for the derived database. Rebuilding or running
//! out of space here never rolls back a committed recording batch.

use std::{
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
        mpsc::{self, SyncSender, TrySendError},
    },
    thread,
    time::{Duration, Instant},
};

use rusqlite::{Connection, ErrorCode};

use super::{CACHE_BYTES, cache_path, discard, refresh, revision};
use crate::{
    record::Mode,
    store::budget::{FREE_RESERVE, has_free_space},
};

// At most one queued and one active batch. A larger batch just asks the
// worker to read the current database instead of copying all the keys.
const MAX_DELTAS: usize = 16_384;
const RETRY: Duration = Duration::from_secs(60);
const RETRY_FULL: Duration = Duration::from_secs(6 * 3600);

pub(in crate::store) struct Delta {
    pub(super) previous: i64,
    pub(super) current: i64,
    pub(super) rows: Vec<(i64, u32, i64, Mode, u32, u32)>,
}

impl Delta {
    pub(in crate::store) fn new(
        db: &Connection,
        previous: i64,
        rows: impl ExactSizeIterator<Item = (i64, u32, i64, Mode, u32, u32)>,
    ) -> rusqlite::Result<Option<Self>> {
        if rows.len() > MAX_DELTAS {
            return Ok(None);
        }
        Ok(revision::read(db)?.map(|current| Self {
            previous,
            current,
            rows: rows.collect(),
        }))
    }
}

enum Job {
    Refresh(Option<Delta>),
    LowSpace,
    #[cfg(test)]
    Barrier(mpsc::Sender<()>),
}

pub(in crate::store) struct Worker {
    jobs: Option<SyncSender<Job>>,
    shutdown: Arc<AtomicBool>,
    #[cfg(test)]
    handle: Option<thread::JoinHandle<()>>,
}

impl Worker {
    pub(in crate::store) fn start(db: &Connection) -> anyhow::Result<Self> {
        let path = db
            .path()
            .filter(|p| !p.is_empty())
            .ok_or_else(|| anyhow::anyhow!("no telemetry file"))?;
        db.execute(
            "INSERT OR IGNORE INTO meta (key, value) VALUES (?1, random())",
            [revision::KEY],
        )?;
        let source = PathBuf::from(path);
        let (jobs, receiver) = mpsc::sync_channel::<Job>(1);
        let shutdown = Arc::new(AtomicBool::new(false));
        let stop = shutdown.clone();
        let handle = thread::Builder::new()
            .name("app-summary".into())
            .spawn(move || {
                let mut retry_at = Instant::now();
                for job in receiver {
                    if stop.load(Ordering::Acquire) {
                        break;
                    }
                    match job {
                        Job::Refresh(delta) => {
                            if Instant::now() >= retry_at {
                                retry_at =
                                    update(&source, delta.as_ref(), CACHE_BYTES, FREE_RESERVE);
                            }
                        }
                        Job::LowSpace => retry_at = release(&source, RETRY),
                        #[cfg(test)]
                        Job::Barrier(done) => done.send(()).unwrap(),
                    }
                }
            })?;
        #[cfg(not(test))]
        drop(handle);
        let worker = Self {
            jobs: Some(jobs),
            shutdown,
            #[cfg(test)]
            handle: Some(handle),
        };
        worker.submit(None);
        Ok(worker)
    }

    pub(in crate::store) fn submit(&self, delta: Option<Delta>) {
        self.submit_job(Job::Refresh(delta));
    }

    pub(in crate::store) fn low_space(&self) {
        self.submit_job(Job::LowSpace);
    }

    fn submit_job(&self, job: Job) {
        let Some(jobs) = &self.jobs else { return };
        match jobs.try_send(job) {
            Ok(()) => {}
            // The queued job compares against the latest committed revision
            // when it starts, so a gap becomes a rebuild instead of a lost delta.
            Err(TrySendError::Full(_)) => {}
            // The original records remain available without the worker.
            Err(TrySendError::Disconnected(_)) => {}
        }
    }

    #[cfg(test)]
    pub(in crate::store) fn synchronize(&self) {
        let (tx, rx) = mpsc::channel();
        self.jobs.as_ref().unwrap().send(Job::Barrier(tx)).unwrap();
        rx.recv_timeout(Duration::from_secs(20)).unwrap();
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        // Cancel queued cache work so daemon shutdown is not delayed past
        // module-stop's timeout; tests join for deterministic cleanup.
        self.shutdown.store(true, Ordering::Release);
        drop(self.jobs.take());
        #[cfg(test)]
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

pub(super) fn update(source: &Path, delta: Option<&Delta>, budget: u64, reserve: u64) -> Instant {
    // Allow for growth to the cap and a rollback journal as large as the
    // cache itself. Count pages already allocated so that discarding the
    // file cannot immediately make room to recreate it.
    let allocated = cache_path(source)
        .symlink_metadata()
        .map_or(0, |m| m.len().min(budget));
    match has_free_space(source, reserve + 2 * budget - allocated) {
        Ok(true) => {}
        Ok(false) => return release(source, RETRY),
        // Without a free-space reading, leave both files alone.
        Err(_) => return Instant::now() + RETRY,
    }
    let Err(error) = refresh(source, delta, budget) else {
        return Instant::now();
    };
    // No polling: a later batch retries. Do not log SQLite messages
    // containing user data.
    let sqlite = error.downcast_ref::<rusqlite::Error>();
    let code = sqlite.and_then(|e| e.sqlite_error_code());
    eprintln!("bbd: app summary unavailable ({code:?}), using recorded rows");
    match code {
        Some(ErrorCode::DiskFull) => release(source, RETRY_FULL),
        Some(ErrorCode::SystemIoFailure)
            if matches!(sqlite,
                Some(rusqlite::Error::SqliteFailure(e, _)) if e.extended_code.get() == rusqlite::ffi::SQLITE_IOERR_SHORT_READ
            ) =>
        {
            release(source, RETRY)
        }
        Some(ErrorCode::DatabaseCorrupt | ErrorCode::NotADatabase) => release(source, RETRY),
        _ => Instant::now() + RETRY,
    }
}

fn release(source: &Path, delay: Duration) -> Instant {
    if let Err(e) = discard(&cache_path(source)) {
        eprintln!("bbd: cannot discard app summary: {:?}", e.kind());
    }
    Instant::now() + delay
}
