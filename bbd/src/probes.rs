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

//! Load, attach and inspect the daemon's eBPF programs.

use std::{collections::HashSet, time::Duration};

use anyhow::Context as _;
use aya::{
    EbpfLoader,
    maps::{HashMap as BpfHashMap, MapData, PerCpuArray},
    programs::{KProbe, ProbeKind, Program, RawTracePoint},
};
use bb_common::{BinderKey, BinderValue, OFF_COUNT, OFF_MISSING};

use crate::{btf::Btf, syscalls};

mod filter;
mod returns;

pub use filter::pin_filter;
pub use returns::ReturnProbe;

const MODERN_OBJECT: &[u8] = aya::include_bytes_aligned!(concat!(env!("OUT_DIR"), "/bb-ebpf"));
const LEGACY_OBJECT: &[u8] =
    aya::include_bytes_aligned!(concat!(env!("OUT_DIR"), "/bb-ebpf-legacy"));

/// (program, kernel function) pairs a feature is attached to.
pub type Plan = Vec<(&'static str, &'static str)>;

/// The eBPF programs, loaded, with the recorders attached.
pub struct Probes {
    pub ebpf: aya::Ebpf,
    pub offsets: [u32; OFF_COUNT],
    pub symbols: HashSet<&'static str>,
    /// Whether SELinux is running (see `syscalls`).
    pub selinux: bool,
    /// The file probes, then each optional feature, with what it is
    /// attached to or why it is not. The file probes' plan begins with the
    /// security hook `file_open` is attached to.
    pub features: Vec<(&'static syscalls::Feature, anyhow::Result<Plan>)>,
    /// They report the outcome of the calls for as long as they are kept.
    pub returns: Vec<ReturnProbe>,
}

/// Which eBPF object variant to load.
#[derive(Clone, Copy, Debug, PartialEq, Eq, clap::ValueEnum)]
pub enum Backend {
    /// Try task storage first and fall back to the legacy hash-table object.
    Auto,
    /// Load the legacy hash-table object directly.
    Legacy,
    /// Load the task-storage object directly without fallback.
    TaskStorage,
}

/// Load the eBPF programs and attach the file probes and every optional
/// feature the kernel allows. Fails only without the file probes.
pub fn load_probes() -> anyhow::Result<Probes> {
    load_probes_with(Backend::Auto)
}

/// Load the eBPF programs using the chosen `backend`.
pub fn load_probes_with(backend: Backend) -> anyhow::Result<Probes> {
    // Kernels before 5.11 account BPF memory against RLIMIT_MEMLOCK
    // (https://lwn.net/Articles/837122/); GKI 5.10 is one of them.
    let rlim = libc::rlimit {
        rlim_cur: libc::RLIM_INFINITY,
        rlim_max: libc::RLIM_INFINITY,
    };
    if unsafe { libc::setrlimit(libc::RLIMIT_MEMLOCK, &rlim) } != 0 {
        eprintln!("bbd: warning: could not raise RLIMIT_MEMLOCK");
    }

    let offsets = Btf::from_kernel()?.kernel_offsets()?;
    let mut ebpf = match backend {
        Backend::Auto => match load_file_programs(MODERN_OBJECT, &offsets, true) {
            Ok(ebpf) => ebpf,
            Err(error) => {
                eprintln!(
                    "bbd: using the syscall hash table: {error} ({})",
                    error.root_cause()
                );
                load_file_programs(LEGACY_OBJECT, &offsets, false)?
            }
        },
        Backend::Legacy => load_file_programs(LEGACY_OBJECT, &offsets, false)?,
        Backend::TaskStorage => load_file_programs(MODERN_OBJECT, &offsets, true)?,
    };

    let symbols = syscalls::kernel_symbols().context("reading /proc/kallsyms")?;
    anyhow::ensure!(
        !symbols.is_empty(),
        "none of the functions to probe in /proc/kallsyms (unsupported kernel, or kallsyms restricted)"
    );

    let selinux = syscalls::selinux_running();
    let hook = syscalls::file_open_hook(&symbols, selinux);
    kprobe(&mut ebpf, "file_open")?
        .attach(hook, 0)
        .with_context(|| format!("attaching kprobe {hook}"))?;
    eprintln!("bbd: file_open on {hook}");

    // Syscall probes: one entry program per argument layout plus a return
    // program, attached to each syscall function this kernel has.
    returns::remove_stale_events()?;
    let mut returns = Vec::new();
    let mut files = vec![("file_open", hook)];
    files.extend(
        attach_feature(
            &mut ebpf,
            &mut returns,
            &syscalls::FILES,
            &symbols,
            selinux,
            &offsets,
        )
        .context("setting up the file probes")?,
    );
    let mut features = vec![(&syscalls::FILES, Ok(files))];

    // Everything else is recorded where the kernel allows it. A probe that
    // can't be set up costs its own records, not the daemon: what is and
    // isn't covered is stored for `bbd stats` to report.
    for feature in syscalls::FEATURES {
        let attached = attach_optional(
            &mut ebpf,
            &mut returns,
            feature,
            &symbols,
            selinux,
            &offsets,
        );
        features.push((feature, attached));
    }
    Ok(Probes {
        ebpf,
        offsets,
        symbols,
        selinux,
        features,
        returns,
    })
}

/// Verify the lookup, insertion and return paths before attaching anything.
/// Some kernels advertise BTF but lack the map type or one of its helpers.
fn load_file_programs(
    object: &[u8],
    offsets: &[u32; OFF_COUNT],
    task_storage: bool,
) -> anyhow::Result<aya::Ebpf> {
    let mut loader = EbpfLoader::new();
    if task_storage {
        // Aya can load task storage but has no userspace map wrapper for it.
        loader.allow_unsupported_maps();
    }
    let mut ebpf = loader
        .override_global("OFFSETS", &offsets[..], true)
        .load(object)
        .context("loading eBPF object (need root and a BPF-enabled kernel)")?;
    for name in ["file_open", "enter_probe_at", "sys_ret"] {
        kprobe(&mut ebpf, name)?
            .load()
            .with_context(|| format!("verifier rejected {name}"))?;
    }
    Ok(ebpf)
}

fn kprobe<'a>(ebpf: &'a mut aya::Ebpf, name: &str) -> anyhow::Result<&'a mut KProbe> {
    Ok(ebpf
        .program_mut(name)
        .with_context(|| format!("program {name} missing from object"))?
        .try_into()?)
}

