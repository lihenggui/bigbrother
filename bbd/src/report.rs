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

//! Classify stored access records for the app, file and timeline reports.

use std::collections::{HashMap, HashSet};

use rusqlite::{
    Connection, Rows, Statement, ToSql, functions::FunctionFlags, limits::Limit, params,
    params_from_iter, types::Value,
};
use serde::Serialize;

use crate::{
    clock::{self, DAY, HOUR},
    paths,
    record::{Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
    rules,
    store::{HistoryRow, Reader, recorded_rows},
    topic,
};

/// Topics whose records each say something of their own (whether the
/// clipboard was read or written, which sensor was turned on); the timeline
/// lists them for these, where there are a handful per entry.
const SUBJECTS_LISTED: &[&str] = &[topic::CLIPBOARD, topic::SENSORS];

/// The folder counted most; a tie goes to the name that sorts first, so the
/// result is stable.
fn most_common_folder(counts: HashMap<String, u32>) -> Option<String> {
    counts
        .into_iter()
        .max_by(|a, b| a.1.cmp(&b.1).then_with(|| b.0.cmp(&a.0)))
        .map(|(folder, _)| folder)
}

#[derive(Serialize)]
pub struct FileRow {
    pub uid: u32,
    pub pkg: String,
    pub cat: String,
    pub path: String,
    pub mode: Mode,
    pub ok: i64,
    pub fail: i64,
    pub first_ts: i64,
    pub last_ts: i64,
    /// Most entries a single provider query returned; 0 for everything else.
    pub items: i64,
    /// What the record means (see [`topic`]); absent for user files and
    /// provider URIs.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub topic: Option<&'static str>,
    /// When it succeeded and when it failed: bit `i` stands for the `i`-th
    /// hour, or 24 hours, counted back from the current hour, which is the
    /// 0th, and the last bit for everything older. How often something
    /// happens is told by these, not by the number of calls, which depends
    /// on how the app is written.
    pub ok_days: i64,
    pub fail_days: i64,
    pub ok_hours: i64,
    pub fail_hours: i64,
    /// The app's isolation was in force every time, so it got nothing.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub withheld: bool,
    /// When it last succeeded and was not withheld, if not at `last_ts`. In
    /// an hour that ended otherwise, that is a time in the same hour.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub obtained_ts: Option<i64>,
    /// When it was last withheld, if the app got something before that.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub withheld_ts: Option<i64>,
}

/// One app's activity of one kind within one hour: what the timeline lists.
#[derive(Serialize)]
pub struct TimelineRow {
    /// Start of the hour, as unix time.
    pub hour_ts: i64,
    pub uid: u32,
    pub pkg: String,
    pub cat: &'static str,
    /// What the records mean (see [`topic`]); absent for user files and
    /// provider URIs.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub topic: Option<&'static str>,
    /// Distinct paths touched.
    pub paths: i64,
    /// Distinct user files opened successfully; 0 for other categories.
    pub files_read: i64,
    pub ok: i64,
    pub fail: i64,
    /// The mode bits of every access, combined.
    pub modes: Mode,
    /// Most entries a single provider query returned.
    pub items: i64,
    /// For user files, the top-level folder most of them are in: of the
    /// files read, or of everything touched if none was.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folder: Option<String>,
    pub first_ts: i64,
    pub last_ts: i64,
    /// For the topics in `SUBJECTS_LISTED`, each path and its counts, in
    /// path order.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub subjects: Option<Vec<SubjectCount>>,
    /// The app's isolation was in force every time, so it got nothing.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub withheld: bool,
}

/// One path of a timeline entry, and how often it was allowed and refused.
#[derive(Serialize, Debug, PartialEq, Eq)]
pub struct SubjectCount {
    pub path: String,
    pub ok: i64,
    pub fail: i64,
}

/// A page of the timeline.
#[derive(Serialize)]
pub struct Timeline {
    pub entries: Vec<TimelineRow>,
    /// Pass as `before` to read the next page; absent when there is no more.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub next_before: Option<i64>,
}

/// A timeline entry while it is being collected.
#[derive(Default)]
struct TimelineAcc {
    pkg: String,
    /// The ids of the paths touched.
    paths: HashSet<i64>,
    /// How many of them are in each top-level folder, for user files.
    folders_touched: HashMap<String, u32>,
    /// The user files read, and those only read in the isolated storage.
    read: FilesRead,
    read_isolated: FilesRead,
    ok: i64,
    fail: i64,
    modes: Mode,
    items: i64,
    first_ts: i64,
    last_ts: i64,
    /// Path -> (ok, fail), for the topics in `SUBJECTS_LISTED`.
    subjects: std::collections::BTreeMap<String, (i64, i64)>,
    withheld: Requests,
}

/// The files read, and how many are in each top-level folder.
#[derive(Default)]
struct FilesRead {
    ids: HashSet<i64>,
    folders: HashMap<String, u32>,
}

impl FilesRead {
    fn add(&mut self, id: i64, path: &str) {
        if self.ids.insert(id)
            && let Some(folder) = paths::top_level_folder(path)
        {
            count_folder(&mut self.folders, folder);
        }
    }
}

/// Bitmask of category codes for `((1 << access.cat) & ?3) != 0`, or None when unfiltered.
fn cat_mask(cats: &[Category]) -> Option<i64> {
    if cats.is_empty() {
        return None;
    }
    let mut mask = 0i64;
    for cat in cats {
        mask |= 1i64 << cat.code();
    }
    Some(mask)
}

/// The lower bound is always ?1. Only a row crossing it needs its packed
/// second-by-second history. Use the clustered hour key to avoid scanning
/// older days even when a report groups by uid.
///
/// Eviction removes the oldest detail histories first. If detail is gone,
/// last_ts proves one access within the window, but only a uniform outcome
/// can be inferred. A mixed row has no provable outcome in that case.
/// Provider result sizes are hourly maxima, unavailable for split rows: -1
/// stands for some size.
fn access_window(since: i64) -> String {
    access_window_of(since, "access", "access")
}

/// The same for the rows a join with `access` picks: `all` of them, and
/// those of the hour that `since` is in.
fn access_window_of(since: i64, all: &str, first_hour: &str) -> String {
    if since <= 0 {
        return all.into();
    }
    format!(
        "(SELECT access.hour, access.uid, access.pkg_id, access.cat, access.path_id, access.mode,
                 access.ok, access.fail, access.first_ts, access.last_ts, access.items
            FROM {all}
            WHERE access.hour >= ?1 / 3600 AND access.first_ts >= ?1
          UNION ALL
          SELECT hour, uid, pkg_id, cat, path_id, mode,
                 slice_ok(s), slice_fail(s), slice_first(s), slice_last(s), -returned
            FROM (
                WITH sliced AS MATERIALIZED (
                    SELECT access.hour, access.uid, access.pkg_id, access.cat, access.path_id, access.mode,
                           access.items > 0 AS returned,
                           detail_slice(access.hour, d.data, ?1, access.ok, access.fail, access.last_ts) AS s
                      FROM {first_hour}
                      LEFT JOIN detail d
                        ON d.hour = access.hour AND d.uid = access.uid
                       AND d.path_id = access.path_id AND d.mode = access.mode
                     WHERE access.hour = ?1 / 3600 AND access.first_ts < ?1 AND +access.last_ts >= ?1
                )
                SELECT hour, uid, pkg_id, cat, path_id, mode, returned, s
                  FROM sliced
                 WHERE s IS NOT NULL
            )) AS access"
    )
}

