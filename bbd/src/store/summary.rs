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

//! Disposable all-time app summaries. Only the recorder writes the cache.
//! The two files commit independently. A reader uses cached rows only
//! inside a pair of snapshots with the same random access revision.

use std::{
    fs, io,
    os::unix::fs::MetadataExt as _,
    path::{Path, PathBuf},
    time::Duration,
};

use rusqlite::{Connection, ErrorCode, OpenFlags, Rows, params};

use super::{Reader, revision};
use crate::record::{ASKED, FILE_OPEN, NOT_FILE_OPEN};
use worker::Delta;

#[cfg(test)]
mod tests;
pub(super) mod worker;

const FORMAT: i32 = 3;
const CACHE_BYTES: u64 = 64 * 1024 * 1024;

fn cache_path(source: &Path) -> PathBuf {
    let mut name = source.as_os_str().to_owned();
    name.push(".summary");
    name.into()
}

/// Use exactly the same grouping for a rebuild and a direct report.
/// Unary + keeps the timestamp index from causing a table lookup per row
/// when we need all the records. Time windows seek inside the subquery.
pub(crate) fn grouped(source: &str, pkg_table: &str) -> String {
    format!(
        "SELECT access.uid, max(pkg.name), access.cat, access.path_id,
                max(access.ok > 0 AND (access.mode & ?2) = 0 AND (access.mode & ?3) != 0),
                sum(access.ok), sum(access.fail), max(access.last_ts),
                max(access.ok > 0 AND (access.mode & ?4) = 0)
           FROM {source}
           CROSS JOIN {pkg_table} pkg ON pkg.id = access.pkg_id
          WHERE +access.last_ts >= ?1
          GROUP BY +access.path_id, access.uid, access.cat
          ORDER BY +access.path_id, access.uid, access.cat"
    )
}

