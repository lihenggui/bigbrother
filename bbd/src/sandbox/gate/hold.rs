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

//! What the starts of an app are held for, and whether the app may start
//! without it.

use bb_common::{GATE_OPTIONAL, GATE_RECORD, GATE_REQUIRED};

use crate::sandbox::{
    items::{Hidden, Mounts, StorageMount},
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
    resolver == Resolver::Record && !mounts.required() && !mounts.hidden.any()
}

/// Whether the app must not start if what its starts are held for fails.
pub(super) fn required((mounts, resolver): Hold) -> bool {
    mounts.required() || matches!(resolver, Resolver::Block | Resolver::Names)
}

/// What the kernel is told about the starts: it ends one it cannot hold only if
/// what the start is held for is required.
pub(super) fn kind(hold: Hold) -> u32 {
    if required(hold) {
        GATE_REQUIRED
    } else if hold.0.hidden.any() {
        GATE_OPTIONAL
    } else {
        GATE_RECORD
    }
}

/// Starts that are not held.
pub(super) const NOT_HELD: Hold = (
    Mounts {
        storage: StorageMount::None,
        chip: None,
        hidden: Hidden::NOTHING,
    },
    Resolver::None,
);

/// Whether `after` requires mounts that `before` did not.
pub(super) fn adds_mounts(before: Mounts, after: Mounts) -> bool {
    (before.storage != after.storage && after.storage.is_active())
        || (before.chip != after.chip && after.chip.is_some())
}

/// Whether starts are held at all for this.
pub(super) fn held(hold: Hold) -> bool {
    hold != NOT_HELD
}

/// Whether a policy can change while the gate cannot hold starts.
pub(super) fn changes_allowed_when_closed(was: Hold, wanted: Hold) -> bool {
    !required(wanted) || (!adds_mounts(was.0, wanted.0) && was.1 == wanted.1)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chip::Chip;

    #[test]
    fn a_start_is_ended_only_for_mounts_the_app_may_not_start_without() {
        let mounts = |shows_chip: bool, hides| Mounts {
            chip: shows_chip.then(Chip::stand_in),
            hidden: if hides { Hidden::ALL } else { Hidden::NOTHING },
            ..Default::default()
        };
        for (hold, wanted) in [
            ((mounts(true, false), Resolver::None), GATE_REQUIRED),
            ((mounts(true, true), Resolver::Record), GATE_REQUIRED),
            ((mounts(false, true), Resolver::Block), GATE_REQUIRED),
            ((mounts(false, false), Resolver::Names), GATE_REQUIRED),
            ((mounts(false, true), Resolver::None), GATE_OPTIONAL),
            ((mounts(false, true), Resolver::Record), GATE_OPTIONAL),
            ((mounts(false, false), Resolver::Record), GATE_RECORD),
        ] {
            assert!(held(hold));
            assert_eq!(kind(hold), wanted, "{hold:?}");
        }
        assert!(!held(NOT_HELD));
    }

    #[test]
    fn a_closed_gate_allows_hiding_the_state_of_the_device() {
        let hiding = Mounts {
            hidden: Hidden::ALL,
            ..Default::default()
        };
        assert!(changes_allowed_when_closed(
            NOT_HELD,
            (hiding, Resolver::None)
        ));
        let files = Mounts {
            storage: StorageMount::Isolated,
            ..Default::default()
        };
        let both = Mounts {
            hidden: Hidden::ALL,
            ..files
        };
        assert!(changes_allowed_when_closed(
            (files, Resolver::None),
            (both, Resolver::None)
        ));
        assert!(!changes_allowed_when_closed(
            (hiding, Resolver::None),
            (both, Resolver::None)
        ));
    }

    #[test]
    fn a_closed_gate_allows_removing_required_mounts() {
        let files = Mounts {
            storage: StorageMount::Isolated,
            ..Default::default()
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
