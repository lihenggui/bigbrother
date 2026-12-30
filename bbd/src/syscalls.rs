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

//! Which kernel functions the syscall probes attach to.
//!
//! Each syscall has an entry function named `<arch prefix><name>`. The eBPF
//! side has one entry program per argument layout; these tables say which
//! syscalls use which layout. Not every kernel has every function (32-bit
//! support is optional), so they are filtered through /proc/kallsyms.
//!
//! Probes are grouped into [`Feature`]s. The file probes ([`FILES`]) are
//! required: the daemon does not start without them. Each of the others is
//! attached if it can be and reported as missing if not.
//!
//! Three probes are on security hooks rather than syscalls. A `security_*`
//! function is a small wrapper that link-time optimization can inline into
//! its only caller: on the android13-5.15 kernels it is, and a probe on what
//! is left of it attaches but never fires. SELinux's own hook functions are
//! called through the table of security modules, never inlined, and GKI
//! kernels build SELinux in, so the probes go there. The wrapper is the
//! fallback for a kernel without them, or where SELinux is not running
//! (`selinux=0`, another `lsm=` list): its functions are then never called.

use std::{
    collections::HashSet,
    fs,
    io::{self, BufRead, BufReader},
    path::Path,
};

/// (eBPF entry program, syscall entry functions it handles).
pub type Table = &'static [(&'static str, &'static [&'static str])];

