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

//! Periods of what apps did with the screen (`screen_session`, see
//! `crate::screen`).

use std::collections::HashMap;

use rusqlite::{OptionalExtension as _, Transaction, TransactionBehavior, params};
use serde::Serialize;

use super::{Reader, Writer};
use crate::record::{ScreenKind, ScreenSession};

/// Most periods returned for one app.
const SCREEN_SESSIONS_LIMIT: u32 = 2000;

pub(super) const BOOT_ID_META: &str = "screen_boot_id";

/// What a buffered period costs of the sample buffer.
pub(super) const COST: usize = 64;

/// A period's identity: (uid, kind, key, start).
type Key = (u32, ScreenKind, i64, i64);

/// State changes survive a storage pause. Reading periods use only the
/// ordinary sample budget.
#[derive(Default)]
pub(super) struct Pending {
    sessions: HashMap<Key, Option<i64>>,
    readings: HashMap<Key, Option<i64>>,
}

fn key_of(session: &ScreenSession) -> Key {
    (session.uid, session.kind, session.key, session.start_ts)
}

impl Pending {
    pub(super) fn is_empty(&self) -> bool {
        self.sessions.is_empty() && self.readings.is_empty()
    }

    pub(super) fn clear(&mut self) {
        self.sessions.clear();
        self.readings.clear();
    }

    pub(super) fn can_use_reserve(&self, kind: ScreenKind, cap: usize) -> bool {
        kind != ScreenKind::Reading && self.sessions.len() < cap
    }

    pub(super) fn buffered(&self, session: &ScreenSession) -> bool {
        let rows = if session.kind == ScreenKind::Reading {
            &self.readings
        } else {
            &self.sessions
        };
        rows.contains_key(&key_of(session))
    }

    pub(super) fn buffer(&mut self, session: ScreenSession) {
        let rows = if session.kind == ScreenKind::Reading {
            &mut self.readings
        } else {
            &mut self.sessions
        };
        rows.insert(key_of(&session), session.end_ts);
    }

    /// Active sessions need their opens and closes when writing resumes.
    pub(super) fn discard_readings(&mut self) -> (usize, u64) {
        let dropped = self.readings.len() as u64;
        self.readings.clear();
        (self.sessions.len() * COST, dropped)
    }
}

pub(super) fn write(pending: &Pending, tx: &Transaction<'_>) -> rusqlite::Result<()> {
    let mut upsert = tx.prepare_cached(
        "INSERT INTO screen_session (uid, kind, key, start_ts, end_ts)
         VALUES (?1, ?2, ?3, ?4, ?5)
         ON CONFLICT (uid, kind, key, start_ts) DO UPDATE SET end_ts = excluded.end_ts",
    )?;
    for (&(uid, kind, key, start_ts), end_ts) in pending.sessions.iter().chain(&pending.readings) {
        upsert.execute(params![uid, kind.as_str(), key, start_ts, end_ts])?;
    }
    Ok(())
}

impl Writer {
    pub fn reconcile_screen_boot(&self, boot: &str, last_up: i64) -> anyhow::Result<()> {
        let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate)?;
        let previous: Option<String> = tx
            .query_row(
                "SELECT value FROM meta WHERE key = ?1",
                [BOOT_ID_META],
                |row| row.get(0),
            )
            .optional()?;
        if previous.as_deref() == Some(boot) {
            return Ok(());
        }
        // A matching display ID can be a different display after reboot.
        // Commit the closures with the marker so a retry cannot miss them.
        if previous.is_some() {
            tx.execute(
                "UPDATE screen_session SET end_ts = max(start_ts, ?1)
                 WHERE end_ts IS NULL AND kind IN (?2, ?3)",
                params![
                    last_up,
                    ScreenKind::Capture.as_str(),
                    ScreenKind::Display.as_str()
                ],
            )?;
        }
        tx.execute(
            "INSERT INTO meta (key, value) VALUES (?1, ?2)
             ON CONFLICT (key) DO UPDATE SET value = excluded.value",
            params![BOOT_ID_META, boot],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// The periods not ended: those a previous run left open.
    pub fn open_screen_sessions(&self) -> anyhow::Result<Vec<ScreenSession>> {
        let mut stmt = self
            .conn
            .prepare("SELECT uid, kind, key, start_ts FROM screen_session WHERE end_ts IS NULL")?;
        let rows = stmt.query_map([], |r| {
            Ok((
                r.get::<_, u32>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, i64>(3)?,
            ))
        })?;
        let mut open = Vec::new();
        for row in rows {
            let (uid, kind, key, start_ts) = row?;
            // A kind this build does not know was left by a later one.
            let Some(kind) = ScreenKind::parse(&kind) else {
                continue;
            };
            open.push(ScreenSession {
                uid,
                kind,
                key,
                start_ts,
                end_ts: None,
            });
        }
        Ok(open)
    }

    /// Latest reading period per uid that can still continue after restart.
    pub fn recent_screen_readings(&self, since: i64) -> anyhow::Result<Vec<ScreenSession>> {
        let mut stmt = self.conn.prepare(
            "SELECT uid, start_ts, end_ts FROM (
                 SELECT uid, start_ts, end_ts,
                        row_number() OVER (PARTITION BY uid ORDER BY end_ts DESC, start_ts DESC) AS latest
                 FROM screen_session WHERE kind = ?1 AND end_ts >= ?2
             ) WHERE latest = 1",
        )?;
        let rows = stmt.query_map(params![ScreenKind::Reading.as_str(), since], |r| {
            Ok(ScreenSession {
                uid: r.get(0)?,
                kind: ScreenKind::Reading,
                key: 0,
                start_ts: r.get(1)?,
                end_ts: Some(r.get(2)?),
            })
        })?;
        Ok(rows.collect::<Result<_, _>>()?)
    }
}

