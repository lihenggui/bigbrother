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

//! Latest packet-filter refusal timestamps per `(uid, item)` (`sandbox_request`).
//!
//! Feeds `bbd sandbox recent` so Jail marks an item as requested when a
//! packet-filter rule blocks a hidden local service or local network attempt,
//! without storing addresses or ports.

use rusqlite::{Transaction, params};

use super::{
    sandbox::{SandboxReader, SandboxStore},
    sandbox_schema::table_exists,
};
use crate::sandbox_item::Item;

impl SandboxStore {
    /// Record latest refusal timestamps for `(uid, item)` pairs.
    pub fn record_requests(&self, hits: &[(u32, Item, i64)]) -> anyhow::Result<()> {
        if hits.is_empty() {
            return Ok(());
        }
        self.write_sandbox(|tx| {
            let mut stmt = tx.prepare_cached(
                "INSERT INTO sandbox_request (uid, item, last_ts)
                 VALUES (?1, ?2, ?3)
                 ON CONFLICT (uid, item) DO UPDATE SET
                     last_ts = max(last_ts, excluded.last_ts)",
            )?;
            for &(uid, item, ts) in hits {
                stmt.execute(params![uid, item.name(), ts])?;
            }
            Ok(())
        })
    }

    /// Clear recorded request timestamps when `uid` is retired or replaced.
    pub(super) fn forget_requests(tx: &Transaction<'_>, uid: u32) -> anyhow::Result<()> {
        tx.execute("DELETE FROM sandbox_request WHERE uid = ?1", params![uid])?;
        Ok(())
    }
}

impl SandboxReader {
    /// Latest packet-filter refusal timestamps for `uid` from `since` on.
    pub fn requests(&self, uid: u32, since: i64) -> anyhow::Result<Vec<(Item, i64)>> {
        if !table_exists(self.connection(), "sandbox_request")? {
            return Ok(Vec::new());
        }
        let mut stmt = self.connection().prepare(
            "SELECT item, last_ts FROM sandbox_request
             WHERE uid = ?1 AND last_ts >= ?2",
        )?;
        let rows = stmt.query_map(params![uid, since], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })?;
        let mut out = Vec::new();
        for row in rows {
            let (name, ts) = row?;
            if let Some(item) = Item::ALL.into_iter().find(|item| item.name() == name) {
                out.push((item, ts));
            }
        }
        Ok(out)
    }
}
