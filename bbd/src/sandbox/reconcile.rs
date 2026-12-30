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

use std::{
    collections::BTreeSet,
    time::{Duration, Instant},
};

use crate::{
    backoff::Backoff,
    packages::{PackageVersions, Packages, app_id_of},
    store::SandboxStore,
    sync::lock,
};

use super::{Entry, Resumed, Sandbox, dirs};

/// How long to wait before an app that could not be brought to the modes it
/// can have is tried again.
const SETTLE_RETRY: Backoff = Backoff {
    first: Duration::from_secs(10),
    max: Duration::from_secs(1800),
    healthy: None,
};

/// Least time between two log lines about entries that cannot be taken out:
/// each may be tried again on the next package update or command.
const RELEASE_LOG_INTERVAL: Duration = Duration::from_secs(60);

impl Sandbox {
    /// Put the apps that were sandboxed when the daemon last stopped back
    /// in. To be called once, when the daemon starts.
    pub fn resume(&mut self, writer: &SandboxStore, packages: &mut Packages) {
        if packages.refresh() && !packages.is_empty() {
            self.reconcile_entries(writer, packages, None);
        }
        self.suspend_pending_appops();
        self.resume_verified(packages);
        self.next_settle = Some(Instant::now());
    }

    pub fn next_settle(&self) -> Option<Instant> {
        self.next_settle
    }

    /// Hold each app to the modes it can have now. Whether it can ask or
    /// select contacts changes as packages that share its uid come and go,
    /// and earlier releases did not keep it: they left the data to an app
    /// that cannot. Only an app for which that changed is touched, in a
    /// transaction as for a change by the user.
    pub fn settle_modes(&mut self, writer: &SandboxStore, packages: &mut Packages) {
        self.next_settle = None;
        let global = self.global_read().clone();
        let mut entries: Vec<Entry> = self.snapshot_read().values().cloned().collect();
        entries.sort_by_key(|entry| entry.uid);
        // The helper may still be starting. The other apps then wait for the
        // next try, and commands for no more than one answer.
        let until = Instant::now() + super::appops::ANSWER_WAIT;
        let mut failed = false;
        for entry in entries {
            let sharing = packages.for_uid(entry.uid).to_vec();
            if sharing.is_empty() || !self.owns(&entry) {
                continue;
            }
            let uid = entry.uid;
            let mut settled = entry.clone();
            let result = super::settings::sync_modes(&mut settled, &sharing, &global, false)
                .and_then(|()| {
                    let needs_capture = super::appops::needs_write_contacts_capture(
                        &entry,
                        &super::items_of(&entry, &global),
                    );
                    if settled.settings == entry.settings && !needs_capture {
                        return Ok(());
                    }
                    self.commit_settings(writer, entry, settled, &sharing)
                });
            if let Err(error) = result {
                failed = true;
                self.log_reconcile_error(uid, &error);
            }
            if Instant::now() >= until {
                self.next_settle = Some(Instant::now());
                break;
            }
        }
        if failed {
            self.settle_failures = self.settle_failures.saturating_add(1);
            self.next_settle = Some(Instant::now() + SETTLE_RETRY.delay(self.settle_failures));
        } else {
            self.settle_failures = 0;
        }
    }

    fn resume_verified(&mut self, packages: &mut Packages) {
        let mut owned = Vec::new();
        let mut waiting = BTreeSet::new();
        for entry in self.snapshot_read().values() {
            if self.owns(entry) {
                owned.push(entry.clone());
            } else {
                waiting.insert(entry.uid);
            }
        }
        self.awaiting_storage = waiting;
        let mut apps = Vec::new();
        for entry in owned {
            apps.push(Resumed {
                packages: packages.for_uid(entry.uid).to_vec(),
                items: self.items(&entry),
                entry,
            });
        }
        apps.sort_by_key(|app| app.entry.uid);
        for effect in &mut self.effects {
            effect.resume(&apps);
        }
    }

