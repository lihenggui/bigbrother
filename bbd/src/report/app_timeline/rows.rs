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

//! Display grouping, row aggregation, deterministic sorting and hour
//! fingerprinting for `app_timeline`.

use std::{
    borrow::Cow,
    cmp::{Ordering, Reverse},
    collections::{BTreeMap, HashMap},
};

use rusqlite::{Connection, OptionalExtension as _, Statement};

use super::{AppTimelineRow, Granularity};
use crate::{
    paths,
    record::{Category, FILE_OPEN, MODE_DIR, Mode, NOT_FILE_OPEN},
    report::{SUBJECTS_LISTED, SubjectCount},
    rules, topic,
};

/// Maximum subject entries carried on a single `SUBJECTS_LISTED` row.
pub(super) const MAX_SUBJECTS: usize = 64;

/// Maximum preview subjects carried for detail-bearing topics and storage bursts.
pub(super) const MAX_PREVIEW_SUBJECTS: usize = 12;

/// Maximum top-level folders named on a coalesced storage burst.
const TOP_FOLDERS: usize = 3;

/// Topics that carry bounded subject previews in `app_timeline` so the UI can
/// show what commands ran, which apps were probed, which properties or device
/// identifiers were requested, or which personal collection was queried.
const PREVIEW_TOPICS: &[&str] = &[
    topic::SHELL_COMMAND,
    topic::ROOT_CHECK,
    topic::APP_PROBE,
    topic::INSTALLED_APPS,
    topic::SYSTEM_PROPERTIES,
    topic::SYSTEM_SETTINGS,
    topic::PHONE_IDENTITY,
    topic::WIFI_INFO,
    topic::LOCATION,
    topic::LOCAL_PORTS,
    topic::LOCAL_NETWORK,
    topic::DEVICE_DISCOVERY,
    topic::CONTACTS,
    topic::MESSAGES,
    topic::CALENDAR,
];

/// Subject cap for `(cat, topic)`: 64 for `SUBJECTS_LISTED` (exhaustive for
/// clipboard/sensors), 12 for detail-bearing topics and shared storage, or
/// `None` when the row title already says everything.
pub(super) fn subject_cap(cat: &str, topic_id: Option<&str>) -> Option<usize> {
    if cat == Category::Storage.as_str() {
        return Some(MAX_PREVIEW_SUBJECTS);
    }
    let t = topic_id?;
    if SUBJECTS_LISTED.contains(&t) {
        Some(MAX_SUBJECTS)
    } else if PREVIEW_TOPICS.contains(&t) {
        Some(MAX_PREVIEW_SUBJECTS)
    } else {
        None
    }
}

const FLAG_TOUCHED: u8 = 1;
const FLAG_OPENED: u8 = 2;
const FLAG_DIR: u8 = 4;

const FNV64_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
const FNV64_PRIME: u64 = 0x1000_0000_01b3;
const FNV128_OFFSET: u128 = 0x6c62_272e_07bb_0142_62b8_2175_6295_c58d;
const FNV128_PRIME: u128 = 0x0000_0000_0100_0000_0000_0000_0000_013b;

#[derive(Hash, PartialEq, Eq, Clone)]
pub(super) enum DisplayScope {
    None,
    Path(i64),
}

#[derive(Hash, PartialEq, Eq, Clone)]
pub(super) struct DisplayKey {
    pub(super) cat: Cow<'static, str>,
    pub(super) topic: Option<&'static str>,
    pub(super) scope: DisplayScope,
    pub(super) isolated: bool,
    /// Isolation does not keep it from the app, unlike others of its kind.
    /// Apart from them, so that an entry is withheld as a whole or not at all.
    pub(super) let_through: bool,
}