// Many paths share a top-level folder. Allocate its name only once.
fn count_folder(counts: &mut HashMap<String, u32>, folder: &str) {
    if let Some(count) = counts.get_mut(folder) {
        *count += 1;
    } else {
        counts.insert(folder.to_owned(), 1);
    }
}

mod app_timeline;
mod apps;
mod recent;
mod search;
mod withheld;

pub use app_timeline::{AppTimelineQuery, DEFAULT_LIMIT, MAX_LIMIT, app_timeline};
pub use apps::apps;
use withheld::{Accesses, Held, HeldRows, InForce, Kept, Requests};

/// Paths, aggregated across hours, most recent first. `uids` and `cats`
/// (any of them), `topic` (or the path itself, for a path without one),
/// `prefix` and `contains` (a substring, ignoring ASCII case) narrow the
/// result when given.
#[allow(clippy::too_many_arguments)]
pub fn files(
    reader: &Reader,
    uids: &[u32],
    cats: &[Category],
    topic: Option<&str>,
    prefix: Option<&str>,
    contains: Option<&str>,
    since: i64,
    limit: u32,
    offset: u32,
) -> anyhow::Result<Vec<FileRow>> {
    reader.require_split_schema()?;
    let conn = reader.connection();
    let in_force = InForce::of(reader);
    in_force.register(conn)?;
    let cats = cat_mask(cats);
    let global = contains.is_some() && since <= 0 && uids.len() != 1;
    if global && topic.is_none() && search::use_page(uids, limit, offset) {
        let filters: [&dyn ToSql; 4] = [&since, &prefix, &cats, &contains];
        if let Some(page) = search::page(conn, uids, filters, limit, offset, &in_force)? {
            return Ok(page);
        }
    }
    // A flush between finding the page and totalling it must not change it.
    let tx = conn.unchecked_transaction()?;
    let page = if global || search::wide(uids) {
        None
    } else {
        let filters = recent::Filters {
            since,
            prefix,
            cats,
            contains,
            topic,
        };
        recent::keys(&tx, uids, &filters, limit.saturating_add(offset) as usize)?
    };
    let (sql, picked) = files_query(&tx, uids, since, global, page.as_deref(), in_force.column())?;
    let mut stmt = tx.prepare(&sql)?;
    let filters: [&dyn ToSql; 7] = [&since, &prefix, &cats, &contains, &limit, &offset, &topic];
    let rows = stmt.query_map(
        params_from_iter(
            filters
                .into_iter()
                .chain(picked.iter().map(|value| value as &dyn ToSql)),
        ),
        |r| file_row(r, &in_force),
    )?;
    Ok(rows.collect::<Result<_, _>>()?)
}

