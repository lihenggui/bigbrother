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

//! Keep every mutation of the hourly records in sync with their revision.

use rusqlite::{Connection, OptionalExtension as _};

pub(super) const KEY: &str = "access_revision";

/// A missing revision means no cache was ever enabled for this database.
/// Random values never reuse the sequence of a replaced database or a
/// transaction lost after a power failure.
pub(super) fn read(db: &Connection) -> rusqlite::Result<Option<i64>> {
    db.query_row("SELECT value FROM meta WHERE key = ?1", [KEY], |r| r.get(0))
        .optional()
}

/// Called in the transaction changing hourly records, including every
/// deletion batch. Removing seconds alone does not affect these totals.
pub(super) fn invalidate(db: &Connection) -> rusqlite::Result<()> {
    db.execute("UPDATE meta SET value = random() WHERE key = ?1", [KEY])?;
    Ok(())
}
