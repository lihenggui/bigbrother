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

use std::collections::{BTreeSet, HashMap};

use super::{Entry, Status, items::Settings};

/// Both directions of a batch use the same installation and package snapshot.
pub struct GlobalUpdate<'a> {
    pub entries: &'a super::Snapshot,
    pub packages: &'a crate::packages::Packages,
    pub before: &'a Settings,
    pub after: &'a Settings,
}

/// One thing the sandbox does to an app (say, the storage it sees, or the
/// app ops it is refused).
///
/// Both [`Effect::enable`] and [`Effect::disable`] run the effects in the
/// order they were added, since a step such as stopping the app has to come
/// last either way. When one fails, those that already ran are undone in
/// reverse order and the command fails, so that an app is never left half
/// sandboxed.
pub trait Effect: Send {
    /// Names the effect in an error.
    fn name(&self) -> &'static str;

    /// Read the preimage, if this effect changes state outside the daemon.
    fn prepare_change(
        &mut self,
        _entry: &mut Entry,
        _before: Option<&Settings>,
        _after: Option<&Settings>,
    ) -> anyhow::Result<Option<String>> {
        Ok(None)
    }

    /// Prevent automatic enforcement while an earlier transaction is unresolved.
    fn suspend(&mut self, _uid: u32) {}

    fn restores_from_preimage(&self) -> bool {
        false
    }

    fn restore_preimage(
        &mut self,
        _undo: &crate::store::AppOpsUndo,
        _writer: &crate::store::SandboxStore,
    ) -> anyhow::Result<()> {
        Ok(())
    }

    /// Release the transaction fence using the policy that actually committed.
    fn finish_change(&mut self, _entry: &Entry, _items: Option<&Settings>) {}

    /// Apply the effect to `entry.uid`, under which run `packages`, as
    /// `items` say. It may change the entry, for instance to keep what it
    /// replaced; the entry is written after the last effect.
    fn enable(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        items: &Settings,
    ) -> anyhow::Result<()>;

    /// Take the effect off again, from what `entry` keeps. `items` are the
    /// ones that applied.
    fn disable(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        items: &Settings,
    ) -> anyhow::Result<()>;

