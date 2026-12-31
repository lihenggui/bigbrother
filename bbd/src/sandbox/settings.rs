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

use std::collections::BTreeMap;

use anyhow::Context as _;

use crate::{
    packages::{Packages, app_id_of},
    sandbox_item::{Item, Mode},
    store::SandboxStore,
    sync::write,
};

use super::{
    DISABLE_ALL_WAIT, Entry, Sandbox,
    answers::{Configured, GlobalItems},
    effect::{Change, GlobalUpdate},
    folders::Folders,
    items::Settings,
    items_of,
};

struct AppliedUpdate {
    entry: Entry,
    sharing: Vec<String>,
    before: Settings,
    after: Settings,
}

impl Sandbox {
    /// Set what the sandbox does to `package`, as installed for Android user
    /// `user`, item by item: to a mode, or with `None` back to following the
    /// global settings. Items not named keep what they have. The app may be
    /// in the sandbox or have been in it; for an app in it, what changes is
    /// carried out at once, and undone if it cannot all be.
    pub fn configure(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        package: &str,
        user: u32,
        changes: &BTreeMap<Item, Option<Mode>>,
    ) -> anyhow::Result<Configured> {
        let global = self.global_read().clone();
        self.change_own(writer, packages, package, user, |settings, uid, sharing| {
            apply_configure_changes(settings, uid, sharing, &global, changes)
        })
    }

    /// Change the folders shared with `package`, as [`Self::configure`]
    /// changes its items.
    pub(super) fn change_folders(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        package: &str,
        user: u32,
        change: impl FnOnce(&mut Folders) -> anyhow::Result<()>,
    ) -> anyhow::Result<Configured> {
        self.change_own(writer, packages, package, user, |settings, _, _| {
            let mut own = Settings::parse(settings);
            change(own.folders_mut())?;
            Ok(own)
        })
    }

    /// Give `package` the settings that `change` makes of its own, its uid
    /// and the packages that share it.
    fn change_own(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        package: &str,
        user: u32,
        change: impl FnOnce(&str, u32, &[String]) -> anyhow::Result<Settings>,
    ) -> anyhow::Result<Configured> {
        let uid = self.uid_of_entry(writer, packages, package, user)?;
        self.require_recovered(uid)?;
        let entry = match self.snapshot_read().get(&uid).cloned() {
            Some(entry) => Some(entry),
            None => writer.sandbox_entry(uid)?,
        };
        let mut entry = entry.with_context(|| format!("{package} is not in the sandbox"))?;
        let current = packages.packages_of(app_id_of(uid));
        let recorded = writer.sandbox_packages(uid)?;
        let owner = self
            .existing_owner(&entry, current, &recorded)?
            .with_context(|| format!("{package} is not in the sandbox"))?;
        anyhow::ensure!(
            !entry.enabled || entry.package == owner,
            "the installation has changed"
        );
        entry.package = owner;
        let own = change(&entry.settings, uid, current)?;
        let before = self.items(&entry);
        let previous = entry.clone();
        entry.settings = own.to_text();
        let after = self.items(&entry);
        if matches!(after.mode(Item::Contacts), Mode::SelectedContacts(_))
            && !matches!(before.mode(Item::Contacts), Mode::SelectedContacts(_))
            && super::contacts::eligible(uid, current)
        {
            super::contacts::require_capacity(writer, packages, &self.global_read(), Some(uid))?;
        }
        if entry.enabled {
            let sharing = packages.for_uid(uid).to_vec();
            self.commit_settings(writer, previous, entry, &sharing)?;
        } else {
            writer.put_sandbox(&entry)?;
        }
        Ok(Configured {
            uid,
            folders: own.folders().iter().map(str::to_owned).collect(),
            settings: own,
            items: after,
        })
    }

