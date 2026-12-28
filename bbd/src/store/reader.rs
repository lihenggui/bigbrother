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

use std::{collections::HashMap, path::Path};

use anyhow::Context as _;
use rusqlite::{
    Connection, OpenFlags, OptionalExtension as _,
    functions::{Aggregate, Context, FunctionFlags},
    params,
};
use serde::Serialize;

use crate::{
    clock::HOUR,
    record::{Category, MODE_ISOLATED, Mode, is_high_rate},
};

use super::{
    detail::{self, SliceSummary},
    held::HeldSpan,
    schema::{SCHEMA_VERSION, has_schema, require_schema},
    screen::BOOT_ID_META,
};

/// Most entries returned for one path's history.
const HISTORY_LIMIT: u32 = 2000;

/// The highest bit [`Bits`] sets, which also stands for every larger number.
const LAST_BIT: i64 = 62;

/// `bits(n)`: the union of bit `n` of every row, `n` in 0 to [`LAST_BIT`]
/// and a larger one counted as the last; rows without `n` add nothing. A
/// set of small numbers in one integer, gathered without the temporary
/// table `sum(DISTINCT 1 << n)` builds for each group.
struct Bits;

impl Aggregate<i64, i64> for Bits {
    fn init(&self, _: &mut Context<'_>) -> rusqlite::Result<i64> {
        Ok(0)
    }

    fn step(&self, ctx: &mut Context<'_>, bits: &mut i64) -> rusqlite::Result<()> {
        if let Some(n) = ctx.get::<Option<i64>>(0)? {
            *bits |= 1 << n.clamp(0, LAST_BIT);
        }
        Ok(())
    }

    fn finalize(&self, _: &mut Context<'_>, bits: Option<i64>) -> rusqlite::Result<i64> {
        Ok(bits.unwrap_or(0))
    }
}

/// Most sensor sessions returned for one app.
const SENSOR_SESSIONS_LIMIT: u32 = 2000;

/// One entry in a path's history: an access, or several in the same second.
#[derive(Serialize)]
pub struct HistoryRow {
    pub ts: i64,
    pub mode: Mode,
    pub ok: i64,
    pub fail: i64,
    /// Which path it is of, when the histories of several are merged.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    /// The app's isolation was in force, so it got nothing.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub withheld: bool,
    #[serde(skip)]
    pub cat: Category,
    /// Most entries a query of the same hour returned, or -1 if not known
    /// how many.
    #[serde(skip)]
    pub items: i64,
}

/// One period an app had a sensor on, as `bbd sensors` prints it.
#[derive(Serialize, Debug, PartialEq)]
pub struct SensorSessionRow {
    /// The sensor's type (`android.sensor.accelerometer`); empty if it could
    /// not be identified.
    pub sensor: String,
    /// Whether the rate asked for is high (see `crate::record::HIGH_RATE_PERIOD_NS`).
    pub high_rate: bool,
    /// The sampling period asked for, 0 for the fastest the sensor has.
    /// Absent for sensors that report on change or once, or that could not
    /// be identified, for which a rate means nothing.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub period_ns: Option<i64>,
    /// The same as a rate; absent with `period_ns`, or when it is 0.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rate_hz: Option<f64>,
    pub start_ts: i64,
    /// `null` while the sensor is on.
    pub end_ts: Option<i64>,
}

#[derive(Serialize)]
pub struct Stats {
    pub rows: i64,
    pub apps: i64,
    pub oldest_ts: Option<i64>,
    pub newest_ts: Option<i64>,
}

/// SQL for the `access` rows of the apps and hours that `picked`, a
/// condition on `uid` and `hour`, selects. The rows are stored by hour and
/// then by app, so reading those of one app takes the hours it has any in.
pub fn recorded_rows(picked: &str) -> String {
    format!(
        "(SELECT DISTINCT uid, hour FROM usage_bucket WHERE {picked}) AS recorded
         CROSS JOIN access ON access.hour = recorded.hour AND access.uid = recorded.uid"
    )
}

