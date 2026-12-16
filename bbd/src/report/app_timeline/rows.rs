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
    cmp::Ordering,
    collections::{BTreeMap, HashMap},
};

use rusqlite::{Connection, OptionalExtension as _, Statement};

use super::{AppTimelineRow, Granularity};
use crate::{
    record::{Category, FILE_OPEN, Mode, NOT_FILE_OPEN},
    report::{SUBJECTS_LISTED, SubjectCount},
    rules,
};

/// Maximum subject entries carried on a single timeline row.
pub(super) const MAX_SUBJECTS: usize = 64;

const FLAG_TOUCHED: u8 = 1;
const FLAG_OPENED: u8 = 2;

const FNV64_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
const FNV64_PRIME: u64 = 0x1000_0000_01b3;
const FNV128_OFFSET: u128 = 0x6c62_272e_07bb_0142_62b8_2175_6295_c58d;
const FNV128_PRIME: u128 = 0x0000_0000_0100_0000_0000_0000_0000_013b;

#[derive(Hash, PartialEq, Eq, Clone)]
pub(super) enum DisplayScope {
    None,
    Folder(Option<String>),
    Path(i64),
}

#[derive(Hash, PartialEq, Eq, Clone)]
pub(super) struct DisplayKey {
    pub(super) cat: Cow<'static, str>,
    pub(super) topic: Option<&'static str>,
    pub(super) scope: DisplayScope,
    pub(super) isolated: bool,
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
            DisplayScope::Folder(None) => hash128_bytes(&mut h, &[1]),
            DisplayScope::Folder(Some(folder)) => {
                hash128_bytes(&mut h, &[2]);
                hash128_str(&mut h, folder);
            }
            DisplayScope::Path(path_id) => {
                hash128_bytes(&mut h, &[3]);
                hash128_bytes(&mut h, &path_id.to_le_bytes());
            }
        }
        hash128_bytes(&mut h, &[u8::from(self.isolated)]);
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
        }
    }

    pub(super) fn add(&mut self, obs: RowObs, paths: &mut PathCache<'_>) -> rusqlite::Result<()> {
        let is_storage = self.key.cat == Category::Storage.as_str();
        let is_open =
            is_storage && obs.ok > 0 && obs.mode & NOT_FILE_OPEN == 0 && obs.mode & FILE_OPEN != 0;
        if !matches!(self.key.scope, DisplayScope::Path(_)) {
            let entry = self.path_flags.entry(obs.path_id).or_default();
            *entry |= FLAG_TOUCHED;
            if is_open {
                *entry |= FLAG_OPENED;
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
        if self
            .key
            .topic
            .is_some_and(|topic| SUBJECTS_LISTED.contains(&topic))
        {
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
        let folder = match &self.key.scope {
            DisplayScope::Folder(folder) => folder.clone(),
            _ => None,
        };
        let sample_path = match self.sample {
            Some((_, _, path_id)) => {
                let text = paths.get(path_id)?.path.clone();
                (!text.is_empty()).then_some(text)
            }
            None => None,
        };
        let (subjects, subjects_truncated) = if self
            .key
            .topic
            .is_some_and(|topic| SUBJECTS_LISTED.contains(&topic))
        {
            let mut list: Vec<SubjectCount> = Vec::with_capacity(self.subjects.len());
            for (path_id, (ok, fail)) in self.subjects {
                list.push(SubjectCount {
                    path: paths.get(path_id)?.path.clone(),
                    ok,
                    fail,
                });
            }
            list.sort_by(|a, b| a.path.cmp(&b.path));
            let truncated = list.len() > MAX_SUBJECTS;
            list.truncate(MAX_SUBJECTS);
            (Some(list), truncated)
        } else {
            (None, false)
        };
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
            folder,
            sample_path,
            subjects,
            subjects_truncated,
        })
    }
}