fn file_row(r: &rusqlite::Row<'_>, in_force: &InForce) -> rusqlite::Result<FileRow> {
    let uid = r.get(0)?;
    let path: String = r.get(3)?;
    let cat = Category::from_code(r.get(2)?).unwrap_or(Category::Storage);
    let topic = rules::topic_of(&path);
    let mode = r.get(4)?;
    let last_ts = r.get(8)?;
    let ok_ts: Option<i64> = r.get(14)?;
    let kept = r
        .get_ref(15)?
        .as_blob_or_null()?
        .and_then(HeldRows::from_blob)
        .zip(in_force.items_of(uid, cat, &path, topic, mode))
        .map_or_else(Kept::default, |(held, item)| held.by(item));
    let got = kept.got.or(ok_ts).filter(|_| !kept.every);
    Ok(FileRow {
        uid,
        pkg: r.get(1)?,
        cat: cat.as_str().to_owned(),
        withheld: kept.every,
        obtained_ts: got.filter(|&at| at < last_ts),
        withheld_ts: kept.last.filter(|&at| got.is_some_and(|got| at > got)),
        topic,
        path,
        mode,
        ok: r.get(5)?,
        fail: r.get(6)?,
        first_ts: r.get(7)?,
        last_ts,
        items: r.get(9)?,
        ok_days: r.get(10)?,
        fail_days: r.get(11)?,
        ok_hours: r.get(12)?,
        fail_hours: r.get(13)?,
    })
}

/// The columns of a [`FileRow`] after `items`, aggregated over `access`:
/// on which days and in which hours it succeeded and failed, when it last
/// succeeded, and `held`.
/// Counted by the hour a record is stored in, so that the records of one
/// hour fall on one bit, as they do on the timeline.
fn occasion_columns(held: Option<&str>) -> String {
    let hour = clock::now() / HOUR;
    let occasions = |outcome: &str, hours: i64| {
        format!("bits(CASE WHEN access.{outcome} > 0 THEN ({hour} - access.hour) / {hours} END)")
    };
    [
        occasions("ok", DAY / HOUR),
        occasions("fail", DAY / HOUR),
        occasions("ok", 1),
        occasions("fail", 1),
        "max(CASE WHEN access.ok > 0 THEN access.last_ts END)".to_owned(),
        held.unwrap_or("NULL").to_owned(),
    ]
    .join(", ")
}

