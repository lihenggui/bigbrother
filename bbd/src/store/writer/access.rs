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

use rusqlite::{OptionalExtension as _, Statement, Transaction, TransactionBehavior, params};
use smallvec::SmallVec;

use super::{Agg, BUFFER_BYTES, Key, Writer};
use crate::store::{
    budget::{self, ACCESS_ROW_CHARGE, BucketDelta, DETAIL_ROW_OVERHEAD, tier_of, tier_of_code},
    detail::{self, DetailObs},
    revision,
    summary::worker::Delta,
};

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

    pub(super) fn write_access(&self, tx: &Transaction<'_>) -> anyhow::Result<Option<Delta>> {
        if self.pending.is_empty() {
            return Ok(None);
        }
        let mut paths = vec![""; self.paths.len()];
        for (path, &id) in &self.paths {
            paths[id] = path;
        }
        let mut intern = tx.prepare_cached("INSERT INTO path (path) VALUES (?1)")?;
        let mut path_id = tx.prepare_cached("SELECT id FROM path WHERE path = ?1")?;
        let ids = intern_paths(&mut intern, &mut path_id, &paths)?;
        // Cluster writes by `(hour, uid, path_id, mode)` so both `access` and
        // `detail` touch nearby B-tree pages even for previously interned paths.
        let mut entries = self.pending.iter().collect::<Vec<_>>();
        entries.sort_unstable_by_key(|(k, _)| (k.hour, k.uid, ids[k.path], k.mode));
        let pkg_ids = intern_packages(tx, &entries)?;
        let mut bucket_deltas: HashMap<(u32, u8, i64), BucketDelta> = HashMap::new();
        write_access_rows(tx, &entries, &ids, &pkg_ids, &mut bucket_deltas)?;
        budget::apply_bucket_deltas(tx, &bucket_deltas)?;
        let delta = summary_delta(tx, &entries, &ids)?;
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
            // Both flush paths hold the immediate write transaction, so a
            // miss stays a miss until this insert. Repeats only need a lookup.
            if let Some(id) = path_id.query_row([path], |r| r.get(0)).optional()? {
                return Ok(id);
            }
            intern.insert([path])
        })
        .collect()
}

fn intern_packages<'a>(
    tx: &Transaction<'_>,
    entries: &[(&Key, &'a Agg)],
) -> rusqlite::Result<HashMap<&'a str, i64>> {
    let mut lookup = tx.prepare_cached("SELECT id FROM package WHERE name = ?1")?;
    let mut insert = tx.prepare_cached("INSERT INTO package (name) VALUES (?1)")?;
    let mut cache: HashMap<&'a str, i64> = HashMap::new();
    for (_, a) in entries {
        let name = a.pkg.as_str();
        if cache.contains_key(name) {
            continue;
        }
        let id = if let Some(id) = lookup.query_row([name], |r| r.get(0)).optional()? {
            id
        } else {
            insert.insert([name])?
        };
        cache.insert(name, id);
    }
    Ok(cache)
}

struct ExistingAccess {
    ok: i64,
    fail: i64,
    first_ts: i64,
    implicit: bool,
    cat: u8,
}

struct AccessStatements<'a> {
    lookup: rusqlite::CachedStatement<'a>,
    insert_access: rusqlite::CachedStatement<'a>,
    update_access: rusqlite::CachedStatement<'a>,
    lookup_detail: rusqlite::CachedStatement<'a>,
    insert_detail: rusqlite::CachedStatement<'a>,
    update_detail: rusqlite::CachedStatement<'a>,
}

impl<'a> AccessStatements<'a> {
    fn prepare(tx: &'a Transaction<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            lookup: tx.prepare_cached(
                "SELECT ok, fail, first_ts, implicit, cat
                 FROM access
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
            )?,
            insert_access: tx.prepare_cached(
                "INSERT INTO access
                     (hour, uid, pkg_id, cat, path_id, mode, ok, fail, first_ts, last_ts, items, implicit)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)",
            )?,
            update_access: tx.prepare_cached(
                "UPDATE access
                 SET ok = ok + ?5,
                     fail = fail + ?6,
                     first_ts = min(first_ts, ?7),
                     last_ts = max(last_ts, ?8),
                     items = max(items, ?9),
                     implicit = ?10
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
            )?,
            lookup_detail: tx.prepare_cached(
                "SELECT data FROM detail
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
            )?,
            insert_detail: tx.prepare_cached(
                "INSERT INTO detail (hour, uid, path_id, mode, data)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
            )?,
            update_detail: tx.prepare_cached(
                "UPDATE detail SET data = ?5
                 WHERE hour = ?1 AND uid = ?2 AND path_id = ?3 AND mode = ?4",
            )?,
        })
    }
}