    pub fn watches_package_updates(&self) -> bool {
        !self.snapshot_read().is_empty()
            || self
                .effects
                .iter()
                .any(|effect| effect.watches_package_updates())
    }

    pub fn package_list_changed(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        previous: &mut PackageVersions,
    ) {
        if !packages.refresh() || packages.is_empty() {
            return;
        }
        let changed = packages.updated_app_ids(previous);
        if !changed.is_empty() {
            for effect in &mut self.effects {
                effect.packages_updated(&changed);
            }
        }
        self.reconcile(writer, packages, None);
        self.next_settle = Some(Instant::now());
    }

    pub fn storage_ready(&mut self, writer: &SandboxStore, packages: &mut Packages) {
        // An installation that could not be verified before was passed over.
        self.next_settle = Some(Instant::now());
        if !self.awaiting_storage.is_empty() {
            self.release_reassigned(writer, packages);
        }
        let apps: Vec<_> = self
            .snapshot_read()
            .values()
            .filter_map(|entry| {
                let items = self.items(entry);
                (items.mounts().required() && self.owns(entry)).then(|| Resumed {
                    packages: Vec::new(),
                    entry: entry.clone(),
                    items,
                })
            })
            .collect();
        for effect in &mut self.effects {
            effect.storage_ready(&apps);
        }
        self.auto_storage_ready(writer, packages);
    }

    pub fn next_mediafs_check(&self) -> Option<Instant> {
        self.effects
            .iter()
            .filter_map(|effect| effect.next_mediafs_check())
            .min()
    }

    pub fn check_mediafs(&mut self) {
        let mut recovered = BTreeSet::new();
        for effect in &mut self.effects {
            recovered.extend(effect.check_mediafs());
        }
        if recovered.is_empty() {
            return;
        }
        let apps: Vec<_> = {
            let snapshot = self.snapshot_read();
            recovered
                .into_iter()
                .filter_map(|uid| {
                    let entry = snapshot.get(&uid)?;
                    let items = self.items(entry);
                    (items.mounts().storage.is_photos() && self.owns(entry)).then(|| Resumed {
                        packages: Vec::new(),
                        entry: entry.clone(),
                        items,
                    })
                })
                .collect()
        };
        if !apps.is_empty() {
            for effect in &mut self.effects {
                effect.mediafs_ready(&apps);
            }
        }
    }

    /// Read the current package list and retire entries whose installation
    /// is gone. A verified shared UID member can continue to own the sandbox.
    pub(crate) fn release_reassigned(&mut self, writer: &SandboxStore, packages: &mut Packages) {
        if !self.snapshot_read().is_empty() && packages.refresh() && !packages.is_empty() {
            self.reconcile(writer, packages, None);
        }
    }

    pub(super) fn reconcile(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        until: Option<Instant>,
    ) {
        let changed = self.reconcile_entries(writer, packages, until);
        let available = self.awaiting_storage.iter().any(|uid| {
            self.snapshot_read()
                .get(uid)
                .is_some_and(|entry| self.owns(entry))
        });
        if changed || available {
            self.resume_verified(packages);
        }
    }

