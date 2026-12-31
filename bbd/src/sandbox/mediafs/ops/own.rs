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

//! Which files in shared folders have only what the app wrote.

use std::{collections::HashMap, mem};

use crate::sandbox::mediafs::tree::FileId;

/// How many files are remembered at least, of those last written to.
const KEPT: usize = 8192;

/// The files with only what the app wrote, and their length. One that has
/// another length by now was written to by another app.
#[derive(Default)]
pub struct OwnFiles {
    recent: HashMap<FileId, u64>,
    older: HashMap<FileId, u64>,
}

impl OwnFiles {
    pub fn length(&self, file: FileId) -> Option<u64> {
        self.recent
            .get(&file)
            .or_else(|| self.older.get(&file))
            .copied()
    }

    /// Whether `file`, which has `length`, is one of them. `None` stands for
    /// one that was deleted, which nobody else can write to.
    pub fn has(&mut self, file: FileId, length: Option<u64>) -> bool {
        let Some(known) = self.length(file) else {
            return false;
        };
        let is_own = length.is_none_or(|length| length == known);
        if !is_own {
            // Or it would be again once the app gives it that length.
            self.forget(file);
        }
        is_own
    }

    pub fn set(&mut self, file: FileId, length: u64) {
        if self.recent.len() >= KEPT && !self.recent.contains_key(&file) {
            self.older = mem::take(&mut self.recent);
        }
        self.older.remove(&file);
        self.recent.insert(file, length);
    }

    pub fn forget(&mut self, file: FileId) {
        self.recent.remove(&file);
        self.older.remove(&file);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustix::fs::stat;

    #[test]
    fn a_file_with_another_length_is_not_the_apps_own_again() {
        let file = FileId::of(&stat("/").unwrap());
        let mut own = OwnFiles::default();
        assert!(!own.has(file, Some(0)));
        own.set(file, 5);
        assert!(own.has(file, Some(5)) && own.has(file, None));
        assert!(!own.has(file, Some(3)));
        assert!(!own.has(file, Some(5)));
    }
}
