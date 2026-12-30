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

//! The return program's places on the recorded calls.
//!
//! The kernel sets aside a number of instances for each function with a
//! return probe, and every call in progress takes one, whoever makes it.
//! The return of a call that finds none left is skipped, and what the call
//! did is then not recorded. Through the perf interface, which Aya uses,
//! that number is `max(10, 2 * CPUs)`, and an open can wait for a disk or
//! for the other end of a pipe. A kprobe event in tracefs says how many it
//! needs, so the program is attached to one for each function. Kernels have
//! both or neither (`CONFIG_KPROBE_EVENTS`), and Android mounts tracefs.

use std::{
    fs::{self, OpenOptions},
    io::{self, Write as _},
    os::fd::{AsFd as _, AsRawFd as _, BorrowedFd, FromRawFd as _, OwnedFd},
    sync::atomic::{AtomicU32, Ordering},
};

use anyhow::Context as _;
use aya::programs::KProbe;

use crate::syscalls;

const KPROBE_EVENTS: &str = "/sys/kernel/tracing/kprobe_events";
/// Hit count of each event.
const KPROBE_PROFILE: &str = "/sys/kernel/tracing/kprobe_profile";
/// The group the daemon's events are in.
const GROUP: &str = "bbd";

/// Opens in progress at once, over all processes: the most the kernel takes.
const OPEN_INSTANCES: u32 = 4096;
/// Other calls in progress at once: they wait for a disk at most.
const CALL_INSTANCES: u32 = 1024;

/// The return program on one function. Dropping it detaches the program.
pub struct ReturnProbe {
    /// Of its event in tracefs.
    name: String,
    /// Keeps the program attached. The kernel does not remove an event in
    /// use, so it is closed before that.
    perf: Option<OwnedFd>,
}

impl ReturnProbe {
    /// Attach `program`, which is loaded, to the return of `function`.
    pub fn attach(program: &KProbe, function: &str) -> anyhow::Result<Self> {
        // Another daemon or self-test may be running, and this process may
        // still be detaching the probes it checked the kernel with.
        static ATTACHED: AtomicU32 = AtomicU32::new(0);
        let count = ATTACHED.fetch_add(1, Ordering::Relaxed);
        let name = format!("{}{count}_{function}", own_prefix());
        change_events(&definition(&name, function))
            .with_context(|| format!("adding a kprobe event for {function}"))?;
        // From here on dropping it removes the event.
        let mut probe = Self { name, perf: None };
        let id = format!("/sys/kernel/tracing/events/{GROUP}/{}/id", probe.name);
        let id = fs::read_to_string(&id)
            .with_context(|| format!("reading {id}"))?
            .trim()
            .parse()
            .with_context(|| format!("reading {id}"))?;
        let perf = open_event(id, program.fd()?.as_fd())
            .with_context(|| format!("attaching to the kprobe event for {function}"))?;
        probe.perf = Some(perf);
        Ok(probe)
    }

    /// Whether `call` reaches the function. A function inlined into its
    /// callers can remain as a symbol that nothing calls.
    pub fn sees(&self, call: impl Fn()) -> anyhow::Result<bool> {
        // Enough to outnumber hits by other processes.
        const CALLS: u64 = 32;
        let before = self.hits()?;
        for _ in 0..CALLS {
            call();
        }
        Ok(self.hits()? - before >= CALLS)
    }

    fn hits(&self) -> anyhow::Result<u64> {
        let profile = fs::read_to_string(KPROBE_PROFILE)
            .with_context(|| format!("reading {KPROBE_PROFILE}"))?;
        hits_of(&profile, &self.name)
            .with_context(|| format!("{} is not in {KPROBE_PROFILE}", self.name))
    }
}

impl Drop for ReturnProbe {
    fn drop(&mut self) {
        self.perf = None;
        if let Err(e) = change_events(&removal(&self.name)) {
            eprintln!("bbd: could not remove the kprobe event {}: {e}", self.name);
        }
    }
}

/// Remove the events of a daemon that was killed. They no longer do anything
/// but take up memory.
pub fn remove_stale_events() -> anyhow::Result<()> {
    let events =
        fs::read_to_string(KPROBE_EVENTS).with_context(|| format!("reading {KPROBE_EVENTS}"))?;
    let own = own_prefix();
    for name in own_events(&events).filter(|name| !name.starts_with(&own)) {
        match change_events(&removal(name)) {
            // In use: of a daemon or a self-test that is running.
            Err(e) if e.raw_os_error() != Some(libc::EBUSY) => {
                eprintln!("bbd: could not remove the old kprobe event {name}: {e}");
            }
            _ => {}
        }
    }
    Ok(())
}

/// What adds the return event `name` on `function`.
fn definition(name: &str, function: &str) -> String {
    let instances = if function == syscalls::OPEN {
        OPEN_INSTANCES
    } else {
        CALL_INSTANCES
    };
    format!("r{instances}:{GROUP}/{name} {function}\n")
}

