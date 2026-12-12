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

use std::collections::BTreeSet;

use rusqlite::{Connection, ToSql, params, params_from_iter, types::Value};

use crate::record::Mode;

use super::{FileRow, file_row, occasion_columns, uid_filter};

// For small UID lists, grouping the matching rows from access_uid_last
// is cheaper than seeking each page key in every hour. No UIDs means all.
const MIN_UIDS: usize = 8;

// Bound both the deduplication set and the primary-key probes per hour.
// Larger exports and deep pages use the grouped query.
const MAX_KEYS: u32 = 256;

// Stop speculative work on sparse matches or a clock that has jumped
// beyond the normal 30-day retention window.
const MAX_RECENT: usize = 4096;
const MAX_HOURS: usize = 31 * 24;

pub(super) fn wide(uids: &[u32]) -> bool {
    uids.is_empty() || uids.len() >= MIN_UIDS
}

pub(super) fn use_page(uids: &[u32], limit: u32, offset: u32) -> bool {
    wide(uids) && limit.saturating_add(offset) <= MAX_KEYS
}

pub(super) const MATCHES: &str = "WITH matches AS MATERIALIZED (
    SELECT id FROM path WHERE instr(lower(path), lower(?4)) > 0
      AND (?2 IS NULL OR substr(path, 1, length(?2)) = ?2))";

/// Keep rejected rows in the result so they count towards the work
/// limit, including paths with the right text but the wrong category.
/// Only matching paths and UIDs need a category lookup outside the index.
pub(super) fn key_query(conn: &Connection, uids: &[u32]) -> anyhow::Result<(String, Vec<Value>)> {
    let (filter, params) = uid_filter(conn, uids, 4, "access.uid")?;
    let sql = format!(
        "{MATCHES}
         SELECT last_ts, uid, path_id, mode, hour,
                CASE WHEN path_id IN (SELECT id FROM matches) {filter}
                      AND (?3 IS NULL OR EXISTS (
                        SELECT 1 FROM access a
                         WHERE (a.hour, a.uid, a.path_id, a.mode) =
                               (access.hour, access.uid, access.path_id, access.mode)
                           AND instr(?3, ',' || a.cat || ',') > 0))
                     THEN 1 ELSE 0 END
           FROM access INDEXED BY access_last
          WHERE last_ts >= ?1
          ORDER BY last_ts DESC
          LIMIT CASE WHEN EXISTS (SELECT 1 FROM matches) THEN {} ELSE 0 END",
        MAX_RECENT + 1
    );
    Ok((sql, params))
}

/// Seek to the next recorded hour instead of enumerating clock gaps.
const HOURS: &str = "WITH RECURSIVE hours(hour) AS (
    SELECT min(hour) FROM access
    UNION ALL
    SELECT (SELECT min(hour) FROM access WHERE hour > hours.hour)
      FROM hours WHERE hour < ?1
)
SELECT hour FROM hours WHERE hour <= ?1 LIMIT ?2";

/// Sorted keys within each hour follow the clustered primary key. Apply
/// the category filter again because an older hour may differ. Resolve
/// timestamp ties and pagination only after calculating the totals.
fn totals() -> String {
    format!(
        "WITH page AS MATERIALIZED (
    SELECT json_extract(value, '$[0]') AS uid, json_extract(value, '$[1]') AS path_id,
           json_extract(value, '$[2]') AS mode FROM json_each(?1)
)
SELECT access.uid, max(access.pkg), access.cat,
       (SELECT path FROM path WHERE id = access.path_id) AS name, access.mode,
       sum(access.ok), sum(access.fail), min(access.first_ts), max(access.last_ts),
       max(access.items), {}
  FROM json_each(?4) AS hours CROSS JOIN page CROSS JOIN access
    ON (access.hour, access.uid, access.path_id, access.mode) =
       (hours.value, page.uid, page.path_id, page.mode)
 WHERE access.last_ts >= ?2 AND (?3 IS NULL OR instr(?3, ',' || access.cat || ',') > 0)
 GROUP BY access.uid, access.path_id, access.mode
 ORDER BY max(access.last_ts) DESC, name, access.uid, access.mode
 LIMIT ?5 OFFSET ?6",
        occasion_columns()
    )
}

#[derive(Default)]
struct Candidates {
    keys: BTreeSet<(u32, i64, Mode)>,
    newest_hour: i64,
}

