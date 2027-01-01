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

//! Report the enforcement observed for each Jail entry.

use std::collections::BTreeMap;

use super::Sandbox;
use crate::{
    sandbox::{
        Status,
        answers::{HookState, Listed, ListedApp},
        cpu,
        items::{InPlace, Part, Settings},
        target::Target,
    },
    sandbox_item::Item,
    store::SandboxStore,
    sync::lock,
};

impl Sandbox {
    /// Live status for CLI/UI queries, probing external services and rules.
    pub fn status(&self) -> Status {
        self.collect_status(true)
    }

    /// Cached in-memory status for periodic background bookkeeping (`note_held`).
    pub(in crate::sandbox) fn status_cached(&self) -> Status {
        self.collect_status(false)
    }

    fn collect_status(&self, live: bool) -> Status {
        let mut status = Status {
            exceeding_chips: cpu::exceeding().iter().map(|&id| id.into()).collect(),
            ..Status::default()
        };
        for effect in &self.effects {
            if live {
                effect.report_live(&mut status);
            } else {
                effect.report(&mut status);
            }
        }
        self.auto.report(&mut status);
        status
    }

    /// Every entry, enabled or not.
    pub(super) fn list(
        &self,
        writer: &SandboxStore,
        packages: &crate::packages::Packages,
    ) -> anyhow::Result<Listed> {
        let global = self.global_read();
        let status = self.status();
        let (rules, recording) = (writer.net_rule_counts()?, writer.net_recording()?);
        let auto_isolated = writer.sandbox_auto_isolated_times()?;
        let apps = writer
            .sandbox_entries()?
            .into_iter()
            .map(|entry| {
                let in_place = in_place(&status, entry.uid, packages);
                let settings = Settings::parse(&entry.settings);
                let items = settings.over(&global);
                let unmet = if entry.enabled {
                    let mut unmet = unmet_of(&status, entry.uid, &items, packages);
                    annotate_unmet(&status, entry.uid, &mut unmet);
                    unmet
                } else {
                    BTreeMap::new()
                };
                let clipboard_choices = (entry.enabled
                    && items.mode(Item::Clipboard) == crate::sandbox_item::Mode::Ask)
                    .then(|| status.clipboard_choices.get(&entry.uid).copied())
                    .flatten()
                    .unwrap_or_default();
                ListedApp {
                    clipboard_choice: clipboard_choices.read,
                    clipboard_write_choice: clipboard_choices.write,
                    unmet,
                    folders: settings.folders().iter().map(str::to_owned).collect(),
                    appops_checking: entry.enabled && status.checking_appops.contains(&entry.uid),
                    items,
                    network_rules: rules.get(&entry.uid).copied().unwrap_or(0),
                    name_rules_not_in_effect: if entry.enabled && !in_place.dns_names {
                        lock(&self.book).get(&entry.uid).map_or(0, |targets| {
                            targets
                                .iter()
                                .filter(|target| !matches!(target, Target::Ip(..)))
                                .count() as u32
                        })
                    } else {
                        0
                    },
                    recording_since: recording.get(&entry.uid).copied(),
                    auto_isolated_at: entry
                        .enabled
                        .then(|| auto_isolated.get(&entry.uid).copied())
                        .flatten(),
                    uid: entry.uid,
                    package: entry.package,
                    install_id: entry.install_id,
                    enabled: entry.enabled,
                    created: entry.created,
                    settings,
                }
            })
            .collect();
        Ok(Listed {
            apps,
            hook_health: status.hook.health,
        })
    }
}

/// The parts of the app's items that are on but not in place.
pub(super) fn unmet_of(
    status: &Status,
    uid: u32,
    items: &Settings,
    packages: &crate::packages::Packages,
) -> BTreeMap<Item, Vec<Part>> {
    let held = status.held_ops.get(&uid);
    items.unmet(&in_place(status, uid, packages), |op| {
        held.is_some_and(|held| held.contains(op))
    })
}

fn in_place(status: &Status, uid: u32, packages: &crate::packages::Packages) -> InPlace {
    let eligible_clipboard = super::super::contacts::eligible(
        uid,
        packages.packages_of(crate::packages::app_id_of(uid)),
    );
    InPlace {
        mounts: status.gate && status.gated_uids.contains(&uid),
        android_id_hook: status.hook.android_id,
        app_list_hook: status.hook.app_list,
        visible_apps_hook: status.hook.health.visible_apps_hook == HookState::Working,
        contacts_hook: status.contacts_uids.contains(&uid),
        clipboard_hook: eligible_clipboard
            && status.hook.health.clipboard_hook == HookState::Working,
        uri_grants_hook: status.hook.uri_grants,
        ad_id_hook: status.hook.ad_id,
        permissions_hook: status.hook.permissions,
        legacy_access_hook: status.hook.legacy_access,
        audio_answers: status.hook.audio_answers,
        projection_hook: status.hook.projection,
        groups_hook: status.hook.groups,
        kept_answers_hook: status.hook.kept_answers,
        kept: status.kept_answers.get(&uid).copied().unwrap_or_default(),
        packet_filter: status.network_uids.contains(&uid),
        network_dns: status.network_dns_uids.contains(&uid),
        recording: status.recording_uids.contains(&uid),
        dns_names: status.dns_uids.contains(&uid),
        usb_state_hook: status.hook.health.usb_state_hook == HookState::Working,
        debug_ports: status
            .adb_ports
            .get(&uid)
            .is_none_or(|&listed| listed && status.network),
        local_services: status
            .local_services
            .get(&uid)
            .is_none_or(|&listed| listed && status.network),
        lan_filter: status
            .lan_filter
            .get(&uid)
            .is_none_or(|&listed| listed && status.network),
        accessibility_hook: status.hook.health.accessibility_hook == HookState::Working,
        app_names_hook: status.hook.health.app_names_hook == HookState::Working,
        hidden: status.hidden.get(&uid).copied().unwrap_or_default(),
        readback: status.held_ops.contains_key(&uid),
    }
}

fn annotate_unmet(status: &Status, uid: u32, unmet: &mut BTreeMap<Item, Vec<Part>>) {
    if status.contacts_unknown
        && let Some(parts) = unmet.get_mut(&Item::Contacts)
    {
        for part in parts {
            if *part == Part::ContactsHook {
                *part = Part::ContactsUnknown;
            }
        }
    }
    if status.unknown_appops.contains(&uid) {
        for part in unmet.values_mut().flatten() {
            if *part == Part::AppOps {
                *part = Part::AppOpsUnknown;
            }
        }
    }
    if let Some(&cause) = status.mount_failures.get(&uid) {
        for (item, parts) in unmet {
            if parts.contains(&Part::Mounts) {
                parts.push(cause);
                if matches!(item, Item::Storage | Item::CpuInfo)
                    && status.mount_launch_refused.contains(&uid)
                {
                    parts.push(Part::MountLaunchRefused);
                }
            }
        }
    }
}
