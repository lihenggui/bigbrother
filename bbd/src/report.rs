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

use std::collections::HashMap;

use rusqlite::{
    Connection, OptionalExtension as _, Rows, Statement, ToSql, functions::FunctionFlags,
    limits::Limit, params, params_from_iter, types::Value,
};
use serde::Serialize;

use crate::{
    clock::{self, DAY, HOUR},
    paths,
    record::{ASKED, Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
    rules,
    store::Reader,
    topic,
};

/// How many of an app's folders the per-app summary names.
const TOP_FOLDERS: usize = 3;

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

#[derive(Default, Serialize)]
pub struct AppRow {
    pub uid: u32,
    pub pkg: String,
    /// Distinct paths touched, per category.
    pub storage: i64,
    pub device: i64,
    pub system: i64,
    pub process: i64,
    pub provider: i64,
    pub network: i64,
    pub command: i64,
    pub personal: i64,
    pub service: i64,
    pub permission: i64,
    /// Files on shared storage the app opened successfully: what it actually
    /// read or wrote, as opposed to looked for or was refused.
    pub files_read: i64,
    /// Files on shared storage it found without opening them: what it
    /// looked for and was there.
    pub files_found: i64,
    /// Top-level shared-storage folders of the files it read (of everything
    /// it touched, if it read none), most-touched first, limited to
    /// `TOP_FOLDERS`.
    pub folders: Vec<String>,
    /// How many top-level folders it touched in total.
    pub folder_count: usize,
    /// Topics (see [`topic`]) of everything it did other than touch
    /// user files, sorted.
    pub topics: Vec<&'static str>,
    /// Those of `topics` it obtained: those it succeeded in at least once,
    /// and those it only asked for (a binder call, a connection) unless it
    /// was refused that topic.
    pub obtained: Vec<&'static str>,
    pub ok: i64,
    pub fail: i64,
    pub last_ts: i64,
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
    /// The ids of the paths touched, and of the user files read.
    paths: std::collections::HashSet<i64>,
    read: std::collections::HashSet<i64>,
    /// How many of either are in each top-level folder, for user files.
    folders_touched: HashMap<String, u32>,
    folders_read: HashMap<String, u32>,
    ok: i64,
    fail: i64,
    modes: Mode,
    items: i64,
    first_ts: i64,
    last_ts: i64,
    /// Path -> (ok, fail), for the topics in `SUBJECTS_LISTED`.
    subjects: std::collections::BTreeMap<String, (i64, i64)>,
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
/// Provider result sizes are hourly maxima, unavailable for split rows.
fn access_window(since: i64) -> String {
    access_window_for(since, "")
}

fn access_window_for(since: i64, uid_clause: &str) -> String {
    if since <= 0 {
        return "access".into();
    }
    format!(
        "(SELECT access.hour, access.uid, access.pkg_id, access.cat, access.path_id, access.mode,
                 access.ok, access.fail, access.first_ts, access.last_ts, access.items
            FROM access
            WHERE access.hour >= ?1 / 3600 AND access.first_ts >= ?1 {uid_clause}
          UNION ALL
          SELECT hour, uid, pkg_id, cat, path_id, mode,
                 slice_ok(s), slice_fail(s), slice_first(s), slice_last(s), 0
            FROM (
                WITH sliced AS MATERIALIZED (
                    SELECT access.hour, access.uid, access.pkg_id, access.cat, access.path_id, access.mode,
                           detail_slice(access.hour, d.data, ?1, access.ok, access.fail, access.last_ts) AS s
                      FROM access
                      LEFT JOIN detail d
                        ON d.hour = access.hour AND d.uid = access.uid
                       AND d.path_id = access.path_id AND d.mode = access.mode
                     WHERE access.hour = ?1 / 3600 AND access.first_ts < ?1 AND access.last_ts >= ?1 {uid_clause}
                )
                SELECT hour, uid, pkg_id, cat, path_id, mode, s
                  FROM sliced
                 WHERE s IS NOT NULL
            )) AS access"
    )
}

fn app_rows_sql(since: i64) -> String {
    crate::store::summary::grouped(&access_window(since), "package")
}

/// One row per uid, most recently active first.
pub fn apps(reader: &Reader, since: i64) -> anyhow::Result<Vec<AppRow>> {
    reader.require_split_schema()?;
    if since == 0
        && let Some(apps) = reader.cached_apps(|rows| collect_apps(reader, rows))
    {
        return Ok(apps);
    }
    let mut stmt = reader.connection().prepare(&app_rows_sql(since))?;
    let mut rows = stmt.query(params![since, NOT_FILE_OPEN, FILE_OPEN, ASKED])?;
    collect_apps(reader, &mut rows)
}

fn collect_apps(reader: &Reader, rows: &mut Rows<'_>) -> anyhow::Result<Vec<AppRow>> {
    let mut lookup = reader
        .connection()
        .prepare("SELECT path FROM path WHERE id = ?1")?;
    let mut path = SummaryPath::default();
    let mut summaries = HashMap::<u32, AppSummary>::new();
    while let Some(row) = rows.next()? {
        let uid: u32 = row.get(0)?;
        let cat = Category::from_code(row.get::<_, u8>(2)?);
        if cat != Some(Category::Provider) {
            path.load(&mut lookup, row.get(3)?)?;
        }
        summaries
            .entry(uid)
            .or_default()
            .add(uid, row, cat, &path)?;
    }
    let mut apps: Vec<_> = summaries.into_values().map(AppSummary::finish).collect();
    apps.sort_unstable_by_key(|app| (std::cmp::Reverse(app.last_ts), app.uid));
    Ok(apps)
}

/// Apps often share a path. Classify only the current path
/// while the access statement holds its read snapshot.
#[derive(Default)]
struct SummaryPath {
    id: Option<i64>,
    folder: Option<String>,
    topic: Option<&'static str>,
}

impl SummaryPath {
    fn load(&mut self, lookup: &mut Statement<'_>, id: i64) -> rusqlite::Result<()> {
        if self.id != Some(id) {
            let name = lookup
                .query_row([id], |r| r.get::<_, String>(0))
                .optional()?;
            self.id = Some(id);
            self.folder = name
                .as_deref()
                .and_then(paths::top_level_folder)
                .map(str::to_owned);
            self.topic = name.as_deref().and_then(rules::topic_of);
        }
        Ok(())
    }
}

#[derive(Default)]
struct AppSummary {
    app: AppRow,
    read: HashMap<String, u32>,
    touched: HashMap<String, u32>,
    topics: std::collections::BTreeSet<&'static str>,
    /// Topics with a success the system reported.
    obtained: std::collections::BTreeSet<&'static str>,
    /// Topics the app only asked for, and those it was refused.
    asked: std::collections::BTreeSet<&'static str>,
    refused: std::collections::BTreeSet<&'static str>,
}

// Many paths share a top-level folder. Allocate its name only once.
fn count_folder(counts: &mut HashMap<String, u32>, folder: &str) {
    if let Some(count) = counts.get_mut(folder) {
        *count += 1;
    } else {
        counts.insert(folder.to_owned(), 1);
    }
}

impl AppSummary {
    fn add(
        &mut self,
        uid: u32,
        row: &rusqlite::Row<'_>,
        cat: Option<Category>,
        path: &SummaryPath,
    ) -> anyhow::Result<()> {
        let app = &mut self.app;
        app.uid = uid;
        let pkg = row.get_ref(1)?.as_str()?;
        if pkg > app.pkg.as_str() {
            pkg.clone_into(&mut app.pkg);
        }
        let ok = row.get::<_, i64>(5)?;
        let fail = row.get::<_, i64>(6)?;
        app.ok += ok;
        app.fail += fail;
        app.last_ts = app.last_ts.max(row.get(7)?);
        match cat {
            Some(Category::Storage) => {
                app.storage += 1;
                let opened: bool = row.get(4)?;
                app.files_read += i64::from(opened);
                app.files_found += i64::from(!opened && ok > 0);
                if let Some(folder) = path.folder.as_deref() {
                    count_folder(&mut self.touched, folder);
                    if opened {
                        count_folder(&mut self.read, folder);
                    }
                }
                return Ok(());
            }
            Some(Category::Provider) => {
                app.provider += 1;
                return Ok(());
            }
            Some(Category::Device) => app.device += 1,
            Some(Category::System) => app.system += 1,
            Some(Category::Process) => app.process += 1,
            Some(Category::Network) => app.network += 1,
            Some(Category::Command) => app.command += 1,
            Some(Category::Personal) => app.personal += 1,
            Some(Category::Service) => app.service += 1,
            Some(Category::Permission) => app.permission += 1,
            None => {}
        }
        if let Some(topic) = path.topic {
            self.topics.insert(topic);
            if row.get(8)? {
                self.obtained.insert(topic);
            } else if ok > 0 {
                self.asked.insert(topic);
            }
            if fail > 0 {
                self.refused.insert(topic);
            }
        }
        Ok(())
    }

    fn finish(mut self) -> AppRow {
        // Prefer folders of successful opens, then those merely touched.
        let folders = if self.read.is_empty() {
            self.touched
        } else {
            self.read
        };
        self.app.folder_count = folders.len();
        let mut ranked: Vec<_> = folders.into_iter().collect();
        ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        self.app.folders = ranked
            .into_iter()
            .take(TOP_FOLDERS)
            .map(|(name, _)| name)
            .collect();
        self.app.topics = self.topics.into_iter().collect();
        // What an app asked for counts as obtained unless the system refused
        // it that kind of data, as it reports for the clipboard or the
        // location; most requests have no other record to tell.
        let mut obtained = self.obtained;
        obtained.extend(self.asked.difference(&self.refused));
        self.app.obtained = obtained.into_iter().collect();
        self.app
    }
}

mod app_timeline;
mod search;

pub use app_timeline::{AppTimelineQuery, DEFAULT_LIMIT, MAX_LIMIT, app_timeline};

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
    let cats = cat_mask(cats);
    let global = contains.is_some() && since <= 0 && uids.len() != 1;
    if global && topic.is_none() && search::use_page(uids, limit, offset) {
        let filters: [&dyn ToSql; 4] = [&since, &prefix, &cats, &contains];
        if let Some(page) = search::page(conn, uids, filters, limit, offset)? {
            return Ok(page);
        }
    }
    let (sql, uid_params) = files_query(conn, uids, since, global)?;
    let mut stmt = conn.prepare(&sql)?;
    let filters: [&dyn ToSql; 7] = [&since, &prefix, &cats, &contains, &limit, &offset, &topic];
    let rows = stmt.query_map(
        params_from_iter(
            filters
                .into_iter()
                .chain(uid_params.iter().map(|uid| uid as &dyn ToSql)),
        ),
        file_row,
    )?;
    Ok(rows.collect::<Result<_, _>>()?)
}

