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
//! Keep a record of when each item was seen in force for each app.
//!
//! An item counts while all it takes is in place, as `bbd sandbox list`
//! reports it, and only in a mode that keeps all of its data from the app.
//! What stops being in force counts until it was last seen, so that a
//! request in between is not reported as having got nothing.

use std::{
    collections::{BTreeMap, BTreeSet},
    time::{Duration, Instant},
};

use super::{Sandbox, listing::unmet_of};
use crate::{
    log::{Limited, Policy, RECURRING_INTERVAL},
    packages::Packages,
    sandbox::{
        Status,
        items::{Part, Settings},
    },
    sandbox_item::{FILES_HELD, Item, Mode, VISIBLE_HELD},
    store::{HeldChange, HeldName, SandboxStore},
};

/// How often to look, besides after every change.
const LOOK_INTERVAL: Duration = Duration::from_secs(60);

/// How often to write down that nothing changed. What was in force since
/// then is not known after the daemon is killed.
const CONFIRM_INTERVAL: Duration = Duration::from_secs(30 * 60);

/// How soon to look again while the system has yet to answer for an app's
/// restrictions, as after each change to its items.
const ANSWER_INTERVAL: Duration = Duration::from_secs(1);

/// How long to wait for the answer before taking the restrictions as gone.
const ANSWER_WAIT: Duration = Duration::from_secs(10);

type Names = BTreeSet<HeldName>;

/// The items that keep something the records show from an app.
const RECORDED: [Item; 13] = [
    Item::Storage,
    Item::Contacts,
    Item::Messages,
    Item::Calendar,
    Item::Accounts,
    Item::Clipboard,
    Item::Location,
    Item::Camera,
    Item::Microphone,
    Item::BodySensors,
    Item::DeviceIds,
    Item::InstalledApps,
    Item::NearbyDevices,
];

/// What is in force for an app, and what cannot be told yet.
#[derive(Debug, Default, PartialEq, Eq)]
struct InForce {
    held: Names,
    unknown: Names,
}

pub(in crate::sandbox) struct HeldTimes {
    /// As written down, each item with the time it was last found in force.
    open: BTreeMap<u32, BTreeMap<HeldName, i64>>,
    /// Until what the last daemon left open is ended.
    unfinished: bool,
    looked: i64,
    /// The latest time there was before the clock was set back, also while
    /// no daemon ran. What comes into force before it comes again was not in
    /// force the first time.
    repeated_until: i64,
    next: Instant,
    /// Since when there is no answer for an app's restrictions.
    unanswered: BTreeMap<u32, Instant>,
    /// When to write down again that all is as it was.
    confirm: Instant,
    errors: Limited,
}

impl HeldTimes {
    /// Nothing is known to be in force yet, whatever was before.
    pub(super) fn load(store: &SandboxStore) -> Self {
        let now = crate::clock::now();
        let mut held = Self {
            open: BTreeMap::new(),
            unfinished: true,
            looked: now,
            repeated_until: 0,
            next: Instant::now(),
            unanswered: BTreeMap::new(),
            confirm: Instant::now() + CONFIRM_INTERVAL,
            errors: Limited::new(RECURRING_INTERVAL, Policy::ResetOnChange),
        };
        if let Err(e) = held.end_earlier(store, now) {
            held.log(&e);
        }
        held
    }

    /// The uid may belong to another installation from now on.
    pub(in crate::sandbox) fn forget(&mut self, uid: u32) {
        self.open.remove(&uid);
    }

    /// The apps without an answer for their restrictions for which one may
    /// still come.
    fn awaited(&mut self, unanswered: &BTreeSet<u32>, at: Instant) -> BTreeSet<u32> {
        self.unanswered.retain(|uid, _| unanswered.contains(uid));
        for uid in unanswered {
            self.unanswered.entry(*uid).or_insert(at);
        }
        self.unanswered
            .iter()
            .filter(|(_, since)| at.duration_since(**since) < ANSWER_WAIT)
            .map(|(uid, _)| *uid)
            .collect()
    }

    fn end_earlier(&mut self, store: &SandboxStore, now: i64) -> anyhow::Result<()> {
        if self.unfinished {
            store.end_held(now)?;
            let newest = store.newest_record()?.unwrap_or_default();
            self.repeated_until = self.repeated_until.max(newest);
            self.unfinished = false;
        }
        Ok(())
    }

    fn log(&mut self, error: &anyhow::Error) {
        self.errors.log(format_args!(
            "bbd: sandbox: cannot write down what is in force: {error:#}"
        ));
    }

    fn note(&mut self, store: &SandboxStore, found: &BTreeMap<u32, InForce>, now: i64) {
        if let Err(e) = self.try_note(store, found, now) {
            self.log(&e);
        }
    }

    fn try_note(
        &mut self,
        store: &SandboxStore,
        found: &BTreeMap<u32, InForce>,
        now: i64,
    ) -> anyhow::Result<()> {
        self.end_earlier(store, now)?;
        if now < self.looked {
            store.rewind_held(now)?;
            self.repeated_until = self.repeated_until.max(self.looked);
            for seen in self.open.values_mut().flat_map(BTreeMap::values_mut) {
                *seen = now.min(*seen);
            }
            self.looked = now;
        }
        let changes = self.changes(found);
        if !changes.is_empty() {
            store.change_held(&changes, now.max(self.repeated_until))?;
        }
        for HeldChange { uid, began, ended } in changes {
            let open = self.open.entry(uid).or_default();
            open.retain(|name, _| !ended.contains_key(name));
            open.extend(began.into_iter().map(|name| (name, now)));
        }
        self.open.retain(|_, open| !open.is_empty());
        for (uid, open) in &mut self.open {
            let held = found.get(uid).map(|found| &found.held);
            for (name, seen) in open {
                if held.is_some_and(|held| held.contains(name)) {
                    *seen = now;
                }
            }
        }
        self.looked = now;
        if Instant::now() >= self.confirm {
            self.confirm_open(store)?;
        }
        Ok(())
    }

