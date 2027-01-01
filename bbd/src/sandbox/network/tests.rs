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

use std::collections::{BTreeSet, HashSet};
use std::sync::atomic::Ordering;

use super::{
    LanTargetState, Listed, Network, Others, Unavailable,
    rules::{
        CHAIN, ChainFeatures, Family, LAN, LAN_CHAIN, LEAVING, LOCAL, LOCK_WAIT, Match, NOT_THERE,
        REFUSE, STAYING, Tools, chains, lan_subchain, uninstall_all,
    },
    topology::LanPrefix,
};
use crate::{
    log::{Limited, Policy, SANDBOX_INTERVAL},
    sandbox::{Effect, Entry, Resumed, Status, items::Settings},
    sandbox_item::{Item, Mode},
    test_sync::{Rc, RefCell},
};

/// The kernel: the uids listed, and the tables of both families.
#[derive(Default)]
struct Kernel {
    listed: BTreeSet<u32>,
    /// The chains there are, as (family, chain).
    chains: HashSet<(&'static str, String)>,
    /// The families whose `OUTPUT` jumps to the sandbox's chain.
    jumps: Vec<&'static str>,
    /// The tools that fail, by name.
    failing: Vec<&'static str>,
    /// Whether the list cannot be changed.
    list_fails: bool,
    fail_insert: Option<u32>,
    runs: u32,
    /// The programs that took their pin, with the uids listed then.
    published: Vec<(&'static str, BTreeSet<u32>)>,
    /// The programs that cannot take the pin.
    publish_fails: Vec<&'static str>,
    others: Others,
}

#[derive(Clone, Default)]
struct Fake(Rc<RefCell<Kernel>>);

impl Tools for Fake {
    fn run(&self, tool: &str, args: &[&str], input: &str) -> anyhow::Result<i32> {
        let mut kernel = self.0.borrow_mut();
        kernel.runs += 1;
        if kernel.failing.contains(&tool) {
            return Ok(4);
        }
        let family = if tool.starts_with("ip6") { "v6" } else { "v4" };
        let fam_enum = if tool.starts_with("ip6") {
            Family::V6
        } else {
            Family::V4
        };
        if tool.ends_with("-restore") {
            assert_eq!(args, ["--noflush", "-w", LOCK_WAIT]);
            assert!(!kernel.published.is_empty(), "no program is pinned");
            let lan = kernel.others.lan.lock().unwrap().clone();
            let full = chains(
                fam_enum,
                ChainFeatures {
                    adb: true,
                    local: true,
                    lan: true,
                },
                &lan,
            );
            let sub = lan_subchain(fam_enum, &lan);
            if input == full {
                for chain in [CHAIN, LAN_CHAIN, REFUSE] {
                    kernel.chains.insert((family, chain.to_string()));
                }
            } else {
                assert_eq!(input, sub);
                kernel.chains.insert((family, LAN_CHAIN.to_string()));
            }
            return Ok(0);
        }
        assert_eq!(&args[..2], ["-w", LOCK_WAIT]);
        let has =
            |kernel: &Kernel, chain: &str| kernel.chains.contains(&(family, chain.to_string()));
        let jumps = kernel.jumps.iter().filter(|j| **j == family).count();
        if matches!(args[2], "-C" | "-I" | "-D") {
            assert_eq!(&args[3..], ["OUTPUT", "-j", CHAIN]);
            // A rule that jumps to a chain that is not there cannot be
            // read.
            if !has(&kernel, CHAIN) {
                return Ok(2);
            }
            return Ok(match args[2] {
                "-C" if jumps > 0 => 0,
                "-I" => {
                    kernel.jumps.push(family);
                    0
                }
                "-D" if jumps > 0 => {
                    let at = kernel.jumps.iter().position(|j| *j == family).unwrap();
                    kernel.jumps.remove(at);
                    0
                }
                _ => NOT_THERE,
            });
        }
        let chain = args[3];
        if !has(&kernel, chain) {
            return Ok(NOT_THERE);
        }
        if args[2] == "-X" {
            // A chain another still jumps to cannot be removed.
            if chain == REFUSE && has(&kernel, CHAIN) {
                return Ok(4);
            }
            kernel.chains.remove(&(family, chain.to_string()));
        }
        Ok(0)
    }

    fn publish(&self, each: &Match) -> anyhow::Result<()> {
        let mut kernel = self.0.borrow_mut();
        anyhow::ensure!(
            !kernel.publish_fails.contains(&each.program),
            "the pin cannot be replaced"
        );
        let listed = kernel.listed.clone();
        kernel.published.push((each.program, listed));
        Ok(())
    }
}

impl Listed for Fake {
    fn insert(&mut self, uid: u32) -> anyhow::Result<()> {
        let mut kernel = self.0.borrow_mut();
        anyhow::ensure!(
            !kernel.list_fails && kernel.fail_insert != Some(uid),
            "the list is full"
        );
        kernel.listed.insert(uid);
        Ok(())
    }

    fn contains(&self, uid: u32) -> anyhow::Result<bool> {
        Ok(self.0.borrow().listed.contains(&uid))
    }

    fn remove(&mut self, uid: u32) -> anyhow::Result<()> {
        let mut kernel = self.0.borrow_mut();
        anyhow::ensure!(!kernel.list_fails, "the list cannot be changed");
        kernel.listed.remove(&uid);
        Ok(())
    }
}

impl Fake {
    /// A daemon that has just started.
    fn network(&self) -> Network {
        Network::with(
            Box::new(self.clone()),
            Box::new(self.clone()),
            self.0.borrow().others.clone(),
            true,
            true,
            true,
        )
    }

    /// One that found no app sandboxed when it started.
    fn started(&self) -> Network {
        let mut network = self.network();
        network.resume(&[]);
        network
    }

    /// Whether both families have the chains, each jumped to once.
    fn has_rules(&self) -> bool {
        let kernel = self.0.borrow();
        let whole = |family: &'static str| {
            let chains = [CHAIN, LAN_CHAIN, REFUSE]
                .iter()
                .filter(|chain| kernel.chains.contains(&(family, chain.to_string())))
                .count();
            let jumps = kernel.jumps.iter().filter(|j| **j == family).count();
            assert!(
                (chains, jumps) == (3, 1) || (chains, jumps) == (0, 0),
                "{family}: {chains} chains, {jumps} jumps"
            );
            chains == 3
        };
        let (v4, v6) = (whole("v4"), whole("v6"));
        assert_eq!(v4, v6);
        v4
    }

    /// The uids the kernel refuses: those listed, with the rules there.
    fn refused(&self) -> Vec<u32> {
        if !self.has_rules() {
            return Vec::new();
        }
        self.0.borrow().listed.iter().copied().collect()
    }

    fn runs(&self) -> u32 {
        self.0.borrow().runs
    }
}

fn entry(uid: u32) -> Entry {
    Entry {
        uid,
        package: format!("com.example.app{uid}"),
        enabled: true,
        android_id: String::new(),
        saved_ops: String::new(),
        saved_permissions: String::new(),
        created: 0,
        settings: String::new(),
        install_id: String::new(),
    }
}

fn items(network: Mode) -> Settings {
    let mut own = Settings::default();
    own.set(Item::Network, Some(network)).unwrap();
    own.over(&Settings::default())
}

fn in_place(network: &Network) -> bool {
    let mut status = Status::default();
    network.report_live(&mut status);
    status.network
}

#[test]
fn the_chains_ask_a_program_once_and_leave_loopback_but_for_adbd() {
    let empty_lan = LanTargetState::default();
    let rule_for_adbd =
        "-A bb_sandbox -o lo -m bpf --object-pinned /sys/fs/bpf/bb_adb -j bb_refuse\n";
    let rule_for_local =
        "-A bb_sandbox -o lo -m bpf --object-pinned /sys/fs/bpf/bb_local -j bb_refuse\n";
    let both = chains(
        Family::V4,
        ChainFeatures {
            adb: true,
            local: true,
            lan: false,
        },
        &empty_lan,
    );
    assert_eq!(
        chains(Family::V4, ChainFeatures::default(), &empty_lan),
        both.replace(rule_for_adbd, "").replace(rule_for_local, "")
    );
    assert_eq!(
        both,
        "*filter\n\
         :bb_sandbox - [0:0]\n\
         :bb_refuse - [0:0]\n\
         -A bb_sandbox -o lo -m bpf --object-pinned /sys/fs/bpf/bb_adb -j bb_refuse\n\
         -A bb_sandbox -o lo -m bpf --object-pinned /sys/fs/bpf/bb_local -j bb_refuse\n\
         -A bb_sandbox -o lo -j RETURN\n\
         -A bb_sandbox -m bpf --object-pinned /sys/fs/bpf/bb_network -j bb_refuse\n\
         -A bb_refuse -p tcp -j REJECT --reject-with tcp-reset\n\
         -A bb_refuse -j REJECT\n\
         COMMIT\n"
    );

    let lan = LanTargetState {
        active: true,
        version: 1,
        interfaces: BTreeSet::from(["wlan0".into()]),
        prefixes: vec![
            LanPrefix {
                iface: "wlan0".into(),
                network: "192.168.1.0".parse().unwrap(),
                prefix: 24,
            },
            LanPrefix {
                iface: "wlan0".into(),
                network: "2001:db8:1::".parse().unwrap(),
                prefix: 64,
            },
        ],
    };
    let v4 = lan_subchain(Family::V4, &lan);
    assert!(v4.contains("-A bb_lan -o wlan0 -d 192.168.1.0/24 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v4.contains("-A bb_lan -o wlan0 -d 169.254.0.0/16 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v4.contains("-A bb_lan -o wlan0 -d 224.0.0.251/32 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v4.contains("-A bb_lan -o wlan0 -d 239.255.255.250/32 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v4.contains("-A bb_lan -o wlan0 -d 255.255.255.255/32 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(!v4.contains("2001:db8"));

    let v6 = lan_subchain(Family::V6, &lan);
    assert!(v6.contains("-A bb_lan -o wlan0 -d 2001:db8:1::/64 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v6.contains(
        "-A bb_lan -o wlan0 -d fe80::/10 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"
    ));
    assert!(v6.contains("-A bb_lan -o wlan0 -d ff02::fb/128 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"));
    assert!(v6.contains(
        "-A bb_lan -o wlan0 -d ff02::c/128 -m bpf --object-pinned /sys/fs/bpf/bb_lan -j bb_refuse\n"
    ));
    assert!(!v6.contains("192.168.1.0"));
}

#[test]
fn apps_are_refused_while_the_network_item_is_on() {
    let fake = Fake::default();
    let mut network = fake.started();
    let (on, off) = (items(Mode::On), items(Mode::Off));

    // Left to the app: nothing is run at all.
    let runs = fake.runs();
    network.enable(&mut entry(10001), &[], &off).unwrap();
    assert_eq!(fake.runs(), runs);

    network.enable(&mut entry(10002), &[], &on).unwrap();
    assert_eq!(fake.refused(), [10002]);
    assert!(in_place(&network));

    // The rules are written for the first app; the others are listed.
    let runs = fake.runs();
    network.enable(&mut entry(10003), &[], &on).unwrap();
    network.update(&mut entry(10001), &[], &off, &on).unwrap();
    network.update(&mut entry(10002), &[], &on, &off).unwrap();
    network.update(&mut entry(10003), &[], &on, &on).unwrap();
    assert_eq!(fake.refused(), [10001, 10003]);
    assert_eq!(fake.runs(), runs);

    // The last one out takes the chains and the jump with it.
    network.disable(&mut entry(10001), &[], &on).unwrap();
    assert!(fake.has_rules());
    network.disable(&mut entry(10003), &[], &on).unwrap();
    assert!(!fake.has_rules());
    assert!(fake.0.borrow().listed.is_empty());
    assert!(in_place(&network));
}

#[test]
fn a_retired_installation_leaves_no_network_policy_for_its_successor() {
    let fake = Fake::default();
    let mut network = fake.started();
    let on = items(Mode::On);
    network.enable(&mut entry(10001), &[], &on).unwrap();
    network.enable(&mut entry(10002), &[], &on).unwrap();

    network.forget(10001);
    let off = items(Mode::Off);
    network.enable(&mut entry(10001), &[], &off).unwrap();
    assert_eq!(fake.refused(), [10002]);

    network.forget(10002);
    assert!(fake.refused().is_empty());
    assert!(!fake.has_rules());
}

#[test]
fn a_daemon_that_starts_writes_the_rules_again() {
    let fake = Fake::default();
    let resumed = |uid, network| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: items(network),
    };

    let mut network = fake.network();
    assert!(!in_place(&network));
    network.resume(&[resumed(10001, Mode::On), resumed(10002, Mode::Off)]);
    assert_eq!(fake.refused(), [10001]);
    assert!(in_place(&network));

    // The rules a daemon before left are written again, so that they
    // name the program of this one.
    let runs = fake.runs();
    let mut network = fake.network();
    network.resume(&[resumed(10001, Mode::On)]);
    assert!(fake.runs() > runs);
    assert!(fake.has_rules());

    // With no app listed they are removed.
    fake.0.borrow_mut().listed.clear();
    let mut network = fake.network();
    network.resume(&[resumed(10002, Mode::Off)]);
    assert!(!fake.has_rules());
    assert!(in_place(&network));
}

#[test]
fn the_rules_a_daemon_left_stay_until_the_next_has_listed_its_apps() {
    let fake = Fake::default();
    let resumed = |uid| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: items(Mode::On),
    };
    fake.network().resume(&[resumed(10001), resumed(10009)]);

    // An app taken out as the daemon starts, its uid having gone to
    // another: the rules, which refuse the others, are not touched.
    let mut network = fake.network();
    let runs = fake.runs();
    network
        .disable(&mut entry(10009), &[], &items(Mode::On))
        .unwrap();
    // Nor are they by one put back in when taking it out failed.
    network
        .enable(&mut entry(10009), &[], &items(Mode::On))
        .unwrap();
    network
        .disable(&mut entry(10009), &[], &items(Mode::On))
        .unwrap();
    assert_eq!(fake.runs(), runs);
    assert!(fake.has_rules());
    network.resume(&[resumed(10001)]);
    assert_eq!(fake.refused(), [10001]);
}

#[test]
fn rules_not_known_to_be_as_meant_are_written_again_with_a_change() {
    let fake = Fake::default();
    let resumed = |uid| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: items(Mode::On),
    };
    fake.network().resume(&[resumed(10001), resumed(10002)]);

    // The next daemon cannot write them: those of the one before stay.
    fake.0.borrow_mut().failing = vec!["iptables-restore"];
    let mut network = fake.network();
    network.resume(&[resumed(10001), resumed(10002)]);
    assert!(!in_place(&network));

    // Giving one app the network back writes them, for the other.
    fake.0.borrow_mut().failing.clear();
    let runs = fake.runs();
    network
        .disable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    assert!(fake.runs() > runs);
    assert_eq!(fake.refused(), [10002]);
    assert!(in_place(&network));
}

#[test]
fn the_program_takes_the_pin_once_with_the_apps_listed() {
    let fake = Fake::default();
    let resumed = [10001, 10002].map(|uid| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: items(Mode::On),
    });
    let mut network = fake.network();
    assert!(fake.0.borrow().published.is_empty());

    // Until it can, the rules there keep the program they name.
    fake.0.borrow_mut().publish_fails = vec![STAYING.program];
    network.resume(&resumed);
    assert!(!in_place(&network));
    assert!(!fake.has_rules());
    assert!(network.network_retry_pending());

    fake.0.borrow_mut().publish_fails.clear();
    network.retry().unwrap();
    assert_eq!(fake.refused(), [10001, 10002]);
    for uid in [10001, 10002] {
        network
            .disable(&mut entry(uid), &[], &items(Mode::On))
            .unwrap();
    }
    network
        .enable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    let listed = BTreeSet::from([10001, 10002]);
    assert_eq!(
        fake.0.borrow().published,
        [
            (LEAVING.program, listed.clone()),
            (STAYING.program, listed.clone()),
            (LOCAL.program, listed.clone()),
            (LAN.program, listed),
        ]
    );
}

#[test]
fn the_rules_are_there_for_an_app_kept_from_single_destinations() {
    let fake = Fake::default();
    let mut network = fake.started();
    let off = items(Mode::Off);
    let destinations = fake.0.borrow().others.destinations.clone();

    // The app has the network, and a destination it is kept from.
    destinations.store(true, Ordering::Relaxed);
    network.enable(&mut entry(10001), &[], &off).unwrap();
    assert!(fake.has_rules());
    assert!(fake.0.borrow().listed.is_empty());

    // The last such destination gone, and the app refreshed.
    destinations.store(false, Ordering::Relaxed);
    network.refresh(&entry(10001), &off).unwrap();
    assert!(!fake.has_rules());

    // Kept from the network as well, then only from a destination.
    network
        .update(&mut entry(10001), &[], &off, &items(Mode::On))
        .unwrap();
    destinations.store(true, Ordering::Relaxed);
    network
        .update(&mut entry(10001), &[], &items(Mode::On), &off)
        .unwrap();
    assert!(fake.has_rules());
    destinations.store(false, Ordering::Relaxed);
    network.disable(&mut entry(10001), &[], &off).unwrap();
    assert!(!fake.has_rules());
}

#[test]
fn the_ports_of_adbd_alone_do_not_fail_a_change() {
    let fake = Fake::default();
    let mut network = fake.started();
    let others = fake.0.borrow().others.clone();
    let off = items(Mode::Off);
    others.ports.store(true, Ordering::Relaxed);
    fake.0.borrow_mut().failing = vec!["ip6tables-restore"];
    network.enable(&mut entry(10001), &[], &off).unwrap();
    assert!(!in_place(&network) && !fake.has_rules());
    assert!(network.network_retry_pending());
    // Not tried with each app.
    let runs = fake.runs();
    network.enable(&mut entry(10003), &[], &off).unwrap();
    assert_eq!(fake.runs(), runs);

    // A destination the app is kept from does.
    others.destinations.store(true, Ordering::Relaxed);
    assert!(network.enable(&mut entry(10002), &[], &off).is_err());
    others.destinations.store(false, Ordering::Relaxed);

    fake.0.borrow_mut().failing.clear();
    network.retry_network();
    assert!(in_place(&network) && fake.has_rules());
    assert!(!network.network_retry_pending());
}

#[test]
fn an_app_given_the_network_back_is_not_refused_by_the_rules_left() {
    let fake = Fake::default();
    let on = items(Mode::On);
    let resumed = || Resumed {
        entry: entry(10001),
        packages: Vec::new(),
        items: items(Mode::On),
    };
    fake.network().resume(&[resumed()]);
    let mut network = fake.network();
    fake.0.borrow().others.ports.store(true, Ordering::Relaxed);
    fake.0.borrow_mut().failing = vec!["ip6tables-restore"];
    network.resume(&[resumed()]);
    network.disable(&mut entry(10001), &[], &on).unwrap();
    assert!(!fake.has_rules());

    // If they stay, the app is not told that it has the network.
    network.refuse(10001).unwrap_err();
    let mut network = fake.network();
    fake.0.borrow_mut().failing = vec!["ip6tables-restore", "iptables"];
    network.resume(&[resumed()]);
    assert!(network.disable(&mut entry(10001), &[], &on).is_err());
}

#[test]
fn rules_that_cannot_be_written_fail_the_change() {
    let fake = Fake::default();
    let mut network = fake.started();
    let on = items(Mode::On);

    // IPv4 takes the rules and IPv6 does not: the app is not listed,
    // and the rules that are there match nothing.
    fake.0.borrow_mut().failing = vec!["ip6tables-restore"];
    assert!(network.enable(&mut entry(10001), &[], &on).is_err());
    assert!(fake.0.borrow().listed.is_empty());
    assert!(!in_place(&network));

    // Written again once they can be.
    fake.0.borrow_mut().failing.clear();
    network.enable(&mut entry(10001), &[], &on).unwrap();
    assert_eq!(fake.refused(), [10001]);
    assert!(in_place(&network));

    // An app that cannot be listed is not taken in.
    fake.0.borrow_mut().list_fails = true;
    assert!(network.enable(&mut entry(10002), &[], &on).is_err());
    // Nor let go while it cannot be taken off the list.
    assert!(network.disable(&mut entry(10001), &[], &on).is_err());
    fake.0.borrow_mut().list_fails = false;
    assert_eq!(fake.refused(), [10001]);

    // A failed withdrawal leaves the settings unchanged and is retryable.
    fake.0.borrow_mut().failing = vec!["iptables"];
    assert!(network.disable(&mut entry(10001), &[], &on).is_err());
    assert_eq!(fake.0.borrow().listed, BTreeSet::from([10001]));
    assert!(!in_place(&network));
    fake.0.borrow_mut().failing.clear();
    network.retry().unwrap();
    network.disable(&mut entry(10001), &[], &on).unwrap();
    assert!(!fake.has_rules());
    assert!(in_place(&network));
}

#[test]
fn a_failed_resume_insert_is_reported_for_its_uid_only() {
    let fake = Fake::default();
    fake.0.borrow_mut().fail_insert = Some(10002);
    let mut network = fake.network();
    network.resume(&[10001, 10002].map(|uid| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: items(Mode::On),
    }));
    let mut status = Status::default();
    network.report(&mut status);
    assert!(status.network);
    assert_eq!(status.network_uids, BTreeSet::from([10001]));

