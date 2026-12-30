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

use std::ops::{BitOr, BitOrAssign};

use super::Item;

/// The states of the device that are hidden from an app.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Hidden(u8);

impl Hidden {
    pub const NOTHING: Self = Self(0);
    pub const DEBUGGING: Self = Self(1);
    pub const ROOT: Self = Self(1 << 1);
    pub const BOOTLOADER: Self = Self(1 << 2);
    /// The name of the chip in the system properties.
    pub const CHIP: Self = Self(1 << 3);
    pub const ALL: Self =
        Self(Self::DEBUGGING.0 | Self::ROOT.0 | Self::BOOTLOADER.0 | Self::CHIP.0);

    /// What `item` hides, if it is one of these.
    pub fn by(item: Item) -> Option<Self> {
        match item {
            Item::DebugState => Some(Self::DEBUGGING),
            Item::RootState => Some(Self::ROOT),
            Item::BootloaderState => Some(Self::BOOTLOADER),
            Item::CpuInfo => Some(Self::CHIP),
            _ => None,
        }
    }

    pub fn any(self) -> bool {
        self != Self::NOTHING
    }

    pub fn has(self, state: Self) -> bool {
        self.0 & state.0 == state.0
    }

    pub fn without(self, others: Self) -> Self {
        Self(self.0 & !others.0)
    }

    /// A number for each set, to name something by.
    pub fn number(self) -> u8 {
        self.0
    }

    pub fn from_number(number: u8) -> Option<Self> {
        Self::ALL.has(Self(number)).then_some(Self(number))
    }
}

impl BitOr for Hidden {
    type Output = Self;

    fn bitor(self, other: Self) -> Self {
        Self(self.0 | other.0)
    }
}

impl BitOrAssign for Hidden {
    fn bitor_assign(&mut self, other: Self) {
        *self = *self | other;
    }
}
