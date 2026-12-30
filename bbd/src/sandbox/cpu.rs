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

//! What tells an app which processor the device has: the files of the kernel
//! that identify the cores, which show another chip instead. The system
//! properties that name the chip are replaced with those of `device`.
//!
//! Programs choose code for a core by its ID, and some crash if there is none.
//! Some take instructions for granted by the ID alone, even if the features do
//! not list them. [`exceeding`] are the chips this can go wrong with.

use std::{collections::BTreeSet, fs, io, sync::OnceLock};

use super::mounts::Replacement;
use crate::chip::{Chip, Cluster, Core};

/// The file with the features and the ID of each core.
///
/// A file is only replaced if apps can read the real one: a file that was
/// unreadable and now has content gives the sandbox away. Not
/// `/proc/sys/kernel/random/boot_id`: apps do not start with a made-up one.
pub const CPUINFO: &str = "/proc/cpuinfo";

/// The directory with one directory for each core.
const CORES: &str = "/sys/devices/system/cpu";

/// In the directory of a core, on arm64: its ID register, which has the same
/// four numbers as [`CPUINFO`]. Missing while the core is offline.
const ID_REGISTER: &str = "regs/identification/midr_el1";

/// The directory with one directory for each group of cores that change their
/// frequency together. The `cpufreq` of each core links to its group's.
const POLICIES: &str = "/sys/devices/system/cpu/cpufreq";

const MAX_FREQUENCY: &str = "cpuinfo_max_freq";

/// The lines of [`CPUINFO`] that are kept, by their key: how many cores there
/// are and what instructions they have, which programs need. The lines of a
/// core's ID get the values of the chip. All others are left out: some name
/// the device (model, vendor, hardware, serial).
const KEPT: &[&str] = &[
    "processor",
    "BogoMIPS",
    "Features",
    "flags",
    "CPU architecture",
];

/// The processor of the device. Read once: the cores are the same until the
/// device restarts, and those that are offline have a directory too.
pub struct Processor {
    cpuinfo: String,
    cores: BTreeSet<usize>,
    has_registers: bool,
    policies: Vec<Policy>,
}

/// Cores that change their frequency together.
struct Policy {
    name: String,
    /// The highest number among them.
    last: usize,
}

impl Processor {
    pub fn read() -> io::Result<Self> {
        let cpuinfo = fs::read_to_string(CPUINFO)?;
        // The chip is still replaced in the main file if the rest cannot be.
        let cores = cores().unwrap_or_else(|e| {
            eprintln!("bbd: sandbox: the ID registers of the cores stay as they are: {e}");
            BTreeSet::new()
        });
        let policies = policies().unwrap_or_else(|e| {
            if e.kind() != io::ErrorKind::NotFound {
                eprintln!("bbd: sandbox: the frequencies of the cores stay as they are: {e}");
            }
            Vec::new()
        });
        let has_registers = cores
            .iter()
            .any(|&core| fs::exists(register_of(core)).unwrap_or(false));
        Ok(Self {
            cpuinfo,
            cores,
            has_registers,
            policies,
        })
    }

    /// What to mount for an app that is to see `chip`.
    pub fn as_chip(&self, chip: &Chip) -> Vec<Replacement> {
        let total = self.cores.last().map_or(0, |last| last + 1);
        let mut files = vec![Replacement {
            content: cpuinfo(&self.cpuinfo, chip, total),
            targets: vec![CPUINFO.into()],
            optional: false,
        }];
        if self.has_registers {
            for &core in &self.cores {
                let content = register(&chip.cluster(core, total).core);
                add(&mut files, content, register_of(core));
            }
        }
        for policy in &self.policies {
            let Cluster { max_frequency, .. } = chip.cluster(policy.last, total);
            let target = format!("{POLICIES}/{}/{MAX_FREQUENCY}", policy.name);
            add(&mut files, format!("{max_frequency}\n"), target);
        }
        files
    }
}

