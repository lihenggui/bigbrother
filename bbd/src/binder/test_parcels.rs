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
