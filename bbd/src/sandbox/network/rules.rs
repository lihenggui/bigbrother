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

//! Packet-filter chain construction, installation, removal, and readback.

use std::{
    collections::BTreeSet,
    io::Write as _,
    net::IpAddr,
    path::Path,
    process::{Command, Stdio},
};

use anyhow::Context as _;

use super::topology::LanPrefix;

/// The sandbox's chain in the `filter` table, which `OUTPUT` jumps to.
pub(super) const CHAIN: &str = "bb_sandbox";

/// The subchain that isolates verified physical LAN interfaces and subnets.
pub(super) const LAN_CHAIN: &str = "bb_lan";

/// The chain a matched packet is refused in.
pub(super) const REFUSE: &str = "bb_refuse";

/// A program a rule names.
pub(super) struct Match {
    pub(super) program: &'static str,
    /// Where it is pinned for the rule to name it.
    pub(super) pin: &'static str,
    /// Where it is pinned until it takes the place of the one of the daemon
    /// before.
    pub(super) new_pin: &'static str,
}

pub(super) const LEAVING: Match = Match {
    program: "network_refused",
    pin: "/sys/fs/bpf/bb_network",
    new_pin: "/sys/fs/bpf/bb_network_new",
};

/// For what stays on the device.
pub(super) const STAYING: Match = Match {
    program: "adb_refused",
    pin: "/sys/fs/bpf/bb_adb",
    new_pin: "/sys/fs/bpf/bb_adb_new",
};

/// For hidden user-app local TCP services on loopback.
pub(super) const LOCAL: Match = Match {
    program: "local_refused",
    pin: "/sys/fs/bpf/bb_local",
    new_pin: "/sys/fs/bpf/bb_local_new",
};

/// For local-network isolation on verified physical Wi-Fi and Ethernet links.
pub(super) const LAN: Match = Match {
    program: "lan_refused",
    pin: "/sys/fs/bpf/bb_lan",
    new_pin: "/sys/fs/bpf/bb_lan_new",
};

pub(super) const MATCHES: [Match; 4] = [LEAVING, STAYING, LOCAL, LAN];

/// Where the system keeps the tools of the packet filter.
pub(super) const TOOLS: &str = "/system/bin";

/// How long a tool waits for the lock on the tables, in seconds, which
/// netd holds while it changes its own rules. Commands run on the main
/// loop: this bounds what writing the rules can hold it up for.
pub(super) const LOCK_WAIT: &str = "2";

/// What the tools exit with when the chain or rule asked about is not
/// there. (A rule that names a chain that is not there is another error,
/// the one of a command that cannot be read.)
pub(super) const NOT_THERE: i32 = 1;

/// The two address families, each with tables of its own.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Family {
    V4,
    V6,
}

impl Family {
    pub(super) const BOTH: [Family; 2] = [Family::V4, Family::V6];

    /// The tool that changes single rules of the family.
    pub(super) fn tool(self) -> &'static str {
        match self {
            Family::V4 => "iptables",
            Family::V6 => "ip6tables",
        }
    }

    /// The tool that replaces whole chains of the family.
    pub(super) fn restore(self) -> &'static str {
        match self {
            Family::V4 => "iptables-restore",
            Family::V6 => "ip6tables-restore",
        }
    }
}

/// Runs the tools of the packet filter.
pub(super) trait Tools: Send {
    fn available(&self, _family: Family) -> anyhow::Result<bool> {
        Ok(true)
    }

    /// Run `tool` with `args`, giving it `input`; what it exited with.
    fn run(&self, tool: &str, args: &[&str], input: &str) -> anyhow::Result<i32>;

    /// Pin a program of this daemon under the name the rules use.
    fn publish(&self, each: &Match) -> anyhow::Result<()>;
}

/// The tools of the device.
pub(super) struct System;

impl Tools for System {
    fn available(&self, family: Family) -> anyhow::Result<bool> {
        Ok(Path::new(TOOLS).join(family.tool()).try_exists()?)
    }

    fn run(&self, tool: &str, args: &[&str], input: &str) -> anyhow::Result<i32> {
        let mut child = Command::new(Path::new(TOOLS).join(tool))
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .with_context(|| format!("running {tool}"))?;
        // Dropped once written, so that the tool sees the end of its input.
        if let Some(mut stdin) = child.stdin.take() {
            // A tool that reads no input may have ended already.
            let _ = stdin.write_all(input.as_bytes());
        }
        let status = child
            .wait()
            .with_context(|| format!("waiting for {tool}"))?;
        // Ended by a signal: not an answer.
        status
            .code()
            .with_context(|| format!("{tool} did not finish"))
    }