impl DisplayKey {
    /// Deterministic 128-bit opaque hash of this display group so emitted row
    /// IDs stay unique and stable without embedding raw paths.
    pub(super) fn group_hash(&self) -> u128 {
        let mut h = FNV128_OFFSET;
        hash128_str(&mut h, &self.cat);
        match self.topic {
            Some(topic) => {
                hash128_bytes(&mut h, &[1]);
                hash128_str(&mut h, topic);
            }
            None => hash128_bytes(&mut h, &[0]),
        }
        match &self.scope {
            DisplayScope::None => hash128_bytes(&mut h, &[0]),
            DisplayScope::Path(path_id) => {
                hash128_bytes(&mut h, &[3]);
                hash128_bytes(&mut h, &path_id.to_le_bytes());
            }
        }
        let flags = u8::from(self.isolated) | u8::from(self.let_through) << 1;
        hash128_bytes(&mut h, &[flags]);
        h
    }
}

pub(super) struct PathMeta {
    pub(super) path: String,
    pub(super) topic: Option<&'static str>,
}

pub(super) struct PathCache<'a> {
    stmt: Statement<'a>,
    entries: HashMap<i64, PathMeta>,
}

impl<'a> PathCache<'a> {
    pub(super) fn new(conn: &'a Connection) -> rusqlite::Result<Self> {
        Ok(Self {
            stmt: conn.prepare("SELECT path FROM path WHERE id = ?1")?,
            entries: HashMap::new(),
        })
    }

    fn ensure(&mut self, path_id: i64) -> rusqlite::Result<()> {
        if !self.entries.contains_key(&path_id) {
            let path: String = self
                .stmt
                .query_row([path_id], |r| r.get(0))
                .optional()?
                .unwrap_or_default();
            let topic = rules::topic_of(&path);
            self.entries.insert(path_id, PathMeta { path, topic });
        }
        Ok(())
    }

    pub(super) fn get(&mut self, path_id: i64) -> rusqlite::Result<&PathMeta> {
        self.ensure(path_id)?;
        Ok(self
            .entries
            .get(&path_id)
            .expect("inserted into path cache"))
    }

    fn is_lexicographically_before(&mut self, a: i64, b: i64) -> rusqlite::Result<bool> {
        self.ensure(a)?;
        self.ensure(b)?;
        let pa = &self.entries.get(&a).expect("ensured").path;
        let pb = &self.entries.get(&b).expect("ensured").path;
        Ok(pa < pb)
    }
}

pub(super) fn compare_rows(a: &AppTimelineRow, b: &AppTimelineRow) -> Ordering {
    b.last_ts
        .cmp(&a.last_ts)
        .then_with(|| b.first_ts.cmp(&a.first_ts))
        .then_with(|| a.granularity.cmp(&b.granularity))
        .then_with(|| a.cat.cmp(&b.cat))
        .then_with(|| a.topic.cmp(&b.topic))
        .then_with(|| a.modes.cmp(&b.modes))
        .then_with(|| a.folder.cmp(&b.folder))
        .then_with(|| a.folders.cmp(&b.folders))
        .then_with(|| a.folder_count.cmp(&b.folder_count))
        .then_with(|| a.sample_path.cmp(&b.sample_path))
        .then_with(|| a.id.cmp(&b.id))
}

fn hash64_bytes(hash: &mut u64, bytes: &[u8]) {
    for &byte in bytes {
        *hash ^= u64::from(byte);
        *hash = hash.wrapping_mul(FNV64_PRIME);
    }
}

fn hash64_i64(hash: &mut u64, value: i64) {
    hash64_bytes(hash, &value.to_le_bytes());
}

fn hash64_opt_i64(hash: &mut u64, value: Option<i64>) {
    match value {
        Some(v) => {
            hash64_bytes(hash, &[1]);
            hash64_i64(hash, v);
        }
        None => hash64_bytes(hash, &[0]),
    }
}

fn hash64_str(hash: &mut u64, text: &str) {
    hash64_bytes(hash, &(text.len() as u64).to_le_bytes());
    hash64_bytes(hash, text.as_bytes());
}

