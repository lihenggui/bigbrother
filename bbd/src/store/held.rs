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
//! When which items of an app's isolation were in force (`sandbox.db`), so
//! that a report can tell the requests that got nothing from those that got
//! the data.

use std::{
    borrow::Cow,
    collections::{BTreeMap, BTreeSet},
};

use rusqlite::{Connection, OpenFlags, Transaction, params};

use super::{
    sandbox::{SandboxReader, SandboxStore},
    sandbox_schema::table_exists,
};
use crate::sandbox_item::VISIBLE_HELD;

/// 2024. A clock before that is not set yet.
const CLOCK_NOT_SET: i64 = 1_704_067_200;

/// Three times as long as records are kept by default.
const KEPT_SECONDS: i64 = 90 * 24 * 3600;

/// A time during which `items` were in force for `uid` without a break.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeldSpan {
    pub uid: u32,
    pub items: BTreeSet<String>,
    pub started: i64,
    /// When they were last found in force, or `None` while they are.
    pub ended: Option<i64>,
}

/// An item, or what is written down with one.
pub type HeldName = Cow<'static, str>;

/// How what is in force for an app changed.
pub struct HeldChange {
    pub uid: u32,
    pub began: BTreeSet<HeldName>,
    /// Each with the time it was last found in force.
    pub ended: BTreeMap<HeldName, i64>,
}

fn joined<'a>(items: impl IntoIterator<Item = &'a str>) -> String {
    items.into_iter().collect::<Vec<_>>().join(",")
}

fn spans(conn: &Connection) -> anyhow::Result<Vec<HeldSpan>> {
    let mut stmt = conn.prepare("SELECT uid, items, started, seen, open FROM sandbox_held")?;
    let spans = stmt
        .query_map([], |r| {
            let (seen, open): (i64, bool) = (r.get(3)?, r.get(4)?);
            Ok(HeldSpan {
                uid: r.get(0)?,
                items: r.get_ref(1)?.as_str()?.split(',').map(Into::into).collect(),
                started: r.get(2)?,
                ended: (!open).then_some(seen),
            })
        })?
        .collect::<Result<_, _>>()?;
    Ok(spans)
}

/// Splits the items that are no longer in force off the spans still open.
fn end_items(
    tx: &Transaction<'_>,
    uid: u32,
    ended: &BTreeMap<HeldName, i64>,
) -> anyhow::Result<()> {
    let open: Vec<(i64, String, i64)> = tx
        .prepare("SELECT rowid, items, started FROM sandbox_held WHERE uid = ?1 AND open")?
        .query_map([uid], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
        .collect::<Result<_, _>>()?;
    for (row, items, started) in open {
        let mut over: BTreeMap<i64, Vec<&str>> = BTreeMap::new();
        let mut left = Vec::new();
        for item in items.split(',') {
            match ended.get(item) {
                Some(&at) => over.entry(at).or_default().push(item),
                None => left.push(item),
            }
        }
        if over.is_empty() {
            continue;
        }
        if left.is_empty() {
            tx.execute("DELETE FROM sandbox_held WHERE rowid = ?1", params![row])?;
        } else {
            tx.execute(
                "UPDATE sandbox_held SET items = ?2 WHERE rowid = ?1",
                params![row, joined(left)],
            )?;
        }
        for (at, items) in over {
            tx.execute(
                "INSERT INTO sandbox_held (uid, items, started, seen, open)
                 VALUES (?1, ?2, ?3, ?4, 0)",
                params![uid, joined(items), started, at],
            )?;
        }
    }
    Ok(())
}

impl SandboxStore {
    /// Write down what came into force at `now` and what no longer is.
    pub fn change_held(&self, changes: &[HeldChange], now: i64) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            for change in changes {
                if !change.ended.is_empty() {
                    end_items(tx, change.uid, &change.ended)?;
                }
                if !change.began.is_empty() {
                    tx.execute(
                        "INSERT INTO sandbox_held (uid, items, started, seen, open)
                         VALUES (?1, ?2, ?3, ?3, 1)",
                        params![
                            change.uid,
                            joined(change.began.iter().map(AsRef::as_ref)),
                            now
                        ],
                    )?;
                }
            }
            Ok(())
        })
    }

    /// Write down when each app's items in force were last all found so.
    pub fn confirm_held(&self, seen: &[(u32, i64)]) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            let mut confirm =
                tx.prepare("UPDATE sandbox_held SET seen = ?2 WHERE uid = ?1 AND open")?;
            for (uid, at) in seen {
                confirm.execute(params![uid, at])?;
            }
            Ok(())
        })
    }

    /// When the latest access on record was, if there is any.
    pub fn newest_record(&self) -> anyhow::Result<Option<i64>> {
        if !self.telemetry_db.exists() {
            return Ok(None);
        }
        let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let conn = Connection::open_with_flags(&self.telemetry_db, flags)?;
        if !table_exists(&conn, "access")? {
            return Ok(None);
        }
        Ok(conn.query_row("SELECT max(last_ts) FROM access", [], |r| r.get(0))?)
    }

    /// End what the last daemon left open when it was last found in force:
    /// what happened after that is not known.
    pub fn end_held(&self, now: i64) -> anyhow::Result<()> {
        self.write_sandbox(|tx| {
            tx.execute("UPDATE sandbox_held SET open = 0 WHERE open", [])?;
            tx.execute(
                "DELETE FROM sandbox_held WHERE seen < ?1",
                params![now - KEPT_SECONDS],
            )?;
            Self::forget_held_after(tx, now)
        })
    }

    /// The clock was set back to `now`: the times after it come again, and
    /// what was in force the first time says nothing about the second. What
    /// still is in force keeps its start: before that, it was not.
    pub fn rewind_held(&self, now: i64) -> anyhow::Result<()> {
        self.write_sandbox(|tx| Self::forget_held_after(tx, now))
    }

    fn forget_held_after(tx: &Transaction<'_>, now: i64) -> anyhow::Result<()> {
        // Without a battery for its clock a device starts in 1970, until it
        // learns the time. That is not a time set back.
        if now < CLOCK_NOT_SET {
            return Ok(());
        }
        tx.execute(
            "UPDATE sandbox_held SET seen = ?1 WHERE seen > ?1",
            params![now],
        )?;
        // An app that could be seen however briefly may have been looked up.
        tx.execute(
            "DELETE FROM sandbox_held
              WHERE NOT open AND started >= seen AND instr(items, ?1) = 0",
            params![VISIBLE_HELD],
        )?;
        Ok(())
    }

    /// The uid may belong to another installation from now on.
    pub(super) fn forget_held(tx: &Transaction<'_>, uid: u32) -> anyhow::Result<()> {
        tx.execute("DELETE FROM sandbox_held WHERE uid = ?1", params![uid])?;
        Ok(())
    }

    #[cfg(test)]
    pub fn held_spans(&self) -> anyhow::Result<Vec<HeldSpan>> {
        spans(&self.conn)
    }

    #[cfg(test)]
    pub fn total_changes(&self) -> u64 {
        self.conn.total_changes()
    }
}

impl SandboxReader {
    /// When what was in force for the apps, in no particular order.
    pub fn held_spans(&self) -> anyhow::Result<Vec<HeldSpan>> {
        if !table_exists(self.connection(), "sandbox_held")? {
            return Ok(Vec::new());
        }
        // The daemon deletes them only as it starts.
        let oldest = crate::clock::now() - KEPT_SECONDS;
        let mut spans = spans(self.connection())?;
        spans.retain(|span| span.ended.is_none_or(|ended| ended >= oldest));
        Ok(spans)
    }
}