fn uid_filter(
    conn: &Connection,
    uids: &[u32],
    fixed: usize,
    column: &str,
) -> anyhow::Result<(String, Vec<Value>)> {
    let max_variables = conn.limit(Limit::SQLITE_LIMIT_VARIABLE_NUMBER)? as usize;
    let uid_slots = max_variables.saturating_sub(fixed);
    let start = fixed + 1;
    let (filter, params) = match uids {
        [] => (String::new(), Vec::new()),
        [uid] => (format!("AND {column} = ?{start}"), vec![Value::from(*uid)]),
        uids if uids.len() <= uid_slots => {
            let placeholders = (start..start + uids.len())
                .map(|index| format!("?{index}"))
                .collect::<Vec<_>>()
                .join(", ");
            (
                format!("AND {column} IN ({placeholders})"),
                uids.iter().copied().map(Value::from).collect(),
            )
        }
        // Keep a single global sort and pagination even for larger UID lists.
        uids => (
            format!("AND {column} IN (SELECT value FROM json_each(?{start}))"),
            vec![Value::from(serde_json::to_string(uids)?)],
        ),
    };
    Ok((filter, params))
}

/// `topic_key(path)`: the topic of a path, or the path itself if it has none.
fn register_topic_key(conn: &Connection) -> rusqlite::Result<()> {
    conn.create_scalar_function(
        "topic_key",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| {
            let path = ctx.get_raw(0).as_str()?;
            Ok(rules::topic_of(path).unwrap_or(path).to_owned())
        },
    )
}

/// The query, and its parameters from `?8` on. `page` limits it to these
/// keys, which must include every one the page can show.
fn files_query(
    conn: &Connection,
    uids: &[u32],
    since: i64,
    global: bool,
    page: Option<&[recent::Key]>,
    held: Option<&str>,
) -> anyhow::Result<(String, Vec<Value>)> {
    register_topic_key(conn)?;
    // A report on all apps, or a broad search that could not fill its page
    // from recent rows, should scan the table once. Disqualify the secondary
    // indexes in GROUP BY as well as WHERE or SQLite still walks one of them
    // for ordering.
    let scan = since <= 0 && (uids.is_empty() || (global && search::wide(uids)));
    let uid = if scan { "+access.uid" } else { "access.uid" };
    let path_id = if scan {
        "+access.path_id"
    } else {
        "access.path_id"
    };
    let (source, filter, params) = if let Some(keys) = page {
        let keys = Value::from(serde_json::to_string(keys)?);
        let rows = recent::ROWS_OF_KEYS;
        (
            access_window_of(since, rows, rows),
            String::new(),
            vec![keys],
        )
    } else if global || uids.is_empty() {
        // A search over a few apps looks up the rows of the matching paths.
        let (filter, params) = uid_filter(conn, uids, 7, uid)?;
        (access_window(since), filter, params)
    } else {
        let (picked, params) = uid_filter(conn, uids, 7, "uid")?;
        let since_hour = since.div_euclid(HOUR);
        let source = access_window_of(
            since,
            &recorded_rows(&format!("hour >= {since_hour} {picked}")),
            &recorded_rows(&format!("hour = {since_hour} {picked}")),
        );
        (source, String::new(), params)
    };
    let occasions = occasion_columns(held);
    // Global searches compare each interned path once. Use a zero limit
    // for a miss: an EXISTS predicate alone still visits the access index.
    // Narrow windows and individual apps start with their indexed rows.
    let (matches, path, join, text, limit) = if global {
        (
            search::MATCHES,
            "(SELECT path FROM path WHERE id = access.path_id)",
            "",
            if scan {
                "AND +access.path_id IN (SELECT id FROM matches)"
            } else {
                "AND access.path_id IN (SELECT id FROM matches)"
            },
            "CASE WHEN EXISTS (SELECT 1 FROM matches) THEN ?5 ELSE 0 END",
        )
    } else {
        (
            "",
            "path.path",
            "JOIN path ON path.id = access.path_id",
            "AND (?2 IS NULL OR substr(path.path, 1, length(?2)) = ?2)
             AND (?4 IS NULL OR instr(lower(path.path), lower(?4)) > 0)",
            "?5",
        )
    };
    let sql = format!(
        "{matches} SELECT access.uid, max(pkg.name), access.cat, {path} AS name, access.mode,
                sum(access.ok), sum(access.fail), min(access.first_ts), max(access.last_ts),
                max(0, max(access.items)), {occasions}
             FROM {source} CROSS JOIN package pkg ON pkg.id = access.pkg_id {join}
             WHERE +access.last_ts >= ?1
               AND (?3 IS NULL OR ((1 << access.cat) & ?3) != 0)
               AND (?7 IS NULL OR topic_key({path}) = ?7)
               {text} {filter}
             GROUP BY {uid}, {path_id}, access.mode
             ORDER BY max(access.last_ts) DESC, name, access.uid, access.mode
             LIMIT {limit} OFFSET ?6"
    );
    Ok((sql, params))
}