    fn reconcile_entries(
        &mut self,
        writer: &SandboxStore,
        packages: &Packages,
        until: Option<Instant>,
    ) -> bool {
        let mut entries: Vec<Entry> = self.snapshot_read().values().cloned().collect();
        entries.sort_by_key(|entry| entry.uid);
        let mut changed = false;
        for mut entry in entries {
            if until.is_some_and(|until| Instant::now() >= until) {
                break;
            }
            let uid = entry.uid;
            let current = packages.packages_of(app_id_of(uid));
            let recorded = match writer.sandbox_packages(uid) {
                Ok(recorded) => recorded,
                Err(e) => {
                    self.log_reconcile_error(uid, &e);
                    continue;
                }
            };
            match self.existing_owner(&entry, current, &recorded) {
                Ok(Some(owner)) => {
                    let mut entry_changed = false;
                    if entry.package != owner {
                        entry.package = owner;
                        entry_changed = true;
                    }
                    let before_settings = entry.settings.clone();
                    let global = self.global_read().clone();
                    if let Err(e) = super::settings::sync_inherited_clipboard_key(
                        &mut entry, current, &global, false,
                    ) {
                        self.log_reconcile_error(uid, &e);
                    } else if entry.settings != before_settings {
                        entry_changed = true;
                    }
                    if entry_changed {
                        if let Err(e) = writer.put_sandbox(&entry) {
                            self.log_reconcile_error(uid, &e);
                            continue;
                        }
                        self.snapshot_write().insert(uid, entry.clone());
                        changed = true;
                    }
                    match self.remember_packages(writer, &entry, current, &recorded) {
                        Ok(updated) => changed |= updated,
                        Err(e) => self.log_reconcile_error(uid, &e),
                    }
                }
                Ok(None) => {
                    if let Err(e) = writer.retire_sandbox(&entry) {
                        self.log_reconcile_error(uid, &e);
                        continue;
                    }
                    self.snapshot_write().remove(&uid);
                    self.awaiting_storage.remove(&uid);
                    self.auto.forget_uid(uid);
                    self.held.forget(uid);
                    self.pending_net_refresh.retain(|pending| *pending != uid);
                    // Nothing saved for the old installation may be applied
                    // to the one the uid belongs to now.
                    for effect in &mut self.effects {
                        effect.forget(uid);
                    }
                    // Nor what it was kept from, or what was recorded of it.
                    lock(&self.book).remove(&uid);
                }
                Err(_) => {
                    // A directory may be unavailable while the user starts.
                }
            }
        }
        changed
    }

    pub(super) fn log_reconcile_error(&mut self, uid: u32, e: &anyhow::Error) {
        if self
            .release_logged
            .is_none_or(|at| at.elapsed() >= RELEASE_LOG_INTERVAL)
        {
            eprintln!("bbd: sandbox: cannot reconcile uid {uid}: {e:#}");
            self.release_logged = Some(Instant::now());
        }
    }

    pub(super) fn owns(&self, entry: &Entry) -> bool {
        self.matches_package(entry, &entry.package).unwrap_or(false)
    }

    fn matches_package(&self, entry: &Entry, package: &str) -> std::io::Result<bool> {
        match &self.user_data {
            Some(root) => dirs::matches_install(root, package, entry.uid, &entry.install_id),
            None => Ok(true),
        }
    }

    pub(super) fn existing_owner(
        &self,
        entry: &Entry,
        current: &[String],
        recorded: &BTreeSet<String>,
    ) -> std::io::Result<Option<String>> {
        let mut unavailable = None;
        let siblings = current
            .iter()
            .filter(|pkg| *pkg != &entry.package && recorded.contains(*pkg));
        for package in std::iter::once(&entry.package)
            .filter(|pkg| current.contains(pkg))
            .chain(siblings)
        {
            match self.matches_package(entry, package) {
                Ok(true) => return Ok(Some(package.clone())),
                Ok(false) => {}
                Err(e) => unavailable = Some(e),
            }
        }
        unavailable.map_or(Ok(None), Err)
    }

    pub(super) fn remember_packages(
        &self,
        writer: &SandboxStore,
        entry: &Entry,
        current: &[String],
        recorded: &BTreeSet<String>,
    ) -> anyhow::Result<bool> {
        let verified: BTreeSet<String> = current
            .iter()
            .filter(|package| {
                recorded.contains(*package)
                    || *package == &entry.package
                    || self.user_data.as_deref().is_none_or(|root| {
                        dirs::share_install(root, package, entry.uid, &entry.install_id)
                            .unwrap_or(false)
                    })
            })
            .cloned()
            .collect();
        if verified == *recorded {
            return Ok(false);
        }
        let names: Vec<String> = verified.into_iter().collect();
        writer.put_sandbox_packages(entry.uid, &names)?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests;