/// None asks the caller to run the complete grouped query. No result is
/// ever truncated to fit the fast path.
pub(super) fn page(
    conn: &Connection,
    uids: &[u32],
    filters: [&dyn ToSql; 4],
    limit: u32,
    offset: u32,
) -> anyhow::Result<Option<Vec<FileRow>>> {
    if limit == 0 {
        return Ok(Some(Vec::new()));
    }
    // A concurrent flush or eviction must not change the page between reads.
    let tx = conn.unchecked_transaction()?;
    let Some(page) = candidates(&tx, uids, filters, limit + offset)? else {
        return Ok(None);
    };
    if page.keys.is_empty() {
        return Ok(Some(Vec::new()));
    }
    let hours = tx
        .prepare(HOURS)?
        .query_map(params![page.newest_hour, MAX_HOURS as i64 + 1], |r| {
            r.get(0)
        })?
        .collect::<Result<Vec<i64>, _>>()?;
    if hours.len() > MAX_HOURS {
        return Ok(None);
    }
    let [since, _, cats, _] = filters;
    let rows = tx
        .prepare(&totals())?
        .query_map(
            params![
                serde_json::to_string(&page.keys)?,
                since,
                cats,
                serde_json::to_string(&hours)?,
                limit,
                offset
            ],
            file_row,
        )?
        .collect::<Result<_, _>>()?;
    tx.commit()?;
    Ok(Some(rows))
}

