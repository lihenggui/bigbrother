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

use super::super::test_parcels::{parcel_string16, string16};
use super::*;

#[test]
fn calls_are_read_from_their_arguments() {
    let args = |values: &[&[u8]]| values.concat();
    let enable = args(&[
        &7i32.to_le_bytes(),
        &1i32.to_le_bytes(),
        &20_000_000i64.to_le_bytes(),
        &0i64.to_le_bytes(),
        &0i32.to_le_bytes(),
    ]);
    assert_eq!(
        sensor_request(ENABLE_DISABLE, &enable),
        Some(SensorRequest::Enable {
            handle: 7,
            period_ns: 20_000_000
        })
    );
    let disable = args(&[&7i32.to_le_bytes(), &0i32.to_le_bytes(), &[0; 20]]);
    assert_eq!(
        sensor_request(ENABLE_DISABLE, &disable),
        Some(SensorRequest::Disable { handle: 7 })
    );
    let rate = args(&[&(-2i32).to_le_bytes(), &5_000_000i64.to_le_bytes()]);
    assert_eq!(
        sensor_request(SET_EVENT_RATE, &rate),
        Some(SensorRequest::Rate {
            handle: -2,
            period_ns: 5_000_000
        })
    );
    assert_eq!(sensor_request(DESTROY, &[]), Some(SensorRequest::Close));
    // Too short to hold the period.
    assert_eq!(sensor_request(ENABLE_DISABLE, &enable[..12]), None);
    assert_eq!(sensor_request("flush", &enable), None);
}

#[test]
fn a_package_name_is_read_even_when_the_capture_ends_after_it() {
    let whole = string16("com.example");
    for args in [&whole[..], &whole[..whole.len() - 2]] {
        assert_eq!(package_argument(args).as_deref(), Some("com.example"));
    }
    assert_eq!(package_argument(&whole[..whole.len() - 3]), None);
}

#[test]
fn only_plausible_package_names_are_read() {
    assert_eq!(package_argument(&parcel_string16(Some(&[]))), None);
    assert_eq!(package_argument(&parcel_string16(None)), None);
    assert_eq!(package_argument(&string16("com example")), None);
    let long = vec![u16::from(b'a'); 256];
    assert_eq!(package_argument(&parcel_string16(Some(&long))), None);
}
