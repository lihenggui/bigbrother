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
    sync::mpsc::{self, SyncSender, TrySendError},
    thread,
    time::{Duration, Instant},
};

use rusqlite::{Connection, ErrorCode};

use super::{CACHE_BYTES, REVISION, cache_path, refresh, revision};
use crate::{
    record::Mode,
    store::budget::{FREE_RESERVE, has_free_space},
};

// At most one queued and one active batch. A larger batch just asks the
// worker to read the current database instead of copying all the keys.
const MAX_DELTAS: usize = 8192;
const QUERY_GRACE: Duration = Duration::from_millis(15);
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
        Ok(revision(db)?.map(|current| Self {
            previous,
            current,
            rows: rows.collect(),
        }))
    }
}

enum Job {
    Refresh {
        delta: Option<Delta>,
        done: Option<mpsc::Sender<()>>,
    },
    #[cfg(test)]
    Barrier(mpsc::Sender<()>),
}

pub(in crate::store) struct Worker {
    jobs: SyncSender<Job>,
}

impl Worker {
    pub(in crate::store) fn start(db: &Connection) -> anyhow::Result<Self> {
        let path = db
            .path()
            .filter(|p| !p.is_empty())
            .ok_or_else(|| anyhow::anyhow!("no telemetry file"))?;
        db.execute(
            "INSERT OR IGNORE INTO meta (key, value) VALUES (?1, random())",
            [REVISION],
        )?;
        let source = PathBuf::from(path);
        let (jobs, receiver) = mpsc::sync_channel::<Job>(1);
        thread::Builder::new()
            .name("app-summary".into())
            .spawn(move || {
                let mut retry_at = Instant::now();
                for job in receiver {
                    match job {
                        Job::Refresh { delta, done } => {
                            if Instant::now() >= retry_at {
                                retry_at = update(&source, delta.as_ref());
                            }
                            if let Some(done) = done {
                                // The query may already have fallen back to the source.
                                let _ = done.send(());
                            }
                        }
                        #[cfg(test)]
                        Job::Barrier(done) => done.send(()).unwrap(),
                    }
                }
            })?;
        let worker = Self { jobs };
        worker.submit(None, false);
        Ok(worker)
    }

    pub(in crate::store) fn submit(&self, delta: Option<Delta>, for_query: bool) {
        // Give a small update a chance to finish before the querying CLI
        // begins its read. Never wait for a rebuild or a busy queue.
        let (done, wait) = if for_query && delta.is_some() {
            let (tx, rx) = mpsc::channel();
            (Some(tx), Some(rx))
        } else {
            (None, None)
        };
        match self.jobs.try_send(Job::Refresh { delta, done }) {
            Ok(()) => {
                if let Some(receiver) = wait {
                    // A timeout or stopped worker just costs a direct query.
                    let _ = receiver.recv_timeout(QUERY_GRACE);
                }
            }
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
        self.jobs.send(Job::Barrier(tx)).unwrap();
        rx.recv_timeout(Duration::from_secs(20)).unwrap();
    }
}

fn update(source: &Path, delta: Option<&Delta>) -> Instant {
    // Allow for a rollback journal as large as the cache itself. Do not
    // spend the recorder's free-space reserve on a derived database.
    match has_free_space(source, FREE_RESERVE + 2 * CACHE_BYTES) {
        Ok(true) => {}
        Ok(false) | Err(_) => return Instant::now() + RETRY,
    }
    let Err(error) = refresh(source, delta, CACHE_BYTES) else {
        return Instant::now();
    };
    // No polling: the next committed batch or maintenance pass after
    // the cooldown retries. Do not log SQLite messages containing user data.
    let code = error
        .downcast_ref::<rusqlite::Error>()
        .and_then(|e| e.sqlite_error_code());
    eprintln!("bbd: app summary unavailable ({code:?}), using recorded rows");
    match code {
        Some(ErrorCode::DiskFull) => Instant::now() + RETRY_FULL,
        Some(ErrorCode::DatabaseCorrupt | ErrorCode::NotADatabase) => {
            // This file holds only a disposable copy, never the original records.
            if let Err(e) = std::fs::remove_file(cache_path(source)) {
                eprintln!("bbd: cannot discard invalid app summary: {:?}", e.kind());
            }
            Instant::now() + RETRY
        }
        _ => Instant::now() + RETRY,
    }
}
