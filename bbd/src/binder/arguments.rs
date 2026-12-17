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

use bb_common::BINDER_ARGS_CAP;

use super::{DESTROY, ENABLE_DISABLE, SET_EVENT_RATE, SETTING_SCHEME, SETTINGS, SensorRequest};

/// The settings provider's authority; see `CONTENT_PROVIDER`.
const SETTINGS_AUTHORITY: &str = "settings";

/// Longest package name Android accepts.
const MAX_PACKAGE_CHARS: usize = 255;
/// More UTF-16 code units than one capture holds: the bound for a string
/// whose length the caller chooses freely.
const CAPTURED_CHARS: usize = BINDER_ARGS_CAP / 2;

/// `flat_binder_object` types (`linux/android/binder.h`): an object of the
/// caller's own, or a handle to one in another process.
const BINDER_TYPE_BINDER: u32 = 0x7362_2a85;
const BINDER_TYPE_HANDLE: u32 = 0x7368_2a85;
/// What follows the type in a `flat_binder_object` (flags, then the object
/// and a cookie as 64-bit values whatever the caller's width), and the
/// stability level `Parcel` writes after every object since Android 11.
const BINDER_OBJECT_REST: usize = 4 + 8 + 8 + 4;

/// The IDs of the `TelephonyCallback` events that report the cell towers
/// around the device: `EVENT_CELL_LOCATION_CHANGED` and
/// `EVENT_CELL_INFO_CHANGED`, the same since Android 12.
const CELL_LOCATION_EVENTS: [i32; 2] = [5, 11];
/// Property name of `MediaDrm.PROPERTY_DEVICE_UNIQUE_ID`.
const DRM_DEVICE_UNIQUE_ID: &str = "deviceUniqueId";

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

    /// A boolean, written as an int. `None` for any value but 0 and 1.
    pub(super) fn boolean(&mut self) -> Option<bool> {
        match self.int()? {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }

    /// A binder object, such as a callback. `None` for anything else.
    pub(super) fn binder(&mut self) -> Option<()> {
        let kind = self.int()?.cast_unsigned();
        if kind != BINDER_TYPE_BINDER && kind != BINDER_TYPE_HANDLE {
            return None;
        }
        self.take(BINDER_OBJECT_REST).map(drop)
    }

    /// An array of ints: its length, then the ints. `None` for a null
    /// array.
    pub(super) fn int_array(&mut self) -> Option<impl Iterator<Item = i32> + use<'a>> {
        let len = usize::try_from(self.int()?).ok()?;
        let bytes = self.take(len.checked_mul(4)?)?;
        Some(
            bytes
                .as_chunks::<4>()
                .0
                .iter()
                .map(|int| i32::from_le_bytes(*int)),
        )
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

/// Whether a `listenWithEventList` call asks for the cell towers around
/// the device. Android 13 added two booleans in front of its arguments,
/// for location access the caller gives up; Android 12 starts with the
/// subscription. Both layouts are tried, the newer first. A call that fits
/// neither, or whose events were not captured whole, is not counted.
pub(super) fn listens_to_cell_location(args: &[u8]) -> bool {
    [true, false]
        .into_iter()
        .find_map(|renounce_flags| telephony_events(args, renounce_flags))
        .is_some_and(|mut events| events.any(|event| CELL_LOCATION_EVENTS.contains(&event)))
}

/// The events of a `listenWithEventList` call: the subscription, the
/// caller's package and attribution tag, the callback, the events, and
/// whether to be told the current state at once. The last value is read
/// only to check that the call was laid out as expected.
fn telephony_events(args: &[u8], renounce_flags: bool) -> Option<impl Iterator<Item = i32>> {
    let mut parcel = ParcelReader::new(args);
    if renounce_flags {
        parcel.boolean()?;
        parcel.boolean()?;
    }
    parcel.int()?;
    parcel.string16(MAX_PACKAGE_CHARS)??;
    // The attribution tag, which may be null.
    parcel.string16(CAPTURED_CHARS)?;
    parcel.binder()?;
    let events = parcel.int_array()?;
    parcel.boolean()?;
    Some(events)
}

/// The uid a call's first argument names.
pub(super) fn uid_argument(args: &[u8]) -> Option<u32> {
    ParcelReader::new(args).int().map(i32::cast_unsigned)
}

/// The uid of a call whose arguments end with it and `after` bytes of
/// values of a fixed size, read back from the end. `None` unless every
/// argument was captured.
pub(super) fn trailing_uid_argument(args: &[u8], after: usize) -> Option<u32> {
    if !captured_whole(args) {
        return None;
    }
    let at = args.len().checked_sub(after + 4)?;
    uid_argument(&args[at..])
}

/// Whether `args` hold every argument of their call. The kernel side
/// captures what the call has, up to `BINDER_ARGS_CAP` bytes: a shorter
/// capture is the whole call.
fn captured_whole(args: &[u8]) -> bool {
    args.len() < BINDER_ARGS_CAP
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

/// Whether `IDrmPlugin.getPropertyByteArray` asks for `deviceUniqueId`.
pub(super) fn is_drm_device_id(args: &[u8]) -> bool {
    let Some(Some(bytes)) = ParcelReader::new(args).string16(CAPTURED_CHARS) else {
        return false;
    };
    bytes.len() == DRM_DEVICE_UNIQUE_ID.len() * 2
        && bytes
            .as_chunks::<2>()
            .0
            .iter()
            .zip(DRM_DEVICE_UNIQUE_ID.bytes())
            .all(|(pair, ch)| *pair == [ch, 0])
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