fn file_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<FileRow> {
    let path: String = r.get(3)?;
    let cat_code: u8 = r.get(2)?;
    Ok(FileRow {
        uid: r.get(0)?,
        pkg: r.get(1)?,
        cat: Category::from_code(cat_code)
            .map_or("storage", Category::as_str)
            .to_owned(),
        topic: rules::topic_of(&path),
        path,
        mode: r.get(4)?,
        ok: r.get(5)?,
        fail: r.get(6)?,
        first_ts: r.get(7)?,
        last_ts: r.get(8)?,
        items: r.get(9)?,
        ok_days: r.get(10)?,
        fail_days: r.get(11)?,
        ok_hours: r.get(12)?,
        fail_hours: r.get(13)?,
    })
}

/// The columns of a [`FileRow`] after `items`, aggregated over `access`:
/// on which days and in which hours it succeeded and failed. Counted by
/// the hour a record is stored in, so that the records of one hour fall on
/// one bit, as they do on the timeline.
fn occasion_columns() -> String {
    let hour = clock::now() / HOUR;
    let occasions = |outcome: &str, hours: i64| {
        format!("bits(CASE WHEN access.{outcome} > 0 THEN ({hour} - access.hour) / {hours} END)")
    };
    [
        occasions("ok", DAY / HOUR),
        occasions("fail", DAY / HOUR),
        occasions("ok", 1),
        occasions("fail", 1),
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

fn files_query(
    conn: &Connection,
    uids: &[u32],
    since: i64,
    global: bool,
) -> anyhow::Result<(String, Vec<Value>)> {
    // The topic of a path, or the path itself if it has none.
    conn.create_scalar_function(
        "topic_key",
        1,
        FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
        |ctx| {
            let path = ctx.get_raw(0).as_str()?;
            Ok(rules::topic_of(path).unwrap_or(path).to_owned())
        },
    )?;
    // A broad search that could not fill its page from recent rows should
    // scan the table once. Disqualify the secondary indexes in GROUP BY
    // as well as WHERE or SQLite still walks access_uid_last for ordering.
    let scan = global && search::wide(uids);
    let uid = if scan { "+access.uid" } else { "access.uid" };
    let path_id = if scan {
        "+access.path_id"
    } else {
        "access.path_id"
    };
    let last = if scan {
        "+access.last_ts"
    } else {
        "access.last_ts"
    };
    let (filter, params) = uid_filter(conn, uids, 7, uid)?;
    let (inner_uid_filter, _) = if !scan && since > 0 && !uids.is_empty() {
        uid_filter(conn, uids, 7, "access.uid")?
    } else {
        (String::new(), Vec::new())
    };
    let occasions = occasion_columns();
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
                max(access.items), {occasions}
             FROM {} CROSS JOIN package pkg ON pkg.id = access.pkg_id {join}
             WHERE {last} >= ?1
               AND (?3 IS NULL OR ((1 << access.cat) & ?3) != 0)
               AND (?7 IS NULL OR topic_key({path}) = ?7)
               {text} {filter}
             GROUP BY {uid}, {path_id}, access.mode
             ORDER BY max(access.last_ts) DESC, name, access.uid, access.mode
             LIMIT {limit} OFFSET ?6",
        access_window_for(since, &inner_uid_filter),
    );
    Ok((sql, params))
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
        entries.extend(timeline_rows(stmt, hour, since)?);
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
) -> anyhow::Result<Vec<TimelineRow>> {
    let mut rows = stmt.query(params![since, hour])?;
    let mut entries: Vec<TimelineRow> = group_kinds(&mut rows)?
        .into_iter()
        .map(|((uid, cat, topic), acc)| {
            let folder = most_common_folder(if acc.read.is_empty() {
                acc.folders_touched
            } else {
                acc.folders_read
            });
            TimelineRow {
                hour_ts: hour * 3600,
                uid,
                pkg: acc.pkg,
                cat: cat.as_str(),
                topic,
                paths: acc.paths.len() as i64,
                files_read: acc.read.len() as i64,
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

fn group_kinds(rows: &mut Rows<'_>) -> rusqlite::Result<KindGroups> {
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
        let first_touch = acc.paths.insert(path_id);
        if cat == Category::Storage {
            let opened = ok > 0 && mode & NOT_FILE_OPEN == 0 && mode & FILE_OPEN != 0;
            let first_read = opened && acc.read.insert(path_id);
            if (first_touch || first_read)
                && let Some(folder) = paths::top_level_folder(path)
            {
                if first_touch {
                    count_folder(&mut acc.folders_touched, folder);
                }
                if first_read {
                    count_folder(&mut acc.folders_read, folder);
                }
            }
        }
        if topic.is_some_and(|topic| SUBJECTS_LISTED.contains(&topic)) {
            let counts = acc.subjects.entry(path.to_owned()).or_default();
            counts.0 += ok;
            counts.1 += fail;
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
