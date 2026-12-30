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

//! The processors that can stand in for the device's own in an isolated app.
//!
//! Like `sandbox_item`, outside `sandbox/`: the command protocol names them.

/// A phone processor, as phones with it describe it.
#[derive(Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Chip {
    /// The name it goes by in settings.
    pub id: &'static str,
    /// `ro.soc.manufacturer`.
    pub manufacturer: &'static str,
    /// `ro.soc.model`.
    pub model: &'static str,
    /// As Linux numbers them, the fastest last.
    clusters: &'static [Cluster],
    /// The instructions of its cores that not every 64-bit phone has, by their
    /// names in `/proc/cpuinfo`. Some programs take them for granted when they
    /// recognise the core.
    features: &'static [&'static str],
}

/// Cores that are alike.
#[derive(Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Cluster {
    cores: usize,
    pub core: Core,
    /// In kHz.
    pub max_frequency: u32,
}

/// The four numbers that identify a core on arm64.
#[derive(Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Core {
    pub implementer: u32,
    pub variant: u32,
    pub part: u32,
    pub revision: u32,
}

/// The instructions of ARMv8.2 cores. The base version has none of them.
const V8_2: &[&str] = &["atomics", "asimdrdm", "fphp", "asimdhp", "asimddp"];

const V9: &[&str] = &[
    "atomics", "asimdrdm", "fphp", "asimdhp", "asimddp", "asimdfhm", "i8mm", "bf16",
];

/// Some chips with ARMv9 cores have their vector extension turned off.
const V9_SVE: &[&str] = &[
    "atomics", "asimdrdm", "fphp", "asimdhp", "asimddp", "asimdfhm", "i8mm", "bf16", "sve", "sve2",
];

/// The first is the default. It has only the instructions every 64-bit phone
/// has.
static CHIPS: [Chip; 12] = [
    Chip {
        id: "msm8998",
        manufacturer: "QTI",
        model: "MSM8998",
        clusters: &[
            cluster(4, qualcomm(0xa, 0x801, 4), 1_900_800),
            cluster(4, qualcomm(0xa, 0x800, 1), 2_457_600),
        ],
        features: &[],
    },
    Chip {
        id: "sm8250",
        manufacturer: "QTI",
        model: "SM8250",
        clusters: &[
            cluster(4, qualcomm(0xd, 0x805, 14), 1_804_800),
            cluster(3, arm(1, 0xd0d, 0), 2_419_200),
            cluster(1, arm(1, 0xd0d, 0), 2_841_600),
        ],
        features: V8_2,
    },
    Chip {
        id: "sm8650",
        manufacturer: "QTI",
        model: "SM8650",
        clusters: &[
            cluster(2, arm(0, 0xd80, 1), 2_265_600),
            cluster(3, arm(0, 0xd81, 1), 3_148_800),
            cluster(2, arm(0, 0xd81, 1), 2_956_800),
            cluster(1, arm(0, 0xd82, 1), 3_302_400),
        ],
        features: V9,
    },
    Chip {
        id: "sm8750",
        manufacturer: "QTI",
        model: "SM8750",
        clusters: &[
            cluster(6, qualcomm(4, 0x001, 4), 3_532_800),
            cluster(2, qualcomm(3, 0x001, 4), 4_320_000),
        ],
        features: V9,
    },
    Chip {
        id: "mt6895",
        manufacturer: "Mediatek",
        model: "MT6895",
        clusters: &[
            cluster(4, arm(2, 0xd05, 0), 2_000_000),
            cluster(4, arm(1, 0xd41, 1), 2_850_000),
        ],
        features: V8_2,
    },
    Chip {
        id: "mt6989",
        manufacturer: "Mediatek",
        model: "MT6989",
        clusters: &[
            cluster(4, arm(0, 0xd81, 1), 2_000_000),
            cluster(3, arm(0, 0xd82, 1), 2_850_000),
            cluster(1, arm(0, 0xd82, 1), 3_250_000),
        ],
        features: V9,
    },
    Chip {
        id: "mt6991",
        manufacturer: "Mediatek",
        model: "MT6991",
        clusters: &[
            cluster(4, arm(0, 0xd81, 1), 2_400_000),
            cluster(3, arm(0, 0xd82, 1), 3_300_000),
            cluster(1, arm(0, 0xd85, 1), 3_730_000),
        ],
        features: V9_SVE,
    },
    Chip {
        id: "s5e9840",
        manufacturer: "Samsung",
        model: "Exynos 2100",
        clusters: &[
            cluster(4, arm(2, 0xd05, 0), 2_210_000),
            cluster(3, arm(1, 0xd41, 0), 2_808_000),
            cluster(1, arm(1, 0xd44, 0), 2_912_000),
        ],
        features: V8_2,
    },
    Chip {
        id: "s5e9925",
        manufacturer: "Samsung",
        model: "s5e9925",
        clusters: &[
            cluster(4, arm(0, 0xd46, 2), 1_824_000),
            cluster(3, arm(2, 0xd47, 0), 2_515_000),
            cluster(1, arm(2, 0xd48, 0), 2_803_000),
        ],
        features: V9_SVE,
    },
    Chip {
        id: "gs101",
        manufacturer: "Google",
        model: "Tensor",
        clusters: &[
            cluster(4, arm(2, 0xd05, 0), 1_803_000),
            cluster(2, arm(4, 0xd0b, 0), 2_253_000),
            cluster(2, arm(1, 0xd44, 0), 2_802_000),
        ],
        features: V8_2,
    },
    Chip {
        id: "gs201",
        manufacturer: "Google",
        model: "GS201",
        clusters: &[
            cluster(4, arm(2, 0xd05, 0), 1_803_000),
            cluster(2, arm(1, 0xd41, 1), 2_348_000),
            cluster(2, arm(1, 0xd44, 0), 2_850_000),
        ],
        features: V8_2,
    },
    Chip {
        id: "zumapro",
        manufacturer: "Google",
        model: "Tensor G4",
        clusters: &[
            cluster(4, arm(0, 0xd80, 1), 1_950_000),
            cluster(3, arm(0, 0xd81, 1), 2_600_000),
            cluster(1, arm(0, 0xd82, 1), 3_105_000),
        ],
        features: V9_SVE,
    },
];

