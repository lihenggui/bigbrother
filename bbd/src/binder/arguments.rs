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

//! The arguments of a watched call, read from the bytes the kernel side
//! captured after the interface name: at most `BINDER_ARGS_CAP` of them,
//! as the caller's `Parcel` wrote them, little-endian and in four-byte
//! steps. Whatever does not fit in the capture cannot be read.

use super::{DESTROY, ENABLE_DISABLE, SET_EVENT_RATE, SETTING_SCHEME, SETTINGS, SensorRequest};

/// The settings provider's authority; see `CONTENT_PROVIDER`.
const SETTINGS_AUTHORITY: &str = "settings";

/// Longest package name Android accepts.
const MAX_PACKAGE_CHARS: usize = 255;

/// Values a caller wrote to a parcel, read back in the order it wrote
/// them. A read past the end of the capture fails.
pub(super) struct ParcelReader<'a> {
    rest: &'a [u8],
}

impl<'a> ParcelReader<'a> {
    pub(super) fn new(bytes: &'a [u8]) -> Self {
        Self { rest: bytes }
    }

    fn take(&mut self, len: usize) -> Option<&'a [u8]> {
        let (head, rest) = self.rest.split_at_checked(len)?;
        self.rest = rest;
        Some(head)
    }

    pub(super) fn int(&mut self) -> Option<i32> {
        Some(i32::from_le_bytes(*self.take(4)?.first_chunk()?))
    }

    pub(super) fn long(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(*self.take(8)?.first_chunk()?))
    }

    /// A string of at most `max` UTF-16 code units: its length (-1 for
    /// null), the units, a zero unit, and padding to four bytes. Returns
    /// the units as UTF-16LE bytes, or `Some(None)` for null. The zero
    /// unit and the padding need not have been captured: a string cut off
    /// after its last unit is read all the same, and nothing after it.
    pub(super) fn string16(&mut self, max: usize) -> Option<Option<&'a [u8]>> {
        let len = self.int()?;
        if len == -1 {
            return Some(None);
        }
        let len = usize::try_from(len).ok().filter(|len| *len <= max)?;
        let units = self.take(len * 2)?;
        let padding = (len * 2 + 2).next_multiple_of(4) - len * 2;
        self.rest = self.rest.get(padding..).unwrap_or_default();
        Some(Some(units))
    }
}

/// The request in a call to a sensor connection's `method`. `None` if
/// its arguments can't be read.
pub(super) fn sensor_request(method: &str, args: &[u8]) -> Option<SensorRequest> {
    let mut parcel = ParcelReader::new(args);
    match method {
        ENABLE_DISABLE => {
            let handle = parcel.int()?;
            if parcel.int()? == 0 {
                return Some(SensorRequest::Disable { handle });
            }
            let period_ns = parcel.long()?.max(0);
            Some(SensorRequest::Enable { handle, period_ns })
        }
        SET_EVENT_RATE => {
            let handle = parcel.int()?;
            let period_ns = parcel.long()?.max(0);
            Some(SensorRequest::Rate { handle, period_ns })
        }
        DESTROY => Some(SensorRequest::Close),
        _ => None,
    }
}

/// The uid a call's first argument names.
pub(super) fn uid_argument(args: &[u8]) -> Option<u32> {
    ParcelReader::new(args).int().map(i32::cast_unsigned)
}

/// The package name a call's first argument names. `None` if the bytes
/// don't hold one.
pub(super) fn package_argument(args: &[u8]) -> Option<String> {
    let bytes = ParcelReader::new(args).string16(MAX_PACKAGE_CHARS)??;
    let units: Vec<u16> = bytes
        .as_chunks::<2>()
        .0
        .iter()
        .map(|pair| u16::from_le_bytes(*pair))
        .collect();
    let name = String::from_utf16(&units).ok()?;
    let valid = name
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_');
    (!name.is_empty() && valid).then_some(name)
}

/// The device-identifying setting a provider call reads, if that is what it
/// is. The call's arguments are the caller's identity (of a length that
/// varies), then the provider's authority, the method and its argument as
/// strings. Rather than depend on the layout of the first, the three strings
/// are looked for.
pub(super) fn setting_read(args: &[u8]) -> Option<String> {
    if !contains_string(args, SETTINGS_AUTHORITY) {
        return None;
    }
    SETTINGS
        .iter()
        .find(|(table, name, _)| {
            contains_string(args, &format!("GET_{table}")) && contains_string(args, name)
        })
        .map(|(table, name, _)| format!("{SETTING_SCHEME}{table}/{name}"))
}

/// Whether `bytes` holds `text` as a whole parcel string: its length in
/// UTF-16 code units, the units, and a terminator.
fn contains_string(bytes: &[u8], text: &str) -> bool {
    let units: Vec<u16> = text.encode_utf16().collect();
    let mut needle = (units.len() as i32).to_le_bytes().to_vec();
    needle.extend(units.iter().flat_map(|unit| unit.to_le_bytes()));
    needle.extend([0, 0]);
    bytes.windows(needle.len()).any(|window| window == needle)
}

#[cfg(test)]
mod tests;
