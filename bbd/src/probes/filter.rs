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

//! Load the packet filter's program as the system loads its own.
//!
//! A rule of the packet filter can name a pinned program. Whenever a process
//! changes a rule of a table, the kernel takes the whole table again and asks
//! SELinux whether that process may run each program the table names. netd
//! keeps its own rules in the table the sandbox's are in, for tethering and
//! data limits among others, and without that permission its every change of
//! the table fails.
//!
//! What SELinux goes by is the domain a program was loaded in. No process of
//! the system may run the programs of the domain root managers give the
//! daemon, and those that change the packet filter may run the programs of
//! `bpfloader`, which loads Android's own. So the program is loaded in that
//! domain, and the device's policy stays as it is.
//!
//! A process changes its domain only while it has a single thread. A child
//! does that, loads the program and pins it. Aya loads a program in the
//! process that asks, allocating memory on the way, which the child of a
//! process with threads must not do: the program is made ready here before
//! the fork ([`Filter::prepare`]), and the child makes system calls only.

use std::{
    ffi::{CStr, CString},
    io, mem,
    os::fd::{AsFd as _, AsRawFd as _, RawFd},
    time::Duration,
};

use anyhow::Context as _;
use aya::maps::Map;
use aya_obj::{
    Object,
    generated::{
        BPF_PSEUDO_MAP_FD, BPF_PSEUDO_MAP_VALUE, bpf_attr, bpf_cmd, bpf_insn, bpf_prog_type,
    },
};

use crate::{proc::wait_for_child, syscalls::selinux_running};

/// The domain of the system's own programs.
const LOADER_DOMAIN: &CStr = c"u:r:bpfloader:s0";
const OWN_DOMAIN: &CStr = c"/proc/self/attr/current";

/// How long the child may take. The verifier needs a few milliseconds, more
/// while a device starts up.
const CHILD_TIMEOUT: Duration = Duration::from_secs(5);
/// The verifier gives up with `EAGAIN` when a signal arrives.
const LOAD_ATTEMPTS: u32 = 5;

/// The descriptor a map has in the program as long as it has not been given
/// one of the daemon's.
const NO_MAP: RawFd = -1;

/// What the child does, in order. Which of them failed is in the upper bits
/// of its exit status, from 1, and the error in the lower ones.
const STEPS: [&str; 3] = [
    "entering the domain of the system's programs",
    "loading the program",
    "pinning the program",
];
const ERRNO_BITS: i32 = 6;
const ERRNO_MASK: i32 = (1 << ERRNO_BITS) - 1;

/// Load the socket filter `name`, on the maps of `ebpf`, and pin it at `pin`
/// for a rule to name.
pub fn pin_filter(ebpf: &aya::Ebpf, name: &str, pin: &CStr) -> anyhow::Result<()> {
    let filter = Filter::prepare(super::MODERN_OBJECT, name, |map| {
        ebpf.map(map).and_then(hash_map_fd)
    })?;
    // Without SELinux there are no domains, and nothing asks for one.
    filter.pin(pin, selinux_running().then_some(LOADER_DOMAIN))
}

/// The filter looks up uids and addresses: hash maps, all of them.
fn hash_map_fd(map: &Map) -> Option<RawFd> {
    match map {
        Map::HashMap(data) => Some(data.fd().as_fd().as_raw_fd()),
        _ => None,
    }
}

/// A program ready to be handed to the kernel.
struct Filter {
    instructions: Vec<bpf_insn>,
    license: CString,
    name: CString,
}

impl Filter {
    /// Take the program `name` out of `object`, with the descriptors `map_fd`
    /// gives for the maps it uses, as Aya does before it loads a program. Type
    /// information and kernel symbols are left out: the filter uses neither.
    fn prepare(
        object: &[u8],
        name: &str,
        map_fd: impl Fn(&str) -> Option<RawFd>,
    ) -> anyhow::Result<Self> {
        let mut object = Object::parse(object).context("reading the eBPF object")?;
        let sections = object.functions.keys().map(|key| key.0).collect();
        // Every program of the object has its maps put in at once, of which
        // only those of this one are looked up.
        let maps = mem::take(&mut object.maps);
        object
            .relocate_maps(
                maps.iter()
                    .map(|(name, map)| (name.as_str(), map_fd(name).unwrap_or(NO_MAP), map)),
                &sections,
            )
            .context("putting the maps in")?;
        object
            .relocate_calls(&sections)
            .context("linking the program")?;
        let program = object
            .programs
            .get(name)
            .with_context(|| format!("program {name} missing from object"))?;
        let instructions = object.functions[&program.function_key()]
            .instructions
            .clone();
        anyhow::ensure!(
            map_fds(&instructions).all(|fd| fd != NO_MAP),
            "{name} uses a map the daemon has not opened"
        );
        Ok(Self {
            instructions,
            license: program.license.clone(),
            name: CString::new(name)?,
        })
    }

