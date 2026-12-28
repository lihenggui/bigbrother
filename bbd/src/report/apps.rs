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

//! Totals per app from the recorded rows, for the app list.
//!
//! An app touches the same paths hour after hour, and each counts once.
//! SQLite would have to sort every row to group them. The rows are read as
//! they are stored instead, and each path of an app keeps one byte.

use std::{
    cmp::Reverse,
    collections::{BTreeSet, HashMap, hash_map::Entry},
    hash::{BuildHasherDefault, Hasher},
};

use rusqlite::{Connection, OptionalExtension as _, params};
use serde::Serialize;

use super::{Accesses, Held, InForce, access_window, count_folder};
use crate::{
    paths,
    record::{ASKED, Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
    rules,
    store::Reader,
};

/// How many of an app's folders the list names.
const TOP_FOLDERS: usize = 3;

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
    /// Files it opened while its isolation gave it a storage of its own.
    /// They are in no other count but `storage`.
    pub files_withheld: i64,
    /// Collections of the media library, document trees and the like that
    /// it queried successfully, and those that its isolation left empty.
    pub collections_read: i64,
    pub collections_withheld: i64,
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
    /// was refused that topic. Writing to the clipboard obtains nothing.
    pub obtained: Vec<&'static str>,
    /// Those of `topics` it asked for while its isolation was in force,
    /// which gave it nothing, and did not obtain at another time.
    pub withheld: Vec<&'static str>,
    pub ok: i64,
    pub fail: i64,
    pub last_ts: i64,
}

/// A file was opened, not just looked for.
const OPENED: u8 = 1;
/// It succeeded, or the app asked and the answer is not seen.
const SUCCEEDED: u8 = 2;
/// The system reported the success.
const CONFIRMED: u8 = 4;
const FAILED: u8 = 8;

/// Mixes an interned path's ID with its category. Both come from this
/// database, one lookup per row, so the hash only has to be quick.
#[derive(Default)]
struct PathKeyHasher(u64);

impl Hasher for PathKeyHasher {
    fn finish(&self) -> u64 {
        self.0
    }

    fn write(&mut self, bytes: &[u8]) {
        for &byte in bytes {
            self.write_u64(u64::from(byte));
        }
    }

    fn write_u64(&mut self, n: u64) {
        let mixed = (self.0 ^ n).wrapping_mul(0x9e37_79b9_7f4a_7c15);
        self.0 = mixed ^ (mixed >> 32);
    }
}

/// Path ID and category, packed by [`path_key`], to what happened to it.
type PathFlags = HashMap<u64, u8, BuildHasherDefault<PathKeyHasher>>;

/// By the same key, what was in force when it happened.
type PathsHeld = HashMap<u64, PathHeld, BuildHasherDefault<PathKeyHasher>>;

/// What was in force during accesses to a path, and their modes combined.
#[derive(Clone, Copy, Default)]
struct PathHeld {
    any: (Held, Mode),
    /// Only those that opened it, for a user file: that it was found before
    /// says nothing about them.
    opened: (Held, Mode),
}

/// Category codes take the lowest byte.
fn path_key(path_id: i64, cat: u8) -> u64 {
    (path_id as u64) << 8 | u64::from(cat)
}

#[derive(Default)]
struct Totals {
    uid: u32,
    /// Almost always one, and few where apps share a uid.
    packages: Vec<i64>,
    ok: i64,
    fail: i64,
    last_ts: i64,
    paths: PathFlags,
    /// Only for an app that was isolated.
    held: Option<PathsHeld>,
}

fn flags_of(mode: Mode, ok: i64, fail: i64) -> u8 {
    let mut flags = 0;
    if ok > 0 {
        flags |= SUCCEEDED;
        if mode & NOT_FILE_OPEN == 0 && mode & FILE_OPEN != 0 {
            flags |= OPENED;
        }
        if mode & ASKED == 0 {
            flags |= CONFIRMED;
        }
    }
    if fail > 0 {
        flags |= FAILED;
    }
    flags
}

/// Unary + keeps the timestamp index from causing a table lookup per row
/// when all the records are read. Time windows seek inside the subquery.
pub(super) fn rows_sql(since: i64) -> String {
    format!(
        "SELECT access.uid, access.pkg_id, access.cat, access.path_id, access.mode,
                access.ok, access.fail, access.last_ts, access.first_ts,
                access.items
           FROM {}
          WHERE +access.last_ts >= ?1",
        access_window(since)
    )
}

