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

//! Whether the kernel's reports of ports that open and close arrive.

use std::{
    net::{Ipv4Addr, TcpListener},
    thread,
    time::{Duration, Instant},
};

use aya::maps::{MapData, RingBuf};
use bb_common::{EV_LISTENER, EventHeader, read_event};

use crate::probes::{Probes, attach_listeners};

const TIMEOUT: Duration = Duration::from_secs(1);
const POLL: Duration = Duration::from_millis(2);

/// Attach the program, and open and close a port as root.
pub fn are_reported(probes: &mut Probes, ring: &mut RingBuf<MapData>) -> anyhow::Result<()> {
    attach_listeners(&mut probes.ebpf, &probes.offsets)?;
    while ring.next().is_some() {}
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
    anyhow::ensure!(is_reported(ring), "a port that opened was not reported");
    drop(listener);
    anyhow::ensure!(is_reported(ring), "a port that closed was not reported");
    Ok(())
}

fn is_reported(ring: &mut RingBuf<MapData>) -> bool {
    let started = Instant::now();
    while started.elapsed() < TIMEOUT {
        while let Some(item) = ring.next() {
            if read_event::<EventHeader>(&item).is_some_and(|header| header.kind == EV_LISTENER) {
                return true;
            }
        }
        thread::sleep(POLL);
    }
    false
}