    fn publish(&self, each: &Match) -> anyhow::Result<()> {
        std::fs::rename(each.new_pin, each.pin)
            .with_context(|| format!("replacing the {} pinned before", each.program))
    }
}

/// Shared live LAN targets published by `LanFilter` for `Network`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct LanTargetState {
    pub active: bool,
    pub version: u64,
    pub interfaces: BTreeSet<String>,
    pub prefixes: Vec<LanPrefix>,
}

/// Optional eBPF matchers installed inside `bb_sandbox`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct ChainFeatures {
    pub(super) adb: bool,
    pub(super) local: bool,
    pub(super) lan: bool,
}

/// Strict validation for Linux interface names placed into `iptables-restore`.
fn safe_iface(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 15
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
}

fn lan_body(family: Family, lan: &LanTargetState) -> String {
    if !lan.active {
        return String::new();
    }
    let pin = LAN.pin;
    let mut out = String::new();
    for iface in &lan.interfaces {
        if !safe_iface(iface) {
            continue;
        }
        for p in lan.prefixes.iter().filter(|p| p.iface == *iface) {
            let matches_family = matches!(
                (family, p.network),
                (Family::V4, IpAddr::V4(_)) | (Family::V6, IpAddr::V6(_))
            );
            if matches_family {
                out.push_str(&format!(
                    "-A {LAN_CHAIN} -o {iface} -d {}/{} -m bpf --object-pinned {pin} -j {REFUSE}\n",
                    p.network, p.prefix
                ));
            }
        }
        let fixed: &[&str] = match family {
            Family::V4 => &[
                "169.254.0.0/16",
                "224.0.0.251/32",
                "239.255.255.250/32",
                "255.255.255.255/32",
            ],
            Family::V6 => &["fe80::/10", "ff02::fb/128", "ff02::c/128"],
        };
        for dest in fixed {
            out.push_str(&format!(
                "-A {LAN_CHAIN} -o {iface} -d {dest} -m bpf --object-pinned {pin} -j {REFUSE}\n"
            ));
        }
    }
    out
}

/// Atomic `iptables-restore --noflush` payload replacing only `:bb_lan`.
pub(super) fn lan_subchain(family: Family, lan: &LanTargetState) -> String {
    let body = lan_body(family, lan);
    format!("*filter\n:{LAN_CHAIN} - [0:0]\n{body}COMMIT\n")
}

/// The sandbox's chains, as `iptables-restore` reads them, with rules for the
/// enabled loopback and LAN matchers. A chain is named before its rules, which
/// empties it: with `--noflush` the chains not named are left as they are.
pub(super) fn chains(family: Family, features: ChainFeatures, lan: &LanTargetState) -> String {
    let leaving = LEAVING.pin;
    let staying = if features.adb {
        format!(
            "-A {CHAIN} -o lo -m bpf --object-pinned {} -j {REFUSE}\n",
            STAYING.pin
        )
    } else {
        String::new()
    };
    let local = if features.local {
        format!(
            "-A {CHAIN} -o lo -m bpf --object-pinned {} -j {REFUSE}\n",
            LOCAL.pin
        )
    } else {
        String::new()
    };
    let lan_header = if features.lan {
        format!(":{LAN_CHAIN} - [0:0]\n")
    } else {
        String::new()
    };
    let lan_jump = if features.lan {
        format!("-A {CHAIN} -j {LAN_CHAIN}\n")
    } else {
        String::new()
    };
    let lan_rules = if features.lan {
        lan_body(family, lan)
    } else {
        String::new()
    };
    format!(
        "*filter\n\
         :{CHAIN} - [0:0]\n\
         {lan_header}\
         :{REFUSE} - [0:0]\n\
         {staying}\
         {local}\
         -A {CHAIN} -o lo -j RETURN\n\
         -A {CHAIN} -m bpf --object-pinned {leaving} -j {REFUSE}\n\
         {lan_jump}\
         {lan_rules}\
         -A {REFUSE} -p tcp -j REJECT --reject-with tcp-reset\n\
         -A {REFUSE} -j REJECT\n\
         COMMIT\n"
    )
}

/// Replace `:bb_lan` atomically without touching `OUTPUT` or `bb_sandbox`.
pub(super) fn replace_lan_chain(
    tools: &dyn Tools,
    family: Family,
    lan: &LanTargetState,
) -> anyhow::Result<()> {
    let restore = family.restore();
    let payload = lan_subchain(family, lan);
    let code = tools.run(restore, &["--noflush", "-w", LOCK_WAIT], &payload)?;
    anyhow::ensure!(code == 0, "{restore} failed ({code})");
    Ok(())
}

