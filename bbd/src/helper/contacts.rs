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

//! A full set of contact rules is committed only after its final frame.
//! The caller is the sandbox thread, never the recording loop or a Binder caller.

use std::{
    collections::BTreeSet,
    sync::mpsc,
    time::{Duration, Instant},
};

use super::Bridge;
use crate::{clock, sync::lock};

#[derive(Default)]
pub(super) struct Slot(Option<(u64, mpsc::Sender<Option<BTreeSet<u32>>>)>);

impl Slot {
    pub(super) fn receive(&mut self, line: &str) {
        let Some((id, body)) = line.split_once(' ') else {
            return;
        };
        if !self
            .0
            .as_ref()
            .is_some_and(|(pending, _)| Some(*pending) == id.parse().ok())
        {
            return;
        }
        let result = match body.strip_prefix("ok ") {
            Some("-") => Some(BTreeSet::new()),
            None if body == "missing" => Some(BTreeSet::new()),
            Some(uids) => uids.split(',').map(|uid| uid.parse().ok()).collect(),
            None => None,
        };
        if let Some((_, reply)) = self.0.take() {
            // A change can finish after the sandbox thread stopped waiting.
            let _ = reply.send(result);
        }
    }
}

impl Bridge {
    pub(crate) fn contact_scopes(&self, rows: &[String], publish: bool) -> Option<BTreeSet<u32>> {
        let (send, receive) = mpsc::channel();
        let (id, input) = {
            let mut queries = lock(&self.0.queries);
            let input = queries.input.clone()?;
            let id = queries.next_id;
            queries.next_id += 1;
            queries.contacts.0 = Some((id, send));
            (id, input)
        };
        let action = if publish { "apply" } else { "check" };
        let sent = clock::clock_ns(libc::CLOCK_MONOTONIC) / 1_000_000;
        // Frames are atomic writes below PIPE_BUF. Allow a busy reader to drain
        // a full pipe without holding the lock shared with other helper queries.
        let start = Instant::now();
        let send = |line: &str| loop {
            match input.send(line) {
                Ok(()) => break Some(()),
                Err(e)
                    if e.downcast_ref::<std::io::Error>()
                        .is_some_and(|e| e.kind() == std::io::ErrorKind::WouldBlock)
                        && start.elapsed() < Duration::from_millis(150) =>
                {
                    std::thread::sleep(Duration::from_millis(1))
                }
                Err(_) => break None,
            }
        };
        for row in rows {
            send(&format!("contacts {id} row {row}"))?;
        }
        // The count guards against partial publication and the timestamp bounds queued work.
        send(&format!("contacts {id} {action} {} {sent}", rows.len()))?;
        // Absence of a reply never stands in for a successful readback.
        let budget = Duration::from_millis(if publish { 3000 } else { 750 });
        receive
            .recv_timeout(budget.saturating_sub(start.elapsed()))
            .ok()?
    }
}
