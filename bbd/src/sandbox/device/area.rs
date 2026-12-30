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

//! The files under `/dev/__properties__`, as bionic lays them out
//! (`prop_area.h`, `prop_info.h`; the same from Android 12 to 17).
//!
//! A file is a header and then data, in which every offset counts from the
//! start of the data. The first object is the root of a trie: one level for
//! each part of a name between dots, the parts of one level in a binary tree
//! ordered by length and then by bytes. A node with a property points to its
//! serial, its value and its full name.
//!
//! The system may have been writing to a file while it was copied. Every offset
//! is therefore checked before it is followed, and a search ends after a fixed
//! number of steps.

use std::io;

/// `bytes_used`, `serial`, `magic`, `version` and 28 reserved words.
const HEADER: usize = 128;
const MAGIC_AT: usize = 8;
const VERSION_AT: usize = 12;
const MAGIC: u32 = 0x504f_5250;
const VERSION: u32 = 0xfc6e_d0ab;

/// `namelen`, `prop`, `left`, `right`, `children`, then the name.
const NODE: usize = 20;
const NODE_PROP: usize = 4;
const NODE_LEFT: usize = 8;
const NODE_RIGHT: usize = 12;
const NODE_CHILDREN: usize = 16;

/// The serial, then the value, then the full name.
const SERIAL: usize = 4;
const VALUE_MAX: usize = 92;
const INFO: usize = SERIAL + VALUE_MAX;

/// Set in the serial while the value is written.
pub const DIRTY: u32 = 1;

/// The most nodes a search visits. No name in a file of this size is as deep.
const STEPS: usize = 4096;

/// Where a property is in a file: the offset of its serial.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Found(usize);

impl Found {
    pub fn serial_at(self) -> usize {
        self.0
    }

    pub fn value_at(self) -> usize {
        self.0 + SERIAL
    }
}

/// The length of the value a serial goes with.
fn length_of(serial: u32) -> usize {
    (serial >> 24) as usize
}

fn word(bytes: &[u8], at: usize) -> Option<u32> {
    let end = at.checked_add(4)?;
    Some(u32::from_ne_bytes(bytes.get(at..end)?.try_into().ok()?))
}

fn malformed() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "not a property file as known")
}

/// The offset in the file of what a word of a node points to, or `None` for
/// a null one.
fn pointed(bytes: &[u8], at: usize) -> io::Result<Option<usize>> {
    let offset = word(bytes, at).ok_or_else(malformed)? as usize;
    if offset == 0 {
        return Ok(None);
    }
    let at = HEADER.checked_add(offset).ok_or_else(malformed)?;
    if at.is_multiple_of(4) && at < bytes.len() {
        Ok(Some(at))
    } else {
        Err(malformed())
    }
}

/// The node for `part` in the binary tree of one level with the root `node`.
fn sibling(
    bytes: &[u8],
    mut node: usize,
    part: &[u8],
    steps: &mut usize,
) -> io::Result<Option<usize>> {
    loop {
        *steps = steps.checked_sub(1).ok_or_else(malformed)?;
        let length = word(bytes, node).ok_or_else(malformed)? as usize;
        let from = node + NODE;
        let name = from
            .checked_add(length)
            .and_then(|end| bytes.get(from..end))
            .ok_or_else(malformed)?;
        let next = match (part.len(), part).cmp(&(name.len(), name)) {
            std::cmp::Ordering::Equal => return Ok(Some(node)),
            std::cmp::Ordering::Less => NODE_LEFT,
            std::cmp::Ordering::Greater => NODE_RIGHT,
        };
        let Some(next) = pointed(bytes, node + next)? else {
            return Ok(None);
        };
        node = next;
    }
}

/// Where the property `name` is in the file `bytes`, or `None` if it is not
/// in it. An error if the file is not laid out as known here.
pub fn find(bytes: &[u8], name: &str) -> io::Result<Option<Found>> {
    if word(bytes, MAGIC_AT) != Some(MAGIC) || word(bytes, VERSION_AT) != Some(VERSION) {
        return Err(malformed());
    }
    let mut steps = STEPS;
    let mut node = HEADER;
    for part in name.split('.') {
        let Some(level) = pointed(bytes, node + NODE_CHILDREN)? else {
            return Ok(None);
        };
        let Some(found) = sibling(bytes, level, part.as_bytes(), &mut steps)? else {
            return Ok(None);
        };
        node = found;
    }
    let Some(found) = pointed(bytes, node + NODE_PROP)? else {
        return Ok(None);
    };
    // The full name follows, ended by a zero. It has to match before anything
    // is written there.
    let from = found + INFO;
    let end = from + name.len();
    if bytes.get(from..end) == Some(name.as_bytes()) && bytes.get(end) == Some(&0) {
        Ok(Some(Found(found)))
    } else {
        Err(malformed())
    }
}