pub struct Reader {
    conn: Connection,
    held: Vec<HeldSpan>,
}

impl Reader {
    /// Open the telemetry database (`bb.db`) read-only.
    pub fn open(path: &Path) -> anyhow::Result<Self> {
        // Without NO_MUTEX SQLite takes a lock for every column a report reads.
        // One thread at a time uses a connection: the type is not `Sync`.
        let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let conn = Connection::open_with_flags(path, flags)
            .with_context(|| format!("opening {} (has the daemon run yet?)", path.display()))?;
        if !has_schema(&conn)? {
            anyhow::bail!(
                "{} has no records yet (has the daemon run yet?)",
                path.display()
            );
        }
        conn.create_aggregate_function(
            "bits",
            1,
            FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
            Bits,
        )?;
        register_detail_functions(&conn)?;
        Ok(Self {
            conn,
            held: Vec::new(),
        })
    }

    /// Reports tell by `held`, when what was in force for the apps, which
    /// requests got nothing.
    pub fn with_held(mut self, held: Vec<HeldSpan>) -> Self {
        self.held = held;
        self
    }

    pub(crate) fn held(&self) -> &[HeldSpan] {
        &self.held
    }

    /// Reports use the read-only, schema-checked telemetry connection.
    pub(crate) fn connection(&self) -> &Connection {
        &self.conn
    }

    /// Reports using the v18 telemetry layout need `SCHEMA_VERSION`.
    pub(crate) fn require_split_schema(&self) -> anyhow::Result<()> {
        require_schema(&self.conn, SCHEMA_VERSION)
    }

    /// When one app touched one path, most recent first.
    #[cfg(test)]
    pub fn history(&self, uid: u32, path: &str, since: i64) -> anyhow::Result<Vec<HistoryRow>> {
        self.history_of(uid, &[path.to_owned()], since, None)
    }

    /// Apply the source filter before either limit so a busy isolated
    /// process cannot push all of the app's own observations off the page.
    pub fn history_of(
        &self,
        uid: u32,
        paths: &[String],
        since: i64,
        isolated: Option<bool>,
    ) -> anyhow::Result<Vec<HistoryRow>> {
        self.require_split_schema()?;
        let min_hour = since.div_euclid(HOUR);
        let mut path_stmt = self
            .connection()
            .prepare_cached("SELECT id FROM path WHERE path = ?1")?;
        let mut stmt = self.connection().prepare_cached(
            "SELECT a.hour, a.mode, a.ok, a.fail, a.first_ts, a.implicit, d.data,
                    a.cat, a.items
             FROM access a
             LEFT JOIN detail d
               ON d.hour = a.hour AND d.uid = a.uid
              AND d.path_id = a.path_id AND d.mode = a.mode
             WHERE a.path_id = ?1
               AND a.uid = ?2
               AND a.hour >= ?3
               AND (?4 IS NULL OR ((a.mode & ?5) != 0) = ?4)
             ORDER BY a.hour DESC, a.mode DESC",
        )?;
        let mut rows = Vec::new();
        for path in paths {
            let Some(path_id): Option<i64> =
                path_stmt.query_row([path], |r| r.get(0)).optional()?
            else {
                continue;
            };
            let named = (paths.len() > 1).then_some(path);
            let mut per_path = Vec::new();
            let mut prev_hour: Option<i64> = None;
            let mut query_rows =
                stmt.query(params![path_id, uid, min_hour, isolated, MODE_ISOLATED])?;
            while let Some(r) = query_rows.next()? {
                let hour: i64 = r.get(0)?;
                if prev_hour.is_some_and(|prev| prev != hour)
                    && per_path.len() >= HISTORY_LIMIT as usize
                {
                    break;
                }
                prev_hour = Some(hour);
                let mode: Mode = r.get(1)?;
                let ok: i64 = r.get(2)?;
                let fail: i64 = r.get(3)?;
                let first_ts: i64 = r.get(4)?;
                let implicit = r.get::<_, i64>(5)? != 0;
                let cat = Category::from_code(r.get(7)?).unwrap_or(Category::Storage);
                let items: i64 = r.get(8)?;
                let row = |ts, ok, fail| HistoryRow {
                    ts,
                    mode,
                    ok,
                    fail,
                    path: named.cloned(),
                    withheld: false,
                    cat,
                    items,
                };
                if implicit {
                    if first_ts >= since {
                        per_path.push(row(first_ts, ok, fail));
                    }
                } else if let Some(blob) = r.get::<_, Option<Vec<u8>>>(6)? {
                    for obs in detail::decode_range(hour, &blob, since, i64::MAX)? {
                        per_path.push(row(obs.ts, obs.ok, obs.fail));
                    }
                }
            }
            per_path.sort_by_key(|row| (std::cmp::Reverse(row.ts), row.mode));
            per_path.truncate(HISTORY_LIMIT as usize);
            rows.extend(per_path);
        }
        rows.sort_by_key(|row| std::cmp::Reverse(row.ts));
        rows.truncate(HISTORY_LIMIT as usize);
        Ok(rows)
    }

