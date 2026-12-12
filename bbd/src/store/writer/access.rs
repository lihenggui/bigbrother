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

//! Commit a burst of hourly and per-second rows without waiting for
//! ancillary data or moving the timer for the next complete flush.

use std::{collections::HashMap, time::Duration};

use rusqlite::{Statement, Transaction, TransactionBehavior, params};

use super::{Agg, BUFFER_BYTES, EventKey, Key, Writer};
use crate::store::{budget, revision, summary::worker::Delta};

impl Writer {
    /// Leave a quarter of the buffer for events still arriving. When
    /// sessions occupy most of it, avoid a transaction per access.
    pub fn flush_access_if_needed(&mut self) -> anyhow::Result<()> {
        if self.buffered_bytes.get() < BUFFER_BYTES * 3 / 4
            || self.access_bytes < BUFFER_BYTES / 4
            || self.defer_pressure
            || self.pause_reason.is_some()
        {
            return Ok(());
        }
        // A lock, rollback or lack of space leaves the batch intact.
        // Only the normal flush should retry, checkpoint or evict records.
        self.defer_pressure = true;
        if !budget::has_free_space(&self.path, budget::FREE_RESERVE)?
            || self.budget().needs_reclaim(&self.conn, &self.path)?
        {
            return Ok(());
        }
        self.conn.busy_timeout(Duration::ZERO)?;
        let tx = Transaction::new_unchecked(&self.conn, TransactionBehavior::Immediate);
        self.conn.busy_timeout(budget::DEFAULT_BUSY_TIMEOUT)?;
        let tx = tx?;
        let delta = self.write_access(&tx)?;
        tx.commit()?;
        self.commit_access(delta);
        // last_flush belongs to the complete batch, including any open
        // sensor sessions and pending network clears.
        self.stats_dirty = true;
        Ok(())
    }

    pub(super) fn write_access(&self, tx: &Transaction<'_>) -> rusqlite::Result<Option<Delta>> {
        if self.pending.is_empty() {
            return Ok(None);
        }
        let mut paths = vec![""; self.paths.len()];
        for (path, &id) in &self.paths {
            paths[id] = path;
        }
        let mut intern = tx.prepare_cached("INSERT OR IGNORE INTO path (path) VALUES (?1)")?;
        let mut path_id = tx.prepare_cached("SELECT id FROM path WHERE path = ?1")?;
        let ids = intern_paths(&mut intern, &mut path_id, &paths)?;
        let mut upsert = tx.prepare_cached(
            "INSERT INTO access
                     (hour, uid, pkg, cat, path_id, mode, ok, fail, first_ts, last_ts, items)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                 ON CONFLICT (hour, uid, path_id, mode) DO UPDATE SET
                     ok = ok + excluded.ok,
                     fail = fail + excluded.fail,
                     first_ts = min(first_ts, excluded.first_ts),
                     last_ts = max(last_ts, excluded.last_ts),
                     items = max(items, excluded.items)",
        )?;
        upsert_aggregates(&mut upsert, &self.pending, &ids)?;
        let delta = summary_delta(tx, &self.pending, &ids)?;
        let mut insert_event = tx.prepare_cached(
            "INSERT INTO event (uid, path_id, mode, ts, ok, fail)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)
                 ON CONFLICT (uid, path_id, mode, ts) DO UPDATE SET
                     ok = ok + excluded.ok,
                     fail = fail + excluded.fail",
        )?;
        insert_events(&mut insert_event, &self.events, &ids)?;
        Ok(delta)
    }

    pub(super) fn commit_access(&mut self, delta: Option<Delta>) {
        if !self.pending.is_empty()
            && let Some(worker) = &self.summary
        {
            worker.submit(delta);
        }
        self.release_samples(self.access_bytes);
        self.access_bytes = 0;
        self.defer_pressure = false;
        self.pending.clear();
        self.events.clear();
        self.paths.clear();
    }
}

fn intern_paths(
    intern: &mut Statement<'_>,
    path_id: &mut Statement<'_>,
    paths: &[&str],
) -> rusqlite::Result<Vec<i64>> {
    paths
        .iter()
        .map(|path| {
            intern.execute([path])?;
            path_id.query_row([path], |r| r.get(0))
        })
        .collect()
}