    /// Change what the effect does to an app in the sandbox from what
    /// `before` says to what `after` says.
    fn update(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()>;

    /// Allow effects with shared state to collect updates for a global change.
    fn begin_updates(&mut self, _change: &GlobalUpdate) {}

    /// Publish the collected updates before the global change is committed.
    fn publish_updates(&mut self) -> anyhow::Result<()> {
        Ok(())
    }

    /// End the batch and discard any unpublished updates.
    fn end_updates(&mut self) {}

    /// Take up again, in a daemon that just started, the apps that were
    /// sandboxed when the last one stopped. Unlike [`Effect::enable`] this
    /// cannot fail the whole: an effect reports what it could not do and
    /// carries on.
    fn resume(&mut self, _apps: &[Resumed]) {}

    fn watches_package_updates(&self) -> bool {
        false
    }

    /// A different installed version may be able to use its mounts.
    fn packages_updated(&mut self, _app_ids: &BTreeSet<u32>) {}

    /// Revisit verified storage stand-ins when credential-encrypted data opens.
    fn storage_ready(&mut self, _apps: &[Resumed]) {}

    /// Sweep processes whose `storage=photos` FUSE server just recovered.
    fn mediafs_ready(&mut self, _apps: &[Resumed]) {}

    /// Next periodic health check or crash-recovery retry for `mediafs`.
    fn next_mediafs_check(&self) -> Option<std::time::Instant> {
        None
    }

    /// Check `mediafs` servers and return UIDs whose FUSE mount just recovered.
    fn check_mediafs(&mut self) -> Vec<u32> {
        Vec::new()
    }

    /// Drop optional resolver admission work once the relay stops.
    fn relay_stopped(&mut self) {}

    /// Drop bookkeeping without changing permissions or signalling the successor.
    fn forget(&mut self, _uid: u32) {}

    /// Carry out what changed for an app in the sandbox other than its
    /// items: the destinations it is kept from. `items` are those that
    /// apply to it.
    fn refresh(&mut self, _entry: &Entry, _items: &Settings) -> anyhow::Result<()> {
        Ok(())
    }

    /// Capture addresses before the new name rule takes effect.
    fn stage_name_rule(&mut self, _entry: &Entry, _target: &super::target::Target) {}

    fn cancel_name_rule(&mut self) {}

    fn name_addresses(&self) -> Vec<crate::store::net::NameAddress> {
        Vec::new()
    }

    fn contacts_renewal(&self) -> Option<std::time::Instant> {
        None
    }

    fn renew_contacts(&mut self) {}

    fn next_network_expiry(
        &self,
        _at: std::time::Instant,
        _wall: i64,
    ) -> Option<std::time::Instant> {
        None
    }

    fn expire_network(&mut self, _snapshot: &super::Snapshot, _at: std::time::Instant, _wall: i64) {
    }

    fn network_retry_pending(&self) -> bool {
        false
    }

    fn retry_network(&mut self) {}

    /// Next periodic verification of external packet-filter rules.
    fn next_network_check(&self) -> Option<std::time::Instant> {
        None
    }

    fn check_network(&mut self) {}

    /// adbd may have begun or ceased to listen on a port.
    fn listeners_changed(&mut self) {}

    /// Whether this effect needs live network topology and proxy updates.
    fn needs_topology(&self) -> bool {
        false
    }

    /// Receive an updated merged network topology snapshot.
    fn topology_changed(&mut self, _snapshot: &super::network::TopologySnapshot) {}

    /// Drain packet-filter refusal hits since the last drain (`(uid, item, unix_ts)`).
    fn drain_hits(&mut self) -> Vec<(u32, crate::sandbox_item::Item, i64)> {
        Vec::new()
    }

    /// Release state kept for undoing a refresh once its rule is committed
    /// or the previous rules are back in the book.
    fn finish_refresh(&mut self, _uid: u32) {}

    /// Fill in what the effect knows about its own state without blocking I/O.
    fn report(&self, _status: &mut Status) {}

    /// Fill in live status, probing external services or tools when needed.
    fn report_live(&self, status: &mut Status) {
        self.report(status);
    }

    /// Tell Android it can act on a choice only after the daemon saved it.
    fn found_written(&mut self, _uid: u32) {}

    /// Bring the enabled `entries` up to date with what the effect found
    /// changed by the user while their apps were sandboxed, since it was
    /// last asked; the uids of the entries it changed, which are written.
    fn found(&mut self, _entries: &mut HashMap<u32, Entry>) -> Vec<u32> {
        Vec::new()
    }
}

/// A sandboxed app taken up again by a daemon that just started.
#[derive(Clone, Debug)]
pub struct Resumed {
    pub entry: Entry,
    /// The packages that run under its uid.
    pub packages: Vec<String>,
    /// What applies to it.
    pub items: Settings,
}

/// What is done to an app's effects.
#[derive(Clone, Copy)]
pub(super) enum Change<'a> {
    Enable(&'a Settings),
    Disable(&'a Settings),
    Update(&'a Settings, &'a Settings),
}

impl Change<'_> {
    pub(super) fn settings(&self) -> (Option<&Settings>, Option<&Settings>) {
        match self {
            Change::Enable(after) => (None, Some(after)),
            Change::Disable(before) => (Some(before), None),
            Change::Update(before, after) => (Some(before), Some(after)),
        }
    }

    /// What undoes it.
    pub(super) fn reversed(self) -> Self {
        match self {
            Change::Enable(items) => Change::Disable(items),
            Change::Disable(items) => Change::Enable(items),
            Change::Update(before, after) => Change::Update(after, before),
        }
    }

    pub(super) fn apply(
        self,
        effect: &mut dyn Effect,
        entry: &mut Entry,
        packages: &[String],
    ) -> anyhow::Result<()> {
        match self {
            Change::Enable(items) => effect.enable(entry, packages, items),
            Change::Disable(items) => effect.disable(entry, packages, items),
            Change::Update(before, after) => effect.update(entry, packages, before, after),
        }
    }
}