/// The value of a property, or `None` while it is being written. It then does
/// not end where the serial says.
pub fn value(bytes: &[u8], found: Found) -> Option<&str> {
    let serial = word(bytes, found.serial_at())?;
    let length = length_of(serial);
    if serial & DIRTY != 0 || length >= VALUE_MAX {
        return None;
    }
    let from = found.value_at();
    if bytes.get(from + length) != Some(&0) {
        return None;
    }
    std::str::from_utf8(bytes.get(from..from + length)?).ok()
}

/// Give a property in a copy of a file another value. `false` if it does not fit.
pub fn set(bytes: &mut [u8], found: Found, value: &str) -> bool {
    if value.len() >= VALUE_MAX {
        return false;
    }
    let from = found.value_at();
    let Some(serial) = word(bytes, found.serial_at()) else {
        return false;
    };
    let Some(place) = bytes.get_mut(from..from + VALUE_MAX) else {
        return false;
    };
    place.fill(0);
    place[..value.len()].copy_from_slice(value.as_bytes());
    let serial = ((value.len() as u32) << 24) | (serial & 0x00ff_fffe);
    bytes[found.serial_at()..from].copy_from_slice(&serial.to_ne_bytes());
    true
}

#[cfg(test)]
pub mod tests {
    use super::*;

    /// Lays a file out as init does: the root, the backup, then each object
    /// as it is needed.
    pub struct Builder {
        bytes: Vec<u8>,
        used: usize,
    }

    impl Builder {
        pub fn new(size: usize) -> Self {
            let mut bytes = vec![0; size];
            bytes[MAGIC_AT..MAGIC_AT + 4].copy_from_slice(&MAGIC.to_ne_bytes());
            bytes[VERSION_AT..VERSION_AT + 4].copy_from_slice(&VERSION.to_ne_bytes());
            Self {
                bytes,
                used: NODE + VALUE_MAX,
            }
        }

        fn put(&mut self, at: usize, value: u32) {
            self.bytes[at..at + 4].copy_from_slice(&value.to_ne_bytes());
        }

        fn take(&mut self, size: usize) -> usize {
            let at = self.used;
            self.used += size.next_multiple_of(4);
            at
        }

        fn node(&mut self, part: &str) -> usize {
            let offset = self.take(NODE + part.len() + 1);
            let at = HEADER + offset;
            self.put(at, part.len() as u32);
            self.bytes[at + NODE..at + NODE + part.len()].copy_from_slice(part.as_bytes());
            offset
        }

        pub fn add(mut self, name: &str, value: &str) -> Self {
            let mut parent = HEADER;
            for part in name.split('.') {
                let mut link = parent + NODE_CHILDREN;
                parent = loop {
                    let Some(at) = pointed(&self.bytes, link).unwrap() else {
                        let offset = self.node(part);
                        self.put(link, offset as u32);
                        break HEADER + offset;
                    };
                    let length = word(&self.bytes, at).unwrap() as usize;
                    let name = &self.bytes[at + NODE..at + NODE + length];
                    link = match (part.len(), part.as_bytes()).cmp(&(length, name)) {
                        std::cmp::Ordering::Equal => break at,
                        std::cmp::Ordering::Less => at + NODE_LEFT,
                        std::cmp::Ordering::Greater => at + NODE_RIGHT,
                    };
                };
            }
            let offset = self.take(INFO + name.len() + 1);
            let at = HEADER + offset;
            self.put(at, (value.len() as u32) << 24);
            self.bytes[at + SERIAL..at + SERIAL + value.len()].copy_from_slice(value.as_bytes());
            self.bytes[at + INFO..at + INFO + name.len()].copy_from_slice(name.as_bytes());
            self.put(parent + NODE_PROP, offset as u32);
            self
        }

        pub fn build(self) -> Vec<u8> {
            self.bytes
        }
    }