    /// The periods one app had sensors on that overlap the time from
    /// `since`, most recent start first.
    pub fn sensor_sessions(&self, uid: u32, since: i64) -> anyhow::Result<Vec<SensorSessionRow>> {
        let mut stmt = self.connection().prepare(
            "SELECT sensor, continuous, period_ns, start_ts, end_ts FROM sensor_session
             WHERE uid = ?1 AND (end_ts IS NULL OR end_ts >= ?2)
             ORDER BY start_ts DESC, sensor
             LIMIT ?3",
        )?;
        let rows = stmt.query_map(params![uid, since, SENSOR_SESSIONS_LIMIT], |r| {
            let continuous: bool = r.get(1)?;
            let period_ns: i64 = r.get(2)?;
            let period = continuous.then_some(period_ns);
            Ok(SensorSessionRow {
                sensor: r.get(0)?,
                high_rate: is_high_rate(continuous, period_ns),
                period_ns: period,
                rate_hz: period.filter(|p| *p > 0).map(|p| 1e9 / p as f64),
                start_ts: r.get(3)?,
                end_ts: r.get(4)?,
            })
        })?;
        Ok(rows.collect::<Result<_, _>>()?)
    }

    pub fn stats(&self) -> anyhow::Result<Stats> {
        let (rows, apps, oldest_ts, newest_ts) = self.connection().query_row(
            "SELECT count(*), count(DISTINCT uid), min(first_ts), max(last_ts) FROM access",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )?;
        Ok(Stats {
            rows,
            apps,
            oldest_ts,
            newest_ts,
        })
    }