/// One period, as `bbd screen` prints it.
#[derive(Serialize, Debug, PartialEq, Eq)]
pub struct ScreenSessionRow {
    /// `capture`, `display`, `reading` or `grant` (see `crate::screen`).
    pub kind: String,
    pub start_ts: i64,
    /// `null` while it goes on.
    pub end_ts: Option<i64>,
}

impl Reader {
    /// Periods that overlap the time from `since`, open first and newest
    /// start first within each group.
    pub fn screen_sessions(&self, uid: u32, since: i64) -> anyhow::Result<Vec<ScreenSessionRow>> {
        super::schema::require_schema(self.connection(), super::schema::SCHEMA_VERSION)?;
        let mut stmt = self.connection().prepare(
            "SELECT kind, start_ts, end_ts FROM screen_session
             WHERE uid = ?1 AND (end_ts IS NULL OR end_ts >= ?2)
             ORDER BY end_ts IS NOT NULL, start_ts DESC, kind, key
             LIMIT ?3",
        )?;
        let rows = stmt.query_map(params![uid, since, SCREEN_SESSIONS_LIMIT], |r| {
            Ok(ScreenSessionRow {
                kind: r.get(0)?,
                start_ts: r.get(1)?,
                end_ts: r.get(2)?,
            })
        })?;
        Ok(rows.collect::<Result<_, _>>()?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::ScreenKind::{Capture, Display, Grant, Reading},
        store::Counters,
    };

    fn session(kind: ScreenKind, key: i64, start_ts: i64, end_ts: Option<i64>) -> ScreenSession {
        ScreenSession {
            uid: 10100,
            kind,
            key,
            start_ts,
            end_ts,
        }
    }

    fn row(kind: &str, start_ts: i64, end_ts: Option<i64>) -> ScreenSessionRow {
        ScreenSessionRow {
            kind: kind.into(),
            start_ts,
            end_ts,
        }
    }

    #[test]
    fn periods_are_written_over_and_read_by_overlap() {
        let dir = std::env::temp_dir().join(format!("bbd-screen-store-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        w.screen_session(session(Capture, 0, 1000, None));
        w.screen_session(session(Reading, 0, 900, Some(950)));
        w.screen_session(session(Reading, 0, 900, Some(990)));
        w.flush(&Counters::default(), 1000).unwrap();
        assert_eq!(
            w.open_screen_sessions().unwrap(),
            [session(Capture, 0, 1000, None)]
        );
        w.screen_session(session(Capture, 0, 1000, Some(1600)));
        w.screen_session(session(Display, 7, 2000, None));
        w.flush(&Counters::default(), 2000).unwrap();
        assert_eq!(
            w.open_screen_sessions().unwrap(),
            [session(Display, 7, 2000, None)]
        );

        let r = Reader::open(&db).unwrap();
        assert_eq!(
            r.screen_sessions(10100, 0).unwrap(),
            [
                row("display", 2000, None),
                row("capture", 1000, Some(1600)),
                row("reading", 900, Some(990)),
            ]
        );
        // From 1000 on: what ended before is left out, what goes on is not.
        assert_eq!(
            r.screen_sessions(10100, 1000).unwrap(),
            [row("display", 2000, None), row("capture", 1000, Some(1600))]
        );
        assert!(r.screen_sessions(10200, 0).unwrap().is_empty());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn open_periods_are_returned_ahead_of_newer_closed_periods_at_the_limit() {
        let dir = std::env::temp_dir().join(format!("bbd-screen-limit-{}", std::process::id()));
        let db = dir.join("bb.db");
        let mut writer = Writer::open(&db).unwrap();
        writer.screen_session(session(Grant, 0, 1, None));
        writer.screen_session(session(Capture, 0, 2, None));
        let last = i64::from(SCREEN_SESSIONS_LIMIT) + 3;
        for start in 3..=last {
            writer.screen_session(session(Reading, 0, start, Some(start)));
        }
        writer.flush(&Counters::default(), last).unwrap();

        let reader = Reader::open(&db).unwrap();
        let rows = reader.screen_sessions(10100, 0).unwrap();
        assert_eq!(rows.len(), SCREEN_SESSIONS_LIMIT as usize);
        assert_eq!(rows[0], row("capture", 2, None));
        assert_eq!(rows[1], row("grant", 1, None));
        assert_eq!(rows[2], row("reading", last, Some(last)));
        assert_eq!(rows.last(), Some(&row("reading", 6, Some(6))));
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn a_v16_database_gains_the_table_and_keeps_its_records() {
        let dir = std::env::temp_dir().join(format!("bbd-screen-v16-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        // Seed an authentic v16 telemetry database (before `screen_session` and v18 packing).
        let conn = rusqlite::Connection::open(&db).unwrap();
        conn.execute_batch(
            "CREATE TABLE path (id INTEGER PRIMARY KEY, path TEXT NOT NULL UNIQUE);
             CREATE TABLE access (
                 hour INTEGER NOT NULL, uid INTEGER NOT NULL, pkg TEXT NOT NULL,
                 cat TEXT NOT NULL, path_id INTEGER NOT NULL, mode INTEGER NOT NULL,
                 ok INTEGER NOT NULL, fail INTEGER NOT NULL,
                 first_ts INTEGER NOT NULL, last_ts INTEGER NOT NULL, items INTEGER NOT NULL,
                 PRIMARY KEY (hour, uid, path_id, mode)
             ) WITHOUT ROWID;
             CREATE TABLE event (
                 uid INTEGER NOT NULL, path_id INTEGER NOT NULL, mode INTEGER NOT NULL,
                 ts INTEGER NOT NULL, ok INTEGER NOT NULL, fail INTEGER NOT NULL,
                 PRIMARY KEY (uid, path_id, mode, ts)
             ) WITHOUT ROWID;
             CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
             CREATE TABLE sensor_session (
                 uid INTEGER NOT NULL, pid INTEGER NOT NULL, proc_start INTEGER NOT NULL,
                 connection INTEGER NOT NULL, handle INTEGER NOT NULL, sensor TEXT NOT NULL,
                 continuous INTEGER NOT NULL, period_ns INTEGER NOT NULL,
                 start_ts INTEGER NOT NULL, end_ts INTEGER,
                 PRIMARY KEY (uid, pid, connection, handle, start_ts)
             ) WITHOUT ROWID;
             CREATE TABLE net_dest (
                 uid INTEGER NOT NULL, hour INTEGER NOT NULL, host TEXT NOT NULL,
                 addr TEXT NOT NULL, port INTEGER NOT NULL, conn INTEGER NOT NULL,
                 refused INTEGER NOT NULL, sent INTEGER NOT NULL, recv INTEGER NOT NULL,
                 counted INTEGER NOT NULL, first_ts INTEGER NOT NULL, last_ts INTEGER NOT NULL,
                 PRIMARY KEY (uid, hour, host, addr, port)
             ) WITHOUT ROWID;
             INSERT INTO path VALUES (1, 'appop:android:camera');
             INSERT INTO access VALUES (0, 10100, 'com.example.app', 'permission', 1, 1, 1, 0, 100, 100, 0);
             INSERT INTO event VALUES (10100, 1, 1, 100, 1, 0);
             PRAGMA user_version = 16;",
        )
        .unwrap();
        drop(conn);

        let before = Reader::open(&db).unwrap();
        assert!(
            crate::report::apps(&before, 0)
                .err()
                .unwrap()
                .to_string()
                .contains("database schema 16 requires migration to 18")
        );
        assert!(
            before
                .screen_sessions(10100, 0)
                .unwrap_err()
                .to_string()
                .contains("database schema 16 requires migration to 18")
        );
        drop(before);
        let mut w = Writer::open(&db).unwrap();
        let conn = rusqlite::Connection::open(&db).unwrap();
        let version: i32 = conn
            .pragma_query_value(None, "user_version", |r| r.get(0))
            .unwrap();
        assert_eq!(version, crate::store::schema::SCHEMA_VERSION);
        w.screen_session(session(Capture, 0, 200, None));
        w.flush(&Counters::default(), 200).unwrap();
        let r = Reader::open(&db).unwrap();
        assert_eq!(
            r.history(10100, "appop:android:camera", 0).unwrap().len(),
            1
        );
        assert_eq!(
            r.screen_sessions(10100, 0).unwrap(),
            [row("capture", 200, None)]
        );
        drop((r, w, conn));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
