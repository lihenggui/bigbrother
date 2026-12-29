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

//! Whether an exec is reported when its strings are not in memory yet. The
//! eBPF programs cannot load them and have to wait until the kernel does.
//! On arm64 the pointers have a tag, as those to an app's heap do.

use std::{
    fs::File,
    os::{fd::AsRawFd as _, unix::fs::FileExt as _},
    ptr,
    time::Duration,
};

use anyhow::Context as _;
use aya::maps::{MapData, RingBuf};
use bb_common::{CallId, EV_EXEC, EV_RESULT, EventHeader, ExecEvent, ResultEvent, read_event};
use rustix::fs::{MemfdFlags, memfd_create};

use super::UID;
use crate::proc::wait_for_child;

/// An exec the child makes.
struct Exec {
    path: &'static [u8],
    argument: &'static [u8],
    starts: bool,
}

/// The kernel may not read the argument of this one.
const MISSING: Exec = Exec {
    path: b"/bbd-selftest-missing\0",
    argument: b"\0",
    starts: false,
};
/// The daemon's own program, which prints its version and ends.
const OWN: Exec = Exec {
    path: b"/proc/self/exe\0",
    argument: b"--version\0",
    starts: true,
};
/// Where the argument is in the mapping. Reading the path also maps the pages
/// around it, 64 KiB by default, and must not reach the argument.
const ARGUMENT_AT: usize = 1 << 20;
/// How long the program may take to start and end.
const TIMEOUT: Duration = Duration::from_secs(5);

