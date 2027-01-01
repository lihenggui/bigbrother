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

//! Hourly counts of `IClipboard` metadata probes (`clipboard_probe`).

use std::collections::HashMap;

use rusqlite::{Transaction, params};
use serde::Serialize;

use super::{Reader, Writer};
use crate::{clock::HOUR, record::ClipboardProbeKind};

/// Sample-buffer charge per buffered `(hour, uid, kind)` aggregate.
pub(super) const COST: usize = 64;

type Key = (i64, u32, ClipboardProbeKind);

#[derive(Clone, Copy)]
struct Agg {
    count: u32,
    first_ts: i64,
    last_ts: i64,
}

#[derive(Default)]
pub(super) struct Pending {
    rows: HashMap<Key, Agg>,
}

impl Pending {
    pub(super) fn is_empty(&self) -> bool {
        self.rows.is_empty()
    }

    pub(super) fn len(&self) -> usize {
        self.rows.len()
    }

    pub(super) fn clear(&mut self) {
        self.rows.clear();
    }

    pub(super) fn contains(&self, key: Key) -> bool {
        self.rows.contains_key(&key)
    }

    pub(super) fn add(&mut self, key: Key, ts: i64) {
        self.rows
            .entry(key)
            .and_modify(|agg| {
                agg.count = agg.count.saturating_add(1);
                agg.first_ts = agg.first_ts.min(ts);
                agg.last_ts = agg.last_ts.max(ts);
            })
            .or_insert(Agg {
                count: 1,
                first_ts: ts,
                last_ts: ts,
            });
    }
}

pub(super) fn write(pending: &Pending, tx: &Transaction<'_>) -> rusqlite::Result<()> {
    let mut upsert = tx.prepare_cached(
        "INSERT INTO clipboard_probe (hour, uid, kind, count, first_ts, last_ts)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)
         ON CONFLICT (hour, uid, kind) DO UPDATE SET
             count = count + excluded.count,
             first_ts = min(first_ts, excluded.first_ts),
             last_ts = max(last_ts, excluded.last_ts)",
    )?;
    for (&(hour, uid, kind), agg) in &pending.rows {
        upsert.execute(params![
            hour,
            uid,
            i64::from(kind.code()),
            i64::from(agg.count),
            agg.first_ts,
            agg.last_ts,
        ])?;
    }
    Ok(())
}

impl Writer {
    /// Buffer one clipboard metadata probe for the next flush.
    pub fn clipboard_probe(&mut self, uid: u32, kind: ClipboardProbeKind, ts: i64) {
        let key = (ts.div_euclid(HOUR), uid, kind);
        if self.clipboard_probes.contains(key) || self.reserve_sample(COST) {
            self.clipboard_probes.add(key, ts);
        }
    }
}

/// Summary printed by `bbd clipboard-probes`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
pub struct ClipboardProbesRow {
    pub has_clip: i64,
    pub has_text: i64,
    pub description: i64,
    pub last_ts: Option<i64>,
}

impl Reader {
    /// Sum clipboard metadata probes for `uid` from `since` on.
    pub fn clipboard_probes(&self, uid: u32, since: i64) -> anyhow::Result<ClipboardProbesRow> {
        super::schema::require_schema(self.connection(), super::schema::SCHEMA_VERSION)?;
        let since_hour = since.div_euclid(HOUR);
        let mut stmt = self.connection().prepare(
            "SELECT kind, sum(count), max(last_ts)
             FROM clipboard_probe
             WHERE uid = ?1 AND hour >= ?2 AND last_ts >= ?3
             GROUP BY kind",
        )?;
        let rows = stmt.query_map(params![uid, since_hour, since], |r| {
            Ok((r.get::<_, u8>(0)?, r.get::<_, i64>(1)?, r.get::<_, i64>(2)?))
        })?;
        let mut out = ClipboardProbesRow::default();
        for row in rows {
            let (code, count, last_ts) = row?;
            match ClipboardProbeKind::from_code(code) {
                Some(ClipboardProbeKind::HasClip) => out.has_clip += count,
                Some(ClipboardProbeKind::HasText) => out.has_text += count,
                Some(ClipboardProbeKind::Description) => out.description += count,
                None => continue,
            }
            out.last_ts = Some(out.last_ts.map_or(last_ts, |prev| prev.max(last_ts)));
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        record::{Category, MODE_CALL},
        report,
        store::Counters,
    };

    #[test]
    fn probes_aggregate_by_hour_and_never_affect_reports() {
        let dir = std::env::temp_dir().join(format!("bbd-clip-probes-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let db = dir.join("bb.db");
        let mut w = Writer::open(&db).unwrap();
        w.record(
            10100,
            "com.example.chat",
            Category::Service,
            "binder:android.content.IClipboard/getPrimaryClip".into(),
            MODE_CALL,
            true,
            7205,
            0,
        );
        w.flush(&Counters::default(), 7205).unwrap();

        let before = {
            let r = Reader::open(&db).unwrap();
            serde_json::to_string(&(
                report::apps(&r, 0).unwrap(),
                report::files(&r, &[10100], &[], None, None, None, 0, 100, 0).unwrap(),
                report::timeline(&r, 0, 20_000, 100).unwrap(),
            ))
            .unwrap()
        };

        for i in 0..10_000 {
            let kind = match i % 3 {
                0 => ClipboardProbeKind::HasClip,
                1 => ClipboardProbeKind::HasText,
                _ => ClipboardProbeKind::Description,
            };
            w.clipboard_probe(10100, kind, 7200 + (i % 600));
        }
        w.flush(&Counters::default(), 7800).unwrap();

        let r = Reader::open(&db).unwrap();
        let after = serde_json::to_string(&(
            report::apps(&r, 0).unwrap(),
            report::files(&r, &[10100], &[], None, None, None, 0, 100, 0).unwrap(),
            report::timeline(&r, 0, 20_000, 100).unwrap(),
        ))
        .unwrap();
        assert_eq!(before, after);

        let probes = r.clipboard_probes(10100, 0).unwrap();
        assert_eq!(probes.has_clip, 3334);
        assert_eq!(probes.has_text, 3333);
        assert_eq!(probes.description, 3333);
        assert_eq!(probes.last_ts, Some(7799));
        assert_eq!(
            r.clipboard_probes(10200, 0).unwrap(),
            ClipboardProbesRow::default()
        );

        drop((r, w));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