    /// Carry out for a sandboxed app the settings in `entry` in place of
    /// those in `previous`, and write them. If either fails, the app is left
    /// with `previous`.
    pub(super) fn commit_settings(
        &mut self,
        writer: &SandboxStore,
        previous: Entry,
        mut entry: Entry,
        sharing: &[String],
    ) -> anyhow::Result<()> {
        let uid = entry.uid;
        let (before, after) = (self.items(&previous), self.items(&entry));
        if before == after && !super::appops::needs_write_contacts_capture(&previous, &before) {
            writer.put_sandbox(&entry)?;
            self.snapshot_write().insert(uid, entry);
            return Ok(());
        }
        let change = Change::Update(&before, &after);
        self.stage_and_apply(writer, &mut entry, sharing, change, true)?;
        if let Err(error) = writer.commit_sandbox(&[&entry], None) {
            self.snapshot_write().insert(uid, previous);
            self.reverse_completed(&mut entry, sharing, change);
            return Err(error);
        }
        self.complete_change(&entry, Some(&after));
        self.snapshot_write().insert(uid, entry);
        Ok(())
    }

    /// Change the global settings, and with them every app in the sandbox
    /// that follows them. All or nothing: if one app cannot be changed, the
    /// apps changed already are put back and the settings stay as they were.
    pub fn set_global(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        changes: &BTreeMap<Item, Mode>,
    ) -> anyhow::Result<GlobalItems> {
        let old = self.global_read().clone();
        let mut new = old.clone();
        for (item, mode) in changes {
            new.set(*item, Some(mode.clone()))?;
        }
        let renew_clipboard = changes.get(&Item::Clipboard) == Some(&Mode::Ask);
        if new == old && !renew_clipboard {
            return Ok(self.global_items());
        }
        if matches!(new.mode(Item::Contacts), Mode::SelectedContacts(_))
            && !matches!(old.mode(Item::Contacts), Mode::SelectedContacts(_))
        {
            super::contacts::require_capacity(writer, packages, &new, None)?;
        }
        let modes: Vec<_> = new
            .iter()
            .map(|(item, mode)| (item.name(), mode.to_string()))
            .collect();
        let pairs: Vec<_> = modes
            .iter()
            .map(|(name, mode)| (*name, mode.as_str()))
            .collect();
        let mut uids: Vec<u32> = self.snapshot_read().keys().copied().collect();
        uids.sort_unstable();
        *write(&self.global) = new.clone();

        let mut changed = Vec::new();
        self.begin_global_updates(packages, &old, &new);
        let result = self
            .update_global_entries(
                writer,
                packages,
                uids,
                &old,
                &new,
                renew_clipboard,
                &mut changed,
            )
            .and_then(|()| self.publish_global_updates())
            .and_then(|()| {
                let entries: Vec<_> = changed.iter().map(|update| &update.entry).collect();
                writer.commit_sandbox(&entries, Some(&pairs))
            });
        if let Err(error) = result {
            self.reverse_global_updates(packages, &new, old, changed);
            return Err(error.context("the global settings are as they were"));
        }
        for effect in &mut self.effects {
            effect.end_updates();
        }
        for update in changed {
            self.complete_change(&update.entry, Some(&update.after));
            self.snapshot_write().insert(update.entry.uid, update.entry);
        }
        self.auto_settings_changed();
        Ok(self.global_items())
    }

    fn begin_global_updates(&mut self, packages: &Packages, before: &Settings, after: &Settings) {
        let change = GlobalUpdate {
            entries: &self.snapshot(),
            packages,
            before,
            after,
        };
        for effect in &mut self.effects {
            effect.begin_updates(&change);
        }
    }

    fn publish_global_updates(&mut self) -> anyhow::Result<()> {
        for effect in &mut self.effects {
            effect.publish_updates().with_context(|| effect.name())?;
        }
        Ok(())
    }