    fake.0.borrow_mut().listed.remove(&10001);
    let mut status = Status::default();
    network.report(&mut status);
    assert!(status.network_uids.is_empty());
}

#[test]
fn losing_one_output_jump_is_visible_and_repaired() {
    let fake = Fake::default();
    let mut network = fake.started();
    network
        .enable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    fake.0.borrow_mut().jumps.retain(|family| *family == "v4");
    assert!(!in_place(&network));

    network.retry().unwrap();
    assert_eq!(fake.refused(), [10001]);
    assert!(in_place(&network));
}

#[test]
fn losing_refuse_chain_is_visible_and_repaired() {
    let fake = Fake::default();
    let mut network = fake.started();
    network
        .enable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    fake.0
        .borrow_mut()
        .chains
        .remove(&("v6", REFUSE.to_owned()));
    assert!(!in_place(&network));
    assert!(network.network_retry_pending());

    network.check_network();
    assert_eq!(fake.refused(), [10001]);
    assert!(in_place(&network));
}

#[test]
fn lan_subchain_replaces_atomically_on_topology_update() {
    let fake = Fake::default();
    let mut network = fake.started();
    let lan = fake.0.borrow().others.lan.clone();
    {
        let mut guard = lan.lock().unwrap();
        guard.active = true;
        guard.version = 1;
        guard.interfaces.insert("wlan0".into());
        guard.prefixes.push(LanPrefix {
            iface: "wlan0".into(),
            network: "192.168.1.0".parse().unwrap(),
            prefix: 24,
        });
    }
    network.topology_changed(&super::TopologySnapshot::default());
    assert!(fake.has_rules());
    let jumps_before = fake.0.borrow().jumps.clone();

    // Roam to another Wi-Fi subnet: only :bb_lan is replaced, OUTPUT jump stays untouched.
    {
        let mut guard = lan.lock().unwrap();
        guard.version = 2;
        guard.prefixes = vec![LanPrefix {
            iface: "wlan0".into(),
            network: "10.0.0.0".parse().unwrap(),
            prefix: 24,
        }];
    }
    network.topology_changed(&super::TopologySnapshot::default());
    assert!(fake.has_rules());
    assert_eq!(fake.0.borrow().jumps, jumps_before);
}