/// Add `target`, which can be missing, to what is replaced with `content`.
fn add(files: &mut Vec<Replacement>, content: String, target: String) {
    match files
        .iter_mut()
        .find(|file| file.optional && file.content == content)
    {
        Some(file) => file.targets.push(target),
        None => files.push(Replacement {
            content,
            targets: vec![target],
            optional: true,
        }),
    }
}

/// The chips with instructions the device does not have. Read once.
pub fn exceeding() -> &'static [&'static str] {
    static EXCEEDING: OnceLock<Vec<&str>> = OnceLock::new();
    EXCEEDING.get_or_init(|| match fs::read_to_string(CPUINFO) {
        Ok(cpuinfo) => {
            let features = features(&cpuinfo);
            Chip::all()
                .filter(|chip| features.as_ref().is_some_and(|has| chip.exceeds(has)))
                .map(|chip| chip.id)
                .collect()
        }
        Err(e) => {
            eprintln!("bbd: sandbox: cannot read the features of the processor: {e}");
            Vec::new()
        }
    })
}

/// The instructions every core has, or `None` if they are not those of arm64.
fn features(cpuinfo: &str) -> Option<Vec<&str>> {
    cpuinfo
        .lines()
        .filter_map(|line| line.split_once(':'))
        .filter(|(key, _)| key.trim() == "Features")
        .map(|(_, names)| names.split_whitespace().collect::<Vec<_>>())
        .reduce(|mut common, names| {
            common.retain(|name| names.contains(name));
            common
        })
}

/// The number of each core.
fn cores() -> io::Result<BTreeSet<usize>> {
    names_in(CORES).map(|names| names.iter().filter_map(|name| core_number(name)).collect())
}

fn core_number(name: &str) -> Option<usize> {
    name.strip_prefix("cpu")?.parse().ok()
}

fn policies() -> io::Result<Vec<Policy>> {
    let mut policies = Vec::new();
    for name in names_in(POLICIES)? {
        let Some(first) = name.strip_prefix("policy").and_then(|n| n.parse().ok()) else {
            continue;
        };
        // Some kernels do not list them while all are offline.
        let cores = fs::read_to_string(format!("{POLICIES}/{name}/related_cpus"));
        let cores = cores.unwrap_or_default();
        let last = cores.split_whitespace().filter_map(|n| n.parse().ok());
        let last = last.max().unwrap_or(first);
        policies.push(Policy { name, last });
    }
    Ok(policies)
}

fn names_in(directory: &str) -> io::Result<Vec<String>> {
    fs::read_dir(directory)?
        .map(|entry| Ok(entry?.file_name().to_string_lossy().into_owned()))
        .collect()
}

fn register_of(core: usize) -> String {
    format!("{CORES}/cpu{core}/{ID_REGISTER}")
}

/// The content of [`ID_REGISTER`].
fn register(core: &Core) -> String {
    /// The architecture is told by the feature registers.
    const ARCHITECTURE: u32 = 0xf;
    let id = core.implementer << 24
        | core.variant << 20
        | ARCHITECTURE << 16
        | core.part << 4
        | core.revision;
    format!("{id:#018x}\n")
}

/// The value of the line of [`CPUINFO`] with this key, if it is one of those
/// that make up the ID.
fn value(core: &Core, key: &str) -> Option<String> {
    match key {
        "CPU implementer" => Some(format!("{:#04x}", core.implementer)),
        "CPU variant" => Some(format!("{:#x}", core.variant)),
        "CPU part" => Some(format!("{:#05x}", core.part)),
        "CPU revision" => Some(core.revision.to_string()),
        _ => None,
    }
}