    /// Load the program in `domain`, or in the daemon's own without one, and
    /// pin it at `path`.
    fn pin(&self, path: &CStr, domain: Option<&CStr>) -> anyhow::Result<()> {
        let mut load = self.load_attr();
        // SAFETY: the child only makes system calls and exits.
        let pid = unsafe { libc::fork() };
        if pid < 0 {
            return Err(io::Error::last_os_error()).context("starting a child process");
        }
        if pid == 0 {
            // SAFETY: in the child, which never returns from this.
            unsafe { load_in_child(&mut load, path, domain) }
        }
        let status = wait_for_child(pid, CHILD_TIMEOUT)
            .context("the process loading the program did not end")?;
        outcome(status)
    }

    /// What `bpf(BPF_PROG_LOAD)` takes. It points into `self`.
    fn load_attr(&self) -> bpf_attr {
        // SAFETY: all zeroes is a value of every member.
        let mut attr = unsafe { mem::zeroed::<bpf_attr>() };
        // SAFETY: the member a program is loaded with.
        let load = unsafe { &mut attr.__bindgen_anon_3 };
        load.prog_type = bpf_prog_type::BPF_PROG_TYPE_SOCKET_FILTER as u32;
        load.insns = self.instructions.as_ptr() as u64;
        load.insn_cnt = self.instructions.len() as u32;
        load.license = self.license.as_ptr() as u64;
        // Cut to what the kernel keeps, with the zero at its end.
        let kept = load.prog_name.len() - 1;
        for (to, from) in load.prog_name[..kept].iter_mut().zip(self.name.to_bytes()) {
            *to = *from as _;
        }
        attr
    }
}

/// The descriptors of the maps a program refers to.
fn map_fds(instructions: &[bpf_insn]) -> impl Iterator<Item = RawFd> {
    /// `BPF_LD | BPF_IMM | BPF_DW`: a constant or an address of 8 bytes.
    const LOAD_IMM64: u8 = 0x18;
    instructions
        .iter()
        .filter(|insn| {
            insn.code == LOAD_IMM64
                && matches!(
                    u32::from(insn.src_reg()),
                    BPF_PSEUDO_MAP_FD | BPF_PSEUDO_MAP_VALUE
                )
        })
        .map(|insn| insn.imm)
}

/// The child: enter `domain`, load the program and pin it at `path`.
///
/// # Safety
///
/// Only for the child of a fork. `load` is of a [`Filter`] that is still there.
unsafe fn load_in_child(load: &mut bpf_attr, path: &CStr, domain: Option<&CStr>) -> ! {
    // SAFETY: plain system calls on memory made before the fork.
    unsafe {
        if let Some(domain) = domain {
            let fd = libc::open(OWN_DOMAIN.as_ptr(), libc::O_WRONLY | libc::O_CLOEXEC);
            let len = domain.count_bytes();
            if fd < 0 || libc::write(fd, domain.as_ptr().cast(), len) != len as isize {
                fail(0);
            }
        }
        let mut attempt = 1;
        let program = loop {
            let fd = bpf(bpf_cmd::BPF_PROG_LOAD, load);
            if fd >= 0 {
                break fd;
            }
            if last_errno() != libc::EAGAIN || attempt == LOAD_ATTEMPTS {
                fail(1);
            }
            attempt += 1;
        };
        let mut pin = mem::zeroed::<bpf_attr>();
        pin.__bindgen_anon_4.pathname = path.as_ptr() as u64;
        pin.__bindgen_anon_4.bpf_fd = program as u32;
        if bpf(bpf_cmd::BPF_OBJ_PIN, &mut pin) < 0 {
            fail(2);
        }
        libc::_exit(0)
    }
}

/// # Safety
///
/// `attr` holds what `command` takes.
unsafe fn bpf(command: bpf_cmd, attr: &mut bpf_attr) -> i32 {
    // SAFETY: the kernel reads `attr` by the size it is given.
    let result = unsafe {
        libc::syscall(
            libc::SYS_bpf,
            command as libc::c_int,
            &raw mut *attr,
            size_of::<bpf_attr>(),
        )
    };
    result as i32
}

fn last_errno() -> i32 {
    io::Error::last_os_error().raw_os_error().unwrap_or(0)
}

/// End the child: `STEPS[step]` failed.
fn fail(step: i32) -> ! {
    let errno = last_errno().min(ERRNO_MASK);
    // SAFETY: ends the process, without the daemon's exit handlers.
    unsafe { libc::_exit((step + 1) << ERRNO_BITS | errno) }
}