/// Attach an optional feature. Log the alternative used, or why the feature
/// is not recorded.
fn attach_optional(
    ebpf: &mut aya::Ebpf,
    returns: &mut Vec<ReturnProbe>,
    feature: &syscalls::Feature,
    symbols: &HashSet<&'static str>,
    selinux: bool,
    offsets: &[u32],
) -> anyhow::Result<Plan> {
    let attach = if feature.name == "access" {
        attach_access
    } else {
        attach_feature
    };
    let attached = attach(ebpf, returns, feature, symbols, selinux, offsets);
    match &attached {
        Ok(plan) if feature.alternatives => {
            for (_, function) in plan {
                eprintln!("bbd: {} on {function}", feature.name);
            }
        }
        Ok(_) => {}
        Err(e) => eprintln!("bbd: warning: not recording {}: {e:#}", feature.name),
    }
    attached
}

/// Attach `access` to the first of its functions that `faccessat` reaches.
/// Which ones are inlined depends on the kernel version and build.
fn attach_access(
    ebpf: &mut aya::Ebpf,
    returns: &mut Vec<ReturnProbe>,
    feature: &syscalls::Feature,
    symbols: &HashSet<&'static str>,
    selinux: bool,
    offsets: &[u32],
) -> anyhow::Result<Plan> {
    let mut left = symbols.clone();
    while let Some(&(_, function)) = syscalls::attach_plan(feature, &left, selinux).first() {
        let attached = attach_feature(ebpf, returns, feature, &left, selinux, offsets)
            .and_then(|plan| keep_if_called(returns).map(|()| plan));
        match attached {
            Ok(plan) => return Ok(plan),
            Err(e) => eprintln!("bbd: {} not on {function}: {e:#}", feature.name),
        }
        left.remove(function);
    }
    anyhow::bail!("none of its functions can be used");
}

/// Detach the return probe attached last unless `faccessat` reaches it.
fn keep_if_called(returns: &mut Vec<ReturnProbe>) -> anyhow::Result<()> {
    let probe = returns.pop().context("no return probe attached")?;
    let called = probe.sees(|| {
        let (dir, path) = (libc::AT_FDCWD, c"/".as_ptr());
        // SAFETY: the path is a C string. The result does not matter.
        unsafe { libc::syscall(libc::SYS_faccessat, dir, path, libc::F_OK) };
    })?;
    anyhow::ensure!(called, "faccessat does not reach it");
    returns.push(probe);
    Ok(())
}