#[test]
fn cached_report_runs_no_tools_and_periodic_check_repairs_missing_jumps() {
    let fake = Fake::default();
    let mut network = fake.started();
    network
        .enable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    let runs = fake.runs();
    let mut status = Status::default();
    network.report(&mut status);
    assert!(status.network);
    assert_eq!(status.network_uids, BTreeSet::from([10001]));
    assert_eq!(fake.runs(), runs);
    assert!(network.next_network_check().is_some());

    fake.0.borrow_mut().jumps.retain(|family| *family == "v4");
    network.check_network();
    assert!(fake.has_rules());
    assert!(in_place(&network));
}

#[test]
fn stale_generations_cannot_acknowledge_a_failed_withdrawal() {
    let fake = Fake::default();
    let on = items(Mode::On);
    let mut network = fake.started();
    network.enable(&mut entry(10001), &[], &on).unwrap();
    fake.0.borrow_mut().failing = vec!["iptables-restore"];
    let mut restarted = fake.network();
    restarted.resume(&[10001, 10002].map(|uid| Resumed {
        entry: entry(uid),
        packages: Vec::new(),
        items: on.clone(),
    }));

    assert!(restarted.disable(&mut entry(10001), &[], &on).is_err());
    fake.0.borrow_mut().failing.clear();
    restarted.retry().unwrap();
    restarted.disable(&mut entry(10001), &[], &on).unwrap();
    assert_eq!(fake.refused(), [10002]);
}