/// A kind of activity recorded by probes that the daemon can run without.
pub struct Feature {
    /// Stable id, reported by `bbd stats` as `coverage_<name>`.
    pub name: &'static str,
    pub table: Table,
    /// The program attached to the return of each function, to report the
    /// call's outcome.
    pub return_program: Option<&'static str>,
    /// A program for a later point of the same calls, and the functions it can
    /// be attached to, best first. It has no return program.
    pub inner: Option<(&'static str, &'static [&'static str])>,
    /// Kernel struct offsets (`bb_common::OFF_*`) its programs read.
    pub offsets: &'static [usize],
    /// The functions of each entry are the same call reached at different
    /// places, best first: only the first one the kernel has is attached,
    /// as attaching more would report each call more than once.
    pub alternatives: bool,
}

/// The return program of calls that return an integer.
const SYS_RET: Option<&str> = Some("sys_ret");

/// The file probes. Unlike the others these are required.
pub const FILES: Feature = Feature {
    name: "files",
    table: TABLE,
    return_program: SYS_RET,
    inner: None,
    offsets: &[],
    alternatives: false,
};

pub const FEATURES: &[Feature] = &[
    // Apart from `files`: a kernel without this function only loses its opens.
    Feature {
        name: "opens",
        table: &[("enter_open", &[OPEN])],
        return_program: Some("open_ret"),
        inner: None,
        offsets: &[bb_common::OFF_FILENAME_UPTR, bb_common::OFF_OPEN_FLAGS],
        alternatives: false,
    },
    // faccessat, recorded at its path lookup (see `LOOKUP_TABLE`).
    Feature {
        name: "access",
        table: LOOKUP_TABLE,
        return_program: None,
        inner: None,
        offsets: &[
            bb_common::OFF_TASK_STACK,
            bb_common::OFF_USER_REGS,
            bb_common::OFF_SYSCALL_NR,
        ],
        alternatives: true,
    },
    Feature {
        name: "exec",
        table: EXEC_TABLE,
        return_program: Some("exec_ret"),
        inner: Some(("enter_creds_for_exec", CREDS_FOR_EXEC_HOOKS)),
        offsets: &[],
        alternatives: false,
    },
    Feature {
        name: "network",
        table: NETWORK_TABLE,
        return_program: None,
        inner: None,
        offsets: &[],
        alternatives: false,
    },
    Feature {
        name: "process",
        table: PROCESS_TABLE,
        return_program: SYS_RET,
        inner: None,
        offsets: &[],
        alternatives: false,
    },
    Feature {
        name: "netlink",
        table: NETLINK_TABLE,
        return_program: SYS_RET,
        inner: None,
        offsets: &[
            bb_common::OFF_SOCK_PROTOCOL,
            bb_common::OFF_SKB_DATA,
            bb_common::OFF_SKB_LEN,
        ],
        alternatives: true,
    },
];

/// The security hook an exec reaches after the kernel has read its strings,
/// best first (see the module documentation).
const CREDS_FOR_EXEC_HOOKS: &[&str] = &[
    "selinux_bprm_creds_for_exec",
    "security_bprm_creds_for_exec",
];

/// Shared by the open syscalls, 32-bit ones included. Functions closer to
/// them are inlined on some kernels.
pub const OPEN: &str = "do_filp_open";

/// The sandbox's gate (see `sandbox::gate`): not a recorder, and attached
/// apart from the others, once the sandbox is ready to answer it.
pub const GATE: Feature = Feature {
    name: "sandbox",
    table: GATE_TABLE,
    return_program: None,
    inner: None,
    offsets: &[bb_common::OFF_TASK_START],
    alternatives: false,
};

/// The bytes of TCP connections. Its program is on a tracepoint
/// (`probes::attach_traffic`).
pub const TRAFFIC: Feature = Feature {
    name: "traffic",
    table: &[],
    return_program: None,
    inner: None,
    offsets: &[
        bb_common::OFF_SOCK_PROTOCOL,
        bb_common::OFF_SK_FAMILY,
        bb_common::OFF_SK_DADDR,
        bb_common::OFF_SK_DPORT,
        bb_common::OFF_SK_V6_DADDR,
        bb_common::OFF_SK_UID,
        bb_common::OFF_TCP_ACKED,
        bb_common::OFF_TCP_RECEIVED,
    ],
    alternatives: false,
};

/// Which sockets of the system listen (`probes::attach_listeners`).
pub const LISTENERS: Feature = Feature {
    name: "listeners",
    table: &[],
    return_program: None,
    inner: None,
    offsets: &[bb_common::OFF_SK_UID],
    alternatives: false,
};

/// `setresuid`, which zygote's child calls to become the app. On arm64,
/// 32-bit processes reach the same function through `setresuid32`; the
/// second is the 16-bit call of the old 32-bit table.
#[cfg(target_arch = "aarch64")]
const GATE_TABLE: Table = &[(
    "gate_setresuid",
    &["__arm64_sys_setresuid", "__arm64_sys_setresuid16"],
)];
#[cfg(target_arch = "x86_64")]
const GATE_TABLE: Table = &[("gate_setresuid", &["__x64_sys_setresuid"])];

/// Not a syscall but the security hook every netlink message passes, which
/// has the same names on every architecture. Alternatives, best first (see
/// the module documentation).
const NETLINK_TABLE: Table = &[(
    "enter_netlink",
    &["selinux_netlink_send", "security_netlink_send"],
)];

/// Path lookups inside `faccessat`, starting with the one that the fewest
/// other calls share: on 6.1 and 6.6, `stat` does not reach
/// `user_path_at_empty`. Any of them can be inlined, so the first one that
/// `faccessat` reaches is used.
///
/// Apps detect a probe on the entry function by timing calls with invalid
/// arguments. Those calls fail before the lookup.
const LOOKUP_TABLE: Table = &[(
    "access_ret",
    &["user_path_at", "user_path_at_empty", "filename_lookup"],
)];

/// The hook `file_open` attaches to, best first (see the module
/// documentation).
const FILE_OPEN_HOOKS: &[&str] = &["selinux_file_open", "security_file_open"];

/// The function `file_open` attaches to: the first of [`FILE_OPEN_HOOKS`]
/// the kernel has and calls. When kallsyms lists none of them, the last is
/// attached by name all the same: the probe is required, and the kernel's
/// own lookup of the name may still find it.
pub fn file_open_hook(symbols: &HashSet<&'static str>, selinux: bool) -> &'static str {
    FILE_OPEN_HOOKS
        .iter()
        .copied()
        .find(|f| usable(f, symbols, selinux))
        .unwrap_or(FILE_OPEN_HOOKS[FILE_OPEN_HOOKS.len() - 1])
}

/// Whether SELinux is running, and so its hook functions are called. Its
/// filesystem is mounted only then.
pub fn selinux_running() -> bool {
    Path::new("/sys/fs/selinux/enforce").exists()
}

/// Whether a probe on `function` can fire: the kernel has it and, for one of
/// SELinux's hook functions, SELinux is running.
fn usable(function: &str, symbols: &HashSet<&'static str>, selinux: bool) -> bool {
    symbols.contains(function) && (selinux || !function.starts_with("selinux_"))
}

/// arm64. 32-bit processes use a separate syscall table whose entries are
/// either shared with the 64-bit one (listed once here), 32-bit-only
/// (`__arm64_sys_access`...), or have a compat variant (`__arm64_compat_sys_*`).
#[cfg(target_arch = "aarch64")]
const TABLE: Table = &[
    (
        "enter_probe",
        &[
            "__arm64_sys_access",
            "__arm64_sys_stat64",
            "__arm64_sys_lstat64",
            "__arm64_sys_readlink",
        ],
    ),
    (
        "enter_probe_at",
        &[
            "__arm64_sys_newfstatat",
            "__arm64_sys_fstatat64",
            "__arm64_sys_statx",
            "__arm64_sys_faccessat2",
            "__arm64_sys_readlinkat",
        ],
    ),
    ("enter_watch", &["__arm64_sys_inotify_add_watch"]),
];

#[cfg(target_arch = "aarch64")]
const EXEC_TABLE: Table = &[
    (
        "enter_execve",
        &["__arm64_sys_execve", "__arm64_compat_sys_execve"],
    ),
    (
        "enter_execveat",
        &["__arm64_sys_execveat", "__arm64_compat_sys_execveat"],
    ),
];

/// 32-bit processes use the same functions for connect and sendto.
#[cfg(target_arch = "aarch64")]
const NETWORK_TABLE: Table = &[
    ("enter_connect", &["__arm64_sys_connect"]),
    ("enter_sendto", &["__arm64_sys_sendto"]),
    (
        "enter_sendmsg",
        &[
            "__arm64_sys_sendmsg",
            "__arm64_compat_sys_sendmsg",
            "__arm64_sys_sendmmsg",
            "__arm64_compat_sys_sendmmsg",
        ],
    ),
];

#[cfg(target_arch = "aarch64")]
const PROCESS_TABLE: Table = &[
    (
        "enter_ptrace",
        &["__arm64_sys_ptrace", "__arm64_compat_sys_ptrace"],
    ),
    (
        "enter_vm_read",
        &[
            "__arm64_sys_process_vm_readv",
            "__arm64_compat_sys_process_vm_readv",
        ],
    ),
    (
        "enter_vm_write",
        &[
            "__arm64_sys_process_vm_writev",
            "__arm64_compat_sys_process_vm_writev",
        ],
    ),
];

/// x86_64 (emulators, host testing).
#[cfg(target_arch = "x86_64")]
const TABLE: Table = &[
    (
        "enter_probe",
        &[
            "__x64_sys_access",
            "__x64_sys_newstat",
            "__x64_sys_newlstat",
            "__x64_sys_readlink",
        ],
    ),
    (
        "enter_probe_at",
        &[
            "__x64_sys_newfstatat",
            "__x64_sys_statx",
            "__x64_sys_faccessat2",
            "__x64_sys_readlinkat",
        ],
    ),
    ("enter_watch", &["__x64_sys_inotify_add_watch"]),
];

#[cfg(target_arch = "x86_64")]
const EXEC_TABLE: Table = &[
    ("enter_execve", &["__x64_sys_execve"]),
    ("enter_execveat", &["__x64_sys_execveat"]),
];

#[cfg(target_arch = "x86_64")]
const NETWORK_TABLE: Table = &[
    ("enter_connect", &["__x64_sys_connect"]),
    ("enter_sendto", &["__x64_sys_sendto"]),
    (
        "enter_sendmsg",
        &["__x64_sys_sendmsg", "__x64_sys_sendmmsg"],
    ),
];

#[cfg(target_arch = "x86_64")]
const PROCESS_TABLE: Table = &[
    ("enter_ptrace", &["__x64_sys_ptrace"]),
    ("enter_vm_read", &["__x64_sys_process_vm_readv"]),
    ("enter_vm_write", &["__x64_sys_process_vm_writev"]),
];

/// The functions named in the tables that the running kernel has.
///
/// /proc/kallsyms lists every symbol of the kernel, a few hundred thousand
/// of them; only the few dozen the probes attach to are kept.
pub fn kernel_symbols() -> anyhow::Result<HashSet<&'static str>> {
    let file = fs::File::open("/proc/kallsyms")?;
    Ok(parse_kallsyms(BufReader::with_capacity(64 * 1024, file))?)
}

/// Every function named in a table.
fn wanted_symbols() -> HashSet<&'static str> {
    [&FILES, &GATE]
        .into_iter()
        .chain(FEATURES)
        .flat_map(|feature| feature.table.iter().chain(&feature.inner))
        .flat_map(|(_, functions)| functions.iter().copied())
        .chain(FILE_OPEN_HOOKS.iter().copied())
        .collect()
}

fn parse_kallsyms(mut text: impl BufRead) -> io::Result<HashSet<&'static str>> {
    let wanted = wanted_symbols();
    let mut found = HashSet::new();
    let mut line = String::new();
    while text.read_line(&mut line)? > 0 {
        // "<address> <type> <name> [module]"
        if let Some(name) = line.split_ascii_whitespace().nth(2)
            && let Some(known) = wanted.get(name)
        {
            found.insert(*known);
        }
        line.clear();
    }
    Ok(found)
}