fn write_access_rows(
    tx: &Transaction<'_>,
    entries: &[(&Key, &Agg)],
    path_ids: &[i64],
    pkg_ids: &HashMap<&str, i64>,
    bucket_deltas: &mut HashMap<(u32, u8, i64), BucketDelta>,
) -> anyhow::Result<()> {
    let mut stmts = AccessStatements::prepare(tx)?;
    for (k, a) in entries {
        let path_id = path_ids[k.path];
        let pkg_id = pkg_ids[a.pkg.as_str()];
        let incoming: SmallVec<[DetailObs; 4]> = a
            .seconds
            .iter()
            .map(|s| DetailObs {
                ts: s.ts,
                ok: i64::from(s.ok),
                fail: i64::from(s.fail),
            })
            .collect();
        let existing = stmts
            .lookup
            .query_row(params![k.hour, k.uid, path_id, k.mode], |r| {
                Ok(ExistingAccess {
                    ok: r.get(0)?,
                    fail: r.get(1)?,
                    first_ts: r.get(2)?,
                    implicit: r.get::<_, i64>(3)? != 0,
                    cat: r.get(4)?,
                })
            })
            .optional()?;
        match existing {
            None => insert_new_access(
                k,
                a,
                path_id,
                pkg_id,
                &incoming,
                &mut stmts.insert_access,
                &mut stmts.insert_detail,
                bucket_deltas,
            )?,
            Some(old) => merge_existing_access(
                k,
                a,
                path_id,
                old,
                &incoming,
                &mut stmts.update_access,
                &mut stmts.lookup_detail,
                &mut stmts.insert_detail,
                &mut stmts.update_detail,
                bucket_deltas,
            )?,
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn insert_new_access(
    k: &Key,
    a: &Agg,
    path_id: i64,
    pkg_id: i64,
    incoming: &[DetailObs],
    insert_access: &mut Statement<'_>,
    insert_detail: &mut Statement<'_>,
    bucket_deltas: &mut HashMap<(u32, u8, i64), BucketDelta>,
) -> anyhow::Result<()> {
    let is_singleton = incoming.len() == 1;
    insert_access.execute(params![
        k.hour,
        k.uid,
        pkg_id,
        i64::from(a.cat.code()),
        path_id,
        k.mode,
        a.ok,
        a.fail,
        incoming[0].ts,
        incoming[incoming.len() - 1].ts,
        a.items,
        i64::from(is_singleton),
    ])?;
    let detail_delta = if is_singleton {
        0
    } else {
        let blob = detail::encode(k.hour, incoming)?;
        let charge = blob.len() as i64 + DETAIL_ROW_OVERHEAD;
        insert_detail.execute(params![k.hour, k.uid, path_id, k.mode, blob])?;
        charge
    };
    let tier = tier_of(a.cat, k.mode);
    let entry = bucket_deltas.entry((k.uid, tier, k.hour)).or_default();
    entry.rows += 1;
    entry.detail_bytes += detail_delta;
    entry.charge_bytes += ACCESS_ROW_CHARGE + detail_delta;
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn merge_existing_access(
    k: &Key,
    a: &Agg,
    path_id: i64,
    old: ExistingAccess,
    incoming: &[DetailObs],
    update_access: &mut Statement<'_>,
    lookup_detail: &mut Statement<'_>,
    insert_detail: &mut Statement<'_>,
    update_detail: &mut Statement<'_>,
    bucket_deltas: &mut HashMap<(u32, u8, i64), BucketDelta>,
) -> anyhow::Result<()> {
    let keep_implicit = old.implicit && incoming.len() == 1 && incoming[0].ts == old.first_ts;
    update_access.execute(params![
        k.hour,
        k.uid,
        path_id,
        k.mode,
        a.ok,
        a.fail,
        incoming[0].ts,
        incoming[incoming.len() - 1].ts,
        a.items,
        i64::from(keep_implicit),
    ])?;
    let detail_delta = if keep_implicit {
        0
    } else if old.implicit {
        let promoted = [DetailObs {
            ts: old.first_ts,
            ok: old.ok,
            fail: old.fail,
        }];
        let blob = detail::merge(k.hour, &promoted, incoming)?;
        let charge = blob.len() as i64 + DETAIL_ROW_OVERHEAD;
        insert_detail.execute(params![k.hour, k.uid, path_id, k.mode, blob])?;
        charge
    } else if let Some(existing_blob) = lookup_detail
        .query_row(params![k.hour, k.uid, path_id, k.mode], |r| {
            r.get::<_, Vec<u8>>(0)
        })
        .optional()?
    {
        let old_charge = existing_blob.len() as i64 + DETAIL_ROW_OVERHEAD;
        let existing = detail::decode(k.hour, &existing_blob)?;
        let new_blob = detail::merge(k.hour, &existing, incoming)?;
        let new_charge = new_blob.len() as i64 + DETAIL_ROW_OVERHEAD;
        update_detail.execute(params![k.hour, k.uid, path_id, k.mode, new_blob])?;
        new_charge - old_charge
    } else {
        // Detail was previously evicted; record only the newly arrived seconds.
        let blob = detail::encode(k.hour, incoming)?;
        let charge = blob.len() as i64 + DETAIL_ROW_OVERHEAD;
        insert_detail.execute(params![k.hour, k.uid, path_id, k.mode, blob])?;
        charge
    };
    if detail_delta != 0 {
        let tier = tier_of_code(old.cat, k.mode);
        let entry = bucket_deltas.entry((k.uid, tier, k.hour)).or_default();
        entry.detail_bytes += detail_delta;
        entry.charge_bytes += detail_delta;
    }
    Ok(())
}

fn summary_delta(
    tx: &Transaction<'_>,
    pending: &[(&Key, &Agg)],
    ids: &[i64],
) -> rusqlite::Result<Option<Delta>> {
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
            .query_row("SELECT coalesce(sum(fail),0) FROM access", [], |row| {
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
                "CREATE TRIGGER reject BEFORE INSERT ON usage_bucket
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

    #[test]
    fn thirty_seconds_of_repeated_probes_fit_before_the_timer() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        for ts in 0..30 {
            for id in 0..1200 {
                writer.record(
                    10100,
                    "com.a",
                    Category::Storage,
                    format!("/storage/emulated/0/Documents/{id:04}"),
                    MODE_PROBE,
                    false,
                    ts,
                    0,
                );
            }
        }
        assert_eq!(writer.dropped.buffer, 0);
        assert!(writer.buffered_bytes.get() < BUFFER_BYTES * 3 / 4);
        writer.flush(&Counters::default(), 30).unwrap();
        assert_eq!(count(&writer), 36_000);
        let rows: (u32, u32) = writer
            .conn
            .query_row("SELECT count(*), sum(fail) FROM access", [], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .unwrap();
        assert_eq!(rows, (1200, 36_000));
    }

    fn decode_all_observations(writer: &Writer) -> Vec<(i64, u32, u32)> {
        let mut events = Vec::new();
        let mut stmt = writer
            .conn
            .prepare(
                "SELECT a.hour, a.first_ts, a.ok, a.fail, a.implicit, d.data
                 FROM access a
                 LEFT JOIN detail d
                   ON d.hour = a.hour AND d.uid = a.uid
                  AND d.path_id = a.path_id AND d.mode = a.mode
                 ORDER BY a.hour",
            )
            .unwrap();
        let mut rows = stmt.query([]).unwrap();
        while let Some(r) = rows.next().unwrap() {
            let hour: i64 = r.get(0).unwrap();
            if r.get::<_, i64>(4).unwrap() != 0 {
                events.push((
                    r.get::<_, i64>(1).unwrap(),
                    r.get::<_, u32>(2).unwrap(),
                    r.get::<_, u32>(3).unwrap(),
                ));
            } else {
                let blob: Vec<u8> = r.get(5).unwrap();
                for obs in detail::decode(hour, &blob).unwrap() {
                    events.push((obs.ts, obs.ok as u32, obs.fail as u32));
                }
            }
        }
        events
    }

    #[test]
    fn unordered_seconds_survive_a_rollback_and_merge_across_flushes() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        let record = |writer: &mut Writer, ts, ok, items| {
            writer.record(
                10100,
                "com.a",
                Category::Storage,
                "/one".into(),
                MODE_PROBE,
                ok,
                ts,
                items,
            );
        };
        for (ts, ok, items) in [
            (3599, false, 1),
            (3596, true, 3),
            (3600, false, 1),
            (3598, false, 4),
            (3598, true, 2),
            (3597, false, 1),
        ] {
            record(&mut writer, ts, ok, items);
        }
        writer
            .conn
            .execute_batch(
                "CREATE TRIGGER reject BEFORE INSERT ON detail
            BEGIN SELECT RAISE(ABORT, 'refused'); END;",
            )
            .unwrap();
        let buffered = writer.buffered_bytes.get();
        assert!(writer.flush(&Counters::default(), 3600).is_err());
        assert_eq!(writer.buffered_bytes.get(), buffered);
        assert_eq!(count(&writer), 0);
        writer.conn.execute_batch("DROP TRIGGER reject").unwrap();
        writer.flush(&Counters::default(), 3601).unwrap();
        record(&mut writer, 3599, true, 5);
        record(&mut writer, 3598, false, 1);
        writer.flush(&Counters::default(), 3602).unwrap();
        assert_eq!(
            decode_all_observations(&writer),
            [
                (3596, 1, 0),
                (3597, 0, 1),
                (3598, 1, 2),
                (3599, 1, 1),
                (3600, 0, 1)
            ]
        );
        let hours = writer
            .conn
            .prepare("SELECT first_ts,last_ts,ok,fail,items FROM access ORDER BY hour")
            .unwrap()
            .query_map([], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, u32>(2)?,
                    r.get::<_, u32>(3)?,
                    r.get::<_, u32>(4)?,
                ))
            })
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        assert_eq!(hours, [(3596, 3599, 3, 4, 5), (3600, 3600, 0, 1, 1)]);
    }

    #[test]
    fn a_full_buffer_accepts_existing_seconds_and_discards_exact_counts() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        let record = |writer: &mut Writer, ts, ok| {
            writer.record(
                10100,
                "com.a",
                Category::Storage,
                "/one".into(),
                MODE_PROBE,
                ok,
                ts,
                0,
            );
        };
        record(&mut writer, 1, true);
        record(&mut writer, 3, false);
        writer.buffered_bytes.set(BUFFER_BYTES);
        record(&mut writer, 1, false);
        record(&mut writer, 2, false);
        record(&mut writer, 3, true);
        assert_eq!(writer.dropped.buffer, 1);
        assert!(writer.discard_batch_for_space());
        assert_eq!(writer.dropped.storage, 4);
        assert_eq!(writer.buffered_bytes.get(), 0);
        assert_eq!(writer.access_bytes, 0);
    }

    #[test]
    fn an_existing_path_needs_no_insert_on_a_later_flush() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        fill(&mut writer);
        writer.flush_access_if_needed().unwrap();
        writer
            .conn
            .execute_batch(
                "CREATE TRIGGER reject BEFORE INSERT ON path
             BEGIN SELECT RAISE(ABORT, 'already recorded'); END;",
            )
            .unwrap();
        fill(&mut writer);
        writer.flush(&Counters::default(), 20).unwrap();
        assert_eq!(count(&writer), 2);
    }

    #[test]
    fn both_tables_receive_a_burst_in_stored_path_order() {
        let mut writer = Writer::open(Path::new(":memory:")).unwrap();
        writer
            .conn
            .execute_batch(
                "CREATE TEMP TABLE writes(kind TEXT, id INTEGER);
             CREATE TEMP TRIGGER hourly AFTER INSERT ON access BEGIN
                 INSERT INTO writes VALUES('hour', NEW.path_id);
             END;
             CREATE TEMP TRIGGER details AFTER INSERT ON detail BEGIN
                 INSERT INTO writes VALUES('detail', NEW.path_id);
             END;",
            )
            .unwrap();
        // Database IDs run opposite to the path IDs assigned in memory.
        for id in (1..=64).rev() {
            let path = format!("/data/{id}");
            writer
                .conn
                .execute("INSERT INTO path VALUES(?1, ?2)", params![id, path])
                .unwrap();
            for ts in [2, 1] {
                writer.record(
                    10100,
                    "com.a",
                    Category::Storage,
                    path.clone(),
                    MODE_PROBE,
                    false,
                    ts,
                    0,
                );
            }
        }
        writer.flush(&Counters::default(), 3).unwrap();
        for kind in ["hour", "detail"] {
            let writes = writer
                .conn
                .prepare("SELECT id FROM writes WHERE kind=?1 ORDER BY rowid")
                .unwrap()
                .query_map([kind], |r| r.get::<_, i64>(0))
                .unwrap()
                .collect::<rusqlite::Result<Vec<_>>>()
                .unwrap();
            let expected = (1..=64).collect::<Vec<_>>();
            assert_eq!(writes, expected);
        }
    }

    #[test]
    fn singleton_stays_implicit_on_same_second_and_promotes_on_new_second() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let path = "/storage/emulated/0/DCIM/promo.jpg";
        let record_one = |w: &mut Writer, ts: i64, ok: bool| {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                path.into(),
                MODE_PROBE,
                ok,
                ts,
                0,
            );
        };

        // 1. Single observation -> implicit=1, zero detail rows, zero detail_bytes.
        record_one(&mut w, 3610, true);
        w.flush(&Counters::default(), 3610).unwrap();
        let state = |w: &Writer| -> (i64, i64, i64, i64, i64) {
            let (ok, fail, implicit): (i64, i64, i64) = w
                .conn
                .query_row("SELECT ok, fail, implicit FROM access", [], |r| {
                    Ok((r.get(0)?, r.get(1)?, r.get(2)?))
                })
                .unwrap();
            let details: i64 = w
                .conn
                .query_row("SELECT count(*) FROM detail", [], |r| r.get(0))
                .unwrap();
            let detail_bytes: i64 = w
                .conn
                .query_row(
                    "SELECT coalesce(sum(detail_bytes), 0) FROM usage_bucket",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            (ok, fail, implicit, details, detail_bytes)
        };
        assert_eq!(state(&w), (1, 0, 1, 0, 0));

        // 2. Second flush at the exact same second -> stays implicit=1, counts summed.
        record_one(&mut w, 3610, false);
        w.flush(&Counters::default(), 3610).unwrap();
        assert_eq!(state(&w), (1, 1, 1, 0, 0));

        // 3. New timestamp in same hour -> promotes to packed detail, implicit=0.
        record_one(&mut w, 3625, true);
        w.flush(&Counters::default(), 3625).unwrap();
        let (ok, fail, implicit, details, detail_bytes) = state(&w);
        assert_eq!((ok, fail, implicit, details), (2, 1, 0, 1));
        let blob: Vec<u8> = w
            .conn
            .query_row("SELECT data FROM detail", [], |r| r.get(0))
            .unwrap();
        assert_eq!(detail_bytes, blob.len() as i64 + DETAIL_ROW_OVERHEAD);
        assert_eq!(
            detail::decode(1, &blob).unwrap(),
            [
                DetailObs {
                    ts: 3610,
                    ok: 1,
                    fail: 1
                },
                DetailObs {
                    ts: 3625,
                    ok: 1,
                    fail: 0
                },
            ]
        );
    }

    #[test]
    fn appending_after_detail_eviction_keeps_implicit_zero_and_records_new_seconds() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        let path = "/storage/emulated/0/DCIM/evicted_append.jpg";
        for ts in [3610, 3620] {
            w.record(
                10100,
                "com.a",
                Category::Storage,
                path.into(),
                MODE_PROBE,
                true,
                ts,
                0,
            );
        }
        w.flush(&Counters::default(), 3620).unwrap();
        // Evict detail (now > 2 hours later) so access stays with implicit=0 and no detail.
        assert_eq!(
            budget::evict_one_batch(&w.conn, 3 * 3600).unwrap(),
            (1, false)
        );

        // Late observation in the same hour records only the new timestamp without fabricating old ones.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            path.into(),
            MODE_PROBE,
            false,
            3650,
            0,
        );
        w.flush(&Counters::default(), 3650).unwrap();

        let (ok, fail, implicit): (i64, i64, i64) = w
            .conn
            .query_row("SELECT ok, fail, implicit FROM access", [], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .unwrap();
        assert_eq!((ok, fail, implicit), (2, 1, 0));
        let blob: Vec<u8> = w
            .conn
            .query_row("SELECT data FROM detail", [], |r| r.get(0))
            .unwrap();
        assert_eq!(
            detail::decode(1, &blob).unwrap(),
            [DetailObs {
                ts: 3650,
                ok: 0,
                fail: 1
            }]
        );
        let bucket_detail: i64 = w
            .conn
            .query_row("SELECT sum(detail_bytes) FROM usage_bucket", [], |r| {
                r.get(0)
            })
            .unwrap();
        assert_eq!(bucket_detail, blob.len() as i64 + DETAIL_ROW_OVERHEAD);
    }

    #[test]
    fn negative_timestamps_use_euclidean_hours_and_promote_cleanly() {
        let mut w = Writer::open(Path::new(":memory:")).unwrap();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/neg".into(),
            MODE_PROBE,
            true,
            -10,
            0,
        );
        w.flush(&Counters::default(), 0).unwrap();
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/neg".into(),
            MODE_PROBE,
            false,
            -5,
            0,
        );
        // i64::MIN would overflow Euclidean hour * 3600; it must be dropped safely.
        w.record(
            10100,
            "com.a",
            Category::Storage,
            "/min".into(),
            MODE_PROBE,
            true,
            i64::MIN,
            0,
        );
        w.flush(&Counters::default(), 0).unwrap();
        assert_eq!(w.dropped.buffer, 1);
        let hour: i64 = w
            .conn
            .query_row("SELECT hour FROM access", [], |r| r.get(0))
            .unwrap();
        assert_eq!(hour, -1);
        assert_eq!(decode_all_observations(&w), [(-10, 1, 0), (-5, 0, 1)]);
    }
}
