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

//! What the starts of an app are held for.

use crate::sandbox::{
    items::{Mounts, StorageMount},
    resolver::Cover,
};

/// What the starts of an app are held for: its mounts, and what it finds
/// at the socket of the system's resolver.
pub(super) type Hold = (Mounts, Resolver);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(in crate::sandbox) enum Resolver {
    None,
    Block,
    Names,
    Record,
}

impl Resolver {
    pub(super) fn cover(self) -> Cover {
        match self {
            Self::None => Cover::None,
            Self::Block => Cover::Null,
            Self::Names | Self::Record => Cover::Relay,
        }
    }
}

pub(super) fn recording_only((mounts, resolver): Hold) -> bool {
    resolver == Resolver::Record && !mounts.any()
}

/// Starts that are not held.
pub(super) const NOT_HELD: Hold = (
    Mounts {
        storage: StorageMount::None,
        cpu_info: false,
    },
    Resolver::None,
);

pub(super) fn adds_mounts(before: Mounts, after: Mounts) -> bool {
    (before.storage != after.storage && after.storage.is_active())
        || (!before.cpu_info && after.cpu_info)
}

/// Whether starts are held at all for this.
pub(super) fn held(hold: Hold) -> bool {
    hold.0.any() || hold.1 != Resolver::None
}

pub(super) fn changes_allowed_when_closed(was: Hold, wanted: Hold) -> bool {
    !held(wanted) || recording_only(wanted) || (!adds_mounts(was.0, wanted.0) && was.1 == wanted.1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_closed_gate_allows_removing_required_mounts() {
        let files = Mounts {
            storage: StorageMount::Isolated,
            cpu_info: false,
        };
        let record = (NOT_HELD.0, Resolver::Record);
        assert!(changes_allowed_when_closed(
            (files, Resolver::None),
            NOT_HELD
        ));
        assert!(changes_allowed_when_closed(
            (files, Resolver::Record),
            record
        ));
        assert!(!changes_allowed_when_closed(
            NOT_HELD,
            (files, Resolver::None)
        ));
    }
}