    fn services() -> Vec<u8> {
        Builder::new(8192)
            .add("init.svc.zygote", "running")
            .add("init.svc.adbd", "running")
            .add("init.svc.statsd", "running")
            .add("init.svc.surfaceflinger", "running")
            .build()
    }

    #[test]
    fn finds_each_property_by_its_whole_name() {
        let bytes = services();
        for name in ["adbd", "zygote", "statsd", "surfaceflinger"] {
            let found = find(&bytes, &format!("init.svc.{name}")).unwrap().unwrap();
            assert_eq!(value(&bytes, found), Some("running"));
        }
        for absent in ["init.svc", "init.svc.adb", "init.svc.adbd.x", "adbd", ""] {
            assert_eq!(find(&bytes, absent).unwrap(), None, "{absent}");
        }
    }

    #[test]
    fn a_new_value_changes_that_property_alone() {
        let real = services();
        let mut copy = real.clone();
        let found = find(&copy, "init.svc.adbd").unwrap().unwrap();
        assert!(set(&mut copy, found, "stopped"));
        assert_eq!(value(&copy, found), Some("stopped"));
        let changed: Vec<_> = (0..real.len()).filter(|&at| real[at] != copy[at]).collect();
        let place = found.serial_at()..found.value_at() + VALUE_MAX;
        assert!(!changed.is_empty() && changed.iter().all(|at| place.contains(at)));
    }

    #[test]
    fn a_shorter_value_leaves_nothing_of_the_longer_one() {
        let mut bytes = Builder::new(4096).add("sys.usb.state", "mtp,adb").build();
        let found = find(&bytes, "sys.usb.state").unwrap().unwrap();
        assert!(set(&mut bytes, found, ""));
        assert_eq!(value(&bytes, found), Some(""));
        let place = &bytes[found.serial_at()..found.value_at() + VALUE_MAX];
        assert!(place.iter().all(|&byte| byte == 0));
        assert!(!set(&mut bytes, found, &"x".repeat(VALUE_MAX)));
    }

    #[test]
    fn a_value_that_is_being_written_is_not_read() {
        let mut bytes = services();
        let found = find(&bytes, "init.svc.adbd").unwrap().unwrap();
        bytes[found.serial_at()] |= DIRTY as u8;
        assert_eq!(value(&bytes, found), None);
        assert!(set(&mut bytes, found, "stopped"));
        assert_eq!(value(&bytes, found), Some("stopped"));
    }

    #[test]
    fn files_in_another_layout_are_an_error() {
        let mut other = services();
        other[MAGIC_AT] ^= 1;
        assert!(find(&other, "init.svc.adbd").is_err());
        let mut newer = services();
        newer[VERSION_AT] ^= 1;
        assert!(find(&newer, "init.svc.adbd").is_err());
        for size in [0, 1, HEADER - 1, HEADER, HEADER + NODE - 1, HEADER + 256] {
            assert!(
                find(&services()[..size], "init.svc.adbd").is_err(),
                "{size}"
            );
        }
    }

    #[test]
    fn an_empty_file_has_no_property() {
        let bytes = Builder::new(4096).build();
        assert_eq!(find(&bytes, "init.svc.adbd").unwrap(), None);
    }

    #[test]
    fn offsets_out_of_the_file_and_loops_end_the_search() {
        let good = services();
        // Every word of the data in turn, pointed out of the file, at itself
        // and at the root: nothing is read out of bounds and nothing hangs.
        for at in (HEADER..HEADER + 512).step_by(4) {
            for offset in [u32::MAX, u32::MAX - 3, (at - HEADER) as u32, 0, 8191] {
                let mut bad = good.clone();
                bad[at..at + 4].copy_from_slice(&offset.to_ne_bytes());
                if let Ok(Some(found)) = find(&bad, "init.svc.adbd") {
                    let _ = value(&bad, found);
                    let _ = set(&mut bad, found, "stopped");
                }
            }
        }
        // The first level, after the root and the backup.
        let first = HEADER + NODE + VALUE_MAX;
        for offset in [(first - HEADER) as u32, 8192, 6] {
            let mut bad = good.clone();
            bad[first + NODE_LEFT..first + NODE_LEFT + 4].copy_from_slice(&offset.to_ne_bytes());
            bad[first + NODE_RIGHT..first + NODE_RIGHT + 4].copy_from_slice(&offset.to_ne_bytes());
            assert!(find(&bad, "persist.sys.usb.config").is_err(), "{offset}");
        }
    }
}