fn hash64_opt_str(hash: &mut u64, text: Option<&str>) {
    match text {
        Some(s) => {
            hash64_bytes(hash, &[1]);
            hash64_str(hash, s);
        }
        None => hash64_bytes(hash, &[0]),
    }
}

fn hash128_bytes(hash: &mut u128, bytes: &[u8]) {
    for &byte in bytes {
        *hash ^= u128::from(byte);
        *hash = hash.wrapping_mul(FNV128_PRIME);
    }
}

fn hash128_str(hash: &mut u128, text: &str) {
    hash128_bytes(hash, &(text.len() as u64).to_le_bytes());
    hash128_bytes(hash, text.as_bytes());
}

/// Deterministic fingerprint of the finalized, sorted in-range entries of one
/// ordinary hour. Invariant to post-`until` writes that leave visible entries
/// unchanged, while catching any change to grouping, ordering or evidence.
pub(super) fn fingerprint_entries(entries: &[AppTimelineRow]) -> u64 {
    let mut h = FNV64_OFFSET;
    hash64_bytes(&mut h, &(entries.len() as u64).to_le_bytes());
    for row in entries {
        hash64_str(&mut h, &row.id);
        hash64_bytes(
            &mut h,
            &[match row.granularity {
                Granularity::Burst => 1,
                Granularity::Hour => 2,
            }],
        );
        hash64_opt_i64(&mut h, row.hour_ts);
        hash64_i64(&mut h, row.first_ts);
        hash64_i64(&mut h, row.last_ts);
        hash64_str(&mut h, &row.cat);
        hash64_opt_str(&mut h, row.topic);
        hash64_i64(&mut h, row.paths);
        hash64_i64(&mut h, row.files_read);
        hash64_i64(&mut h, row.ok);
        hash64_i64(&mut h, row.fail);
        hash64_bytes(&mut h, &row.modes.to_le_bytes());
        hash64_opt_i64(&mut h, row.items);
        hash64_opt_str(&mut h, row.folder.as_deref());
        match &row.folders {
            None => hash64_bytes(&mut h, &[0]),
            Some(list) => {
                hash64_bytes(&mut h, &[1]);
                hash64_bytes(&mut h, &(list.len() as u64).to_le_bytes());
                for folder in list {
                    hash64_str(&mut h, folder);
                }
            }
        }
        hash64_opt_i64(&mut h, row.folder_count.map(|c| c as i64));
        hash64_opt_str(&mut h, row.sample_path.as_deref());
        hash64_bytes(&mut h, &[u8::from(row.subjects_truncated)]);
        match &row.subjects {
            None => hash64_bytes(&mut h, &[0]),
            Some(list) => {
                hash64_bytes(&mut h, &[1]);
                hash64_bytes(&mut h, &(list.len() as u64).to_le_bytes());
                for sub in list {
                    hash64_str(&mut h, &sub.path);
                    hash64_i64(&mut h, sub.ok);
                    hash64_i64(&mut h, sub.fail);
                }
            }
        }
    }
    h
}

/// One observation contributed to a [`RowBuilder`].
pub(super) struct RowObs {
    pub(super) path_id: i64,
    pub(super) mode: Mode,
    pub(super) ok: i64,
    pub(super) fail: i64,
    pub(super) first_ts: i64,
    pub(super) last_ts: i64,
}

pub(super) struct RowBuilder<'a> {
    key: &'a DisplayKey,
    pub(super) first_ts: i64,
    pub(super) last_ts: i64,
    path_flags: HashMap<i64, u8>,
    ok: i64,
    fail: i64,
    modes: Mode,
    /// `(is_open_rank, ts, path_id)` for representative sample selection.
    sample: Option<(u8, i64, i64)>,
    subjects: BTreeMap<i64, (i64, i64)>,
    /// When user files were first and last opened.
    opened: Option<(i64, i64)>,
}

impl<'a> RowBuilder<'a> {
    pub(super) fn new(key: &'a DisplayKey) -> Self {
        Self {
            key,
            first_ts: i64::MAX,
            last_ts: i64::MIN,
            path_flags: HashMap::new(),
            ok: 0,
            fail: 0,
            modes: 0,
            sample: None,
            subjects: BTreeMap::new(),
            opened: None,
        }
    }