/// (entry program, function) pairs to attach, limited to functions that
/// exist and are called (`selinux` tells whether SELinux's are), and to the
/// first of them for a feature of alternatives. The feature's inner program
/// comes first, on the first of its functions, as the others count on it.
pub fn attach_plan(
    feature: &Feature,
    symbols: &HashSet<&'static str>,
    selinux: bool,
) -> Vec<(&'static str, &'static str)> {
    let take = if feature.alternatives { 1 } else { usize::MAX };
    let functions = |&(program, functions): &(&'static str, &'static [&'static str]), take| {
        functions
            .iter()
            .filter(|f| usable(f, symbols, selinux))
            .take(take)
            .map(move |f| (program, *f))
    };
    let mut entries = feature
        .table
        .iter()
        .flat_map(|entry| functions(entry, take))
        .peekable();
    // It completes what the others report, so it is not attached alone.
    let inner = feature.inner.as_ref().filter(|_| entries.peek().is_some());
    inner
        .into_iter()
        .flat_map(|inner| functions(inner, 1))
        .chain(entries)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plan_skips_missing_functions() {
        let probe_at = TABLE
            .iter()
            .find(|(p, _)| *p == "enter_probe_at")
            .unwrap()
            .1[0];
        let symbols = parse_kallsyms(
            format!(
                "0000000000000000 t some_static_fn\n\
                 0000000000000000 T {probe_at} [some_module]\n"
            )
            .as_bytes(),
        )
        .unwrap();
        let plan = attach_plan(&FILES, &symbols, true);
        assert_eq!(plan, [("enter_probe_at", probe_at)]);
    }

    #[test]
    fn only_the_functions_probes_attach_to_are_kept() {
        let symbols = parse_kallsyms(
            format!(
                "0000000000000000 t {OPEN}\n\
                 0000000000000000 t some_static_fn\n\
                 0000000000000000 T security_netlink_send\n\
                 0000000000000000 d some_variable\t[some_module]\n"
            )
            .as_bytes(),
        )
        .unwrap();
        assert_eq!(symbols, HashSet::from([OPEN, "security_netlink_send"]));
    }

    #[test]
    fn every_table_entry_names_a_real_program() {
        for (program, functions) in TABLE.iter().chain(GATE.table).chain(
            FEATURES
                .iter()
                .flat_map(|feature| feature.table.iter().chain(&feature.inner)),
        ) {
            assert!(
                program.starts_with("enter_") || ["access_ret", "gate_setresuid"].contains(program),
                "{program}"
            );
            assert!(!functions.is_empty());
        }
    }

    #[test]
    fn features_attach_what_the_kernel_has() {
        let symbols =
            parse_kallsyms(format!("0 T {}\n", NETWORK_TABLE[0].1[0]).as_bytes()).unwrap();
        let plans: Vec<_> = FEATURES
            .iter()
            .map(|f| (f.name, attach_plan(f, &symbols, true).len()))
            .collect();
        assert_eq!(
            plans,
            [
                ("opens", 0),
                ("access", 0),
                ("exec", 0),
                ("network", 1),
                ("process", 0),
                ("netlink", 0)
            ]
        );
    }

    #[test]
    fn an_exec_is_seen_again_at_one_security_hook() {
        let exec = FEATURES.iter().find(|f| f.name == "exec").unwrap();
        let entry = EXEC_TABLE[0].1[0];
        let plan = |functions: &[&str], selinux| {
            let text: String = functions.iter().map(|f| format!("0 t {f}\n")).collect();
            attach_plan(exec, &parse_kallsyms(text.as_bytes()).unwrap(), selinux)
        };
        let [selinux, wrapper] = CREDS_FOR_EXEC_HOOKS else {
            panic!("one hook and its wrapper");
        };
        let [at_entry, at_selinux, at_wrapper] = [
            ("enter_execve", entry),
            ("enter_creds_for_exec", *selinux),
            ("enter_creds_for_exec", *wrapper),
        ];
        let all = [entry, *wrapper, *selinux];
        assert_eq!(plan(&all, true), [at_selinux, at_entry]);
        assert_eq!(plan(&all, false), [at_wrapper, at_entry]);
        assert_eq!(plan(&[entry], true), [at_entry]);
        assert_eq!(plan(&[*selinux], true), []);
    }

    fn netlink() -> &'static Feature {
        FEATURES.iter().find(|f| f.name == "netlink").unwrap()
    }

    #[test]
    fn faccessat_is_probed_at_one_lookup_and_not_at_its_entry() {
        let access = FEATURES.iter().find(|f| f.name == "access").unwrap();
        let has = |functions: &[&str]| {
            let text: String = functions.iter().map(|f| format!("0 T {f}\n")).collect();
            attach_plan(access, &parse_kallsyms(text.as_bytes()).unwrap(), true)
        };
        assert_eq!(
            has(&["filename_lookup"]),
            [("access_ret", "filename_lookup")]
        );
        // Up to 6.6, and from 6.12 on.
        assert_eq!(
            has(&["filename_lookup", "user_path_at_empty"]),
            [("access_ret", "user_path_at_empty")]
        );
        assert_eq!(
            has(&["filename_lookup", "user_path_at"]),
            [("access_ret", "user_path_at")]
        );
        assert!(
            wanted_symbols()
                .iter()
                .all(|function| !function.ends_with("sys_faccessat"))
        );
    }

    #[test]
    fn security_hooks_attach_to_selinux_before_the_wrapper() {
        let both = parse_kallsyms(
            "0 t security_file_open\n\
             0 t selinux_file_open\n\
             0 t security_netlink_send\n\
             0 t selinux_netlink_send\n"
                .as_bytes(),
        )
        .unwrap();
        assert_eq!(file_open_hook(&both, true), "selinux_file_open");
        // One function only: each would report every request.
        assert_eq!(
            attach_plan(netlink(), &both, true),
            [("enter_netlink", "selinux_netlink_send")]
        );
    }

    #[test]
    fn security_hooks_use_the_wrapper_when_selinux_is_not_running() {
        let both = parse_kallsyms(
            "0 t security_file_open\n\
             0 t selinux_file_open\n\
             0 t security_netlink_send\n\
             0 t selinux_netlink_send\n"
                .as_bytes(),
        )
        .unwrap();
        assert_eq!(file_open_hook(&both, false), "security_file_open");
        assert_eq!(
            attach_plan(netlink(), &both, false),
            [("enter_netlink", "security_netlink_send")]
        );
    }

    #[test]
    fn security_hooks_fall_back_to_the_wrapper() {
        let wrappers = parse_kallsyms(
            "0 T security_file_open\n\
             0 T security_netlink_send\n"
                .as_bytes(),
        )
        .unwrap();
        assert_eq!(file_open_hook(&wrappers, true), "security_file_open");
        assert_eq!(
            attach_plan(netlink(), &wrappers, true),
            [("enter_netlink", "security_netlink_send")]
        );
        // The file probe is required, so it is tried even when kallsyms
        // lists neither.
        assert_eq!(file_open_hook(&HashSet::new(), true), "security_file_open");
    }
}
