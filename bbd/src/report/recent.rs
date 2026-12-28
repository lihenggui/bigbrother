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

//! Find a page of the paths of a few apps in their newest hours, so that
//! only the paths on it are totalled over the whole range.

use std::{cmp::Reverse, collections::HashMap};

use rusqlite::{Connection, params, params_from_iter, types::Value};

use super::{register_topic_key, uid_filter};
use crate::{clock::HOUR, record::Mode};

/// With fewer rows, totalling them all is as fast.
const MIN_ROWS: i64 = if cfg!(test) { 1000 } else { 65_536 };

/// Most paths to look up one by one.
const MAX_KEYS: usize = 4096;

/// Looking up a row costs about as much as reading this many in a row.
const LOOKUP_COST: i64 = 4;

/// Path ID, app and mode: what a row of the report stands for.
pub(super) type Key = (i64, u32, Mode);

/// The rows of the keys in the JSON array `?8`, through the index that
/// starts with the path.
pub(super) const ROWS_OF_KEYS: &str = "
    (SELECT json_extract(value, '$[0]') AS path_id, json_extract(value, '$[1]') AS uid,
            json_extract(value, '$[2]') AS mode FROM json_each(?8)) AS page
    CROSS JOIN access INDEXED BY access_path
      ON access.path_id = page.path_id AND access.uid = page.uid AND access.mode = page.mode";

pub(super) struct Filters<'a> {
    pub(super) since: i64,
    pub(super) prefix: Option<&'a str>,
    pub(super) cats: Option<i64>,
    pub(super) contains: Option<&'a str>,
    pub(super) topic: Option<&'a str>,
}

/// Whether a path passes the filters that depend on it alone.
struct PathFilter<'a> {
    filters: &'a Filters<'a>,
    stmt: rusqlite::Statement<'a>,
    known: HashMap<i64, bool>,
}

impl<'a> PathFilter<'a> {
    fn new(conn: &'a Connection, filters: &'a Filters<'a>) -> anyhow::Result<Option<Self>> {
        if filters.prefix.is_none() && filters.contains.is_none() && filters.topic.is_none() {
            return Ok(None);
        }
        register_topic_key(conn)?;
        let stmt = conn.prepare(
            "SELECT 1 FROM path
             WHERE id = ?1
               AND (?2 IS NULL OR substr(path, 1, length(?2)) = ?2)
               AND (?3 IS NULL OR instr(lower(path), lower(?3)) > 0)
               AND (?4 IS NULL OR topic_key(path) = ?4)",
        )?;
        Ok(Some(Self {
            filters,
            stmt,
            known: HashMap::new(),
        }))
    }

    fn passes(&mut self, path_id: i64) -> rusqlite::Result<bool> {
        if let Some(&known) = self.known.get(&path_id) {
            return Ok(known);
        }
        let Filters {
            prefix,
            contains,
            topic,
            ..
        } = self.filters;
        let passes = self
            .stmt
            .exists(params![path_id, prefix, contains, topic])?;
        self.known.insert(path_id, passes);
        Ok(passes)
    }
}