/// Make an exec that fails and one that succeeds, and tell for each whether
/// it was reported.
pub fn execs_reported(ring: &mut RingBuf<MapData>) -> anyhow::Result<[(&'static str, bool); 2]> {
    Ok([
        ("fails", reported(ring, &MISSING)?),
        ("succeeds", reported(ring, &OWN)?),
    ])
}

fn reported(ring: &mut RingBuf<MapData>, exec: &Exec) -> anyhow::Result<bool> {
    let strings = Untouched::new(exec)?;
    while ring.next().is_some() {}
    // SAFETY: the child only makes system calls and exits.
    let child = unsafe { libc::fork() };
    anyhow::ensure!(child >= 0, "fork: {}", std::io::Error::last_os_error());
    if child == 0 {
        // SAFETY: in the child, which never returns from this.
        unsafe { strings.exec() }
    }
    wait_for_child(child, TIMEOUT).context("the exec did not end")?;
    let mut outcome = Outcome::default();
    while let Some(item) = ring.next() {
        outcome.take(&item, child as u32, exec);
    }
    Ok(outcome.complete)
}

/// Strings in a mapping that nothing has read, so none of its pages are in
/// the page tables.
struct Untouched {
    start: *mut libc::c_void,
    len: usize,
}

impl Untouched {
    fn new(exec: &Exec) -> anyhow::Result<Self> {
        let file = File::from(memfd_create("bbd-selftest", MemfdFlags::CLOEXEC)?);
        file.write_all_at(exec.path, 0)?;
        file.write_all_at(exec.argument, ARGUMENT_AT as u64)?;
        let len = ARGUMENT_AT + exec.argument.len();
        // SAFETY: a new mapping of a file of this length, at any address.
        let start = unsafe {
            libc::mmap(
                ptr::null_mut(),
                len,
                libc::PROT_READ,
                libc::MAP_SHARED,
                file.as_raw_fd(),
                0,
            )
        };
        anyhow::ensure!(
            start != libc::MAP_FAILED,
            "mmap: {}",
            std::io::Error::last_os_error()
        );
        Ok(Self { start, len })
    }

    /// Take [`UID`] and make the exec.
    ///
    /// # Safety
    ///
    /// Only in the child of `fork`. Makes system calls only.
    unsafe fn exec(&self) -> ! {
        unsafe {
            let uid = UID as libc::uid_t;
            let path = self.start.cast::<libc::c_char>().cast_const();
            let argv = [tagged(path), tagged(path.add(ARGUMENT_AT)), ptr::null()];
            #[cfg(target_arch = "aarch64")]
            libc::syscall(libc::SYS_prctl, PR_SET_TAGGED_ADDR_CTRL, 1, 0, 0, 0);
            let envp: [*const libc::c_char; 1] = [ptr::null()];
            // The program opens /dev/null in its place.
            libc::syscall(libc::SYS_close, libc::STDOUT_FILENO);
            if libc::syscall(libc::SYS_setresuid, uid, uid, uid) == 0 {
                let argv = tagged(argv.as_ptr());
                libc::syscall(libc::SYS_execve, tagged(path), argv, envp.as_ptr());
            }
            libc::_exit(1)
        }
    }
}

impl Drop for Untouched {
    fn drop(&mut self) {
        // SAFETY: the mapping made in `new`, which nothing refers to now.
        unsafe { libc::munmap(self.start, self.len) };
    }
}

/// Lets a process pass tagged pointers to the kernel. Android does this for
/// every app.
#[cfg(target_arch = "aarch64")]
const PR_SET_TAGGED_ADDR_CTRL: libc::c_int = 55;

/// `pointer` with the tag Android gives those to the heap.
fn tagged<T>(pointer: *const T) -> *const T {
    if cfg!(target_arch = "aarch64") {
        pointer.map_addr(|address| address | 0xb4 << 56)
    } else {
        pointer
    }
}

/// The child's exec and what came of it.
#[derive(Default)]
struct Outcome {
    call: Option<CallId>,
    /// Reported with its path, its argument if it starts, and its result.
    complete: bool,
}

impl Outcome {
    fn take(&mut self, bytes: &[u8], child: u32, exec: &Exec) {
        let Some(hdr) = read_event::<EventHeader>(bytes) else {
            return;
        };
        if hdr.uid != UID || hdr.pid != child {
            return;
        }
        match hdr.kind {
            EV_EXEC => {
                self.call = read_event::<ExecEvent>(bytes)
                    .filter(|event| {
                        event.path.starts_with(exec.path)
                            && (!exec.starts || event.args[0].starts_with(exec.argument))
                    })
                    .map(|event| CallId::new(event.hdr.boot_ns()));
            }
            EV_RESULT => {
                self.complete |= read_event::<ResultEvent>(bytes).is_some_and(|result| {
                    self.call == Some(result.call) && (result.ret >= 0) == exec.starts
                });
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::selftest::event_bytes;

    const CHILD: u32 = 4321;

    fn header(kind: u32, call: u64) -> EventHeader {
        EventHeader {
            kind,
            uid: UID,
            pid: CHILD,
            tid: CHILD,
            boot_ns_low: call as u32,
            boot_ns_high: (call >> 32) as u32,
        }
    }

    fn event(path: &[u8], argument: &[u8]) -> ExecEvent {
        // SAFETY: ExecEvent is plain data; all zeros is a valid value.
        let mut exec: ExecEvent = unsafe { std::mem::zeroed() };
        exec.hdr = header(EV_EXEC, 7);
        exec.path[..path.len()].copy_from_slice(path);
        exec.args[0][..argument.len()].copy_from_slice(argument);
        exec
    }

    fn complete(exec: &Exec, event: &ExecEvent, call: u64, ret: i32) -> bool {
        let mut outcome = Outcome::default();
        let result = ResultEvent {
            hdr: header(EV_RESULT, 9),
            call: CallId::new(call),
            ret,
        };
        outcome.take(event_bytes(event), CHILD, exec);
        outcome.take(event_bytes(&result), CHILD, exec);
        outcome.complete
    }

    #[test]
    fn an_exec_that_starts_counts_with_its_strings_and_its_result() {
        let whole = event(OWN.path, OWN.argument);
        assert!(complete(&OWN, &whole, 7, 0));
        assert!(!complete(&OWN, &whole, 8, 0));
        assert!(!complete(&OWN, &whole, 7, -libc::EACCES));
        assert!(!complete(&OWN, &event(MISSING.path, OWN.argument), 7, 0));
        assert!(!complete(&OWN, &event(OWN.path, b"\0"), 7, 0));
    }

    #[test]
    fn an_exec_that_fails_counts_without_its_argument() {
        let whole = event(MISSING.path, b"\0");
        assert!(complete(&MISSING, &whole, 7, -libc::ENOENT));
        assert!(!complete(&MISSING, &whole, 7, 0));
    }

    #[test]
    fn the_strings_are_mapped_apart() {
        let strings = Untouched::new(&OWN).unwrap();
        // SAFETY: the mapping has this length.
        let mapped = unsafe { std::slice::from_raw_parts(strings.start.cast::<u8>(), strings.len) };
        assert!(mapped.starts_with(OWN.path));
        assert_eq!(mapped[ARGUMENT_AT..], *OWN.argument);
    }
}
