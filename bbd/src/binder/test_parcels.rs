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

//! Call arguments as an app's `Parcel` writes them, for the tests.

pub(super) fn utf16(text: &str) -> Vec<u16> {
    text.encode_utf16().collect()
}

/// A string as `Parcel::writeString16` writes it: its length (-1 for
/// null), the units, a zero unit, and padding to four bytes.
pub(super) fn parcel_string16(units: Option<&[u16]>) -> Vec<u8> {
    let Some(units) = units else {
        return (-1i32).to_le_bytes().to_vec();
    };
    let mut bytes = (units.len() as i32).to_le_bytes().to_vec();
    bytes.extend(units.iter().flat_map(|unit| unit.to_le_bytes()));
    bytes.extend([0, 0]);
    bytes.resize(bytes.len().next_multiple_of(4), 0);
    bytes
}

/// A string that is not null.
pub(super) fn string16(text: &str) -> Vec<u8> {
    parcel_string16(Some(&utf16(text)))
}

/// What an app writes for `ITelephonyRegistry.listenWithEventList`.
pub(super) struct Listen<'a> {
    /// Android 13 and later write two booleans first.
    pub renounce_flags: bool,
    pub package: &'a str,
    pub tag: Option<Vec<u16>>,
    pub callback_type: u32,
    pub events: &'a [i32],
}

/// `flat_binder_object` types: the caller's own object, a handle to one in
/// another process, and a file descriptor.
pub(super) const BINDER_TYPE_BINDER: u32 = 0x7362_2a85;
pub(super) const BINDER_TYPE_HANDLE: u32 = 0x7368_2a85;
pub(super) const BINDER_TYPE_FD: u32 = 0x6664_2a85;

impl Default for Listen<'_> {
    fn default() -> Self {
        Self {
            renounce_flags: true,
            package: "com.example.app",
            tag: None,
            callback_type: BINDER_TYPE_BINDER,
            events: &[],
        }
    }
}

impl Listen<'_> {
    pub(super) fn args(&self) -> Vec<u8> {
        let mut args = Vec::new();
        if self.renounce_flags {
            args.extend(1i32.to_le_bytes());
            args.extend(0i32.to_le_bytes());
        }
        // The subscription: 1, as the first SIM's often is, which could
        // pass for a boolean.
        args.extend(1i32.to_le_bytes());
        args.extend(string16(self.package));
        args.extend(parcel_string16(self.tag.as_deref()));
        args.extend(self.callback_type.to_le_bytes());
        // Flags, the object, its cookie, and the stability level.
        args.extend(0x17fi32.to_le_bytes());
        args.extend(0x7d4c_1a2b_3c40u64.to_le_bytes());
        args.extend(0x7d4c_1a2b_3c80u64.to_le_bytes());
        args.extend(0x0c00_0001i32.to_le_bytes());
        args.extend((self.events.len() as i32).to_le_bytes());
        args.extend(self.events.iter().flat_map(|event| event.to_le_bytes()));
        // Whether to be told the current state at once.
        args.extend(1i32.to_le_bytes());
        args
    }
}