fn upsert_aggregates(
    upsert: &mut Statement<'_>,
    pending: &HashMap<Key, Agg>,
    path_ids: &[i64],
) -> rusqlite::Result<()> {
    for (k, a) in pending {
        upsert.execute(params![
            k.hour,
            k.uid,
            a.pkg,
            a.cat.as_str(),
            path_ids[k.path],
            k.mode,
            a.ok,
            a.fail,
            a.first_ts,
            a.last_ts,
            a.items
        ])?;
    }
    Ok(())
}

fn summary_delta(
    tx: &Transaction<'_>,
    pending: &HashMap<Key, Agg>,
    ids: &[i64],
) -> rusqlite::Result<Option<Delta>> {
    if pending.is_empty() {
        return Ok(None);
    }
    let Some(previous) = revision::read(tx)? else {
        return Ok(None);
    };
    revision::invalidate(tx)?;
    Delta::new(
        tx,
        previous,
        pending
            .iter()
            .map(|(k, a)| (k.hour, k.uid, ids[k.path], k.mode, a.ok, a.fail)),
    )
}

fn insert_events(
    insert_event: &mut Statement<'_>,
    events: &HashMap<EventKey, (u32, u32)>,
    path_ids: &[i64],
) -> rusqlite::Result<()> {
    for (k, (ok, fail)) in events {
        insert_event.execute(params![k.uid, path_ids[k.path], k.mode, k.ts, ok, fail])?;
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::{Category, MODE_PROBE},
        store::{
            Counters,
            net::{NetKey, NetSeen},
        },
    };
    use std::{fs, path::Path};

    fn fill(writer: &mut Writer) {
        // Reserve a large capacity before entering record, without
        // needing to insert a multi-megabyte path in the database.
        let mut name = String::with_capacity(BUFFER_BYTES * 3 / 4);
        name.push_str("/storage/emulated/0/Documents/a");
        writer.record(
            10100,
            "com.a",
            Category::Storage,
            name,
            MODE_PROBE,
            false,
            10,
            0,
        );
    }

    fn count(writer: &Writer) -> i64 {
        writer
            .conn
            .query_row("SELECT coalesce(sum(fail),0) FROM event", [], |row| {
                row.get(0)
            })
            .unwrap()
    }

    fn sample(writer: &mut Writer) {
        let key = NetKey {
            uid: 10100,
            hour: 0,
            host: "example.org".into(),
            addr: "192.0.2.1".into(),
            port: 443,
        };
        writer.net_record(
            key,
            NetSeen {
                conn: 1,
                ..Default::default()
            },
            10,
        );
    }

    #[test]
    fn an_early_commit_publishes_once_and_leaves_network_samples_clearable() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        sample(&mut writer);
        let pending = writer.buffered_bytes.get();
        fill(&mut writer);
        writer.flush_access_if_needed().unwrap();
        assert_eq!(count(&writer), 1);
        assert_eq!(writer.buffered_bytes.get(), pending);
        assert_eq!(writer.net.get_mut().len(), 1);
        assert_eq!(writer.meta("last_flush").unwrap(), None);
        writer.net_clear(10100, None).unwrap();
        assert_eq!(writer.buffered_bytes.get(), 0);
        writer.flush(&Counters::default(), 40).unwrap();
        assert_eq!(writer.meta("last_flush").unwrap(), Some(40));
        writer.flush(&Counters::default(), 70).unwrap();
        assert_eq!(writer.meta("last_flush").unwrap(), Some(40));
        assert_eq!(count(&writer), 1);
    }

    #[test]
    fn an_early_commit_updates_the_summary_before_the_full_flush() {
        use crate::store::Reader;
        let dir = std::env::temp_dir().join(format!("bbd-early-summary-{}", std::process::id()));
        let path = dir.join("bb.db");
        let mut writer = Writer::open(&path).unwrap();
        writer.start_app_summary().unwrap();
        writer.wait_for_summary();
        let reader = Reader::open(&path).unwrap();
        for n in 1..=2 {
            fill(&mut writer);
            writer.flush_access_if_needed().unwrap();
            writer.wait_for_summary();
            let cached = reader.cached_apps(|rows| Ok(rows.next()?.unwrap().get::<_, i64>(6)?));
            assert_eq!(cached, Some(n));
        }
        writer.flush(&Counters::default(), 30).unwrap();
        assert_eq!(count(&writer), 2);
        drop((writer, reader));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn an_early_rollback_waits_for_regular_flush_and_retries_exactly_once() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        fill(&mut writer);
        writer
            .conn
            .execute_batch(
                "CREATE TRIGGER reject BEFORE INSERT ON event
            BEGIN SELECT RAISE(ABORT, 'refused'); END;",
            )
            .unwrap();
        assert!(writer.flush_access_if_needed().is_err());
        writer.conn.execute_batch("DROP TRIGGER reject").unwrap();
        writer.flush_access_if_needed().unwrap();
        assert_eq!(count(&writer), 0);
        assert!(writer.buffered_bytes.get() >= BUFFER_BYTES * 3 / 4);
        writer.flush(&Counters::default(), 30).unwrap();
        assert_eq!(count(&writer), 1);
        assert_eq!(writer.buffered_bytes.get(), 0);
        fill(&mut writer);
        writer.flush_access_if_needed().unwrap();
        assert_eq!(count(&writer), 2);
    }

    #[test]
    fn a_busy_database_defers_the_batch_and_restores_the_normal_timeout() {
        let dir = std::env::temp_dir().join(format!("bbd-pressure-{}", std::process::id()));
        let path = dir.join("bb.db");
        let mut writer = Writer::open(&path).unwrap();
        fill(&mut writer);
        let mut other = rusqlite::Connection::open(&path).unwrap();
        let tx = other
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .unwrap();
        let err = writer.flush_access_if_needed().unwrap_err();
        assert_eq!(
            err.downcast_ref::<rusqlite::Error>()
                .unwrap()
                .sqlite_error_code(),
            Some(rusqlite::ErrorCode::DatabaseBusy)
        );
        let ms: u32 = writer
            .conn
            .pragma_query_value(None, "busy_timeout", |r| r.get(0))
            .unwrap();
        assert_eq!(u128::from(ms), budget::DEFAULT_BUSY_TIMEOUT.as_millis());
        tx.rollback().unwrap();
        writer.flush_access_if_needed().unwrap();
        assert_eq!(count(&writer), 0);
        writer.flush_for_query(&Counters::default(), 20).unwrap();
        assert_eq!(count(&writer), 1);
        drop((writer, other));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn insufficient_headroom_never_discards_a_batch_during_an_early_write() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        fill(&mut w);
        let budget = w.budget_bytes;
        w.budget_bytes = 1;
        w.flush_access_if_needed().unwrap();
        assert_eq!(count(&w), 0);
        assert_eq!(w.dropped.storage, 0);
        w.budget_bytes = budget;
        w.flush(&Counters::default(), 30).unwrap();
        assert_eq!(count(&w), 1);
    }

    #[test]
    fn reports_each_source_of_loss_and_their_sum_after_recovery() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        let counters = Counters {
            dropped: 3,
            ..Default::default()
        };
        writer.flush_for_query(&counters, 0).unwrap();
        assert!(!writer.reserve_sample(BUFFER_BYTES + 1));
        writer.flush_for_query(&counters, 1).unwrap();
        assert_eq!(writer.meta("events_dropped_buffer").unwrap(), Some(1));
        sample(&mut writer);
        fill(&mut writer);
        assert!(writer.discard_batch_for_space());
        writer.flush(&counters, 30).unwrap();
        for (key, value) in [
            ("events_dropped_kernel", 3),
            ("events_dropped_buffer", 1),
            ("events_dropped_storage", 2),
            ("events_dropped", 6),
        ] {
            assert_eq!(writer.meta(key).unwrap(), Some(value));
        }
        writer.flush(&counters, 60).unwrap();
        assert_eq!(writer.meta("last_flush").unwrap(), Some(30));
    }
}