impl Reader {
    /// Cache failures, including a busy or damaged file, must not make the
    /// source unreadable. The caller retries its entire query on a miss.
    pub(crate) fn cached_apps<T>(
        &self,
        read: impl FnOnce(&mut Rows<'_>) -> anyhow::Result<T>,
    ) -> Option<T> {
        // No cache error is authoritative, even if it occurs halfway through.
        self.try_cached_apps(read).unwrap_or_default()
    }

    fn try_cached_apps<T>(
        &self,
        read: impl FnOnce(&mut Rows<'_>) -> anyhow::Result<T>,
    ) -> anyhow::Result<Option<T>> {
        let Some(source) = self.connection().path().filter(|p| !p.is_empty()) else {
            return Ok(None);
        };
        let path = cache_path(Path::new(source));
        let original = path.symlink_metadata()?;
        if !self.connection().is_autocommit() || !original.is_file() {
            return Ok(None);
        }
        // Pin the path dictionary before checking the cache. A path ID may
        // be reused after the last reference to it expires.
        let records = self.connection().unchecked_transaction()?;
        let Some(version) = revision::read(&records)? else {
            return Ok(None);
        };
        let mut cache = Connection::open_with_flags(
            &path,
            OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NOFOLLOW,
        )?;
        // Only the all-time reader waits briefly for a just-committed
        // batch. The recorder keeps draining the kernel buffer.
        cache.busy_timeout(Duration::from_millis(5))?;
        for delay in [0, 2, 4, 8, 16] {
            if delay > 0 {
                std::thread::sleep(Duration::from_millis(delay));
            }
            let tx = cache.transaction()?;
            match tx.pragma_query_value(None, "user_version", |r| r.get::<_, i32>(0)) {
                Ok(FORMAT) => {}
                Err(e)
                    if matches!(
                        e.sqlite_error_code(),
                        Some(ErrorCode::DatabaseBusy | ErrorCode::DatabaseLocked)
                    ) =>
                {
                    continue;
                }
                _ => return Ok(None),
            }
            if revision::read(&tx)? == Some(version) {
                // An open descriptor can outlive a discarded cache and
                // its journal. Never validate it against the replacement.
                if original.ino() != path.symlink_metadata()?.ino()
                    || !valid_file(&tx, &path, CACHE_BYTES)?
                {
                    return Ok(None);
                }
                let mut stmt = tx.prepare(READ)?;
                return Ok(Some(read(&mut stmt.query([])?)?));
            }
        }
        Ok(None)
    }
}

const READ: &str = "SELECT uid, pkg, cat, path_id, opened, ok, fail, last_ts, confirmed
                      FROM summary ORDER BY path_id, uid, cat";

const SCHEMA: &str = "
    CREATE TABLE meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID;
    CREATE TABLE summary (
        uid INTEGER NOT NULL,
        pkg TEXT NOT NULL,
        cat INTEGER NOT NULL,
        path_id INTEGER NOT NULL,
        opened INTEGER NOT NULL,
        ok INTEGER NOT NULL,
        fail INTEGER NOT NULL,
        last_ts INTEGER NOT NULL,
        confirmed INTEGER NOT NULL,
        PRIMARY KEY (path_id, uid, cat)
    ) WITHOUT ROWID;";

/// On conflict the recorder keeps the original category and package of
/// the hourly row. Read them back from that exact row. Only the counts
/// are deltas, since the open flag and timestamp are monotonic.
const APPLY: &str = "
    INSERT INTO summary
    SELECT a.uid, pkg.name, a.cat, a.path_id,
           a.ok > 0 AND (a.mode & ?2) = 0 AND (a.mode & ?3) != 0,
           json_extract(d.value, '$[4]'), json_extract(d.value, '$[5]'), a.last_ts,
           a.ok > 0 AND (a.mode & ?4) = 0
      FROM json_each(?1) d CROSS JOIN records.access a
        ON (a.hour, a.uid, a.path_id, a.mode) =
           (json_extract(d.value, '$[0]'), json_extract(d.value, '$[1]'),
            json_extract(d.value, '$[2]'), json_extract(d.value, '$[3]'))
      JOIN records.package pkg ON pkg.id = a.pkg_id
     WHERE a.last_ts >= 0
    ON CONFLICT(path_id, uid, cat) DO UPDATE SET
        pkg = max(pkg, excluded.pkg),
        opened = max(opened, excluded.opened),
        ok = ok + excluded.ok,
        fail = fail + excluded.fail,
        last_ts = max(last_ts, excluded.last_ts),
        confirmed = max(confirmed, excluded.confirmed)";

#[derive(Debug, PartialEq)]
enum Refresh {
    Current,
    Applied,
    Rebuilt,
}

fn refresh(source: &Path, delta: Option<&Delta>, budget: u64) -> anyhow::Result<Refresh> {
    let mut db = open_cache(source, budget)?;
    let tx = db.transaction()?;
    let current: i64 = tx.query_row(
        "SELECT value FROM records.meta WHERE key = ?1",
        [revision::KEY],
        |r| r.get(0),
    )?;
    let cached = revision::read(&tx)?;
    if cached == Some(current) {
        return Ok(Refresh::Current);
    }
    let outcome = match delta {
        Some(batch) if cached == Some(batch.previous) && batch.current == current => {
            let updated = tx.execute(
                APPLY,
                params![
                    serde_json::to_string(&batch.rows)?,
                    NOT_FILE_OPEN,
                    FILE_OPEN,
                    ASKED
                ],
            )?;
            anyhow::ensure!(updated == batch.rows.len(), "incomplete app summary update");
            Refresh::Applied
        }
        _ => {
            // Initial fill, a missed batch or a deletion. Maxima and
            // successful opens cannot be recovered by subtracting counts.
            tx.execute("DELETE FROM summary", [])?;
            let sql = format!(
                "INSERT INTO summary {}",
                grouped("records.access AS access", "records.package")
            );
            tx.execute(&sql, params![0, NOT_FILE_OPEN, FILE_OPEN, ASKED])?;
            Refresh::Rebuilt
        }
    };
    tx.execute(
        "INSERT OR REPLACE INTO meta (key, value) VALUES (?1, ?2)",
        params![revision::KEY, current],
    )?;
    tx.commit()?;
    Ok(outcome)
}

fn open_cache(source: &Path, budget: u64) -> anyhow::Result<Connection> {
    let path = cache_path(source);
    let db = match open_file(&path, budget)? {
        Some(db) => db,
        None => {
            discard(&path)?;
            open_file(&path, budget)?.ok_or_else(|| anyhow::anyhow!("invalid new app summary"))?
        }
    };

    // Opening the source read-only also prevents ATTACH from creating an
    // empty telemetry file if the module was removed during a refresh.
    let source = source
        .to_str()
        .ok_or_else(|| anyhow::anyhow!("invalid database name"))?;
    let escaped = source
        .replace('%', "%25")
        .replace('?', "%3F")
        .replace('#', "%23");
    db.execute(
        "ATTACH DATABASE ?1 AS records",
        [format!("file:{escaped}?mode=ro")],
    )?;
    Ok(db)
}

/// Return None only for a disposable file we cannot reuse. A lock or
/// transient I/O error must not cause another connection's file to be lost.
fn open_file(path: &Path, budget: u64) -> anyhow::Result<Option<Connection>> {
    match path.symlink_metadata() {
        Ok(m) if !m.is_file() => anyhow::bail!("invalid summary file"),
        Ok(m) if m.len() > budget => return Ok(None),
        Ok(_) => {}
        // A previous discard may have stopped after unlinking the database.
        Err(e) if e.kind() == io::ErrorKind::NotFound => discard_journals(path)?,
        Err(e) => return Err(e.into()),
    }
    let mut db =
        Connection::open_with_flags(path, OpenFlags::default() | OpenFlags::SQLITE_OPEN_NOFOLLOW)?;
    db.busy_timeout(Duration::from_millis(300))?;
    let size: u32 = db.pragma_query_value(None, "page_size", |r| r.get(0))?;
    // SQLite clamps max_page_count upwards for an existing oversized file.
    let pages: u32 = db.pragma_update_and_check(
        None,
        "max_page_count",
        u32::try_from(budget / u64::from(size))?,
        |r| r.get(0),
    )?;
    if u64::from(pages) * u64::from(size) > budget {
        return Ok(None);
    }
    match db.pragma_query_value(None, "user_version", |r| r.get::<_, i32>(0))? {
        0 => {
            let tx = db.transaction()?;
            if tx.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema)", [], |r| {
                r.get(0)
            })? {
                return Ok(None);
            }
            tx.execute_batch(SCHEMA)?;
            tx.pragma_update(None, "user_version", FORMAT)?;
            tx.commit()?;
        }
        FORMAT => {
            if !valid_file(&db, path, budget)? {
                return Ok(None);
            }
            // SQLITE_ERROR preparing these fixed statements means a
            // missing table or column, even if the version still matches.
            for sql in [READ, "SELECT key, value FROM meta"] {
                if let Err(e) = db.prepare(sql) {
                    if e.sqlite_error_code() == Some(rusqlite::ErrorCode::Unknown) {
                        return Ok(None);
                    }
                    return Err(e.into());
                }
            }
        }
        _ => return Ok(None),
    }
    Ok(Some(db))
}