/// Load and attach the probes of one optional feature. Returns the
/// (program, kernel function) pairs attached.
pub fn attach_feature(
    ebpf: &mut aya::Ebpf,
    returns: &mut Vec<ReturnProbe>,
    feature: &syscalls::Feature,
    symbols: &HashSet<&'static str>,
    selinux: bool,
    offsets: &[u32],
) -> anyhow::Result<Plan> {
    anyhow::ensure!(
        feature
            .offsets
            .iter()
            .all(|&slot| offsets[slot] != OFF_MISSING),
        "this kernel's type information lacks a field it reads"
    );
    let plan = syscalls::attach_plan(feature, symbols, selinux);
    anyhow::ensure!(
        !plan.is_empty(),
        "this kernel has none of the functions it attaches to"
    );
    let programs: HashSet<_> = plan
        .iter()
        .map(|(name, _)| *name)
        .chain(feature.return_program)
        .collect();
    for name in programs {
        let program = kprobe(ebpf, name)?;
        if program.fd().is_err() {
            program
                .load()
                .with_context(|| format!("verifier rejected {name}"))?;
        }
    }
    // All or nothing: a feature left half attached would go on producing
    // records while being reported as not recorded.
    let mut links = Vec::new();
    let returns_before = returns.len();
    let attached = (|| -> anyhow::Result<()> {
        for (entry, function) in &plan {
            // The return first: a call seen to begin is then seen to end.
            let inner = feature.inner.is_some_and(|(name, _)| name == *entry);
            if let Some(name) = feature.return_program.filter(|_| !inner) {
                let probe = ReturnProbe::attach(kprobe(ebpf, name)?, function)
                    .with_context(|| format!("attaching {name} to {function}"))?;
                returns.push(probe);
            }
            let program = kprobe(ebpf, entry)?;
            if matches!(program.kind(), ProbeKind::Return) {
                let probe = ReturnProbe::attach(program, function)
                    .with_context(|| format!("attaching {entry} to {function}"))?;
                returns.push(probe);
                continue;
            }
            let link = program
                .attach(function, 0)
                .with_context(|| format!("attaching {entry} to {function}"))?;
            links.push((*entry, link));
        }
        Ok(())
    })();
    if let Err(e) = attached {
        for (name, link) in links {
            if let Err(e) = kprobe(ebpf, name).and_then(|program| Ok(program.detach(link)?)) {
                eprintln!("bbd: probes: could not detach {name} after an attach failure: {e:#}");
            }
        }
        returns.truncate(returns_before);
        return Err(e);
    }
    Ok(plan)
}

const TRAFFIC_OFFSETS: &[usize] = &[
    bb_common::OFF_SOCK_PROTOCOL,
    bb_common::OFF_SK_FAMILY,
    bb_common::OFF_SK_DADDR,
    bb_common::OFF_SK_DPORT,
    bb_common::OFF_SK_V6_DADDR,
    bb_common::OFF_SK_UID,
    bb_common::OFF_TCP_ACKED,
    bb_common::OFF_TCP_RECEIVED,
];

/// Load and attach the program that reports what went over the TCP
/// connections of the apps recorded, as each ends.
pub fn attach_traffic(ebpf: &mut aya::Ebpf, offsets: &[u32]) -> anyhow::Result<()> {
    anyhow::ensure!(
        TRAFFIC_OFFSETS
            .iter()
            .all(|&slot| offsets[slot] != OFF_MISSING),
        "this kernel's type information lacks a field it reads"
    );
    let program: &mut RawTracePoint = ebpf
        .program_mut("inet_sock_set_state")
        .context("program inet_sock_set_state missing from object")?
        .try_into()?;
    program
        .load()
        .context("verifier rejected inet_sock_set_state")?;
    program
        .attach("inet_sock_set_state")
        .context("attaching to the inet_sock_set_state tracepoint")?;
    Ok(())
}

/// Run the verifier on programs that startup did not load.
pub fn verify_unloaded_programs(
    ebpf: &mut aya::Ebpf,
    offsets: &[u32; OFF_COUNT],
) -> Vec<(String, anyhow::Result<()>)> {
    let mut names: Vec<String> = ebpf
        .programs()
        .filter(|(_, program)| program.fd().is_err())
        .map(|(name, _)| name.to_owned())
        .collect();
    names.sort();
    names
        .into_iter()
        .map(|name| {
            let verified = verify_one_program(ebpf, &name, offsets);
            (name, verified)
        })
        .collect()
}