/// When one app touched the `paths`, most recent first.
pub fn history(
    reader: &Reader,
    uid: u32,
    paths: &[String],
    since: i64,
    isolated: Option<bool>,
) -> anyhow::Result<Vec<HistoryRow>> {
    let mut rows = reader.history_of(uid, paths, since, isolated)?;
    let in_force = InForce::of(reader);
    if in_force.covers(uid) {
        for row in &mut rows {
            // The history of a single path does not name it.
            let Some(path) = row.path.as_ref().or(paths.first()) else {
                continue;
            };
            let kept = in_force.during(&Accesses {
                uid,
                cat: row.cat,
                ok: row.ok,
                items: row.items,
                first_ts: row.ts,
                last_ts: row.ts,
            });
            row.withheld = in_force
                .items_of(uid, row.cat, path, rules::topic_of(path), row.mode)
                .is_some_and(|items| kept & items != 0);
        }
    }
    Ok(rows)
}

/// Each app's activity per hour and kind (category and topic), most
/// recent hour first, for hours that start before `before` and end after
/// `since`. Records are read an hour at a time, up to and including the
/// hour that reaches `limit`, so an hour is never split across pages.
pub fn timeline(
    reader: &Reader,
    since: i64,
    before: i64,
    limit: usize,
) -> anyhow::Result<Timeline> {
    reader.require_split_schema()?;
    // Read the whole page from one snapshot, even if the daemon flushes meanwhile.
    let tx = reader.connection().unchecked_transaction()?;
    let oldest: Option<i64> = tx.query_row(
        "SELECT min(hour) FROM access WHERE last_ts >= ?1",
        params![since],
        |r| r.get(0),
    )?;
    let Some(oldest) = oldest else {
        return Ok(Timeline {
            entries: Vec::new(),
            next_before: None,
        });
    };
    let in_force = InForce::of(reader);
    let since_hour = since.div_euclid(3600);
    let floor = oldest.max(since_hour);
    // Hours whose start is before `before`.
    let mut end = (before - 1).div_euclid(3600) + 1;
    let mut entries = Vec::new();
    let timeline_sql = |source: &str| {
        format!(
            "SELECT access.uid, pkg.name, access.cat, path.path, access.mode,
                    access.ok, access.fail, access.first_ts, access.last_ts, access.items,
                    access.path_id
                 FROM {source}
                 CROSS JOIN package pkg ON pkg.id = access.pkg_id
                 JOIN path ON path.id = access.path_id
                 WHERE access.hour = ?2 AND access.last_ts >= ?1"
        )
    };
    let mut direct_stmt = tx.prepare(&timeline_sql("access"))?;
    let mut clipped_stmt = None;
    // After a clock jump, years can lie between two recorded hours.
    let mut newest_stmt = tx.prepare("SELECT max(hour) FROM access WHERE hour < ?1")?;
    while end > floor {
        let newest: Option<i64> = newest_stmt.query_row(params![end], |r| r.get(0))?;
        let Some(hour) = newest.filter(|&hour| hour >= floor) else {
            break;
        };
        let stmt = if since > 0 && hour == since_hour {
            match clipped_stmt {
                Some(ref mut s) => s,
                None => clipped_stmt.insert(tx.prepare(&timeline_sql(&access_window(since)))?),
            }
        } else {
            &mut direct_stmt
        };
        entries.extend(timeline_rows(stmt, hour, since, &in_force)?);
        end = hour;
        if entries.len() >= limit && end > floor {
            return Ok(Timeline {
                entries,
                next_before: Some(end * 3600),
            });
        }
    }
    Ok(Timeline {
        entries,
        next_before: None,
    })
}

