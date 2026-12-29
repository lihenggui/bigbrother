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

//! Whether an open is reported with its result while many others wait: the
//! kernel skips the return of a call when too many are in progress (see
//! `probes::returns`).

use std::{
    fs::{File, OpenOptions},
    io,
    path::{Path, PathBuf},
    thread::{self, JoinHandle},
    time::Duration,
};

use anyhow::Context as _;
use aya::maps::{MapData, RingBuf};
use bb_common::{EV_FILE, EV_RESULT, EventHeader, FileEvent, ResultEvent, read_event};
use rustix::fs::{CWD, FileType, Mode, mknodat};

use super::{Seen, UID, exercise};

/// Well over the instances a return probe gets by default, `max(10, 2 * CPUs)`.
const WAITING: usize = 256;
/// How long the threads get to start waiting.
const SETTLE: Duration = Duration::from_millis(200);

/// Have the child open its file while [`WAITING`] opens wait, and tell
/// whether the result of its open arrived.
pub fn result_arrives(ring: &mut RingBuf<MapData>) -> anyhow::Result<bool> {
    let waiting = WaitingOpens::start().context("making opens wait")?;
    while ring.next().is_some() {}
    let (_, Seen { child, .. }) = exercise();
    drop(waiting);
    let mut outcome = Outcome::default();
    while let Some(item) = ring.next() {
        outcome.take(&item, child);
    }
    Ok(outcome.arrived)
}

/// The child's open and what came of it.
#[derive(Default)]
struct Outcome {
    opened: Option<FileEvent>,
    arrived: bool,
}

impl Outcome {
    fn take(&mut self, bytes: &[u8], child: u32) {
        let Some(hdr) = read_event::<EventHeader>(bytes) else {
            return;
        };
        if hdr.uid != UID || hdr.pid != child {
            return;
        }
        match hdr.kind {
            EV_FILE if self.opened.is_none() => self.opened = read_event(bytes),
            EV_RESULT => {
                self.arrived |= read_event::<ResultEvent>(bytes)
                    .zip(self.opened)
                    .is_some_and(|(result, opened)| result.call == opened.call);
            }
            _ => {}
        }
    }
}

/// Threads that each open a pipe nobody writes to.
struct WaitingOpens {
    pipe: PathBuf,
    threads: Vec<JoinHandle<()>>,
}

impl WaitingOpens {
    fn start() -> anyhow::Result<Self> {
        let pipe = std::env::temp_dir().join(format!("bbd-selftest-{}", std::process::id()));
        mknodat(CWD, &pipe, FileType::Fifo, Mode::RUSR | Mode::WUSR, 0)
            .with_context(|| format!("creating {}", pipe.display()))?;
        let mut waiting = Self {
            pipe,
            threads: Vec::with_capacity(WAITING),
        };
        for _ in 0..WAITING {
            let pipe = waiting.pipe.clone();
            let thread = thread::Builder::new()
                .stack_size(64 * 1024)
                .spawn(move || {
                    let _ = File::open(pipe); // Only the wait matters.
                })?;
            waiting.threads.push(thread);
        }
        thread::sleep(SETTLE);
        Ok(waiting)
    }
}

impl Drop for WaitingOpens {
    fn drop(&mut self) {
        if let Err(e) = release(&self.pipe, &mut self.threads) {
            eprintln!("bbd: selftest: could not end the waiting opens: {e}");
        }
        if let Err(e) = std::fs::remove_file(&self.pipe) {
            eprintln!(
                "bbd: selftest: could not remove {}: {e}",
                self.pipe.display()
            );
        }
    }
}

/// Opening the pipe for both ways does not wait, and gives every other open
/// the end it waits for.
fn release(pipe: &Path, threads: &mut Vec<JoinHandle<()>>) -> io::Result<()> {
    let _both_ends = OpenOptions::new().read(true).write(true).open(pipe)?;
    for thread in threads.drain(..) {
        let _ = thread.join(); // It does not panic.
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::selftest::event_bytes;
    use bb_common::CallId;

    const CHILD: u32 = 4321;

    fn header(kind: u32, pid: u32) -> EventHeader {
        EventHeader {
            kind,
            uid: UID,
            pid,
            tid: pid,
            boot_ns_low: 0,
            boot_ns_high: 0,
        }
    }

    fn opened(call: u64) -> FileEvent {
        // SAFETY: FileEvent is plain data; all zeros is a valid value.
        let mut event: FileEvent = unsafe { std::mem::zeroed() };
        event.hdr = header(EV_FILE, CHILD);
        event.call = CallId::new(call);
        event
    }

    fn returned(pid: u32, call: u64) -> ResultEvent {
        ResultEvent {
            hdr: header(EV_RESULT, pid),
            call: CallId::new(call),
            ret: 3,
        }
    }

    #[test]
    fn only_the_result_of_the_childs_open_counts() {
        let mut outcome = Outcome::default();
        outcome.take(event_bytes(&opened(7)), CHILD);
        outcome.take(event_bytes(&returned(CHILD, 8)), CHILD);
        outcome.take(event_bytes(&returned(CHILD + 1, 7)), CHILD);
        assert!(!outcome.arrived);
        outcome.take(event_bytes(&returned(CHILD, 7)), CHILD);
        assert!(outcome.arrived);
    }

    #[test]
    fn waiting_opens_end_when_dropped() {
        let waiting = WaitingOpens::start().unwrap();
        let pipe = waiting.pipe.clone();
        assert!(waiting.threads.iter().all(|thread| !thread.is_finished()));
        drop(waiting);
        assert!(!pipe.exists());
    }
}