    fn confirm_open(&mut self, store: &SandboxStore) -> anyhow::Result<()> {
        let seen: Vec<(u32, i64)> = self
            .open
            .iter()
            .filter_map(|(uid, open)| Some((*uid, *open.values().min()?)))
            .collect();
        if !seen.is_empty() {
            store.confirm_held(&seen)?;
        }
        self.confirm = Instant::now() + CONFIRM_INTERVAL;
        Ok(())
    }

    fn changes(&self, found: &BTreeMap<u32, InForce>) -> Vec<HeldChange> {
        let none = InForce::default();
        let nothing = BTreeMap::new();
        let uids: BTreeSet<u32> = self.open.keys().chain(found.keys()).copied().collect();
        uids.into_iter()
            .map(|uid| {
                let open = self.open.get(&uid).unwrap_or(&nothing);
                let found = found.get(&uid).unwrap_or(&none);
                HeldChange {
                    uid,
                    began: found
                        .held
                        .iter()
                        .filter(|name| !open.contains_key(*name))
                        .cloned()
                        .collect(),
                    ended: open
                        .iter()
                        .filter(|(name, _)| {
                            !found.held.contains(*name) && !found.unknown.contains(*name)
                        })
                        .map(|(name, seen)| (name.clone(), *seen))
                        .collect(),
                }
            })
            .filter(|change| !change.began.is_empty() || !change.ended.is_empty())
            .collect()
    }
}

/// What of `items` is in force, given what is `missing` of each. `checking`:
/// what the system says of the app's restrictions is still being read.
fn in_force(items: &Settings, missing: &BTreeMap<Item, Vec<Part>>, checking: bool) -> InForce {
    let mut found = InForce::default();
    let mut add = |name: HeldName, missing: &[Part]| {
        if missing.is_empty() {
            found.held.insert(name);
        } else if checking && missing == [Part::AppOps] {
            found.unknown.insert(name);
        }
    };
    for item in RECORDED {
        let missing = missing.get(&item).map_or(&[][..], Vec::as_slice);
        // Packet-filter sub-capabilities do not invalidate binder/appop withholding.
        let primary_missing: Vec<Part> = missing
            .iter()
            .copied()
            .filter(|part| !matches!(part, Part::LocalServices | Part::LanFilter))
            .collect();
        let mode = items.mode(item);
        let whole = match &mode {
            Mode::On => true,
            // Which apps it shows besides the system's is told with the item.
            Mode::Allow(_) => item == Item::InstalledApps,
            _ => false,
        };
        if whole {
            add(item.name().into(), &primary_missing);
        }
        // They may be visible while the rest is still being read.
        if whole
            && !missing.contains(&Part::VisibleAppsHook)
            && let Mode::Allow(apps) = &mode
        {
            for app in apps.names().split('+') {
                add(format!("{VISIBLE_HELD}{app}").into(), &[]);
            }
        }
        // The files of the shared storage are replaced by the mounts alone.
        // With photos let through or folders shared, some are the real ones.
        if whole
            && item == Item::Storage
            && items.view().is_none()
            && !missing.contains(&Part::Mounts)
        {
            add(FILES_HELD.into(), &[]);
        }
    }
    found
}

impl Sandbox {
    /// When to look again at what is in force, if any app is in the sandbox.
    pub fn next_held_look(&self) -> Option<Instant> {
        (!self.snapshot_read().is_empty()).then_some(self.held.next)
    }

    /// Write down what came into force since the last look, and what is no
    /// longer in force.
    pub fn note_held(&mut self, store: &SandboxStore, packages: &Packages, now: i64) {
        self.drain_request_hits(store);
        let at = Instant::now();
        let status = self.status_cached();
        let mut checking = self.held.awaited(&status.unknown_appops, at);
        checking.extend(&status.checking_appops);
        self.held.next = at
            + if checking.is_empty() {
                LOOK_INTERVAL
            } else {
                ANSWER_INTERVAL
            };
        let found = self.found_in_force(&status, &checking, packages);
        self.held.note(store, &found, now);
    }

    /// Persist packet-filter refusal hits so `bbd sandbox recent` reflects them.
    pub(super) fn drain_request_hits(&mut self, store: &SandboxStore) {
        let hits: Vec<_> = self
            .effects
            .iter_mut()
            .flat_map(|effect| effect.drain_hits())
            .collect();
        if let Err(e) = store.record_requests(&hits) {
            self.held.log(&e);
        }
    }

    /// The daemon stops: write down until when all was in force.
    pub fn keep_held(&mut self, store: &SandboxStore) {
        self.drain_request_hits(store);
        if let Err(e) = self.held.confirm_open(store) {
            self.held.log(&e);
        }
    }

    fn found_in_force(
        &self,
        status: &Status,
        checking: &BTreeSet<u32>,
        packages: &Packages,
    ) -> BTreeMap<u32, InForce> {
        let global = self.global_read();
        self.snapshot_read()
            .values()
            .map(|entry| {
                let items = Settings::parse(&entry.settings).over(&global);
                let missing = unmet_of(status, entry.uid, &items, packages);
                let checking = checking.contains(&entry.uid);
                (entry.uid, in_force(&items, &missing, checking))
            })
            .collect()
    }
}

#[cfg(test)]
mod tests;