/// The rows of one hour are stored app by app, so the app rarely changes
/// from one row to the next.
fn read_totals(conn: &Connection, since: i64, in_force: &InForce) -> anyhow::Result<Vec<Totals>> {
    let mut stmt = conn.prepare(&rows_sql(since))?;
    let mut rows = stmt.query(params![since])?;
    let mut apps: Vec<Totals> = Vec::new();
    let mut slots = HashMap::<u32, usize>::new();
    let mut current = 0;
    while let Some(row) = rows.next()? {
        let uid: u32 = row.get(0)?;
        if apps.get(current).is_none_or(|app| app.uid != uid) {
            current = match slots.entry(uid) {
                Entry::Occupied(slot) => *slot.get(),
                Entry::Vacant(slot) => {
                    apps.push(Totals {
                        uid,
                        held: in_force.covers(uid).then(PathsHeld::default),
                        ..Totals::default()
                    });
                    *slot.insert(apps.len() - 1)
                }
            };
        }
        let app = &mut apps[current];
        let package = row.get(1)?;
        if !app.packages.contains(&package) {
            app.packages.push(package);
        }
        let (ok, fail): (i64, i64) = (row.get(5)?, row.get(6)?);
        app.ok += ok;
        app.fail += fail;
        let last_ts = row.get(7)?;
        app.last_ts = app.last_ts.max(last_ts);
        let key = path_key(row.get(3)?, row.get(2)?);
        let mode = row.get(4)?;
        *app.paths.entry(key).or_default() |= flags_of(mode, ok, fail);
        if let Some(paths) = &mut app.held {
            let path = paths.entry(key).or_default();
            let accesses = Accesses {
                uid,
                cat: Category::from_code(row.get(2)?).unwrap_or(Category::Storage),
                ok,
                items: row.get(9)?,
                first_ts: row.get(8)?,
                last_ts,
            };
            let items = in_force.during(&accesses);
            path.any.0.add(items, ok > 0);
            path.any.1 |= mode;
            if flags_of(mode, ok, fail) & OPENED != 0 {
                path.opened.0.add(items, true);
                path.opened.1 |= mode;
            }
        }
    }
    Ok(apps)
}

/// What the paths of an app say about it.
#[derive(Default)]
struct Kinds {
    read: HashMap<String, u32>,
    touched: HashMap<String, u32>,
    topics: BTreeSet<&'static str>,
    /// Topics with a success the system reported.
    obtained: BTreeSet<&'static str>,
    /// Topics the app only asked for, and those it was refused.
    asked: BTreeSet<&'static str>,
    refused: BTreeSet<&'static str>,
    withheld: BTreeSet<&'static str>,
}

impl Kinds {
    fn add_file(&mut self, app: &mut AppRow, folder: Option<&str>, flags: u8, withheld: bool) {
        let opened = flags & OPENED != 0;
        app.storage += 1;
        if withheld {
            app.files_withheld += i64::from(opened);
            return;
        }
        app.files_read += i64::from(opened);
        app.files_found += i64::from(!opened && flags & SUCCEEDED != 0);
        if let Some(folder) = folder {
            count_folder(&mut self.touched, folder);
            if opened {
                count_folder(&mut self.read, folder);
            }
        }
    }

    fn add_request(&mut self, topic: &'static str, flags: u8, withheld: bool) {
        if withheld {
            self.withheld.insert(topic);
            return;
        }
        if flags & CONFIRMED != 0 {
            self.obtained.insert(topic);
        } else if flags & SUCCEEDED != 0 {
            self.asked.insert(topic);
        }
        if flags & FAILED != 0 {
            self.refused.insert(topic);
        }
    }

    fn finish(self, app: &mut AppRow) {
        // Prefer folders of successful opens, then those merely touched.
        let folders = if self.read.is_empty() {
            self.touched
        } else {
            self.read
        };
        app.folder_count = folders.len();
        let mut ranked: Vec<_> = folders.into_iter().collect();
        ranked.sort_unstable_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        app.folders = ranked
            .into_iter()
            .take(TOP_FOLDERS)
            .map(|(name, _)| name)
            .collect();
        app.topics = self.topics.into_iter().collect();
        // What an app asked for counts as obtained unless the system refused
        // it that kind of data, as it reports for the clipboard or the
        // location; most requests have no other record to tell.
        let mut obtained = self.obtained;
        obtained.extend(self.asked.difference(&self.refused));
        app.withheld = self.withheld.difference(&obtained).copied().collect();
        app.obtained = obtained.into_iter().collect();
    }
}

/// The counter of a category other than shared storage.
fn count_of(app: &mut AppRow, cat: Category) -> &mut i64 {
    match cat {
        Category::Storage => &mut app.storage,
        Category::Device => &mut app.device,
        Category::System => &mut app.system,
        Category::Process => &mut app.process,
        Category::Provider => &mut app.provider,
        Category::Network => &mut app.network,
        Category::Command => &mut app.command,
        Category::Personal => &mut app.personal,
        Category::Service => &mut app.service,
        Category::Permission => &mut app.permission,
    }
}

