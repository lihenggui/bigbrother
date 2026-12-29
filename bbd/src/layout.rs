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

//! Where the fields are that the eBPF programs read from kernel structs.
//!
//! The kernel's BTF says so. Android's own 5.10 kernel of the
//! `android12-5.10` branch is built without BTF. Its structs are frozen for
//! the sake of vendor modules, so their offsets are built in for arm64. A
//! manufacturer or the author of a custom kernel can still have changed
//! them. Before such offsets are used, probes that only serve this check
//! read what system calls also tell ([`confirm`]).

use std::path::Path;

use anyhow::Context as _;
use bb_common::{OFF_COUNT, OFF_MISSING};

use crate::{
    btf::{Btf, VMLINUX_BTF},
    probes::{self, Probes},
    selftest, syscalls,
};

/// By `bb_common::OFF_*`.
pub type Offsets = [u32; OFF_COUNT];

/// Checks made when events were lost during the ones before.
const ATTEMPTS: usize = 3;

/// The offsets for the running kernel. The ones no program can rely on are
/// `OFF_MISSING`. Fails if files cannot be recorded. `detach` drops the
/// probes used for the check, if any. That takes seconds, as the kernel waits
/// for each.
pub fn offsets(detach: impl FnOnce(Probes)) -> anyhow::Result<Offsets> {
    if Path::new(VMLINUX_BTF).exists() {
        return Btf::from_kernel()?.kernel_offsets();
    }
    let release = selftest::kernel_release();
    let offsets = built_in(&release)
        .with_context(|| format!("kernel {release} has no BTF, and its structs are not known"))?;
    eprintln!("bbd: this kernel has no BTF; checking the built-in struct offsets");
    confirm(offsets, detach).with_context(|| {
        format!("kernel {release} has no BTF, and the structs of android12-5.10 do not fit it")
    })
}

/// Keep the offsets of what the checks confirm.
fn confirm(offsets: Offsets, detach: impl FnOnce(Probes)) -> anyhow::Result<Offsets> {
    let mut attempt = 1;
    let (checked, probes) = loop {
        let mut probes = probes::load_probes(offsets)?;
        let checked = selftest::check(&mut probes)?;
        if !checked.lost() || attempt == ATTEMPTS {
            break (checked, probes);
        }
        attempt += 1;
    };
    detach(probes);
    anyhow::ensure!(
        checked.confirms(syscalls::FILES.name),
        "opened files are not reported as they are"
    );
    let mut checks = Vec::new();
    for feature in syscalls::FEATURES
        .iter()
        .chain([&syscalls::GATE, &syscalls::TRAFFIC])
        .filter(|feature| !feature.offsets.is_empty())
    {
        let confirmed = checked.confirms(feature.name);
        if !confirmed {
            eprintln!(
                "bbd: warning: the built-in offsets for {} are not used: what it reports is wrong",
                feature.name
            );
        }
        checks.push((feature.offsets, confirmed));
    }
    Ok(keep_confirmed(offsets, &checks))
}

/// Drop the offsets of the features that are not confirmed, except those
/// that a confirmed one reads as well.
fn keep_confirmed(mut offsets: Offsets, checks: &[(&[usize], bool)]) -> Offsets {
    let read_by = |confirmed: bool| {
        checks
            .iter()
            .filter(move |(_, of)| *of == confirmed)
            .flat_map(|(slots, _)| slots.iter().copied())
    };
    for slot in read_by(false) {
        if !read_by(true).any(|other| other == slot) {
            offsets[slot] = OFF_MISSING;
        }
    }
    offsets
}

/// The offsets known for a kernel release without its BTF.
#[cfg(target_arch = "aarch64")]
fn built_in(release: &str) -> Option<Offsets> {
    is_5_10(release).then_some(ANDROID12_5_10)
}

#[cfg(not(target_arch = "aarch64"))]
fn built_in(_release: &str) -> Option<Offsets> {
    None
}

/// Whatever follows the version: custom kernels change it.
#[cfg(any(target_arch = "aarch64", test))]
fn is_5_10(release: &str) -> bool {
    release
        .strip_prefix("5.10")
        .is_some_and(|rest| !rest.starts_with(|c: char| c.is_ascii_digit()))
}

/// From `android/abi_gki_aarch64.xml` of android12-5.10. The BTF of
/// android13-5.10 gives the same.
#[cfg(any(target_arch = "aarch64", test))]
const ANDROID12_5_10: Offsets = {
    use bb_common::*;
    let mut offsets = [OFF_MISSING; OFF_COUNT];
    offsets[OFF_FILE_DENTRY] = 24;
    offsets[OFF_FILE_FLAGS] = 64;
    offsets[OFF_DENTRY_PARENT] = 24;
    offsets[OFF_DENTRY_NAME] = 40;
    offsets[OFF_DENTRY_SB] = 104;
    offsets[OFF_DENTRY_INODE] = 48;
    offsets[OFF_INODE_MODE] = 0;
    offsets[OFF_INODE_INO] = 64;
    offsets[OFF_SB_MAGIC] = 96;
    offsets[OFF_SB_DEV] = 16;
    offsets[OFF_FILENAME_UPTR] = 8;
    offsets[OFF_OPEN_FLAGS] = 0;
    offsets[OFF_TASK_START] = 1800;
    offsets[OFF_TASK_STACK] = 56;
    // Below the end of the 16 KiB stack by the size of `struct pt_regs`.
    offsets[OFF_USER_REGS] = 16 * 1024 - 336;
    offsets[OFF_SYSCALL_NR] = 280;
    offsets[OFF_SOCK_PROTOCOL] = 548;
    offsets[OFF_SKB_DATA] = 216;
    offsets[OFF_SKB_LEN] = 112;
    offsets[OFF_SK_FAMILY] = 16;
    offsets[OFF_SK_DADDR] = 0;
    offsets[OFF_SK_DPORT] = 12;
    offsets[OFF_SK_V6_DADDR] = 56;
    offsets[OFF_SK_UID] = 592;
    offsets[OFF_TCP_ACKED] = 1568;
    offsets[OFF_TCP_RECEIVED] = 1520;
    offsets
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_offset_is_built_in() {
        assert!(!ANDROID12_5_10.contains(&OFF_MISSING));
    }

    #[test]
    fn only_the_version_of_the_release_counts() {
        assert!(is_5_10("5.10.149-android12-9-g123-ab456"));
        assert!(is_5_10("5.10.236-custom"));
        assert!(is_5_10("5.10"));
        assert!(!is_5_10("5.100.1"));
        assert!(!is_5_10("5.15.10"));
        assert!(!is_5_10("4.19.5.10"));
    }

    #[test]
    fn offsets_that_are_not_confirmed_are_missing() {
        let offsets = keep_confirmed([7; OFF_COUNT], &[(&[1, 2], true), (&[3, 4], false)]);
        let missing: Vec<_> = (0..OFF_COUNT)
            .filter(|&slot| offsets[slot] == OFF_MISSING)
            .collect();
        assert_eq!(missing, [3, 4]);
    }

    #[test]
    fn an_offset_that_another_feature_confirms_is_kept() {
        let offsets = keep_confirmed([7; OFF_COUNT], &[(&[1, 2], false), (&[2, 3], true)]);
        assert_eq!(offsets[1], OFF_MISSING);
        assert_eq!(offsets[2..4], [7, 7]);
    }
}