/// [`CPUINFO`] with the cores of `chip`, on a device with `total` of them.
fn cpuinfo(real: &str, chip: &Chip, total: usize) -> String {
    let mut out = String::new();
    let mut number = 0;
    for line in real.lines() {
        let (before, after) = line.split_once(':').unwrap_or((line, ""));
        let key = before.trim();
        if key == "processor" {
            number = after.trim().parse().unwrap_or(number);
        }
        if let Some(value) = value(&chip.cluster(number, total).core, key) {
            out.push_str(&format!("{before}: {value}\n"));
            continue;
        }
        let blank = line.trim().is_empty();
        // One empty line between cores, as in the real file.
        if (blank && !out.is_empty() && !out.ends_with("\n\n")) || KEPT.contains(&key) {
            out.push_str(line);
            out.push('\n');
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const ARM: &str = "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd asimddp\n\
        CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x1\n\
        CPU part\t: 0xd05\nCPU revision\t: 0\n\n\
        processor\t: 7\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd sve\n\
        CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x3\n\
        CPU part\t: 0xd4e\nCPU revision\t: 2\n\n\
        Hardware\t: Qualcomm Technologies, Inc SM8550\nSerial\t\t: 0123456789abcdef\n";

    #[test]
    fn a_core_keeps_its_features_and_has_the_id_of_the_chips_core_with_its_number() {
        assert_eq!(
            cpuinfo(ARM, Chip::stand_in(), 8),
            "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd asimddp\n\
             CPU implementer\t: 0x51\nCPU architecture: 8\nCPU variant\t: 0xa\n\
             CPU part\t: 0x801\nCPU revision\t: 4\n\n\
             processor\t: 7\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd sve\n\
             CPU implementer\t: 0x51\nCPU architecture: 8\nCPU variant\t: 0xa\n\
             CPU part\t: 0x800\nCPU revision\t: 1\n\n"
        );
    }

    #[test]
    fn a_file_without_core_ids_is_given_none() {
        let x86 = "processor\t: 0\nvendor_id\t: GenuineIntel\nmodel name\t: Some CPU @ 3GHz\n\
                   flags\t\t: fpu sse2\ncache size\t: 512 KB\n\n";
        let shown = |real| cpuinfo(real, Chip::stand_in(), 1);
        assert_eq!(shown(x86), "processor\t: 0\nflags\t\t: fpu sse2\n\n");
        assert_eq!(shown(""), "");
    }

    #[test]
    fn only_the_features_of_every_core_count() {
        assert_eq!(features(ARM).unwrap(), ["fp", "asimd"]);
        assert_eq!(features("processor\t: 0\nflags\t\t: fpu\n"), None);
    }

    #[test]
    fn cores_and_frequencies_are_those_of_the_chip() {
        let policy = |name: &str, last| Policy {
            name: name.into(),
            last,
        };
        let device = Processor {
            cpuinfo: ARM.into(),
            cores: (0..8).collect(),
            has_registers: true,
            policies: vec![
                policy("policy0", 2),
                policy("policy3", 6),
                policy("policy7", 7),
            ],
        };
        let files = device.as_chip(Chip::stand_in());
        let shown: Vec<_> = files[1..]
            .iter()
            .map(|file| (file.content.as_str(), file.targets.len()))
            .collect();
        assert_eq!(
            shown,
            [
                ("0x0000000051af8014\n", 4),
                ("0x0000000051af8001\n", 4),
                ("1900800\n", 1),
                ("2457600\n", 2),
            ]
        );
        assert_eq!(
            files[1].targets[3],
            "/sys/devices/system/cpu/cpu3/regs/identification/midr_el1"
        );
        assert_eq!(
            files[4].targets,
            [
                "/sys/devices/system/cpu/cpufreq/policy3/cpuinfo_max_freq",
                "/sys/devices/system/cpu/cpufreq/policy7/cpuinfo_max_freq",
            ]
        );
    }

    #[test]
    fn a_device_without_registers_and_frequencies_has_one_file_replaced() {
        let device = Processor {
            cpuinfo: ARM.into(),
            cores: (0..8).collect(),
            has_registers: false,
            policies: Vec::new(),
        };
        let files = device.as_chip(Chip::stand_in());
        assert_eq!(files.len(), 1);
        assert!(!files[0].optional && files[0].targets == [CPUINFO]);
    }

    #[test]
    fn only_the_directories_of_cores_have_a_number() {
        let names = ["cpu0", "cpu11", "cpufreq", "cpuidle", "online", "cpu"];
        let numbers: Vec<_> = names.into_iter().filter_map(core_number).collect();
        assert_eq!(numbers, [0, 11]);
    }
}