/// The hours the apps have rows in, newest first, and how many rows.
fn hours_of(conn: &Connection, uids: &[u32], since: i64) -> anyhow::Result<Vec<(i64, u32, i64)>> {
    let (filter, uid_params) = uid_filter(conn, uids, 1, "uid")?;
    let mut stmt = conn.prepare(&format!(
        "SELECT hour, uid, sum(row_count) FROM usage_bucket
         WHERE hour >= ?1 {filter}
         GROUP BY hour, uid
         ORDER BY hour DESC"
    ))?;
    let since_hour = Value::from(since.div_euclid(HOUR));
    let hours = stmt
        .query_map(
            params_from_iter(std::iter::once(&since_hour).chain(&uid_params)),
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?
        .collect::<Result<_, _>>()?;
    Ok(hours)
}

/// The `wanted` keys accessed last. Thousands can share a second, so those
/// of the last one are ranked by path as the report does.
fn first_of(
    conn: &Connection,
    mut found: Vec<(Key, i64)>,
    wanted: usize,
) -> anyhow::Result<Vec<Key>> {
    if found.len() > wanted {
        let (_, &mut (_, cutoff), _) =
            found.select_nth_unstable_by_key(wanted - 1, |&(_, ts)| Reverse(ts));
        let mut name = conn.prepare("SELECT path FROM path WHERE id = ?1")?;
        let mut tied = Vec::new();
        for &(key, ts) in &found {
            if ts == cutoff {
                let (path_id, uid, mode) = key;
                let path: String = name.query_row([path_id], |r| r.get(0))?;
                tied.push((path, uid, mode, key));
            }
        }
        found.retain(|&(_, ts)| ts > cutoff);
        tied.sort_unstable();
        tied.truncate(wanted - found.len());
        found.extend(tied.into_iter().map(|(.., key)| (key, cutoff)));
    }
    Ok(found.into_iter().map(|(key, _)| key).collect())
}

/// The first `wanted` keys in the order of the report. None asks the caller
/// to total every row.
pub(super) fn keys(
    conn: &Connection,
    uids: &[u32],
    filters: &Filters<'_>,
    wanted: usize,
) -> anyhow::Result<Option<Vec<Key>>> {
    if wanted == 0 || wanted > MAX_KEYS {
        return Ok(None);
    }
    let hours = hours_of(conn, uids, filters.since)?;
    let total: i64 = hours.iter().map(|&(_, _, rows)| rows).sum();
    if total < MIN_ROWS {
        return Ok(None);
    }
    let mut stmt = conn.prepare(
        "SELECT path_id, mode, last_ts FROM access
         WHERE hour = ?1 AND uid = ?2 AND (?3 IS NULL OR ((1 << cat) & ?3) != 0)",
    )?;
    let mut paths = PathFilter::new(conn, filters)?;
    // Hours do not overlap, so the first time a key is met is its last.
    let mut newest = HashMap::<Key, i64>::new();
    for same_hour in hours.chunk_by(|a, b| a.0 == b.0) {
        // The rows of an hour cut by the range need their seconds.
        if same_hour[0].0 * HOUR < filters.since {
            return Ok(None);
        }
        for &(hour, uid, _) in same_hour {
            let mut rows = stmt.query(params![hour, uid, filters.cats])?;
            while let Some(row) = rows.next()? {
                let path_id = row.get(0)?;
                if let Some(paths) = &mut paths
                    && !paths.passes(path_id)?
                {
                    continue;
                }
                newest
                    .entry((path_id, uid, row.get(1)?))
                    .or_insert(row.get(2)?);
            }
        }
        if newest.len() >= wanted {
            break;
        }
    }
    let keys = first_of(conn, newest.into_iter().collect(), wanted)?;
    // Each may have a row in every hour of its app.
    let lookups = (keys.len() * hours.len()) as i64;
    Ok((lookups * LOOKUP_COST <= total).then_some(keys))
}

#[cfg(test)]
mod tests {
    use rusqlite::ToSql;

    use super::*;
    use crate::{
        record::{Category, MODE_PROBE, MODE_READ},
        report::{InForce, file_row, files, files_query},
        store::{Reader, Writer},
    };

    /// 8 hours of two apps that touch the same paths in some of them, with
    /// many ties and an outcome that varies by hour.
    fn seed(conn: &Connection) {
        conn.execute_batch(&format!(
            "INSERT INTO package VALUES (1, 'com.a'), (2, 'com.b');
             WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i + 1 FROM ids WHERE i < 1500)
             INSERT INTO path SELECT i, CASE WHEN i % 50 = 0 THEN '/proc/' || i || '/maps'
                    ELSE printf('/storage/emulated/0/%s/IMG_%05d.jpg',
                                CASE i % 3 WHEN 0 THEN 'DCIM' ELSE 'Music' END, 9000 - i) END
               FROM ids;
             WITH RECURSIVE hours(h) AS (VALUES(1) UNION ALL SELECT h + 1 FROM hours WHERE h < 8)
             INSERT INTO access
             SELECT h, 10100 + (id + h) % 2, 1 + (id + h) % 2,
                    CASE WHEN id % 50 = 0 THEN {system} ELSE {storage} END, id,
                    CASE (id + h) % 5 WHEN 0 THEN {MODE_READ} ELSE {MODE_PROBE} END,
                    id % 4, h % 3, h * 3600 + id % 7, h * 3600 + 7 + (id * h) % 50, 0, 0
               FROM hours CROSS JOIN path WHERE (id + h) % 4 != 0;
             INSERT INTO usage_bucket (uid, tier, hour, row_count, detail_bytes, charge_bytes)
             SELECT uid, 1, hour, count(*), 0, 0 FROM access GROUP BY hour, uid;",
            system = Category::System.code(),
            storage = Category::Storage.code(),
        ))
        .unwrap();
    }

    /// The report without looking for its page first.
    fn from_every_row(
        reader: &Reader,
        uids: &[u32],
        filters: &Filters<'_>,
        limit: u32,
        offset: u32,
    ) -> serde_json::Value {
        let conn = reader.connection();
        let (sql, picked) = files_query(conn, uids, filters.since, false, None, None).unwrap();
        let fixed: [&dyn ToSql; 7] = [
            &filters.since,
            &filters.prefix,
            &filters.cats,
            &filters.contains,
            &limit,
            &offset,
            &filters.topic,
        ];
        let params = fixed
            .into_iter()
            .chain(picked.iter().map(|value| value as &dyn ToSql));
        let rows = conn
            .prepare(&sql)
            .unwrap()
            .query_map(params_from_iter(params), |r| {
                file_row(r, &InForce::default())
            })
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        serde_json::to_value(rows).unwrap()
    }

    #[test]
    fn a_page_found_in_the_newest_hours_equals_the_page_of_every_row() {
        let dir = std::env::temp_dir().join(format!("bbd-recent-page-{}", std::process::id()));
        let db = dir.join("bb.db");
        let w = Writer::open(&db).unwrap();
        seed(&Connection::open(&db).unwrap());
        let reader = Reader::open(&db).unwrap();
        let storage = [Category::Storage];
        let mut found = 0;
        for uids in [&[10100][..], &[10101, 10100, 10555]] {
            for (cats, topic, prefix, contains) in [
                (&[][..], None, None, None),
                (&storage, None, None, None),
                (
                    &storage,
                    None,
                    Some("/storage/emulated/0/DCIM/"),
                    Some("img_08"),
                ),
                (&[], Some(crate::topic::OTHER_PROCESSES), None, None),
                (&[], None, None, Some("nowhere")),
            ] {
                for since in [0, 4 * HOUR, 4 * HOUR + 30, 7 * HOUR + 30] {
                    for (limit, offset) in [(1, 0), (50, 0), (50, 95), (50, 1200), (50, 5000)] {
                        let filters = Filters {
                            since,
                            prefix,
                            cats: crate::report::cat_mask(cats),
                            contains,
                            topic,
                        };
                        let page = keys(
                            reader.connection(),
                            uids,
                            &filters,
                            (limit + offset) as usize,
                        );
                        found += usize::from(page.unwrap().is_some());
                        let rows = files(
                            &reader, uids, cats, topic, prefix, contains, since, limit, offset,
                        )
                        .unwrap();
                        assert_eq!(
                            serde_json::to_value(rows).unwrap(),
                            from_every_row(&reader, uids, &filters, limit, offset),
                            "{uids:?} {cats:?} {topic:?} {prefix:?} {contains:?} {since} {limit} {offset}"
                        );
                    }
                }
            }
        }
        assert!(found > 50, "only {found} pages came from the newest hours");
        drop((reader, w));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