/// One path of one app.
struct Touched {
    path_id: i64,
    cat: u8,
    flags: u8,
    app: usize,
}

/// Apps often share a path, so go through them by path and classify it once.
fn classify(
    conn: &Connection,
    totals: &[Totals],
    in_force: &InForce,
    apps: &mut [AppRow],
) -> anyhow::Result<()> {
    let mut touched: Vec<Touched> = totals
        .iter()
        .enumerate()
        .flat_map(|(app, totals)| {
            totals.paths.iter().map(move |(&key, &flags)| Touched {
                path_id: (key >> 8) as i64,
                cat: key as u8,
                flags,
                app,
            })
        })
        .collect();
    touched.sort_unstable_by_key(|t| t.path_id);
    let mut kinds: Vec<Kinds> = totals.iter().map(|_| Kinds::default()).collect();
    let mut lookup = conn.prepare("SELECT path FROM path WHERE id = ?1")?;
    for same in touched.chunk_by(|a, b| a.path_id == b.path_id) {
        let mut rows = lookup.query([same[0].path_id])?;
        let row = rows.next()?;
        let path = match row {
            Some(row) => Some(row.get_ref(0)?.as_str()?),
            None => None,
        };
        let folder = path.and_then(paths::top_level_folder);
        let mut topic = None;
        for t in same {
            let app = &mut apps[t.app];
            let flags = t.flags;
            let held = totals[t.app]
                .held
                .as_ref()
                .and_then(|paths| paths.get(&path_key(t.path_id, t.cat)))
                .copied()
                .unwrap_or_default();
            let opened_file = t.cat == Category::Storage.code() && flags & OPENED != 0;
            let (held, modes) = if opened_file { held.opened } else { held.any };
            let uid = totals[t.app].uid;
            let items =
                |cat, topic| in_force.items_of(uid, cat, path.unwrap_or_default(), topic, modes);
            match Category::from_code(t.cat) {
                Some(cat @ Category::Storage) => {
                    let withheld = items(cat, None).is_some_and(|items| held.by(items));
                    kinds[t.app].add_file(app, folder, flags, withheld);
                }
                Some(cat @ Category::Provider) => {
                    app.provider += 1;
                    if items(cat, None).is_some_and(|items| held.by(items)) {
                        app.collections_withheld += 1;
                    } else {
                        app.collections_read += i64::from(flags & SUCCEEDED != 0);
                    }
                }
                Some(cat) => {
                    *count_of(app, cat) += 1;
                    if let Some(topic) =
                        *topic.get_or_insert_with(|| path.and_then(rules::topic_of))
                    {
                        kinds[t.app].topics.insert(topic);
                        if let Some(items) = items(cat, Some(topic)) {
                            kinds[t.app].add_request(topic, flags, held.by(items));
                        }
                    }
                }
                None => {}
            }
        }
    }
    for (kinds, app) in kinds.into_iter().zip(apps) {
        kinds.finish(app);
    }
    Ok(())
}

/// The name that sorts last, so that the result is stable.
fn package_name(conn: &Connection, ids: &[i64]) -> anyhow::Result<String> {
    let mut lookup = conn.prepare_cached("SELECT name FROM package WHERE id = ?1")?;
    let mut last = String::new();
    for id in ids {
        let name: Option<String> = lookup.query_row([id], |r| r.get(0)).optional()?;
        last = last.max(name.unwrap_or_default());
    }
    Ok(last)
}

/// One row per uid, most recently active first.
pub fn apps(reader: &Reader, since: i64) -> anyhow::Result<Vec<AppRow>> {
    reader.require_split_schema()?;
    // One snapshot throughout: an ID can be given to another path once the
    // last record of the first is gone.
    let tx = reader.connection().unchecked_transaction()?;
    let in_force = InForce::of(reader);
    let totals = read_totals(&tx, since, &in_force)?;
    let mut apps = totals
        .iter()
        .map(|app| {
            Ok(AppRow {
                uid: app.uid,
                pkg: package_name(&tx, &app.packages)?,
                ok: app.ok,
                fail: app.fail,
                last_ts: app.last_ts,
                ..AppRow::default()
            })
        })
        .collect::<anyhow::Result<Vec<_>>>()?;
    classify(&tx, &totals, &in_force, &mut apps)?;
    tx.commit()?;
    apps.sort_unstable_by_key(|app| (Reverse(app.last_ts), app.uid));
    Ok(apps)
}