/// What the names of the events of this process begin with.
fn own_prefix() -> String {
    format!("r{}_", std::process::id())
}

fn removal(name: &str) -> String {
    format!("-:{GROUP}/{name}\n")
}

/// The names of the events of [`GROUP`] in a listing of `kprobe_events`:
/// `r4096:bbd/r123_name name` in each line.
fn own_events(events: &str) -> impl Iterator<Item = &str> {
    events.lines().filter_map(|line| {
        let (_, event) = line.split_once(':')?;
        let (group, name) = event.split_whitespace().next()?.split_once('/')?;
        (group == GROUP).then_some(name)
    })
}

/// Hit count of the event `name` in `kprobe_profile`, whose lines are
/// `name hits misses`.
fn hits_of(profile: &str, name: &str) -> Option<u64> {
    profile.lines().find_map(|line| {
        let mut fields = line.split_whitespace();
        (fields.next()? == name).then(|| fields.next()?.parse().ok())?
    })
}

/// Append to `kprobe_events`: opened for anything else, it removes the
/// events of every tool.
fn change_events(change: &str) -> io::Result<()> {
    OpenOptions::new()
        .append(true)
        .open(KPROBE_EVENTS)?
        .write_all(change.as_bytes())
}

/// `struct perf_event_attr` as of its first version, which the kernel still
/// takes. See `perf_event_open(2)`.
#[repr(C)]
#[derive(Default)]
struct PerfEventAttr {
    kind: u32,
    size: u32,
    config: u64,
    sample_period: u64,
    sample_type: u64,
    read_format: u64,
    flags: u64,
    wakeup_events: u32,
    bp_type: u32,
    config1: u64,
}

const PERF_TYPE_TRACEPOINT: u32 = 2;
const PERF_FLAG_FD_CLOEXEC: libc::c_ulong = 1 << 3;
const PERF_EVENT_IOC_ENABLE: u32 = 0x2400;
const PERF_EVENT_IOC_SET_BPF: u32 = 0x4004_2408;

/// Run `program` for the trace event `id`, for as long as the result is open.
fn open_event(id: u64, program: BorrowedFd<'_>) -> io::Result<OwnedFd> {
    let attr = PerfEventAttr {
        kind: PERF_TYPE_TRACEPOINT,
        size: size_of::<PerfEventAttr>() as u32,
        config: id,
        ..Default::default()
    };
    // Every process. The program runs on every CPU, whichever is named here.
    let (pid, cpu, group) = (-1, 0, -1);
    // SAFETY: `attr` outlives the call and states its own size.
    let fd = unsafe {
        libc::syscall(
            libc::SYS_perf_event_open,
            &raw const attr,
            pid,
            cpu,
            group,
            PERF_FLAG_FD_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: a new descriptor that nothing else owns.
    let event = unsafe { OwnedFd::from_raw_fd(fd as i32) };
    for (request, argument) in [
        (PERF_EVENT_IOC_SET_BPF, program.as_raw_fd()),
        (PERF_EVENT_IOC_ENABLE, 0),
    ] {
        // SAFETY: both take an integer.
        if unsafe { libc::ioctl(event.as_raw_fd(), request as _, argument) } < 0 {
            return Err(io::Error::last_os_error());
        }
    }
    Ok(event)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opens_get_the_most_instances() {
        assert_eq!(
            definition("r1_f", "do_filp_open"),
            "r4096:bbd/r1_f do_filp_open\n"
        );
        assert_eq!(
            definition("r1_f", "__x64_sys_newfstatat"),
            "r1024:bbd/r1_f __x64_sys_newfstatat\n"
        );
    }

    #[test]
    fn only_the_daemons_own_events_are_removed() {
        let events = "p:kprobes/p_do_sys_open_0 do_sys_open\n\
                      r4096:bbd/r12_do_filp_open do_filp_open\n\
                      r:perfetto_kretprobes/bbd bbd/other\n\
                      r1024:bbd/r12___x64_sys_statx __x64_sys_statx\n";
        let own: Vec<_> = own_events(events).collect();
        assert_eq!(own, ["r12_do_filp_open", "r12___x64_sys_statx"]);
        assert_eq!(removal(own[0]), "-:bbd/r12_do_filp_open\n");
    }

    #[test]
    fn the_hits_of_an_event_are_found_by_its_whole_name() {
        let profile = "  r12_user_path_at_empty                                 7               0\n  \
                       r12_user_path_at                                      41               2\n";
        assert_eq!(hits_of(profile, "r12_user_path_at"), Some(41));
        assert_eq!(hits_of(profile, "r12_user_path"), None);
    }

    #[test]
    fn the_event_attributes_have_the_size_of_the_first_version() {
        assert_eq!(size_of::<PerfEventAttr>(), 64);
    }
}