/// What the child's wait status says.
fn outcome(status: i32) -> anyhow::Result<()> {
    anyhow::ensure!(
        libc::WIFEXITED(status),
        "the process loading the program was ended by signal {}",
        libc::WTERMSIG(status)
    );
    let code = libc::WEXITSTATUS(status);
    if code == 0 {
        return Ok(());
    }
    let step = (code >> ERRNO_BITS)
        .checked_sub(1)
        .and_then(|step| STEPS.get(step as usize))
        .with_context(|| format!("the process loading the program ended with {code}"))?;
    Err(io::Error::from_raw_os_error(code & ERRNO_MASK)).context(*step)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::probes::{LEGACY_OBJECT, MODERN_OBJECT};

    const MAPS: [&str; 3] = ["NETWORK_REFUSED", "NETWORK_RULED", "NETWORK_RULES"];

    fn fd_of(map: &str) -> Option<RawFd> {
        MAPS.iter()
            .position(|name| *name == map)
            .map(|index| 100 + index as RawFd)
    }

    #[test]
    fn the_packet_filter_is_made_ready_with_the_daemons_maps() {
        for object in [MODERN_OBJECT, LEGACY_OBJECT] {
            let filter = Filter::prepare(object, "network_refused", fd_of).unwrap();
            let used: std::collections::BTreeSet<_> = map_fds(&filter.instructions).collect();
            assert_eq!(used, [100, 101, 102].into());
            assert_eq!(filter.license.as_c_str(), c"GPL");

            let attr = filter.load_attr();
            // SAFETY: the member `load_attr` fills in.
            let load = unsafe { attr.__bindgen_anon_3 };
            assert_eq!(load.insn_cnt as usize, filter.instructions.len());
            let name = load.prog_name.map(|byte| byte as u8);
            assert_eq!(&name, b"network_refused\0");
        }
    }

    #[test]
    fn the_filter_for_the_ports_of_adbd_uses_its_two_lists() {
        let fd_of = |map: &str| match map {
            "ADB_HIDDEN" => Some(100),
            "ADB_PORTS" => Some(101),
            _ => None,
        };
        for object in [MODERN_OBJECT, LEGACY_OBJECT] {
            let filter = Filter::prepare(object, "adb_refused", fd_of).unwrap();
            let used: std::collections::BTreeSet<_> = map_fds(&filter.instructions).collect();
            assert_eq!(used, [100, 101].into());
        }
    }

    #[test]
    fn the_filter_for_local_services_uses_its_five_maps() {
        let fd_of = |map: &str| match map {
            "LOCAL_UIDS" => Some(100),
            "LOCAL_SERVICES" => Some(101),
            "LOCAL_ALLOW" => Some(102),
            "LOCAL_PROXY" => Some(103),
            "LOCAL_HITS" => Some(104),
            _ => None,
        };
        for object in [MODERN_OBJECT, LEGACY_OBJECT] {
            let filter = Filter::prepare(object, "local_refused", fd_of).unwrap();
            let used: std::collections::BTreeSet<_> = map_fds(&filter.instructions).collect();
            assert_eq!(used, [100, 101, 102, 103, 104].into());
        }
    }

    #[test]
    fn the_filter_for_lan_isolation_uses_its_three_maps() {
        let fd_of = |map: &str| match map {
            "LAN_UIDS" => Some(100),
            "LAN_PROXY" => Some(101),
            "LAN_HITS" => Some(102),
            _ => None,
        };
        for object in [MODERN_OBJECT, LEGACY_OBJECT] {
            let filter = Filter::prepare(object, "lan_refused", fd_of).unwrap();
            let used: std::collections::BTreeSet<_> = map_fds(&filter.instructions).collect();
            assert_eq!(used, [100, 101, 102].into());
        }
    }

    #[test]
    fn a_program_with_a_map_that_is_not_open_is_not_loaded() {
        let without_rules = |map: &str| fd_of(map).filter(|_| map != "NETWORK_RULES");
        assert!(Filter::prepare(MODERN_OBJECT, "network_refused", without_rules).is_err());
        assert!(Filter::prepare(MODERN_OBJECT, "no_such_program", fd_of).is_err());
    }

    #[test]
    fn the_child_says_which_step_failed_and_why() {
        let exited = |code: i32| code << 8;
        assert!(outcome(exited(0)).is_ok());
        for (step, name) in STEPS.iter().enumerate() {
            let code = (step as i32 + 1) << ERRNO_BITS | libc::EACCES;
            let error = outcome(exited(code)).unwrap_err();
            assert_eq!(error.to_string(), *name);
            let cause = error.downcast_ref::<io::Error>().unwrap();
            assert_eq!(cause.raw_os_error(), Some(libc::EACCES));
        }
        assert!(outcome(exited(1)).is_err());
        assert!(outcome(libc::SIGKILL).is_err());
    }
}