/// A surviving version and revision alone do not establish that the
/// last page is intact, or that the key used for increments still exists.
fn valid_file(db: &Connection, path: &Path, budget: u64) -> anyhow::Result<bool> {
    let bytes = path.symlink_metadata()?.len();
    let mode: String = db.pragma_query_value(None, "journal_mode", |r| r.get(0))?;
    if mode != "delete" || bytes > budget || bytes != super::budget::file_bytes(db)? {
        return Ok(false);
    }
    Ok(db.query_row(
        "SELECT count(*) = 3 FROM pragma_table_info('summary')
         WHERE (name, pk) IN (('path_id', 1), ('uid', 2), ('cat', 3))",
        [],
        |r| r.get(0),
    )?)
}

/// Never expose a partially committed database without its hot journal.
/// A failure at any step leaves either a recoverable database or no cache.
fn discard(path: &Path) -> io::Result<()> {
    remove_if_present(path)?;
    discard_journals(path)
}

fn discard_journals(path: &Path) -> io::Result<()> {
    for suffix in ["-journal", "-wal", "-shm"] {
        let mut file = path.as_os_str().to_owned();
        file.push(suffix);
        remove_if_present(Path::new(&file))?;
    }
    Ok(())
}

fn remove_if_present(file: &Path) -> io::Result<()> {
    match fs::remove_file(file) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}
