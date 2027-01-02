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

//! Schema v19 to v20, in place: add the `clipboard_probe` aggregate table.

use anyhow::Context as _;
use rusqlite::{Connection, TransactionBehavior};

pub(super) fn upgrade(mut conn: Connection) -> anyhow::Result<()> {
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute_batch(
        "CREATE TABLE IF NOT EXISTS clipboard_probe (
             hour     INTEGER NOT NULL,
             uid      INTEGER NOT NULL,
             kind     INTEGER NOT NULL,
             count    INTEGER NOT NULL,
             first_ts INTEGER NOT NULL,
             last_ts  INTEGER NOT NULL,
             PRIMARY KEY (hour, uid, kind)
         ) WITHOUT ROWID;
         PRAGMA user_version = 20;",
    )
    .context("upgrading database schema 19 to 20")?;
    tx.commit()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{Reader, Writer, schema::version_of};

    #[test]
    fn upgrades_v19_in_place_with_clipboard_probe_table() {
        let dir = std::env::temp_dir().join(format!("bbd-v20-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        drop(w);
        Connection::open(&db)
            .unwrap()
            .execute_batch("DROP TABLE clipboard_probe; PRAGMA user_version = 19;")
            .unwrap();

        let w = Writer::open(&db).unwrap();
        let conn = Connection::open(&db).unwrap();
        assert_eq!(version_of(&conn).unwrap(), 20);
        let r = Reader::open(&db).unwrap();
        assert_eq!(r.clipboard_probes(10100, 0).unwrap().last_ts, None);
        drop((r, w, conn));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