fn timeline_rows(
    stmt: &mut Statement<'_>,
    hour: i64,
    since: i64,
    in_force: &InForce,
) -> anyhow::Result<Vec<TimelineRow>> {
    let mut rows = stmt.query(params![since, hour])?;
    let mut entries: Vec<TimelineRow> = group_kinds(&mut rows, in_force)?
        .into_iter()
        .map(|((uid, cat, topic), acc)| {
            // What was only looked for says nothing about the files read.
            let withheld = if acc.read.ids.is_empty() {
                !acc.read_isolated.ids.is_empty() || acc.withheld.withheld()
            } else {
                false
            };
            let read = if withheld {
                acc.read_isolated
            } else {
                acc.read
            };
            let folder = most_common_folder(if read.ids.is_empty() {
                acc.folders_touched
            } else {
                read.folders
            });
            TimelineRow {
                hour_ts: hour * 3600,
                uid,
                pkg: acc.pkg,
                cat: cat.as_str(),
                topic,
                paths: acc.paths.len() as i64,
                files_read: read.ids.len() as i64,
                ok: acc.ok,
                fail: acc.fail,
                modes: acc.modes,
                items: acc.items,
                folder,
                first_ts: acc.first_ts,
                last_ts: acc.last_ts,
                subjects: topic
                    .is_some_and(|topic| SUBJECTS_LISTED.contains(&topic))
                    .then(|| {
                        acc.subjects
                            .into_iter()
                            .map(|(path, (ok, fail))| SubjectCount { path, ok, fail })
                            .collect()
                    }),
                withheld,
            }
        })
        .collect();
    // Most recent activity first, with a fixed order for ties so pages
    // are stable.
    entries.sort_by(|a, b| {
        b.last_ts
            .cmp(&a.last_ts)
            .then_with(|| a.uid.cmp(&b.uid))
            .then_with(|| a.cat.cmp(b.cat))
            .then_with(|| a.topic.cmp(&b.topic))
    });
    Ok(entries)
}

type KindGroups = HashMap<(u32, Category, Option<&'static str>), TimelineAcc>;

fn group_kinds(rows: &mut Rows<'_>, in_force: &InForce) -> rusqlite::Result<KindGroups> {
    let mut found: KindGroups = HashMap::new();
    while let Some(row) = rows.next()? {
        let uid = row.get(0)?;
        let pkg = row.get_ref(1)?.as_str()?;
        let cat = Category::from_code(row.get(2)?).unwrap_or(Category::Storage);
        let path = row.get_ref(3)?.as_str()?;
        let (mode, ok, fail, first_ts, last_ts, items): (Mode, i64, i64, i64, i64, i64) = (
            row.get(4)?,
            row.get(5)?,
            row.get(6)?,
            row.get(7)?,
            row.get(8)?,
            row.get(9)?,
        );
        let path_id: i64 = row.get(10)?;
        let topic = rules::topic_of(path);
        let acc = found
            .entry((uid, cat, topic))
            .or_insert_with(|| TimelineAcc {
                first_ts,
                last_ts,
                ..TimelineAcc::default()
            });
        // Pick a deterministic representative package regardless of path_id scan order,
        // matching `max(pkg)` in `apps` and `files`.
        if pkg > acc.pkg.as_str() {
            pkg.clone_into(&mut acc.pkg);
        }
        if acc.paths.insert(path_id)
            && cat == Category::Storage
            && let Some(folder) = paths::top_level_folder(path)
        {
            count_folder(&mut acc.folders_touched, folder);
        }
        if topic.is_some_and(|topic| SUBJECTS_LISTED.contains(&topic)) {
            let counts = acc.subjects.entry(path.to_owned()).or_default();
            counts.0 += ok;
            counts.1 += fail;
        }
        if let Some(kept) = in_force.items_of(uid, cat, path, topic, mode) {
            let held = in_force.during(&Accesses {
                uid,
                cat,
                ok,
                items,
                first_ts,
                last_ts,
            });
            let withheld = held & kept != 0;
            acc.withheld.add(withheld, ok > 0);
            if cat == Category::Storage
                && ok > 0
                && mode & NOT_FILE_OPEN == 0
                && mode & FILE_OPEN != 0
            {
                let read = if withheld {
                    &mut acc.read_isolated
                } else {
                    &mut acc.read
                };
                read.add(path_id, path);
            }
        }
        acc.ok += ok;
        acc.fail += fail;
        acc.modes |= mode;
        acc.items = acc.items.max(items);
        acc.first_ts = acc.first_ts.min(first_ts);
        acc.last_ts = acc.last_ts.max(last_ts);
    }
    Ok(found)
}

#[cfg(test)]
mod tests;