    fn reverse_global_updates(
        &mut self,
        packages: &Packages,
        new: &Settings,
        old: Settings,
        changed: Vec<AppliedUpdate>,
    ) {
        *write(&self.global) = old.clone();
        for effect in &mut self.effects {
            // Discard entries staged by an app whose update failed partway.
            effect.end_updates();
        }
        self.begin_global_updates(packages, new, &old);
        for AppliedUpdate {
            mut entry,
            sharing,
            before,
            after,
        } in changed.into_iter().rev().filter(|u| u.before != u.after)
        {
            self.reverse_completed(&mut entry, &sharing, Change::Update(&before, &after));
        }
        for effect in &mut self.effects {
            if let Err(undo) = effect.publish_updates() {
                eprintln!(
                    "bbd: sandbox: cannot undo {} for the global settings: {undo:#}",
                    effect.name()
                );
            }
            effect.end_updates();
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn update_global_entries(
        &mut self,
        writer: &SandboxStore,
        packages: &mut Packages,
        uids: Vec<u32>,
        old: &Settings,
        new: &Settings,
        renew_clipboard: bool,
        changed: &mut Vec<AppliedUpdate>,
    ) -> anyhow::Result<()> {
        // Each app may wait for the app ops helper, on the loop that also
        // records: as with taking every app out, the rest are not waited
        // for one by one past a point.
        let until = std::time::Instant::now() + DISABLE_ALL_WAIT;
        for uid in uids {
            let Some(mut entry) = self.snapshot_read().get(&uid).cloned() else {
                continue;
            };
            let before = items_of(&entry, old);
            let written = entry.settings.clone();
            let sharing = packages.for_uid(uid).to_vec();
            sync_modes(&mut entry, &sharing, new, renew_clipboard)?;
            let after = items_of(&entry, new);
            if before == after && entry.settings == written {
                continue;
            }
            anyhow::ensure!(std::time::Instant::now() <= until, "taking too long");

            // An app that keeps what it had for another reason than before,
            // its own limits and not the global mode, is only written.
            if before != after {
                self.stage_and_apply(
                    writer,
                    &mut entry,
                    &sharing,
                    Change::Update(&before, &after),
                    false,
                )
                .with_context(|| format!("uid {uid}"))?;
            }
            changed.push(AppliedUpdate {
                entry,
                sharing,
                before,
                after,
            });
        }
        Ok(())
    }
}

fn apply_configure_changes(
    current_settings: &str,
    uid: u32,
    packages: &[String],
    global: &Settings,
    changes: &BTreeMap<Item, Option<Mode>>,
) -> anyhow::Result<Settings> {
    let mut own = Settings::parse(current_settings);
    own.set_limited(!super::contacts::eligible(uid, packages));
    for (item, mode) in changes {
        if matches!(mode, Some(Mode::SelectedContacts(_))) {
            anyhow::ensure!(
                super::contacts::eligible(uid, packages),
                "selecting contacts requires one app on the primary user"
            );
        }
        if *mode == Some(Mode::Ask) {
            anyhow::ensure!(
                super::contacts::eligible(uid, packages),
                "asking requires one app on the primary user"
            );
        }
        own.set(*item, mode.clone())?;
        if *item == Item::Clipboard {
            if own.over(global).mode(Item::Clipboard) == Mode::Ask {
                own.renew_clipboard_key()?;
            } else {
                own.clear_clipboard_key();
            }
        }
    }
    Ok(own)
}

/// Bring what `entry` keeps about its modes in line with the packages that
/// share its uid now, and with `global`.
pub(super) fn sync_modes(
    entry: &mut Entry,
    sharing: &[String],
    global: &Settings,
    renew: bool,
) -> anyhow::Result<()> {
    let mut own = Settings::parse(&entry.settings);
    // No package at all says that the list could not be read, or that the app
    // is about to be taken out.
    if !sharing.is_empty() && own.set_limited(!super::contacts::eligible(entry.uid, sharing)) {
        entry.settings = own.to_text();
    }
    sync_inherited_clipboard_key(entry, sharing, global, renew)
}

pub(super) fn sync_inherited_clipboard_key(
    entry: &mut Entry,
    sharing: &[String],
    global: &Settings,
    renew: bool,
) -> anyhow::Result<()> {
    let mut own = Settings::parse(&entry.settings);
    if own.get(Item::Clipboard).is_some() {
        return Ok(());
    }
    if global.mode(Item::Clipboard) == Mode::Ask && super::contacts::eligible(entry.uid, sharing) {
        if renew || own.clipboard_key().is_none() {
            own.renew_clipboard_key()?;
            entry.settings = own.to_text();
        }
    } else if own.clipboard_key().is_some() {
        own.clear_clipboard_key();
        entry.settings = own.to_text();
    }
    Ok(())
}

#[cfg(test)]
mod tests;
