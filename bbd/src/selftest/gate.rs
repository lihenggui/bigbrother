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

//! Whether the sandbox's gate tells when a process started. The daemon uses
//! this to find the app it stopped; with another time it would never let the
//! app go on.

use std::time::Duration;

use anyhow::Context as _;
use aya::maps::{Array, HashMap, RingBuf};
use bb_common::{GATE_AFTER_START, GATE_RECORD, GateEvent, read_event};

use super::UID;
use crate::{
    probes::{Probes, attach_feature},
    proc::{process_start, start_ticks, wait_for_child},
    syscalls,
};

const TIMEOUT: Duration = Duration::from_secs(1);

/// Attach the gate and compare the start it reports for a process with the
/// one in procfs.
pub fn reports_start(probes: &mut Probes) -> anyhow::Result<()> {
    attach_feature(
        &mut probes.ebpf,
        &mut probes.returns,
        &syscalls::GATE,
        &probes.symbols,
        probes.selinux,
        &probes.offsets,
    )?;
    let ebpf = &mut probes.ebpf;
    Array::<_, u32>::try_from(ebpf.map_mut("GATE_OPEN").context("no GATE_OPEN map")?)?
        .set(0, &1, 0)?;
    let start = started(ebpf, GATE_RECORD)?;
    anyhow::ensure!(
        start.reported == start.actual,
        "the process started at {}, not {}",
        start.actual,
        start.reported
    );
    // The time without suspends is the field before it, and is the same until
    // the device is suspended for the first time.
    let after = started(ebpf, GATE_AFTER_START)?;
    anyhow::ensure!(
        after.reported != after.actual,
        "the start reported leaves out the time the device was suspended"
    );
    Ok(())
}

/// In clock ticks.
struct Start {
    actual: u64,
    reported: u64,
}

/// Have a child take [`UID`] as an app does. It is not stopped.
fn started(ebpf: &mut aya::Ebpf, kind: u32) -> anyhow::Result<Start> {
    let uids = ebpf
        .map_mut("SANDBOX_UIDS")
        .context("no SANDBOX_UIDS map")?;
    HashMap::<_, u32, u32>::try_from(uids)?.insert(&UID, &kind, 0)?;
    let mut ring = RingBuf::try_from(ebpf.map_mut("GATE").context("no GATE map")?)?;

    // SAFETY: the child only makes system calls and exits.
    let child = unsafe { libc::fork() };
    anyhow::ensure!(child >= 0, "fork: {}", std::io::Error::last_os_error());
    if child == 0 {
        // SAFETY: in the child, which never returns from this.
        unsafe { become_app() }
    }
    // Its entry in procfs stays until it is waited for.
    let actual = process_start(child as u32);
    wait_for_child(child, TIMEOUT).context("the process did not end")?;
    let actual = actual.context("reading when the process started")?;

    while let Some(item) = ring.next() {
        if let Some(event) = read_event::<GateEvent>(&item)
            && (event.pid, event.uid, event.kind) == (child as u32, UID, kind)
        {
            let reported = start_ticks(event.start_low, event.start_high);
            return Ok(Start { actual, reported });
        }
    }
    anyhow::bail!("the start was not reported")
}

/// Take the thread name of zygote's children, then the uid.
///
/// # Safety
///
/// Only in the child of `fork`. Makes system calls only.
unsafe fn become_app() -> ! {
    unsafe {
        let uid = UID as libc::uid_t;
        libc::syscall(libc::SYS_prctl, libc::PR_SET_NAME, c"main".as_ptr());
        libc::syscall(libc::SYS_setresuid, uid, uid, uid);
        libc::_exit(0)
    }
}