    pub(super) fn add(&mut self, obs: RowObs, paths: &mut PathCache<'_>) -> rusqlite::Result<()> {
        let is_storage = self.key.cat == Category::Storage.as_str();
        let is_open =
            is_storage && obs.ok > 0 && obs.mode & NOT_FILE_OPEN == 0 && obs.mode & FILE_OPEN != 0;
        if is_open {
            let (first, last) = self.opened.unwrap_or((obs.first_ts, obs.last_ts));
            self.opened = Some((first.min(obs.first_ts), last.max(obs.last_ts)));
        }
        if !matches!(self.key.scope, DisplayScope::Path(_)) {
            let entry = self.path_flags.entry(obs.path_id).or_default();
            *entry |= FLAG_TOUCHED;
            if is_open {
                *entry |= FLAG_OPENED;
            }
            if is_storage && obs.mode & MODE_DIR != 0 {
                *entry |= FLAG_DIR;
            }
        }
        let needs_sample =
            is_storage || self.key.cat == Category::Provider.as_str() || self.key.topic.is_none();
        if needs_sample {
            let rank = u8::from(is_open);
            let replace = match self.sample {
                None => true,
                Some((cur_rank, cur_ts, cur_id)) => {
                    if rank != cur_rank {
                        rank > cur_rank
                    } else if obs.last_ts != cur_ts {
                        obs.last_ts > cur_ts
                    } else {
                        paths.is_lexicographically_before(obs.path_id, cur_id)?
                    }
                }
            };
            if replace {
                self.sample = Some((rank, obs.last_ts, obs.path_id));
            }
        }
        if subject_cap(&self.key.cat, self.key.topic).is_some() {
            let counts = self.subjects.entry(obs.path_id).or_default();
            counts.0 = counts.0.saturating_add(obs.ok);
            counts.1 = counts.1.saturating_add(obs.fail);
        }
        self.ok = self.ok.saturating_add(obs.ok);
        self.fail = self.fail.saturating_add(obs.fail);
        self.modes |= obs.mode;
        self.first_ts = self.first_ts.min(obs.first_ts);
        self.last_ts = self.last_ts.max(obs.last_ts);
        Ok(())
    }

    pub(super) fn finish(
        self,
        id: String,
        granularity: Granularity,
        hour_ts: Option<i64>,
        items: Option<i64>,
        paths: &mut PathCache<'_>,
    ) -> rusqlite::Result<AppTimelineRow> {
        let is_storage = self.key.cat == Category::Storage.as_str();
        let (path_count, files_read) = if matches!(self.key.scope, DisplayScope::Path(_)) {
            (1, 0)
        } else {
            let read = self
                .path_flags
                .values()
                .filter(|&&flags| flags & FLAG_OPENED != 0)
                .count() as i64;
            (self.path_flags.len() as i64, read)
        };
        let folder_summary = if is_storage {
            rank_storage_folders(&self.path_flags, files_read > 0, paths)?
        } else {
            FolderSummary::default()
        };
        let sample_path = match self.sample {
            Some((_, _, path_id)) => {
                let text = paths.get(path_id)?.path.clone();
                (!text.is_empty()).then_some(text)
            }
            None => None,
        };
        let (subjects, subjects_truncated) =
            collect_subjects(self.key, self.subjects, &self.path_flags, paths)?;
        Ok(AppTimelineRow {
            id,
            granularity,
            hour_ts,
            first_ts: self.first_ts,
            last_ts: self.last_ts,
            cat: self.key.cat.to_string(),
            topic: self.key.topic,
            paths: path_count,
            files_read,
            ok: self.ok,
            fail: self.fail,
            modes: self.modes,
            items,
            returned: items.is_some(),
            opened: self.opened,
            folder: folder_summary.folder,
            folders: folder_summary.folders,
            folder_count: folder_summary.folder_count,
            sample_path,
            subjects,
            subjects_truncated,
            withheld: false,
        })
    }
}