fn candidates(
    conn: &Connection,
    uids: &[u32],
    filters: [&dyn ToSql; 4],
    wanted: u32,
) -> anyhow::Result<Option<Candidates>> {
    let (sql, uid_params) = key_query(conn, uids)?;
    let mut stmt = conn.prepare(&sql)?;
    let mut rows = stmt.query(params_from_iter(
        filters
            .into_iter()
            .chain(uid_params.iter().map(|uid| uid as &dyn ToSql)),
    ))?;
    let mut page = Candidates::default();
    let mut cutoff = None;
    let mut visited = 0;
    while let Some(row) = rows.next()? {
        let ts: i64 = row.get(0)?;
        // Include the whole last second. Only the final sort knows which
        // path wins a tie, independent of the order of the numeric IDs.
        if cutoff.is_some_and(|end| ts < end) {
            break;
        }
        visited += 1;
        if visited > MAX_RECENT {
            return Ok(None);
        }
        if row.get::<_, bool>(5)? {
            page.keys.insert((row.get(1)?, row.get(2)?, row.get(3)?));
            page.newest_hour = page.newest_hour.max(row.get(4)?);
            if page.keys.len() > MAX_KEYS as usize {
                return Ok(None);
            }
            if page.keys.len() >= wanted as usize {
                cutoff = Some(ts);
            }
        }
    }
    Ok(Some(page))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::Category,
        report::{files, files_query},
        store::{Reader, Writer},
    };
    use rusqlite::{StatementStatus, limits::Limit};

    const VISIBLE: &[u32] = &[10100, 10200, 10300, 10400, 10500, 10600, 10700, 10800];
    const CATS: &str = ",storage,provider,";

    fn explain(conn: &Connection, sql: &str, args: impl rusqlite::Params) -> String {
        conn.prepare(&format!("EXPLAIN QUERY PLAN {sql}"))
            .unwrap()
            .query_map(args, |row| row.get(3))
            .unwrap()
            .collect::<rusqlite::Result<Vec<String>>>()
            .unwrap()
            .join("\n")
    }

    #[test]
    fn only_bounded_pages_with_a_wide_uid_filter_seek_each_hour() {
        assert!(use_page(&[], 100, 0));
        assert!(use_page(&[10000; MIN_UIDS], 100, 0));
        assert!(!use_page(&[10000, 10001], 100, 0));
        assert!(!use_page(&[], 1, MAX_KEYS));
        assert!(!use_page(&[], u32::MAX, 1));
    }

    #[test]
    fn both_uid_filters_use_the_covering_index_then_exact_hourly_keys() {
        let dir = std::env::temp_dir().join(format!("bbd-search-plans-{}", std::process::id()));
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        let r = Reader::open(&db).unwrap();
        let conn = r.connection();
        let args = [
            Value::from(0),
            Value::Null,
            Value::from(CATS.to_owned()),
            Value::from("dcim".to_owned()),
        ];
        for variables in [100, 7] {
            conn.set_limit(Limit::SQLITE_LIMIT_VARIABLE_NUMBER, variables)
                .unwrap();
            let (sql, uids) = key_query(conn, VISIBLE).unwrap();
            assert_eq!(uids.len(), if variables == 7 { 1 } else { VISIBLE.len() });
            let plan = explain(conn, &sql, params_from_iter(args.iter().chain(&uids)));
            assert!(plan.contains("COVERING INDEX access_last"), "{plan}");
            assert!(plan.contains("SEARCH a USING PRIMARY KEY"), "{plan}");
            assert!(!plan.contains("TEMP B-TREE FOR ORDER BY"), "{plan}");

            let (sql, uids) = files_query(conn, VISIBLE, 0, true).unwrap();
            let page = [Value::from(100), Value::from(0)];
            let plan = explain(
                conn,
                &sql,
                params_from_iter(args.iter().chain(&page).chain(&uids)),
            );
            assert!(plan.lines().any(|step| step == "SCAN access"), "{plan}");
        }
        let plan = explain(conn, HOURS, params![720, 745]);
        assert!(plan.contains("PRIMARY KEY (hour>?)"), "{plan}");
        let plan = explain(
            conn,
            &totals(),
            params!["[[10100,1,1]]", 0, CATS, "[1]", 100, 0],
        );
        assert!(
            plan.contains("PRIMARY KEY (hour=? AND uid=? AND path_id=? AND mode=?)"),
            "{plan}"
        );
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn category_misses_stop_at_the_budget_and_fall_back_for_older_matches() {
        let dir = std::env::temp_dir().join(format!("bbd-search-sparse-{}", std::process::id()));
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        let seed = Connection::open(&db).unwrap();
        seed.execute_batch(
            "INSERT INTO path VALUES (1, '/storage/emulated/0/data/old');
             INSERT INTO access VALUES (1,10100,'a','storage',1,1,3,0,3600,3600,0);
             WITH RECURSIVE ids(i) AS (VALUES(2) UNION ALL SELECT i+1 FROM ids WHERE i<11)
             INSERT INTO path SELECT i, '/proc/data/' || i FROM ids;
             WITH RECURSIVE hours(h) AS (VALUES(2) UNION ALL SELECT h+1 FROM hours WHERE h<720)
             INSERT INTO access SELECT h,10100,'a','device',id,1,1,0,h*3600,h*3600,0
                 FROM hours CROSS JOIN path WHERE id>1;",
        )
        .unwrap();
        let r = Reader::open(&db).unwrap();
        let conn = r.connection();
        let filters: [&dyn ToSql; 4] = [&0, &Value::Null, &CATS, &"data"];
        let (sql, uids) = key_query(conn, VISIBLE).unwrap();
        let mut stmt = conn.prepare(&sql).unwrap();
        let rows = stmt
            .query_map(
                params_from_iter(
                    filters
                        .into_iter()
                        .chain(uids.iter().map(|uid| uid as &dyn ToSql)),
                ),
                |row| row.get::<_, bool>(5),
            )
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        assert_eq!(rows.len(), MAX_RECENT + 1);
        assert!(!rows.into_iter().any(|matched| matched));
        assert!(stmt.get_status(StatementStatus::VmStep) < 100 * (MAX_RECENT as i32 + 1));
        drop(stmt);
        assert!(page(conn, VISIBLE, filters, 100, 0).unwrap().is_none());
        let result = files(
            &r,
            VISIBLE,
            &[Category::Storage, Category::Provider],
            None,
            Some("data"),
            0,
            100,
            0,
        )
        .unwrap();
        assert_eq!(result.len(), 1);
        assert_eq!(result[0].ok, 3);
        drop((r, seed, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn a_clock_jump_beyond_the_hour_budget_preserves_all_totals() {
        let dir = std::env::temp_dir().join(format!("bbd-search-clock-{}", std::process::id()));
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        let seed = Connection::open(&db).unwrap();
        seed.execute(
            "INSERT INTO path VALUES(1,'/storage/emulated/0/DCIM/photo')",
            [],
        )
        .unwrap();
        let n = MAX_HOURS as i64 + 1;
        seed.execute(
            "WITH RECURSIVE hours(h) AS (VALUES(1) UNION ALL SELECT h+1 FROM hours WHERE h<?1)
             INSERT INTO access SELECT h*1000,10100,'a','storage',1,1,1,0,h*3600000,h*3600000,0 FROM hours",
            [n]
        ).unwrap();
        let r = Reader::open(&db).unwrap();
        let filters: [&dyn ToSql; 4] = [&0, &Value::Null, &CATS, &"dcim"];
        assert!(
            page(r.connection(), VISIBLE, filters, 100, 0)
                .unwrap()
                .is_none()
        );
        let result = files(
            &r,
            VISIBLE,
            &[Category::Storage, Category::Provider],
            None,
            Some("dcim"),
            0,
            100,
            0,
        )
        .unwrap();
        assert_eq!(result.len(), 1);
        assert_eq!(result[0].ok, n);
        drop((r, seed, w));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
