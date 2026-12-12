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

//! Find the visible page before reading its older hourly totals.

use std::collections::HashSet;

use rusqlite::{Connection, ToSql, params, params_from_iter, types::Value};

use crate::record::Mode;

use super::{FileRow, file_row, uid_filter};

// For small UID lists, grouping the matching rows from access_uid_last
// is cheaper than seeking each page key in every hour. No UIDs means all.
const MIN_UIDS: usize = 8;

// Bound both the deduplication set and the primary-key probes per hour.
// Larger exports and deep pages use the grouped query.
const MAX_KEYS: u32 = 256;

pub(super) fn use_page(uids: &[u32], limit: u32, offset: u32) -> bool {
    (uids.is_empty() || uids.len() >= MIN_UIDS) && limit.saturating_add(offset) <= MAX_KEYS
}

pub(super) const MATCHES: &str = "WITH matches AS MATERIALIZED (
    SELECT id FROM path WHERE instr(lower(path), lower(?4)) > 0
      AND (?2 IS NULL OR substr(path, 1, length(?2)) = ?2))";

/// The first occurrence of each key in this order has its maximum last_ts.
/// Look up the category only after testing the covering index for the path
/// and UID. A zero limit on a text miss skips the index altogether.
pub(super) fn key_query(conn: &Connection, uids: &[u32]) -> anyhow::Result<(String, Vec<Value>)> {
    let (filter, params) = uid_filter(conn, uids, 4)?;
    let sql = format!(
        "{MATCHES}
         SELECT uid, path_id, mode FROM access INDEXED BY access_last
          WHERE last_ts >= ?1 AND path_id IN (SELECT id FROM matches) {filter}
            AND (?3 IS NULL OR EXISTS (
                SELECT 1 FROM access a
                 WHERE (a.hour, a.uid, a.path_id, a.mode) =
                       (access.hour, access.uid, access.path_id, access.mode)
                   AND instr(?3, ',' || a.cat || ',') > 0))
          ORDER BY last_ts DESC, (SELECT path FROM path WHERE id = access.path_id), uid, mode
          LIMIT CASE WHEN EXISTS (SELECT 1 FROM matches) THEN -1 ELSE 0 END"
    );
    Ok((sql, params))
}

/// Visit only hours present in the database, even across clock jumps.
/// With hours first, each page key is an exact lookup in the clustered
/// (hour, uid, path_id, mode) primary key. Keep the category filter since
/// older hours of the same key can have a different classification.
const TOTALS: &str = "WITH RECURSIVE hours(hour) AS (
    SELECT min(hour) FROM access
    UNION ALL
    SELECT (SELECT min(hour) FROM access WHERE hour > hours.hour)
      FROM hours WHERE hour IS NOT NULL
), page AS MATERIALIZED (
    SELECT json_extract(value, '$[0]') AS uid, json_extract(value, '$[1]') AS path_id,
           json_extract(value, '$[2]') AS mode FROM json_each(?1)
)
SELECT access.uid, max(access.pkg), access.cat,
       (SELECT path FROM path WHERE id = access.path_id) AS name, access.mode,
       sum(access.ok), sum(access.fail), min(access.first_ts), max(access.last_ts),
       max(access.items)
  FROM hours CROSS JOIN page CROSS JOIN access USING (hour, uid, path_id, mode)
 WHERE access.last_ts >= ?2 AND (?3 IS NULL OR instr(?3, ',' || access.cat || ',') > 0)
 GROUP BY access.uid, access.path_id, access.mode
 ORDER BY max(access.last_ts) DESC, name, access.uid, access.mode";

pub(super) fn page(
    conn: &Connection,
    uids: &[u32],
    filters: [&dyn ToSql; 4],
    limit: u32,
    offset: u32,
) -> anyhow::Result<Vec<FileRow>> {
    if limit == 0 {
        return Ok(Vec::new());
    }
    // A concurrent flush or eviction must not change the page between reads.
    let tx = conn.unchecked_transaction()?;
    let keys = page_keys(&tx, uids, filters, limit, offset)?;
    let mut page = Vec::new();
    if !keys.is_empty() {
        let [since, _, cats, _] = filters;
        let mut stmt = tx.prepare(TOTALS)?;
        let rows = stmt.query_map(
            params![serde_json::to_string(&keys)?, since, cats],
            file_row,
        )?;
        page = rows.collect::<Result<_, _>>()?;
    }
    tx.commit()?;
    Ok(page)
}

fn page_keys(
    conn: &Connection,
    uids: &[u32],
    filters: [&dyn ToSql; 4],
    limit: u32,
    offset: u32,
) -> anyhow::Result<Vec<(u32, i64, Mode)>> {
    let (sql, uid_params) = key_query(conn, uids)?;
    let mut stmt = conn.prepare(&sql)?;
    let mut rows = stmt.query(params_from_iter(
        filters
            .into_iter()
            .chain(uid_params.iter().map(|uid| uid as &dyn ToSql)),
    ))?;
    let mut seen = HashSet::new();
    let mut keys = Vec::new();
    while let Some(row) = rows.next()? {
        let key = (row.get(0)?, row.get(1)?, row.get(2)?);
        if seen.insert(key) && seen.len() > offset as usize {
            keys.push(key);
            if keys.len() == limit as usize {
                break;
            }
        }
    }
    Ok(keys)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::{Reader, Writer};

    #[test]
    fn only_bounded_pages_with_a_wide_uid_filter_seek_each_hour() {
        assert!(use_page(&[], 100, 0));
        assert!(use_page(&[10000; MIN_UIDS], 100, 0));
        assert!(!use_page(&[10000, 10001], 100, 0));
        assert!(!use_page(&[], 1, MAX_KEYS));
        assert!(!use_page(&[], u32::MAX, 1));
    }

    #[test]
    fn totals_seek_the_complete_primary_key_for_each_hour() {
        let dir = std::env::temp_dir().join(format!("bbd-totals-{}", std::process::id()));
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        let r = Reader::open(&db).unwrap();
        let mut stmt = r
            .connection()
            .prepare(&format!("EXPLAIN QUERY PLAN {TOTALS}"))
            .unwrap();
        let steps = stmt
            .query_map(params!["[[10100,1,1]]", 0, Value::Null], |r| r.get(3))
            .unwrap()
            .collect::<rusqlite::Result<Vec<String>>>()
            .unwrap();
        assert!(
            steps.iter().any(|s| s.contains(
                "SEARCH access USING PRIMARY KEY (hour=? AND uid=? AND path_id=? AND mode=?)"
            )),
            "{steps:?}"
        );
        drop(stmt);
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