#[derive(Default)]
struct FolderSummary {
    folder: Option<String>,
    folders: Option<Vec<String>>,
    folder_count: Option<usize>,
}

/// Rank top-level shared-storage folders by distinct touched paths (preferring
/// opened files when any were read, matching `AppRow::folders`).
fn rank_storage_folders(
    path_flags: &HashMap<i64, u8>,
    prefer_opened: bool,
    paths: &mut PathCache<'_>,
) -> rusqlite::Result<FolderSummary> {
    let mut counts: HashMap<String, usize> = HashMap::new();
    for (&path_id, &flags) in path_flags {
        if prefer_opened && flags & FLAG_OPENED == 0 {
            continue;
        }
        let is_dir = flags & FLAG_DIR != 0;
        let path = &paths.get(path_id)?.path;
        if let Some(folder) = paths::storage_folder(path, is_dir) {
            *counts.entry(folder.to_owned()).or_default() += 1;
        }
    }
    if counts.is_empty() {
        return Ok(FolderSummary::default());
    }
    let total = counts.len();
    let mut ranked: Vec<(String, usize)> = counts.into_iter().collect();
    ranked.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    ranked.truncate(TOP_FOLDERS);
    let list: Vec<String> = ranked.into_iter().map(|(name, _)| name).collect();
    let primary = list.first().cloned();
    Ok(FolderSummary {
        folder: primary,
        folders: Some(list),
        folder_count: Some(total),
    })
}

/// Build the bounded `subjects` list for an entry.
///
/// For `SUBJECTS_LISTED` (clipboard, sensors): sorted alphabetically, capped at 64.
/// For `Category::Storage`: opened files come strictly before looked-for paths
/// so the first `min(files_read, subjects.len())` items are guaranteed opened.
/// For other preview topics: highest-count items first, capped at 12.
fn collect_subjects(
    key: &DisplayKey,
    raw: BTreeMap<i64, (i64, i64)>,
    path_flags: &HashMap<i64, u8>,
    paths: &mut PathCache<'_>,
) -> rusqlite::Result<(Option<Vec<SubjectCount>>, bool)> {
    let Some(cap) = subject_cap(&key.cat, key.topic) else {
        return Ok((None, false));
    };
    let is_storage = key.cat == Category::Storage.as_str();
    let is_listed = key
        .topic
        .is_some_and(|topic| SUBJECTS_LISTED.contains(&topic));
    let mut items: Vec<(bool, SubjectCount)> = Vec::with_capacity(raw.len());
    for (path_id, (ok, fail)) in raw {
        let opened = is_storage
            && path_flags
                .get(&path_id)
                .is_some_and(|&f| f & FLAG_OPENED != 0);
        items.push((
            opened,
            SubjectCount {
                path: paths.get(path_id)?.path.clone(),
                ok,
                fail,
            },
        ));
    }
    if is_listed {
        items.sort_by(|a, b| a.1.path.cmp(&b.1.path));
    } else if is_storage {
        items.sort_by(|a, b| {
            b.0.cmp(&a.0)
                .then_with(|| {
                    Reverse(a.1.ok.saturating_add(a.1.fail))
                        .cmp(&Reverse(b.1.ok.saturating_add(b.1.fail)))
                })
                .then_with(|| a.1.path.cmp(&b.1.path))
        });
    } else {
        items.sort_by(|a, b| {
            Reverse(a.1.ok.saturating_add(a.1.fail))
                .cmp(&Reverse(b.1.ok.saturating_add(b.1.fail)))
                .then_with(|| a.1.path.cmp(&b.1.path))
        });
    }
    let truncated = items.len() > cap;
    items.truncate(cap);
    let list: Vec<SubjectCount> = items.into_iter().map(|(_, sub)| sub).collect();
    Ok((Some(list), truncated))
}