    /// Recorder status and network coverage do not need access totals.
    pub fn meta(&self) -> anyhow::Result<HashMap<String, i64>> {
        let mut stmt = self.connection().prepare(
            "SELECT key, value FROM meta
             WHERE key NOT GLOB 'sandbox_session:*'
               AND key NOT GLOB 'sandbox_auto_added:*'
               AND key != ?1",
        )?;
        let meta = stmt
            .query_map([BOOT_ID_META], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<Result<_, _>>()?;
        Ok(meta)
    }
}

fn register_detail_functions(conn: &Connection) -> rusqlite::Result<()> {
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    conn.create_scalar_function("detail_slice", 6, flags, |ctx| {
        let hour: i64 = ctx.get(0)?;
        let data: Option<Vec<u8>> = ctx.get(1)?;
        let since: i64 = ctx.get(2)?;
        let ok: i64 = ctx.get(3)?;
        let fail: i64 = ctx.get(4)?;
        let last_ts: i64 = ctx.get(5)?;
        if let Some(blob) = data {
            let summary = detail::summarize_range(hour, &blob, since, last_ts).map_err(|e| {
                rusqlite::Error::UserFunctionError(format!("invalid detail blob: {e}").into())
            })?;
            if let Some(s) = summary {
                return Ok(Some(s.to_bytes().to_vec()));
            }
        }
        if (fail == 0 && ok > 0) || (ok == 0 && fail > 0) {
            let fallback = SliceSummary {
                count: 1,
                ok: i64::from(fail == 0),
                fail: i64::from(ok == 0),
                first_ts: last_ts,
                last_ts,
            };
            return Ok(Some(fallback.to_bytes().to_vec()));
        }
        Ok(None)
    })?;
    type SliceExtractor = fn(SliceSummary) -> i64;
    let extractors: [(&str, SliceExtractor); 4] = [
        ("slice_ok", |s| s.ok),
        ("slice_fail", |s| s.fail),
        ("slice_first", |s| s.first_ts),
        ("slice_last", |s| s.last_ts),
    ];
    for (name, field) in extractors {
        conn.create_scalar_function(name, 1, flags, move |ctx| {
            let blob: Vec<u8> = ctx.get(0)?;
            let summary = SliceSummary::from_bytes(&blob).ok_or_else(|| {
                rusqlite::Error::UserFunctionError("invalid slice summary payload".into())
            })?;
            Ok(field(summary))
        })?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::{MODE_READ, SensorSession},
        store::{Counters, Writer},
    };

    #[test]
    fn filters_isolated_history_before_the_per_path_limit() {
        let dir = std::env::temp_dir().join(format!("bbd-history-source-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let paths = [String::from("/proc/cpuinfo")];
        for ts in 1..=i64::from(HISTORY_LIMIT) + 1 {
            let mode = if ts == 1 {
                MODE_READ
            } else {
                MODE_READ | MODE_ISOLATED
            };
            w.record(
                10200,
                "com.b",
                Category::System,
                paths[0].clone(),
                mode,
                true,
                ts,
                0,
            );
        }
        w.flush(&Counters::default(), 3000).unwrap();
        let r = Reader::open(&db).unwrap();
        let own = r.history_of(10200, &paths, 0, Some(false)).unwrap();
        assert_eq!(own.len(), 1);
        assert_eq!((own[0].ts, own[0].mode), (1, MODE_READ));
        let isolated = r.history_of(10200, &paths, 0, Some(true)).unwrap();
        assert_eq!(isolated.len(), HISTORY_LIMIT as usize);
        assert!(isolated.iter().all(|row| row.mode & MODE_ISOLATED != 0));
        assert_eq!(
            r.history_of(10200, &paths, 0, None).unwrap().len(),
            HISTORY_LIMIT as usize
        );
        drop((r, w));
        std::fs::remove_dir_all(dir).unwrap();
    }

    fn session(start_ts: i64, end_ts: Option<i64>) -> SensorSession {
        SensorSession {
            uid: 10100,
            pid: 4242,
            proc_start: 777,
            connection: 9,
            handle: 1,
            sensor: "android.sensor.gyroscope".into(),
            continuous: true,
            period_ns: 0,
            start_ts,
            end_ts,
        }
    }

    #[test]
    fn sensor_sessions_are_written_over_and_read_by_overlap() {
        let dir = std::env::temp_dir().join(format!("bbd-sensors-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        // Written while on, then again when it ended.
        w.sensor_session(session(1000, None));
        w.flush(&Counters::default(), 1001).unwrap();
        assert_eq!(w.open_sensor_sessions().unwrap(), [session(1000, None)]);
        w.sensor_session(session(1000, Some(1600)));
        // At 20 ms, and a light sensor, which has no rate to speak of.
        w.sensor_session(SensorSession {
            period_ns: 20_000_000,
            ..session(2000, Some(2300))
        });
        w.sensor_session(SensorSession {
            handle: 5,
            sensor: "android.sensor.light".into(),
            continuous: false,
            ..session(3000, None)
        });
        // Another app's.
        w.sensor_session(SensorSession {
            uid: 10200,
            ..session(3000, None)
        });
        w.flush(&Counters::default(), 3001).unwrap();
        let r = Reader::open(&db).unwrap();
        let rows = r.sensor_sessions(10100, 0).unwrap();
        assert_eq!(
            rows,
            [
                SensorSessionRow {
                    sensor: "android.sensor.light".into(),
                    high_rate: false,
                    period_ns: None,
                    rate_hz: None,
                    start_ts: 3000,
                    end_ts: None,
                },
                SensorSessionRow {
                    sensor: "android.sensor.gyroscope".into(),
                    high_rate: false,
                    period_ns: Some(20_000_000),
                    rate_hz: Some(50.0),
                    start_ts: 2000,
                    end_ts: Some(2300),
                },
                SensorSessionRow {
                    sensor: "android.sensor.gyroscope".into(),
                    high_rate: true,
                    period_ns: Some(0),
                    rate_hz: None,
                    start_ts: 1000,
                    end_ts: Some(1600),
                },
            ]
        );
        assert_eq!(
            serde_json::to_string(&rows[0]).unwrap(),
            r#"{"sensor":"android.sensor.light","high_rate":false,"start_ts":3000,"end_ts":null}"#
        );
        // Those that ended before the range starts are left out; those still
        // on are not.
        let recent = r.sensor_sessions(10100, 2400).unwrap();
        assert_eq!(recent.len(), 1);
        assert_eq!(recent[0].end_ts, None);
        // Kept as long as the other records, and while they are on.
        w.prune(1, 1600 + 86_400 + 1).unwrap();
        assert_eq!(r.sensor_sessions(10100, 0).unwrap().len(), 2);
        drop(r);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn histories_of_several_paths_merge_most_recent_first() {
        let dir = std::env::temp_dir().join(format!("bbd-history-of-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let t = 1_000_000 * 3600;
        let photo = "/storage/emulated/0/DCIM/IMG_1.jpg";
        let song = "/storage/emulated/0/Music/a.mp3";
        w.record(
            10200,
            "com.b",
            Category::Storage,
            photo.into(),
            MODE_READ,
            true,
            t,
            0,
        );
        w.flush(&Counters::default(), t + 10).unwrap();
        w.record(
            10200,
            "com.b",
            Category::Storage,
            song.into(),
            MODE_READ,
            true,
            t + 3600,
            0,
        );
        w.flush(&Counters::default(), t + 3610).unwrap();
        let r = Reader::open(&db).unwrap();
        let history = r
            .history_of(10200, &[photo.to_string(), song.to_string()], 0, None)
            .unwrap();
        assert_eq!(
            history.iter().map(|h| h.ts).collect::<Vec<_>>(),
            [t + 3600, t]
        );
        // Each says which path it is of; one path's alone need not.
        assert_eq!(
            history
                .iter()
                .map(|h| h.path.as_deref())
                .collect::<Vec<_>>(),
            [Some(song), Some(photo)]
        );
        let one = r.history_of(10200, &[photo.to_string()], 0, None).unwrap();
        assert_eq!(one[0].path, None);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn recorder_metadata_excludes_per_uid_sandbox_keys() {
        let dir = std::env::temp_dir().join(format!("bbd-stats-meta-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        let sb = crate::store::SandboxStore::open(&db).unwrap();
        sb.commit_sandbox_enable(
            &crate::store::SandboxEntry {
                uid: 10230,
                package: "com.example.new".into(),
                enabled: true,
                android_id: "0123456789abcdef".into(),
                saved_ops: String::new(),
                saved_permissions: String::new(),
                created: 1_700_000_000,
                settings: String::new(),
                install_id: "a".repeat(32),
            },
            1_700_000_100,
            &["com.example.new".into()],
            true,
        )
        .unwrap();
        w.flush(&Counters::default(), 1_700_000_200).unwrap();

        let meta = Reader::open(&db).unwrap().meta().unwrap();
        assert!(
            meta.iter().all(|(k, _)| !k.starts_with("sandbox_session:")
                && !k.starts_with("sandbox_auto_added:"))
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