/// Run `tool` on one rule or chain.
pub(super) fn single(tools: &dyn Tools, tool: &str, action: &[&str]) -> anyhow::Result<i32> {
    let args: Vec<&str> = ["-w", LOCK_WAIT].iter().chain(action).copied().collect();
    tools.run(tool, &args, "")
}

/// Write the chains of `family` and have `OUTPUT` jump to them. Chains
/// that are there are replaced in one step, and from then on name the
/// program pinned now.
pub(super) fn install(tools: &dyn Tools, family: Family, chains: &str) -> anyhow::Result<()> {
    let (tool, restore) = (family.tool(), family.restore());
    let code = tools.run(restore, &["--noflush", "-w", LOCK_WAIT], chains)?;
    anyhow::ensure!(code == 0, "{restore} failed ({code})");
    // First in `OUTPUT`, ahead of netd's chains.
    match single(tools, tool, &["-C", "OUTPUT", "-j", CHAIN])? {
        0 => Ok(()),
        NOT_THERE => {
            let code = single(tools, tool, &["-I", "OUTPUT", "-j", CHAIN])?;
            anyhow::ensure!(code == 0, "{tool} -I failed ({code})");
            Ok(())
        }
        code => anyhow::bail!("{tool} -C failed ({code})"),
    }
}

/// Remove the jump before touching either chain, including after a partial
/// install or an interrupted removal.
pub(super) fn uninstall(tools: &dyn Tools, family: Family) -> anyhow::Result<()> {
    let tool = family.tool();
    if chain_exists(tools, tool, CHAIN)? {
        // Android's firewall managers can preserve duplicate jumps.
        let mut removed = false;
        for _ in 0..64 {
            match single(tools, tool, &["-D", "OUTPUT", "-j", CHAIN])? {
                0 => {}
                NOT_THERE => {
                    removed = true;
                    break;
                }
                code => anyhow::bail!("{tool} -D failed ({code})"),
            }
        }
        anyhow::ensure!(removed, "{tool} still has sandbox jumps");
        remove_chain(tools, tool, CHAIN)?;
    }
    if chain_exists(tools, tool, LAN_CHAIN)? {
        remove_chain(tools, tool, LAN_CHAIN)?;
    }
    if chain_exists(tools, tool, REFUSE)? {
        remove_chain(tools, tool, REFUSE)?;
    }
    Ok(())
}

/// Check that both address families still have the `OUTPUT` jump and the
/// refusal chain (and `:bb_lan` when enabled) in place.
pub(super) fn chains_intact(tools: &dyn Tools, check_lan: bool) -> bool {
    Family::BOTH.into_iter().all(|family| {
        let tool = family.tool();
        matches!(single(tools, tool, &["-C", "OUTPUT", "-j", CHAIN]), Ok(0))
            && matches!(chain_exists(tools, tool, REFUSE), Ok(true))
            && (!check_lan || matches!(chain_exists(tools, tool, LAN_CHAIN), Ok(true)))
    })
}

pub(super) fn chain_exists(tools: &dyn Tools, tool: &str, chain: &str) -> anyhow::Result<bool> {
    match single(tools, tool, &["-S", chain])? {
        0 => Ok(true),
        NOT_THERE => Ok(false),
        code => anyhow::bail!("{tool} -S failed ({code})"),
    }
}

fn remove_chain(tools: &dyn Tools, tool: &str, chain: &str) -> anyhow::Result<()> {
    for action in ["-F", "-X"] {
        let code = single(tools, tool, &[action, chain])?;
        anyhow::ensure!(code == 0, "{tool} {action} failed ({code})");
    }
    Ok(())
}

pub(super) fn remove_pin(path: &str) -> anyhow::Result<()> {
    match std::fs::remove_file(path) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => {
            Err(e).context("removing the pinned packet filter")
        }
        _ => Ok(()),
    }
}

pub(super) fn uninstall_all(tools: &dyn Tools) -> anyhow::Result<()> {
    both(|family| {
        if tools.available(family)? {
            uninstall(tools, family)?;
        }
        Ok(())
    })
}

pub(super) fn both(mut apply: impl FnMut(Family) -> anyhow::Result<()>) -> anyhow::Result<()> {
    let v4 = apply(Family::V4);
    let v6 = apply(Family::V6);
    v4.and(v6)
}
