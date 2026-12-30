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

//! Makes a process map the property files again that it inherited from zygote.
//!
//! bionic maps a property file when a property in it is first read, and keeps
//! the address in a table. A child of zygote inherits the table and the
//! mappings, so a file mounted over the original has no effect on it. With the
//! file's entry in the table emptied, the process maps the file again at the
//! next read and gets the mounted one.

use std::{
    collections::{HashSet, VecDeque},
    fs::{File, OpenOptions},
    io,
    ops::Range,
    os::unix::fs::FileExt as _,
};

use super::{LetGo, Start, properties::PROPERTIES};

/// What bionic names the memory of a table. A process has several, because the
/// linker and each copy of libc have their own.
const TABLE: &str = "[anon:System property context nodes]";

/// An upper limit for the size of a table. Real ones are much smaller.
const TABLE_MAX: u64 = 1 << 20;

/// How many kinds of process to remember: the children of the 64-bit and of the
/// 32-bit zygote, and of the two that replace them when the system restarts.
const REMEMBERED: usize = 4;

#[derive(Debug, Default, PartialEq, Eq)]
struct Mappings {
    /// The size of an address in the process, in bytes.
    width: usize,
    tables: Vec<Range<u64>>,
    /// The addresses the replaced files are mapped at.
    files: HashSet<u64>,
}

impl Mappings {
    /// Read them from `maps`, the content of `/proc/<pid>/maps`. `replaced`
    /// tells whether the file of a context is replaced.
    fn parse(maps: &str, replaced: impl Fn(&str) -> bool) -> Option<Self> {
        let mut found = Self::default();
        // The last mapping is the highest: above 4 GiB in a 64-bit process.
        let last = maps.lines().next_back()?.split('-').next()?;
        let wide = u64::from_str_radix(last, 16).ok()? > u64::from(u32::MAX);
        found.width = if wide { 8 } else { 4 };
        for line in maps.lines() {
            // The name is the sixth field, padded, and may have spaces in it.
            let name = line.splitn(6, ' ').nth(5).unwrap_or_default().trim_start();
            let table = name == TABLE;
            let file = name
                .strip_prefix(PROPERTIES)
                .and_then(|path| path.rsplit('/').next())
                .is_some_and(&replaced);
            if !table && !file {
                continue;
            }
            let (start, end) = line.split(' ').next()?.split_once('-')?;
            let range = u64::from_str_radix(start, 16).ok()?..u64::from_str_radix(end, 16).ok()?;
            if table {
                found.tables.push(range);
            } else {
                found.files.insert(range.start);
            }
        }
        Some(found)
    }
}

/// The tables a process inherited, and which of their entries to empty. A
/// process with the same content at the same addresses has the same files
/// mapped there.
struct Born {
    tables: Vec<(u64, Vec<u8>)>,
    entries: Vec<u64>,
    /// The size of an address, in bytes.
    width: usize,
}

impl Born {
    /// Fails if a file in `mappings` has no entry, because the process would
    /// go on reading that file.
    fn read(memory: &File, mappings: &Mappings) -> io::Result<Self> {
        let Mappings {
            width,
            tables,
            files,
        } = mappings;
        let mut born = Self {
            tables: Vec::with_capacity(tables.len()),
            entries: Vec::new(),
            width: *width,
        };
        let mut left = files.clone();
        for table in tables {
            let length = table.end.saturating_sub(table.start);
            if length > TABLE_MAX {
                return Err(io::ErrorKind::InvalidData.into());
            }
            let mut content = vec![0; length as usize];
            memory.read_exact_at(&mut content, table.start)?;
            let mut found = HashSet::new();
            for (index, entry) in content.chunks_exact(born.width).enumerate() {
                let mut address = [0; 8];
                address[..born.width].copy_from_slice(entry);
                let address = u64::from_le_bytes(address);
                if files.contains(&address) {
                    // Each file has one entry in a table, if any.
                    if !found.insert(address) {
                        return Err(io::ErrorKind::InvalidData.into());
                    }
                    born.entries.push(table.start + (index * born.width) as u64);
                    left.remove(&address);
                }
            }
            born.tables.push((table.start, content));
        }
        if left.is_empty() {
            Ok(born)
        } else {
            Err(io::Error::new(
                io::ErrorKind::NotFound,
                "a mapped property file is in no table",
            ))
        }
    }

