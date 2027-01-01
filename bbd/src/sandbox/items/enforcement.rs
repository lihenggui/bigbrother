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

//! Compare configured items with current enforcement.

use std::collections::BTreeMap;

use super::{Hidden, InPlace, Item, KEPT, Mode, Part, Settings};

impl Settings {
    /// The parts of each item that is on that are not in place for an app
    /// with these settings: an item is in effect only with all its parts.
    /// `held` says whether the helper holds the app to an op or permission,
    /// and, for a permission an item withholds, whether the system does not
    /// grant it to the app.
    pub fn unmet(&self, parts: &InPlace, held: impl Fn(&str) -> bool) -> BTreeMap<Item, Vec<Part>> {
        let mut unmet = BTreeMap::new();
        // The helper is asked only about an app it withholds something from.
        let known = parts.readback
            || Item::ALL
                .into_iter()
                .all(|item| self.held_for(item).is_empty());
        for item in Item::ALL {
            if self.mode(item) == Mode::Off {
                continue;
            }
            let mut missing = Vec::new();
            // The network's mount is the one over the resolver's socket.
            if (item == Item::Storage && !parts.mounts)
                || (item == Item::Network && !parts.network_dns)
            {
                missing.push(Part::Mounts);
            }
            if self.held_for(item).into_iter().any(|name| !held(name)) {
                missing.push(Part::AppOps);
            }
            if matches!(self.mode(item), Mode::SelectedContacts(_)) && !parts.contacts_hook {
                missing.push(Part::ContactsHook);
            }
            if self.mode(item) == Mode::Ask && !parts.clipboard_hook {
                missing.push(Part::ClipboardHook);
            }
            if item == Item::Storage && !parts.uri_grants_hook {
                missing.push(Part::UriGrantsHook);
            }
            if item == Item::DeviceIds && !parts.android_id_hook {
                missing.push(Part::AndroidIdHook);
            }
            if item == Item::DeviceIds && !parts.ad_id_hook {
                missing.push(Part::AdIdHook);
            }
            // The phone gives the identifiers and the number by other grants
            // than those the item withholds, which only the hooks refuse.
            if item == Item::DeviceIds {
                if !parts.permissions_hook {
                    missing.push(Part::PermissionsHook);
                }
                if !parts.legacy_access_hook {
                    missing.push(Part::LegacyAccessHook);
                }
            }
            push_missing_withheld(parts, item, known, &held, &mut missing);
            if item == Item::InstalledApps {
                if !parts.app_list_hook {
                    missing.push(Part::AppListHook);
                } else {
                    if matches!(self.mode(item), Mode::Allow(_)) && !parts.visible_apps_hook {
                        missing.push(Part::VisibleAppsHook);
                    }
                    if !parts.app_names_hook {
                        missing.push(Part::AppNamesHook);
                    }
                }
                if !parts.local_services {
                    missing.push(Part::LocalServices);
                }
            }
            if item == Item::NearbyDevices && !parts.lan_filter {
                missing.push(Part::LanFilter);
            }
            push_missing_state(parts, item, &mut missing);
            if item == Item::Network && !parts.packet_filter {
                missing.push(Part::PacketFilter);
            }
            if item == Item::NetworkRecord {
                if !parts.recording {
                    missing.push(Part::Recording);
                } else if !parts.dns_names {
                    missing.push(Part::DnsNames);
                }
            }
            if !missing.is_empty() {
                unmet.insert(item, missing);
            }
        }
        unmet
    }
}

/// What is missing of an item that hides a state of the device.
fn push_missing_state(parts: &InPlace, item: Item, missing: &mut Vec<Part>) {
    if item == Item::DebugState && !parts.usb_state_hook {
        missing.push(Part::UsbStateHook);
    }
    if item == Item::DebugState && !parts.debug_ports {
        missing.push(Part::DebugPorts);
    }
    if item == Item::AccessibilityState && !parts.accessibility_hook {
        missing.push(Part::AccessibilityHook);
    }
    if let Some(state) = Hidden::by(item) {
        if !parts.mounts {
            missing.push(Part::Mounts);
        } else if !parts.hidden.has(state) {
            missing.push(Part::DeviceState);
        }
    }
}

/// Only the hook keeps a withheld permission from an app the system grants it;
/// most apps are granted none of them. Until the grants are `known`, that is
/// pending with the app ops.
fn push_missing_withheld(
    parts: &InPlace,
    item: Item,
    known: bool,
    held: &impl Fn(&str) -> bool,
    missing: &mut Vec<Part>,
) {
    let mut any_not_withheld = false;
    for &name in item.withheld() {
        let needed = parts.missing_for_withheld(item, name);
        if needed.is_empty() {
            continue;
        }
        any_not_withheld = true;
        if known && !held(name) {
            for part in needed {
                if !missing.contains(&part) {
                    missing.push(part);
                }
            }
        }
    }
    if any_not_withheld && !known && !missing.contains(&Part::AppOps) {
        missing.push(Part::AppOps);
    }
    // A native service told the app holds one before keeps the answer until it
    // restarts.
    if KEPT
        .iter()
        .zip(parts.kept)
        .any(|(name, kept)| kept && item.withheld().contains(name))
    {
        missing.push(Part::AnswerKept);
    }
}