fn verify_one_program(
    ebpf: &mut aya::Ebpf,
    name: &str,
    offsets: &[u32; OFF_COUNT],
) -> anyhow::Result<()> {
    match name {
        "inet_sock_set_state" => anyhow::ensure!(
            TRAFFIC_OFFSETS
                .iter()
                .all(|&slot| offsets[slot] != OFF_MISSING),
            "this kernel's type information lacks a field it reads"
        ),
        "gate_setresuid" => anyhow::ensure!(
            offsets[bb_common::OFF_TASK_START] != OFF_MISSING,
            "this kernel's type information lacks task_struct.start_boottime"
        ),
        _ => {}
    }
    let program = ebpf
        .program_mut(name)
        .with_context(|| format!("program {name} missing from object"))?;
    match program {
        Program::KProbe(probe) => probe
            .load()
            .with_context(|| format!("verifier rejected {name}"))?,
        Program::RawTracePoint(tracepoint) => tracepoint
            .load()
            .with_context(|| format!("verifier rejected {name}"))?,
        Program::SocketFilter(filter) => filter
            .load()
            .with_context(|| format!("verifier rejected {name}"))?,
        _ => anyhow::bail!("unsupported program type for {name}"),
    }
    Ok(())
}

/// Load and attach the binder tracepoint program, and return the map that
/// tells it which calls to report.
pub fn attach_binder(ebpf: &mut aya::Ebpf) -> anyhow::Result<BinderWatch> {
    let program: &mut RawTracePoint = ebpf
        .program_mut("binder_ioctl")
        .context("program binder_ioctl missing from object")?
        .try_into()?;
    program.load().context("verifier rejected binder_ioctl")?;
    program
        .attach("binder_ioctl")
        .context("attaching to the binder_ioctl tracepoint")?;
    Ok(BpfHashMap::try_from(
        ebpf.take_map("BINDER_WATCH")
            .context("BINDER_WATCH map missing")?,
    )?)
}

pub type BinderWatch = BpfHashMap<MapData, BinderKey, BinderValue>;

/// Tell the kernel side which calls to report.
pub fn watch(map: &mut BinderWatch, entries: Vec<(BinderKey, BinderValue)>) -> anyhow::Result<()> {
    for (key, value) in entries {
        map.insert(&key, &value, 0)?;
    }
    Ok(())
}

/// Per-program run counts and time, as measured by the kernel. This is the
/// CPU time the tracing itself adds to the processes being traced.
pub fn print_profile(ebpf: &aya::Ebpf) {
    eprintln!("bbd: eBPF program cost");
    let mut total = Duration::ZERO;
    let mut programs: Vec<_> = ebpf.programs().collect();
    programs.sort_by_key(|(name, _)| *name);
    for (name, program) in programs {
        let Ok(info) = program.info() else { continue };
        let (runs, time) = (info.run_count(), info.run_time());
        total += time;
        let average = if runs > 0 {
            time.as_nanos() / u128::from(runs)
        } else {
            0
        };
        eprintln!(
            "  {name:<14} runs={runs:<9} total={:>9.3}ms avg={average}ns",
            time.as_secs_f64() * 1000.0
        );
    }
    eprintln!(
        "  all programs   total={:.3}ms",
        total.as_secs_f64() * 1000.0
    );
}

/// Events the kernel side has dropped so far, over every CPU.
pub fn dropped_events(map: &PerCpuArray<MapData, u64>) -> u64 {
    lost(map, bb_common::LOST_EVENTS)
}

/// Calls whose return the kernel skipped, summed over CPUs.
pub fn missed_returns(map: &PerCpuArray<MapData, u64>) -> u64 {
    lost(map, bb_common::LOST_RETURNS)
}

fn lost(map: &PerCpuArray<MapData, u64>, slot: u32) -> u64 {
    map.get(&slot, 0)
        .map_or(0, |per_cpu| per_cpu.iter().sum::<u64>())
}

#[cfg(test)]
mod tests {
    use super::{LEGACY_OBJECT, MODERN_OBJECT};

    #[test]
    fn stripped_objects_retain_metadata_and_programs_for_aya() {
        for (name, data) in [
            ("bb-ebpf", MODERN_OBJECT),
            ("bb-ebpf-legacy", LEGACY_OBJECT),
        ] {
            let object =
                aya_obj::Object::parse(data).unwrap_or_else(|error| panic!("{name}: {error}"));
            assert!(object.btf.is_some(), "{name} is missing .BTF");
            assert!(object.btf_ext.is_some(), "{name} is missing .BTF.ext");
            assert_eq!(object.license.as_c_str(), c"GPL", "{name}");
            assert!(
                object.maps.contains_key("EVENTS"),
                "{name} is missing EVENTS"
            );
            assert!(
                object.programs.contains_key("file_open"),
                "{name} is missing file_open"
            );
            for (program, _) in crate::syscalls::FILES
                .table
                .iter()
                .chain(crate::syscalls::GATE.table)
                .chain(
                    crate::syscalls::FEATURES
                        .iter()
                        .flat_map(|feature| feature.table.iter().chain(&feature.inner)),
                )
            {
                assert!(
                    object.programs.contains_key(*program),
                    "{name} is missing syscall table program {program}"
                );
            }
        }
    }
}
