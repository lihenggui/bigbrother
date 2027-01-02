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

//! Schema v18 → v19, in place.
//!
//! The records stay where they are. Only the small `usage_bucket` table is
//! built again from them and an index dropped, in one transaction, so an
//! upgrade that is cut short leaves v18 as it was.

use std::collections::HashMap;

use anyhow::Context as _;
use rusqlite::{Connection, Transaction, TransactionBehavior};

use super::budget::{
    ACCESS_ROW_CHARGE, BucketDelta, DETAIL_ROW_OVERHEAD, apply_bucket_deltas, tier_of_code,
};

pub(super) fn upgrade(mut conn: Connection) -> anyhow::Result<()> {
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute_batch(
        "DROP TABLE usage_bucket;
         CREATE TABLE usage_bucket (
             hour         INTEGER NOT NULL,
             uid          INTEGER NOT NULL,
             tier         INTEGER NOT NULL,
             row_count    INTEGER NOT NULL,
             detail_bytes INTEGER NOT NULL,
             charge_bytes INTEGER NOT NULL,
             PRIMARY KEY (hour, uid, tier)
         ) WITHOUT ROWID;",
    )
    .and_then(|()| populate_usage_buckets(&tx))
    .and_then(|()| {
        tx.execute_batch(
            "CREATE INDEX usage_bucket_uid_hour ON usage_bucket (uid, hour);
             CREATE INDEX usage_bucket_tier_hour ON usage_bucket (tier, hour, uid);
             DROP INDEX access_uid_last;
             PRAGMA user_version = 19;",
        )
    })
    .context("upgrading database schema 18 to 19")?;
    tx.commit()?;
    Ok(())
}

