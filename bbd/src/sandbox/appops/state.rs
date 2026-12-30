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

//! What the daemon keeps between commands: the helper's connection, and what
//! is known and still to be sent about each uid.

use std::{
    collections::{BTreeMap, BTreeSet},
    thread::Thread,
    time::Instant,
};

use super::protocol::Answer;
use crate::helper::Pipe;

/// The package a uid is held for, and the id of its installation.
pub(super) type Owner = (String, String);

#[derive(Default)]
pub(super) struct State {
    /// Published when the shared helper has announced guard readiness.
    pub(super) input: Option<Pipe>,
    pub(super) supervisor: Option<Thread>,
    /// A command is waiting for the next helper to start.
    pub(super) hurry: bool,
    pub(super) uids: BTreeMap<u32, Guarded>,
    /// The uid of the command waiting for the helper's answer. What it is
    /// held to changes with the answer, and until then no `verify` names
    /// it: the helper would take that `verify` after the command, and hold
    /// the uid again to what the command took away.
    pub(super) asking: Option<u32>,
    /// Installations the helper is to forget, and whether it was told.
    pub(super) forgets: BTreeMap<(u32, String), bool>,
    /// Until when an app that a new helper has not answered for is reported
    /// as being checked; after that, as unknown.
    pub(super) checking_until: Option<Instant>,
    /// Until when a first helper disconnect stays in a quiet recovery window
    /// instead of reporting the guard unavailable.
    pub(super) restarting_until: Option<Instant>,
    /// Whether at least one helper process has connected and reported ready.
    pub(super) ever_connected: bool,
    /// Answers not yet taken by who asked.
    pub(super) answer: Option<Answer>,
    pub(super) request: Option<(u32, u64, String)>,
    pub(super) command_until: Option<Instant>,
    pub(super) restart: bool,
    pub(super) notify_restart: bool,
    pub(super) generation: u64,
    /// Kept apart from the mutating commands, with its request number so
    /// a late answer cannot classify another package of the same uid.
    pub(super) kind: Option<(u32, u64, Option<bool>)>,
}

/// What is kept about one uid.
#[derive(Default)]
pub(super) struct Guarded {
    /// Whom the rest is about.
    pub(super) owner: Option<Owner>,
    /// What the uid is held to, as `set` takes it, or none while it is not
    /// held. A helper that starts is told of it, so that it carries on where
    /// the last one ended.
    pub(super) targets: Option<String>,
    /// Targets held before an in-flight staged transaction mutated `saved_ops`.
    pub(super) pending_held: Option<String>,
    /// A change is unfinished: nothing is verified until it is settled.
    pub(super) blocked: bool,
    /// A `verify` is still to be sent, including when the pipe filled or a
    /// change was in progress.
    pub(super) verify_pending: bool,
    /// The helper has not yet answered the `verify` sent.
    pub(super) verifying: bool,
    /// When a check the helper announced must have ended. A periodic one can
    /// overlap an explicit `verify` for another uid.
    pub(super) check_until: Option<Instant>,
    /// Whether the uid is held could not be read.
    pub(super) unknown: bool,
    /// Whether one immediate re-verification was already sent after
    /// `unknown-readback` for the current helper session.
    pub(super) readback_retried: bool,
    /// Until when an immediate re-verification after `unknown-readback` stays
    /// reported as checking for this uid only.
    pub(super) retry_until: Option<Instant>,
    /// The ops the running helper last found it could not hold, and until
    /// when that counts. Without it the uid is not known to be held.
    pub(super) unheld: Option<(Instant, BTreeSet<String>)>,
    /// The permissions a helper, this one or one before it, last reported it
    /// could not hold. A helper that starts is told so in its `verify`: it
    /// may find them half taken, which it must not take for the user's doing.
    pub(super) unsure: BTreeSet<String>,
    /// The permissions the helper found changed by the user, as
    /// [`super::protocol::found_in`] reads them, not yet kept in the entry.
    pub(super) found: Vec<String>,
    /// Those kept in an entry that is still to be written.
    pub(super) awaiting_write: BTreeMap<String, String>,
    /// Those written, of which the helper is still to be told.
    pub(super) receipts: BTreeMap<String, String>,
}

impl Guarded {
    /// What the helper last said of the uid no longer counts.
    pub(super) fn invalidate(&mut self) {
        self.unheld = None;
        self.unknown = true;
    }

    /// Make `owner` the one the uid is held for. What was learned about
    /// another installation does not apply to it. One that now goes by
    /// another package of its uid keeps the user's changes still to be
    /// written or confirmed: the helper keeps them too, and waits.
    pub(super) fn bind(&mut self, owner: Owner) {
        if self.owner.as_ref() == Some(&owner) {
            return;
        }
        if self.owner.as_ref().is_none_or(|(_, id)| *id != owner.1) {
            self.found.clear();
            self.awaiting_write.clear();
            self.receipts.clear();
        }
        self.invalidate();
        self.readback_retried = false;
        self.retry_until = None;
        self.check_until = None;
        self.verifying = false;
        self.unsure.clear();
        self.owner = Some(owner);
    }

    /// Hold the uid to nothing.
    pub(super) fn let_go(&mut self) {
        self.targets = None;
        self.pending_held = None;
        self.verify_pending = false;
        self.unheld = None;
        self.readback_retried = false;
        self.retry_until = None;
        self.unsure.clear();
    }

    /// Drop what only the helper that ended could still complete.
    pub(super) fn disconnected(&mut self) {
        self.unheld = None;
        self.unknown = false;
        self.readback_retried = false;
        self.retry_until = None;
        self.check_until = None;
        self.receipts.clear();
        self.verify_pending = false;
        self.verifying = false;
    }
}

impl State {
    pub(super) fn uid(&mut self, uid: u32) -> &mut Guarded {
        self.uids.entry(uid).or_default()
    }

    pub(super) fn owner(&self, uid: u32) -> Option<&Owner> {
        self.uids.get(&uid)?.owner.as_ref()
    }

    /// Drop what is kept about `uid`, and have the helper do the same. An
    /// unfinished change stays fenced off.
    pub(super) fn forget(&mut self, uid: u32) {
        let Some(guarded) = self.uids.remove(&uid) else {
            return;
        };
        if guarded.blocked {
            self.uid(uid).blocked = true;
        }
        if let Some((_, token)) = guarded.owner {
            self.forget_installation(uid, token);
        }
    }
}