#[test]
fn offline_cleanup_removes_duplicate_jumps_and_orphaned_chains() {
    let fake = Fake::default();
    fake.started()
        .enable(&mut entry(10001), &[], &items(Mode::On))
        .unwrap();
    fake.0.borrow_mut().jumps.push("v4");
    fake.0.borrow_mut().jumps.retain(|family| *family == "v4");
    fake.0.borrow_mut().chains.remove(&("v6", CHAIN.to_owned()));
    fake.0
        .borrow_mut()
        .chains
        .insert(("v6", "other_firewall".into()));

    uninstall_all(&fake).unwrap();
    uninstall_all(&fake).unwrap();
    assert!(fake.0.borrow().jumps.is_empty());
    assert_eq!(
        fake.0.borrow().chains,
        HashSet::from([("v6", "other_firewall".into())])
    );
}

#[test]
fn without_the_packet_filter_the_network_cannot_be_sandboxed() {
    let fake = Fake::default();
    // What a daemon that had the packet filter left is removed.
    fake.started()
        .enable(&mut entry(10009), &[], &items(Mode::On))
        .unwrap();
    let mut network = Unavailable {
        tools: Box::new(fake.clone()),
        cleanup_pending: true,
        cleanup_errors: Limited::new(SANDBOX_INTERVAL, Policy::Shared),
    };
    network.resume(&[]);
    assert!(!fake.has_rules());
    // An app that had the item on can have its other items changed.
    network
        .update(&mut entry(10009), &[], &items(Mode::On), &items(Mode::On))
        .unwrap();
    assert!(
        network
            .enable(&mut entry(10001), &[], &items(Mode::On))
            .is_err()
    );
    assert!(
        network
            .update(&mut entry(10001), &[], &items(Mode::Off), &items(Mode::On))
            .is_err()
    );
    // An app that leaves the network alone is taken in and out.
    network
        .enable(&mut entry(10002), &[], &items(Mode::Off))
        .unwrap();
    network
        .disable(&mut entry(10002), &[], &items(Mode::Off))
        .unwrap();
    let mut status = Status::default();
    network.report(&mut status);
    assert!(!status.network);
}