/// Fill an empty `usage_bucket` from the records, an hour at a time in the
/// order they are stored: grouping them in SQL would sort them in memory.
pub(super) fn populate_usage_buckets(tx: &Transaction<'_>) -> rusqlite::Result<()> {
    let mut stmt = tx.prepare(
        "SELECT a.hour, a.uid, a.cat, a.mode, length(d.data)
           FROM access a
           LEFT JOIN detail d
             ON d.hour = a.hour AND d.uid = a.uid AND d.path_id = a.path_id AND d.mode = a.mode
          ORDER BY a.hour",
    )?;
    let mut rows = stmt.query([])?;
    let mut buckets = HashMap::<(u32, u8, i64), BucketDelta>::new();
    let mut current = None;
    while let Some(row) = rows.next()? {
        let hour = row.get(0)?;
        if current != Some(hour) {
            apply_bucket_deltas(tx, &buckets)?;
            buckets.clear();
            current = Some(hour);
        }
        let tier = tier_of_code(row.get(2)?, row.get(3)?);
        let detail = row
            .get::<_, Option<i64>>(4)?
            .map_or(0, |bytes| bytes + DETAIL_ROW_OVERHEAD);
        let bucket = buckets.entry((row.get(1)?, tier, hour)).or_default();
        bucket.rows += 1;
        bucket.detail_bytes += detail;
        bucket.charge_bytes += ACCESS_ROW_CHARGE + detail;
    }
    apply_bucket_deltas(tx, &buckets)
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    use super::*;
    use crate::{
        record::{Category, MODE_CALL, MODE_PROBE, MODE_READ},
        report,
        store::{Counters, Reader, Writer, schema::version_of},
    };

    /// Tables and indexes by name, with the columns of each.
    fn layout(conn: &Connection) -> Vec<(String, String)> {
        conn.prepare(
            "SELECT m.name, group_concat(c.name || ':' || c.type || ':' || c.pk, ',')
               FROM sqlite_master m JOIN pragma_table_info(m.name) c
              WHERE m.type = 'table' GROUP BY m.name
             UNION ALL
             SELECT m.name, m.tbl_name || ':' || group_concat(c.name, ',')
               FROM sqlite_master m JOIN pragma_index_info(m.name) c
              WHERE m.type = 'index' GROUP BY m.name
             ORDER BY 1",
        )
        .unwrap()
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap()
    }

    /// Give a new database the layout releases 0.7.0 to 0.7.7 wrote.
    fn turn_back_to_v18(db: &Path) {
        Connection::open(db)
            .unwrap()
            .execute_batch(
                "ALTER TABLE usage_bucket RENAME TO usage_bucket_v19;
                 CREATE TABLE usage_bucket (
                     uid INTEGER NOT NULL, tier INTEGER NOT NULL, hour INTEGER NOT NULL,
                     row_count INTEGER NOT NULL, detail_bytes INTEGER NOT NULL,
                     charge_bytes INTEGER NOT NULL,
                     PRIMARY KEY (uid, tier, hour)
                 ) WITHOUT ROWID;
                 INSERT INTO usage_bucket
                 SELECT uid, tier, hour, row_count, detail_bytes, row_count * 104 + detail_bytes
                   FROM usage_bucket_v19;
                 DROP TABLE usage_bucket_v19;
                 CREATE INDEX usage_bucket_tier_hour ON usage_bucket (tier, hour, uid);
                 CREATE INDEX access_uid_last ON access (uid, last_ts);
                 DROP TABLE IF EXISTS clipboard_probe;
                 PRAGMA user_version = 18;",
            )
            .unwrap();
    }

    fn buckets(conn: &Connection) -> Vec<[i64; 6]> {
        conn.prepare(
            "SELECT hour, uid, tier, row_count, detail_bytes, charge_bytes
               FROM usage_bucket ORDER BY hour, uid, tier",
        )
        .unwrap()
        .query_map([], |r| {
            Ok([
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
            ])
        })
        .unwrap()
        .collect::<rusqlite::Result<_>>()
        .unwrap()
    }

    fn reports(db: &Path) -> String {
        let r = Reader::open(db).unwrap();
        serde_json::to_string(&(
            report::apps(&r, 0).unwrap(),
            report::files(&r, &[10100], &[], None, None, None, 0, 100, 0).unwrap(),
            report::timeline(&r, 0, 100 * 3600, 100).unwrap(),
        ))
        .unwrap()
    }

    #[test]
    fn upgrades_v18_in_place_and_keeps_records_reports_and_usage() {
        let dir = std::env::temp_dir().join(format!("bbd-v19-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        for hour in 1..=3 {
            for (uid, cat, path, mode) in [
                (
                    10100,
                    Category::Storage,
                    "/storage/emulated/0/a",
                    MODE_PROBE,
                ),
                (10100, Category::Storage, "/storage/emulated/0/b", MODE_READ),
                (
                    10200,
                    Category::Permission,
                    "appop:android:camera",
                    MODE_CALL,
                ),
            ] {
                for ts in [hour * 3600 + 5, hour * 3600 + 90] {
                    w.record(uid, "com.a", cat, path.into(), mode, true, ts, 0);
                }
            }
        }
        w.flush(&Counters::default(), 4 * 3600).unwrap();
        drop(w);
        let current = Connection::open(&db).unwrap();
        let (expected_layout, expected_buckets) = (layout(&current), buckets(&current));
        drop(current);
        let expected_reports = reports(&db);

        turn_back_to_v18(&db);
        // One cut short before it was committed changed nothing.
        let conn = Connection::open(&db).unwrap();
        let before = layout(&conn);
        assert_ne!(before, expected_layout);
        conn.execute_batch(
            "DROP INDEX access_uid_last; CREATE INDEX access_uid_last_moved ON access (uid)",
        )
        .unwrap();
        assert!(Writer::open(&db).is_err());
        conn.execute_batch(
            "DROP INDEX access_uid_last_moved;
             CREATE INDEX access_uid_last ON access (uid, last_ts);",
        )
        .unwrap();
        assert_eq!((version_of(&conn).unwrap(), layout(&conn)), (18, before));
        drop(conn);

        let mut w = Writer::open(&db).unwrap();
        let conn = Connection::open(&db).unwrap();
        assert_eq!(
            version_of(&conn).unwrap(),
            crate::store::schema::SCHEMA_VERSION
        );
        assert_eq!(layout(&conn), expected_layout);
        assert_eq!(buckets(&conn), expected_buckets);
        assert_eq!(reports(&db), expected_reports);
        // Recording goes on in the same buckets.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/storage/emulated/0/c".into(),
            MODE_READ,
            true,
            3 * 3600 + 100,
            0,
        );
        w.flush(&Counters::default(), 4 * 3600).unwrap();
        assert_eq!(buckets(&conn).len(), expected_buckets.len());
        drop((w, conn));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