const fn cluster(cores: usize, core: Core, max_frequency: u32) -> Cluster {
    Cluster {
        cores,
        core,
        max_frequency,
    }
}

const fn arm(variant: u32, part: u32, revision: u32) -> Core {
    core(0x41, variant, part, revision)
}

const fn qualcomm(variant: u32, part: u32, revision: u32) -> Core {
    core(0x51, variant, part, revision)
}

const fn core(implementer: u32, variant: u32, part: u32, revision: u32) -> Core {
    Core {
        implementer,
        variant,
        part,
        revision,
    }
}

impl Chip {
    pub fn all() -> impl Iterator<Item = &'static Self> {
        CHIPS.iter()
    }

    pub fn from_id(id: &str) -> Option<&'static Self> {
        Self::all().find(|chip| chip.id == id)
    }

    /// The one shown unless the user chose another.
    pub fn stand_in() -> &'static Self {
        &CHIPS[0]
    }

    /// What stands in for core `number` of a device with `of` cores. The
    /// fastest of the device always is the fastest of the chip.
    pub fn cluster(&self, number: usize, of: usize) -> &Cluster {
        let total: usize = self.clusters.iter().map(|cluster| cluster.cores).sum();
        let nth = ((number + 1) * total).div_ceil(of.max(1));
        let mut up_to = 0;
        self.clusters
            .iter()
            .find(|cluster| {
                up_to += cluster.cores;
                nth <= up_to
            })
            .unwrap_or(&self.clusters[self.clusters.len() - 1])
    }

    /// Whether its cores have instructions that are not among `features`, the
    /// device's own.
    pub fn exceeds(&self, features: &[&str]) -> bool {
        self.features.iter().any(|name| !features.contains(name))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_chip_has_a_name_of_its_own_and_eight_cores_with_the_fastest_last() {
        for chip in Chip::all() {
            assert_eq!(Chip::from_id(chip.id), Some(chip));
            let cores: usize = chip.clusters.iter().map(|cluster| cluster.cores).sum();
            assert_eq!(cores, 8, "{}", chip.id);
            let fastest = chip
                .clusters
                .iter()
                .max_by_key(|cluster| cluster.max_frequency);
            assert_eq!(fastest, chip.clusters.last(), "{}", chip.id);
        }
        assert_eq!(Chip::from_id("unknown"), None);
    }

    #[test]
    fn the_app_names_the_same_chips() {
        let ids: Vec<String> =
            serde_json::from_str(include_str!("../../testdata/protocol/bbd/chips.json")).unwrap();
        assert_eq!(Chip::all().map(|chip| chip.id).collect::<Vec<_>>(), ids);
    }

    #[test]
    fn the_fastest_core_is_the_fastest_whatever_their_number() {
        let chip = Chip::stand_in();
        let slow = |of| {
            (0..of)
                .filter(|&number| chip.cluster(number, of) == &chip.clusters[0])
                .count()
        };
        assert_eq!([1, 2, 4, 6, 8, 9, 10].map(slow), [0, 1, 2, 3, 4, 4, 5]);
        // The number of cores is not known.
        assert_eq!(chip.cluster(3, 0), &chip.clusters[1]);
    }

    #[test]
    fn a_chip_exceeds_a_device_that_lacks_one_of_its_instructions() {
        assert!(!Chip::stand_in().exceeds(&[]));
        let chip = Chip {
            id: "new",
            manufacturer: "",
            model: "",
            clusters: &[],
            features: &["asimdhp", "asimddp"],
        };
        assert!(chip.exceeds(&["asimdhp"]));
        assert!(!chip.exceeds(&["fp", "asimddp", "asimdhp"]));
    }
}