    fn is_that_of(&self, memory: &File) -> bool {
        !self.tables.is_empty()
            && self.tables.iter().all(|(start, content)| {
                let mut theirs = vec![0; content.len()];
                // Unreadable if the process is of another kind.
                memory.read_exact_at(&mut theirs, *start).is_ok() && theirs == *content
            })
    }

    fn empty(&self, memory: &File) -> io::Result<()> {
        self.entries
            .iter()
            .try_for_each(|entry| memory.write_all_at(&[0; 8][..self.width], *entry))
    }
}

/// The tables seen before. Reading all mappings of a process takes longer than
/// everything else done to it, and the children of one zygote inherit the same.
#[derive(Default)]
pub struct Remembered(VecDeque<Born>);

impl Remembered {
    /// Make a starting app map the `replaced` files again when it next reads
    /// from them. Fails if the app has been let go.
    pub fn forget(
        &mut self,
        start: &Start<'_>,
        replaced: impl Fn(&str) -> bool,
        let_go: &LetGo,
    ) -> io::Result<()> {
        let pid = start.pid;
        let memory = OpenOptions::new()
            .read(true)
            .write(true)
            .open(format!("/proc/{pid}/mem"))?;
        if !self.0.iter().any(|born| born.is_that_of(&memory)) {
            let maps = std::fs::read(format!("/proc/{pid}/maps"))?;
            let mappings = Mappings::parse(&String::from_utf8_lossy(&maps), replaced)
                .ok_or(io::ErrorKind::InvalidData)?;
            if mappings.tables.is_empty() && mappings.files.is_empty() {
                return Ok(());
            }
            self.0.truncate(REMEMBERED - 1);
            self.0.push_front(Born::read(&memory, &mappings)?);
        }
        // The process still exists, so what was read above is its own and not
        // that of another with the same pid.
        start.process.signal(0)?;
        let born = self.0.iter().find(|born| born.is_that_of(&memory));
        let born = born.ok_or(io::ErrorKind::NotFound)?;
        let_go.before(start.id, || born.empty(&memory))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proc::Process;

    const MAPS: &str = "\
7ea79c208000-7ea79c221000 r--s 00000000 00:12 60                         /dev/__properties__/property_info
7ea79cc01000-7ea79cc05000 rw-p 00000000 00:00 0                          [anon:System property context nodes]
7ea79ccb8000-7ea79ccd8000 r--s 00000000 00:12 346                        /dev/__properties__/u:object_r:system_prop:s0
7ea79cced000-7ea79cd0d000 r--s 00000000 00:12 249                        /dev/__properties__/u:object_r:locale_prop:s0
7ea79d000000-7ea79d020000 r--s 00000000 00:12 777                        /dev/__properties__/appcompat_override/u:object_r:system_prop:s0
7ea79d13f000-7ea79d143000 rw-p 00000000 00:00 0                          [anon:System property context nodes]
7ea79d200000-7ea79d201000 rw-p 00000000 00:00 0 
";

    fn replaced(context: &str) -> bool {
        context == "u:object_r:system_prop:s0"
    }

    #[test]
    fn finds_the_tables_and_the_replaced_files_in_either_directory() {
        assert_eq!(
            Mappings::parse(MAPS, replaced).unwrap(),
            Mappings {
                width: 8,
                tables: vec![
                    0x7ea7_9cc0_1000..0x7ea7_9cc0_5000,
                    0x7ea7_9d13_f000..0x7ea7_9d14_3000
                ],
                files: HashSet::from([0x7ea7_9ccb_8000, 0x7ea7_9d00_0000]),
            }
        );
        let narrow = "\
eb001000-eb005000 rw-p 00000000 00:00 0 [anon:System property context nodes]
eb0b8000-eb0d8000 r--s 00000000 00:12 346 /dev/__properties__/u:object_r:system_prop:s0
ff8c6000-ff8e7000 rw-p 00000000 00:00 0 [stack]
";
        assert_eq!(Mappings::parse(narrow, replaced).unwrap().width, 4);
        assert_eq!(Mappings::parse("", replaced), None);
    }

    fn memory() -> File {
        OpenOptions::new()
            .read(true)
            .write(true)
            .open("/proc/self/mem")
            .unwrap()
    }

    /// The table, in the test's own memory, with these files mapped.
    fn born(table: &mut [u64], files: &[u64]) -> io::Result<Born> {
        let range = table.as_mut_ptr_range();
        Born::read(
            &memory(),
            &Mappings {
                width: 8,
                tables: std::iter::once(range.start as u64..range.end as u64).collect(),
                files: files.iter().copied().collect(),
            },
        )
    }

    #[test]
    fn empties_the_entries_of_the_replaced_files_alone() {
        let mut table = [1, 0x7000_1000_0000, 0, 0x7000_2000_0000, 7];
        let born = born(&mut table, &[0x7000_2000_0000]).unwrap();
        born.empty(&memory()).unwrap();
        assert_eq!(std::hint::black_box(table), [1, 0x7000_1000_0000, 0, 0, 7]);
    }

    #[test]
    fn a_mapped_file_in_no_table_is_an_error() {
        let mut table = [1, 0x7000_1000_0000];
        assert!(born(&mut table, &[0x7000_2000_0000]).is_err());
        assert_eq!(std::hint::black_box(table), [1, 0x7000_1000_0000]);
    }

    #[test]
    fn a_file_with_two_entries_in_a_table_is_an_error() {
        let mut table = [0x7000_1000_0000, 1, 0x7000_1000_0000];
        assert!(born(&mut table, &[0x7000_1000_0000]).is_err());
    }

    #[test]
    fn an_address_of_a_32_bit_process_leaves_the_word_beside_it() {
        let mut table = [0xeb0b_8000_u32, 0xeb0b_9000, 3, 0];
        let range = table.as_mut_ptr_range();
        let born = Born::read(
            &memory(),
            &Mappings {
                width: 4,
                tables: std::iter::once(range.start as u64..range.end as u64).collect(),
                files: HashSet::from([0xeb0b_8000]),
            },
        )
        .unwrap();
        born.empty(&memory()).unwrap();
        assert_eq!(std::hint::black_box(table), [0, 0xeb0b_9000, 3, 0]);
    }

    #[test]
    fn nothing_is_changed_in_a_process_that_was_let_go() {
        let mut table = [1, 0x7000_1000_0000];
        let born = born(&mut table, &[0x7000_1000_0000]).unwrap();
        let let_go = LetGo::default();
        let_go.all();
        assert!(let_go.before(1, || born.empty(&memory())).is_err());
        assert_eq!(std::hint::black_box(table), [1, 0x7000_1000_0000]);
    }

    #[test]
    fn a_process_is_known_again_only_by_the_same_tables() {
        let mut table = [1, 0x7000_1000_0000];
        let mut born = born(&mut table, &[0x7000_1000_0000]).unwrap();
        assert!(born.is_that_of(&memory()));
        // It mapped another file since it was born.
        std::hint::black_box(&mut table)[0] = 0x7000_3000_0000;
        assert!(!born.is_that_of(&memory()));
        born.tables[0].0 = 8;
        assert!(!born.is_that_of(&memory()));
        born.tables.clear();
        assert!(!born.is_that_of(&memory()));
    }

    #[test]
    fn a_process_that_mapped_none_is_left_alone() {
        let namespace = File::open("/proc/self/ns/mnt").unwrap();
        let start = Start {
            id: 1,
            pid: std::process::id(),
            process: &Process::open(std::process::id() as i32).unwrap(),
            namespace: &namespace,
            mountinfo: "",
        };
        let mut remembered = Remembered::default();
        remembered
            .forget(&start, replaced, &LetGo::default())
            .unwrap();
        assert!(remembered.0.is_empty());
    }
}
