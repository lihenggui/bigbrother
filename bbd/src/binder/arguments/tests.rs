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

use bb_common::{BINDER_ARGS_CAP, BINDER_ARGS_SHORT};

use super::super::test_parcels::{
    BINDER_TYPE_BINDER, BINDER_TYPE_FD, BINDER_TYPE_HANDLE, Listen, parcel_string16, string16,
    utf16,
};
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

#[test]
fn a_uid_is_read_back_from_the_end_of_a_call_captured_whole() {
    // Arguments of a size that varies, the uid, and 28 bytes after it.
    let call = |len: usize| {
        let mut args = vec![0x5a; len - 32];
        args.extend(10234u32.to_le_bytes());
        args.extend([0; 28]);
        args
    };
    for len in [32, 95, 97, 200, 511] {
        assert_eq!(
            trailing_uid_argument(&call(len), 28),
            Some(10234),
            "{len} bytes"
        );
    }
    // Too short to hold it, or perhaps cut off by the capture.
    assert_eq!(trailing_uid_argument(&[0; 31], 28), None);
    for len in [BINDER_ARGS_SHORT, BINDER_ARGS_CAP] {
        assert_eq!(trailing_uid_argument(&call(len), 28), None, "{len} bytes");
    }
}

#[test]
fn listening_for_cell_towers_is_told_apart_from_other_listening() {
    let tags = [None, Some(utf16("ads")), Some(utf16("attribution"))];
    for renounce_flags in [true, false] {
        for package in ["com.example.app", "com.example.apps"] {
            for tag in &tags {
                let listen = |events: &[i32]| {
                    let args = Listen {
                        renounce_flags,
                        package,
                        tag: tag.clone(),
                        events,
                        ..Listen::default()
                    }
                    .args();
                    listens_to_cell_location(&args)
                };
                assert!(listen(&[5]));
                assert!(listen(&[2, 11]));
                // The call state, the signal, the service state,
                // registration failures and barring, and no longer
                // listening.
                assert!(!listen(&[6]));
                assert!(!listen(&[1, 2, 9]));
                assert!(!listen(&[31, 32]));
                assert!(!listen(&[]));
            }
        }
    }
}

#[test]
fn events_are_read_however_many_are_repeated() {
    let mut events = vec![6; 100];
    events.push(11);
    let args = Listen {
        package: "a.b",
        events: &events,
        ..Listen::default()
    }
    .args();
    assert!(listens_to_cell_location(&args));
}

#[test]
fn a_callback_from_another_process_counts_but_nothing_else_does() {
    let listen = |callback_type| {
        let args = Listen {
            callback_type,
            events: &[11],
            ..Listen::default()
        }
        .args();
        listens_to_cell_location(&args)
    };
    assert!(listen(BINDER_TYPE_HANDLE));
    assert!(!listen(BINDER_TYPE_FD));
}

#[test]
fn a_listener_whose_events_were_not_captured_is_not_counted() {
    let args = Listen {
        package: "com.example.a.rather.long.package.name",
        events: &[1, 5, 11],
        ..Listen::default()
    }
    .args();
    assert!(listens_to_cell_location(&args));
    // The short capture, the end of the array, and the value after it.
    for len in [BINDER_ARGS_SHORT, args.len() - 8, args.len() - 4] {
        assert!(!listens_to_cell_location(&args[..len]), "{len} bytes");
    }
}

#[test]
fn an_attribution_tag_cannot_pass_for_the_callback() {
    // The tag holds what a callback listening for the signal looks like.
    let mut fake = BINDER_TYPE_BINDER.to_le_bytes().to_vec();
    fake.extend([0; 24]);
    for value in [1i32, 2, 0] {
        fake.extend(value.to_le_bytes());
    }
    let tag: Vec<u16> = fake
        .as_chunks::<2>()
        .0
        .iter()
        .map(|pair| u16::from_le_bytes(*pair))
        .collect();
    let args = Listen {
        tag: Some(tag),
        events: &[11],
        ..Listen::default()
    }
    .args();
    assert!(listens_to_cell_location(&args));
}
