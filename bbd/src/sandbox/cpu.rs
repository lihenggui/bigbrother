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

//! What a sandboxed app is told about the processor: how many cores there are
//! and what instructions they have, as on the device, and the same chip in
//! place of the device's for every app.
//!
//! Programs look the core up to choose code for it, so there has to be one,
//! and it must not promise more than the device has: some assume
//! instructions from the core alone, whatever the list of features says.
//! [`STAND_IN`] is a core of phones with the first version of the 64-bit
//! instruction set, which every device has.

use std::{fs, io};

use super::mounts::Replacement;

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

/// The lines of [`CPUINFO`] that are kept, by their key: how many cores there
/// are and what instructions they have, which programs need. Those that make
/// up the ID of a core on arm64 are given the values of [`STAND_IN`]. What
/// else names the chip (model, vendor, hardware, serial) is left out.
const KEPT: &[&str] = &[
    "processor",
    "BogoMIPS",
    "Features",
    "flags",
    "CPU architecture",
];

/// The ID of a core.
struct Core {
    implementer: u32,
    variant: u32,
    part: u32,
    revision: u32,
}

/// The performance core of the Snapdragon 835, a Cortex-A73.
const STAND_IN: Core = Core {
    implementer: 0x51,
    variant: 0xa,
    part: 0x800,
    revision: 1,
};

impl Core {
    /// The value of the line of [`CPUINFO`] with this key, if it is one of
    /// those that make up the ID.
    fn value(&self, key: &str) -> Option<String> {
        match key {
            "CPU implementer" => Some(format!("{:#04x}", self.implementer)),
            "CPU variant" => Some(format!("{:#x}", self.variant)),
            "CPU part" => Some(format!("{:#05x}", self.part)),
            "CPU revision" => Some(self.revision.to_string()),
            _ => None,
        }
    }

    /// The content of [`ID_REGISTER`].
    fn register(&self) -> String {
        /// The architecture is told by the feature registers.
        const ARCHITECTURE: u32 = 0xf;
        let id = self.implementer << 24
            | self.variant << 20
            | ARCHITECTURE << 16
            | self.part << 4
            | self.revision;
        format!("{id:#018x}\n")
    }
}

/// What to mount for an app that is not to know the chip. Read once: the
/// cores are the same until the device restarts, and those that are offline
/// have a directory too.
pub fn replacements() -> io::Result<Vec<Replacement>> {
    let mut files = vec![Replacement {
        content: cpuinfo(&fs::read_to_string(CPUINFO)?),
        targets: vec![CPUINFO.into()],
        optional: false,
    }];
    // The other parts of the sandbox work without these.
    let targets = id_registers(&cores().unwrap_or_else(|e| {
        eprintln!("bbd: sandbox: the ID registers of the cores stay as they are: {e}");
        Vec::new()
    }));
    if targets
        .iter()
        .any(|target| fs::exists(target).unwrap_or(false))
    {
        files.push(Replacement {
            content: STAND_IN.register(),
            targets,
            optional: true,
        });
    }
    Ok(files)
}

/// The entries of [`CORES`].
fn cores() -> io::Result<Vec<String>> {
    fs::read_dir(CORES)?
        .map(|entry| Ok(entry?.file_name().to_string_lossy().into_owned()))
        .collect()
}

/// [`CPUINFO`] with the ID of [`STAND_IN`] for every core.
fn cpuinfo(real: &str) -> String {
    let mut out = String::new();
    for line in real.lines() {
        let (before, _) = line.split_once(':').unwrap_or((line, ""));
        let key = before.trim();
        if let Some(value) = STAND_IN.value(key) {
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

/// The ID registers of the cores among `names`, the entries of [`CORES`].
fn id_registers(names: &[String]) -> Vec<String> {
    names
        .iter()
        .filter(|name| {
            name.strip_prefix("cpu")
                .is_some_and(|number| number.parse::<u32>().is_ok())
        })
        .map(|name| format!("{CORES}/{name}/{ID_REGISTER}"))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_core_keeps_its_features_and_has_the_id_of_the_stand_in() {
        let arm = "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd\n\
                   CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x1\n\
                   CPU part\t: 0xd05\nCPU revision\t: 0\n\n\
                   processor\t: 1\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd\n\
                   CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x3\n\
                   CPU part\t: 0xd4e\nCPU revision\t: 2\n\n\
                   Hardware\t: Qualcomm Technologies, Inc SM8550\nSerial\t\t: 0123456789abcdef\n";
        assert_eq!(
            cpuinfo(arm),
            "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd\n\
             CPU implementer\t: 0x51\nCPU architecture: 8\nCPU variant\t: 0xa\n\
             CPU part\t: 0x800\nCPU revision\t: 1\n\n\
             processor\t: 1\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd\n\
             CPU implementer\t: 0x51\nCPU architecture: 8\nCPU variant\t: 0xa\n\
             CPU part\t: 0x800\nCPU revision\t: 1\n\n"
        );
    }

    #[test]
    fn a_file_without_core_ids_is_given_none() {
        let x86 = "processor\t: 0\nvendor_id\t: GenuineIntel\nmodel name\t: Some CPU @ 3GHz\n\
                   flags\t\t: fpu sse2\ncache size\t: 512 KB\n\n";
        assert_eq!(cpuinfo(x86), "processor\t: 0\nflags\t\t: fpu sse2\n\n");
        assert_eq!(cpuinfo(""), "");
    }

    #[test]
    fn the_id_register_has_the_numbers_of_the_stand_in() {
        assert_eq!(STAND_IN.register(), "0x0000000051af8001\n");
    }

    #[test]
    fn only_the_directories_of_cores_have_an_id_register() {
        let names = ["cpu0", "cpu11", "cpufreq", "cpuidle", "online", "cpu"].map(String::from);
        assert_eq!(
            id_registers(&names),
            [
                "/sys/devices/system/cpu/cpu0/regs/identification/midr_el1",
                "/sys/devices/system/cpu/cpu11/regs/identification/midr_el1",
            ]
        );
    }
}
