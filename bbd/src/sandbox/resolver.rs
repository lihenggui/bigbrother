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

//! The system's resolver kept from an app that is kept from the network.
//!
//! An app does not look names up itself: it asks netd, over a socket
//! (`/dev/socket/dnsproxyd`), and netd sends the query on a socket of its
//! own, which the packet filter's rule for the app's uid does not match.
//! A name of the app's choosing would still leave
//! the device, and with it whatever the app wrote into the name.
//!
//! So the socket is covered in the app's mount namespaces: `/dev/null` is
//! mounted over it, the app cannot connect, and its lookups fail without a
//! packet being sent. Every app process has a mount namespace of its own,
//! from which mounts do not spread to others.
//!
//! An app connects anew for each lookup, so this needs no process to be
//! ended: the socket is covered in the processes the app has when the
//! network is taken from it, and uncovered in them when it is given back.
//! A process that starts in between is given the cover at the gate
//! with the mounts of the sandbox: the gate is told
//! first, either way, and the processes the app has are gone through
//! after.
//!
//! An app kept from names or whose connections are recorded can use the
//! daemon's socket. When recording is the only reason for the cover,
//! an unavailable relay leaves netd's socket in place.
//!
//! A connection the app opened before and kept is not closed by this.
//!
//! netd makes the socket anew when it starts again, and a mount on the
//! one before goes with it. Android 15 was seen to end every app when
//! netd is ended, and the processes that start then are covered at the
//! gate.
//!
//! The mount shows in the app's own mounts as `/null` of the system's
//! `/dev`, which names nothing of the sandbox.

use std::{
    collections::{HashMap, HashSet},
    ffi::CString,
    fs::{self, File},
    io,
    os::unix::fs::MetadataExt as _,
    path::Path,
};

use anyhow::Context as _;

use super::{
    Entry, dirs,
    items::Settings,
    items_of,
    names::{NETD as SOCKET, RELAY_SOCKET, SHARED_SOCKETS, Serving, SocketId, socket_id},
};
use crate::{
    proc::{Process, enter},
    store::SandboxReader,
};

/// What is mounted over the socket: there in every namespace, of the same
/// filesystem as the socket, and nothing can be connected to it.
pub const STAND_IN: &str = "/dev/null";

/// Most passes over the processes of one uid, and the pause between two:
/// a process may fork, or have been about to take the uid, while the
/// others were gone through.
const PASSES: u32 = 4;
const PASS_PAUSE: std::time::Duration = std::time::Duration::from_millis(20);

/// The mount point and the optional fields of a line of
/// `/proc/<pid>/mountinfo`: `<id> <parent> <device> <root> <mount point>
/// <options> <optional fields>... - <type> <source> <options>`.
fn mount_point(line: &str) -> Option<(&str, impl Iterator<Item = &str>)> {
    let mut fields = line.split(' ');
    let point = fields.nth(4)?;
    fields.next()?;
    Some((point, fields.take_while(|field| *field != "-")))
}

/// What an app finds at the resolver's socket.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Cover {
    /// netd's socket, as the system has it.
    #[default]
    None,
    /// Nothing to connect to: its lookups fail.
    Null,
    /// The daemon's socket, which passes its lookups on (`names`).
    Relay,
}

impl Cover {
    /// What is mounted over the socket.
    fn source(self) -> Option<&'static str> {
        match self {
            Cover::None => None,
            Cover::Null => Some(STAND_IN),
            Cover::Relay => Some(RELAY_SOCKET),
        }
    }
}

/// The old relay's file may still be linked if its replacement could not
/// start. Both forms of the mount belong to us.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Mounted {
    Known(Cover),
    StaleRelay,
    Other,
}

fn found(mountinfo: &str) -> Mounted {
    // The last mount on the point is the one in view.
    let Some(root) = mountinfo
        .lines()
        .filter(|line| mount_point(line).is_some_and(|(point, _)| point == SOCKET))
        .filter_map(|line| line.split(' ').nth(3))
        .next_back()
    else {
        return Mounted::Known(Cover::None);
    };
    let dev_path = |path: &'static str| path.strip_prefix("/dev");
    // In the shared directory of sockets it is a link to the one in `/dev/socket`.
    let linked = dev_path(SHARED_SOCKETS)
        .and_then(|shared| root.strip_prefix(shared))
        .map(|name| format!("/socket{name}"));
    let root = linked.as_deref().unwrap_or(root);
    if dev_path(STAND_IN) == Some(root) {
        Mounted::Known(Cover::Null)
    } else if dev_path(RELAY_SOCKET) == Some(root) {
        Mounted::Known(Cover::Relay)
    } else if dev_path(RELAY_SOCKET) == root.strip_suffix("//deleted") {
        Mounted::StaleRelay
    } else {
        Mounted::Other
    }
}

enum Change {
    Set(Cover),
    Record(Serving),
    Names(Serving),
    RemoveRelay,
    RemoveCovers,
}

impl Change {
    /// If the namespace needs a change, whether to detach the old mount
    /// first and what to put in its place.
    fn plan(
        &self,
        mounted: Mounted,
        serving: Option<SocketId>,
        covered: Option<SocketId>,
    ) -> anyhow::Result<Option<(bool, Cover)>> {
        let cover = match *self {
            Self::Set(cover) if mounted == Mounted::Known(cover) => return Ok(None),
            Self::Set(cover) => cover,
            Self::Record(_) | Self::Names(_) if serving.is_some() && serving == covered => {
                return Ok(None);
            }
            Self::Record(_) | Self::Names(_) if serving.is_some() => Cover::Relay,
            Self::Names(_) if mounted == Mounted::Known(Cover::Null) => return Ok(None),
            Self::Names(_) => Cover::Null,
            Self::Record(_) if mounted == Mounted::Known(Cover::None) => return Ok(None),
            Self::Record(_) => Cover::None,
            Self::RemoveCovers => {
                return Ok(matches!(
                    mounted,
                    Mounted::Known(Cover::Null | Cover::Relay) | Mounted::StaleRelay
                )
                .then_some((true, Cover::None)));
            }
            Self::RemoveRelay => {
                return Ok(
                    matches!(mounted, Mounted::Known(Cover::Relay) | Mounted::StaleRelay)
                        .then_some((true, Cover::None)),
                );
            }
        };
        anyhow::ensure!(
            mounted != Mounted::Other,
            "a different mount covers the resolver's socket"
        );
        Ok(Some((mounted != Mounted::Known(Cover::None), cover)))
    }
}

/// Whether a mount made on the socket in a namespace with these mounts
/// would show in other namespaces too: whether the mount the socket is in
/// (the last listed of those deepest in its path) is shared. `None` if the
/// socket is in no mount listed.
pub fn spreads(mountinfo: &str) -> Option<bool> {
    path_spreads(mountinfo, SOCKET)
}

/// Whether the mount holding `target` in `mountinfo` propagates mounts to
/// peer namespaces (`shared:`).
pub fn path_spreads(mountinfo: &str, target: &str) -> Option<bool> {
    let mut holder: Option<(usize, bool)> = None;
    for (point, mut optional) in mountinfo.lines().filter_map(mount_point) {
        let within = point == "/"
            || point == target
            || target
                .strip_prefix(point)
                .is_some_and(|rest| rest.starts_with('/'));
        if within && holder.is_none_or(|(depth, _)| point.len() >= depth) {
            holder = Some((
                point.len(),
                optional.any(|field| field.starts_with("shared:")),
            ));
        }
    }
    holder.map(|(_, shared)| shared)
}

struct Target {
    entry: Entry,
    siblings: Vec<String>,
    change: Change,
}

impl Target {
    fn single(entry: Entry, change: Change) -> Self {
        Self {
            entry,
            siblings: Vec::new(),
            change,
        }
    }
}

/// Have every process the app of `entry` has find `cover` at the socket.
///
/// On a thread of its own, which ends with the change: a thread can move
/// to another mount namespace only if it shares its root and working
/// directory with no other, and one that cannot come back is left behind
/// rather than returned to the daemon.
pub fn set(entry: &Entry, cover: Cover) -> anyhow::Result<()> {
    change(vec![Target::single(entry.clone(), Change::Set(cover))]).map(|_| ())
}

/// A failed optional bind leaves Android's socket in place. Failure to
/// remove the previous cover is returned to the caller separately.
pub(super) fn record(entry: &Entry, relay: &Serving) -> anyhow::Result<bool> {
    change(vec![Target::single(
        entry.clone(),
        Change::Record(relay.clone()),
    )])
}

pub(super) fn serve_names(entry: &Entry, relay: &Serving) -> anyhow::Result<bool> {
    change(vec![Target::single(
        entry.clone(),
        Change::Names(relay.clone()),
    )])
    .map(|covered| covered && relay.alive())
}

pub(super) fn optional_cover(items: &Settings, has_name_rules: bool) -> bool {
    !items.network_refused() && !has_name_rules
}

fn has_sandbox_policy(db: &Path) -> anyhow::Result<bool> {
    let sb = crate::store::sandbox_path(db);
    Ok(sb.try_exists().context("checking for sandbox policy")?
        || db.try_exists().context("checking for sandbox policy")?)
}

/// Recover DNS after the supervisor has reaped the daemon. Only the
/// committed policies can still require a resolver cover.
pub fn detach_recording_covers(db: &Path) -> anyhow::Result<()> {
    if !has_sandbox_policy(db)? {
        return Ok(());
    }
    let targets = offline_recording_covers(db).map_err(|_| {
        anyhow::anyhow!("cannot read committed sandbox policy for resolver cleanup")
    })?;
    change(targets).map(|_| ())
}

/// The daemon is stopped before uninstall. Include disabled entries because
/// a failed release may have left a cover in a running process.
pub fn detach_all_covers(db: &Path) -> anyhow::Result<()> {
    if !has_sandbox_policy(db)? {
        return Ok(());
    }
    let targets = offline_all_covers(db)
        .map_err(|_| anyhow::anyhow!("cannot read sandbox policy for resolver cleanup"))?;
    change(targets)?;
    Ok(())
}

fn candidate_siblings(
    reader: &SandboxReader,
    packages: &crate::packages::Packages,
    uid: u32,
) -> anyhow::Result<Vec<String>> {
    let mut siblings = reader.sandbox_packages(uid)?;
    siblings.extend(
        packages
            .packages_of(crate::packages::app_id_of(uid))
            .iter()
            .cloned(),
    );
    Ok(siblings.into_iter().collect())
}

fn offline_all_covers(db: &Path) -> anyhow::Result<Vec<Target>> {
    let reader = SandboxReader::open(db)?;
    let packages = crate::packages::Packages::new(crate::packages::PACKAGES_LIST);
    let mut seen = HashSet::new();
    let mut targets = Vec::new();
    for entry in reader.sandbox_entries()? {
        seen.insert((entry.uid, entry.install_id.clone()));
        let siblings = candidate_siblings(&reader, &packages, entry.uid)?;
        targets.push(Target {
            entry,
            siblings,
            change: Change::RemoveCovers,
        });
    }
    // An enable interrupted after mounting a cover and before committing leaves
    // only its undo journal; include those installations in offline cleanup too.
    for undo in reader.appops_undo()? {
        if !seen.insert((undo.uid, undo.install_id.clone())) {
            continue;
        }
        let siblings = candidate_siblings(&reader, &packages, undo.uid)?;
        targets.push(Target {
            entry: Entry {
                uid: undo.uid,
                package: undo.package,
                enabled: false,
                android_id: String::new(),
                saved_ops: String::new(),
                saved_permissions: String::new(),
                created: 0,
                settings: String::new(),
                install_id: undo.install_id,
            },
            siblings,
            change: Change::RemoveCovers,
        });
    }
    Ok(targets)
}

fn offline_recording_covers(db: &Path) -> anyhow::Result<Vec<Target>> {
    let reader = SandboxReader::open(db)?;
    let packages = crate::packages::Packages::new(crate::packages::PACKAGES_LIST);
    let global = Settings::parse(&reader.sandbox_global()?);
    let protected = reader.net_uids_with_non_address_rules()?;
    let mut committed_enabled = HashSet::new();
    let mut targets = Vec::new();
    for entry in reader.sandbox_entries()? {
        if entry.enabled {
            committed_enabled.insert((entry.uid, entry.install_id.clone()));
            if optional_cover(&items_of(&entry, &global), protected.contains(&entry.uid)) {
                let siblings = candidate_siblings(&reader, &packages, entry.uid)?;
                targets.push(Target {
                    entry,
                    siblings,
                    change: Change::RemoveRelay,
                });
            }
        }
    }
    // Detach stale relay covers left by an enable interrupted before commit.
    for undo in reader.appops_undo()? {
        if !committed_enabled.insert((undo.uid, undo.install_id.clone())) {
            continue;
        }
        let siblings = candidate_siblings(&reader, &packages, undo.uid)?;
        targets.push(Target {
            entry: Entry {
                uid: undo.uid,
                package: undo.package,
                enabled: false,
                android_id: String::new(),
                saved_ops: String::new(),
                saved_permissions: String::new(),
                created: 0,
                settings: String::new(),
                install_id: undo.install_id,
            },
            siblings,
            change: Change::RemoveRelay,
        });
    }
    Ok(targets)
}

pub(super) fn remove_old_relays(entries: impl Iterator<Item = Entry>) -> anyhow::Result<()> {
    change(
        entries
            .map(|entry| Target::single(entry, Change::RemoveRelay))
            .collect(),
    )
    .map(|_| ())
}

fn change(entries: Vec<Target>) -> anyhow::Result<bool> {
    if entries.is_empty() {
        return Ok(true);
    }
    std::thread::Builder::new()
        .name("resolver".into())
        .spawn(move || in_namespaces(entries))
        .context("starting the thread")?
        .join()
        .map_err(|_| anyhow::anyhow!("the thread ended early"))?
}

/// The device and inode of a namespace: what tells two apart.
fn identity(namespace: &File) -> io::Result<(u64, u64)> {
    let meta = namespace.metadata()?;
    Ok((meta.dev(), meta.ino()))
}

fn in_namespaces(entries: Vec<Target>) -> anyhow::Result<bool> {
    if unsafe { libc::unshare(libc::CLONE_FS) } != 0 {
        return Err(io::Error::last_os_error()).context("unshare(CLONE_FS)");
    }
    let home =
        File::open("/proc/thread-self/ns/mnt").context("opening the daemon's mount namespace")?;
    // Never to be mounted in: the daemon's own, and the one every process
    // that is not an app starts in.
    let kept = [
        identity(&home)?,
        identity(&File::open("/proc/1/ns/mnt").context("opening the first namespace")?)?,
    ];
    // Always verify through PID 1's root rather than falling back to a
    // potentially filtered per-app mount view.
    let (changes, verify_error) = verify_entries(
        Path::new(crate::dir::SYSTEM_USER_DE),
        entries,
        has_running_process,
    )?;
    if changes.is_empty() {
        return verify_error.map_or(Ok(false), |e| Err(e.into()));
    }
    let mut complete = true;
    let mut relay_skips = 0u32;
    for pass in 0..PASSES {
        if pass > 0 {
            std::thread::sleep(PASS_PAUSE);
        }
        // Twice at least: what was just about to take the uid is not seen
        // the first time.
        let (changed, recorded) = pass_once(&changes, &home, &kept, &mut relay_skips)?;
        complete &= recorded;
        if changed == 0 && pass > 0 {
            break;
        }
    }
    if relay_skips > 0 {
        eprintln!(
            "bbd: sandbox: skipped {relay_skips} unreadable process(es) during relay cleanup"
        );
    }
    verify_error.map_or(Ok(complete), |e| Err(e.into()))
}

fn verify_entries(
    user_data: &Path,
    entries: Vec<Target>,
    has_process: impl Fn(u32) -> bool,
) -> anyhow::Result<(HashMap<u32, Change>, Option<io::Error>)> {
    verify_entries_with(
        user_data,
        entries,
        |package, uid, expected| dirs::matches_install(user_data, package, uid, expected),
        has_process,
    )
}

fn verify_target(
    entry: &Entry,
    siblings: &[String],
    matches_install: &impl Fn(&str, u32, &str) -> io::Result<bool>,
) -> io::Result<bool> {
    let mut primary_mismatch = false;
    let mut first_error: Option<io::Error> = None;
    for package in std::iter::once(entry.package.as_str()).chain(
        siblings
            .iter()
            .map(String::as_str)
            .filter(|p| *p != entry.package),
    ) {
        // The uid may have gone to another app since.
        match matches_install(package, entry.uid, &entry.install_id) {
            Ok(true) => return Ok(true),
            Ok(false) if package == entry.package => primary_mismatch = true,
            Ok(false) => {}
            Err(e) => {
                // Any non-NotFound error takes precedence so a broken sibling
                // is never masked by a missing primary package.
                if first_error
                    .as_ref()
                    .is_none_or(|prev| prev.kind() == io::ErrorKind::NotFound)
                    && e.kind() != io::ErrorKind::NotFound
                {
                    first_error = Some(e);
                } else {
                    first_error.get_or_insert(e);
                }
            }
        }
    }
    match first_error {
        // A confirmed primary replacement is not overridden by an uninstalled sibling,
        // whereas a stale sibling mismatch must not mask a missing primary installation.
        Some(e) if e.kind() == io::ErrorKind::NotFound && primary_mismatch => Ok(false),
        Some(e) => Err(e),
        None => Ok(false),
    }
}

fn verify_entries_with(
    user_data: &Path,
    entries: Vec<Target>,
    matches_install: impl Fn(&str, u32, &str) -> io::Result<bool>,
    has_process: impl Fn(u32) -> bool,
) -> anyhow::Result<(HashMap<u32, Change>, Option<io::Error>)> {
    let mut changes = HashMap::new();
    let mut verify_error = None;
    for target in entries {
        let Target {
            entry,
            siblings,
            change,
        } = target;
        match verify_target(&entry, &siblings, &matches_install) {
            Ok(true) => {
                changes.insert(entry.uid, change);
            }
            Ok(false) => {}
            Err(e)
                if matches!(change, Change::RemoveCovers)
                    && e.kind() == io::ErrorKind::NotFound
                    && removable_without_entry(user_data, entry.uid, &has_process) => {}
            Err(e) if matches!(change, Change::RemoveRelay) => {
                eprintln!("bbd: sandbox: cannot verify installation for resolver cleanup: {e}");
            }
            Err(e) if matches!(change, Change::RemoveCovers) => {
                verify_error.get_or_insert(e);
            }
            Err(e) => return Err(e.into()),
        }
    }
    Ok((changes, verify_error))
}

/// During offline removal, a missing package directory is safe to skip only
/// when no process of `uid` is running to hold a cover, and either the user's
/// DE directory exists (the app was uninstalled for that user) or a secondary
/// profile is gone while user 0 is reachable.
fn removable_without_entry(user_data: &Path, uid: u32, has_process: &impl Fn(u32) -> bool) -> bool {
    if has_process(uid) {
        return false;
    }
    if dirs::user_dir_exists(user_data, uid) {
        return true;
    }
    crate::packages::user_of(uid) != 0 && dirs::user_dir_exists(user_data, 0)
}

/// One pass over the processes of the selected UIDs. Exited processes are
/// skipped; operational `/proc` errors propagate unless the sweep is only
/// best-effort relay cleanup.
fn pass_once(
    changes: &HashMap<u32, Change>,
    home: &File,
    kept: &[(u64, u64)],
    relay_skips: &mut u32,
) -> anyhow::Result<(u32, bool)> {
    let mut seen = HashSet::new();
    let mut changed = 0;
    let mut complete = true;
    let mut sweep_error = None;
    let strict = changes.values().any(|c| !matches!(c, Change::RemoveRelay));
    for entry in fs::read_dir("/proc").context("listing the processes")? {
        let process = match entry {
            Ok(process) => process,
            Err(e) if strict => {
                sweep_error.get_or_insert(e.into());
                break;
            }
            Err(_) => continue,
        };
        let (theirs, mountinfo, change) =
            match inspect_selected_process(&process, changes, strict, relay_skips) {
                Ok(Some(selected)) => selected,
                Ok(None) => continue,
                Err(e) => {
                    sweep_error.get_or_insert(e);
                    continue;
                }
            };
        let namespace = identity(&theirs).context("looking at a namespace")?;
        // Not an app's process (a shell run as the app), or one that
        // shares the namespace of another already gone through.
        if kept.contains(&namespace) || !seen.insert(namespace) {
            continue;
        }
        let mounted = found(&mountinfo);
        let relay = match change {
            Change::Record(relay) | Change::Names(relay) => Some(relay),
            _ => None,
        };
        let plan = if relay.is_some() {
            // The visible socket's inode is read after entering the namespace.
            None
        } else {
            let Some(plan) = change.plan(mounted, None, None)? else {
                continue;
            };
            Some(plan)
        };
        let done = apply_in_namespace(
            &theirs,
            home,
            &mountinfo,
            change,
            mounted,
            plan,
            &mut complete,
        )?;
        match done {
            Ok(used) => changed += u32::from(used),
            Err(e) if relay.is_some() || matches!(change, Change::RemoveCovers) => {
                sweep_error.get_or_insert(e);
            }
            Err(e) if matches!(change, Change::RemoveRelay) => {
                eprintln!("bbd: sandbox: cannot remove an old resolver relay: {e:#}");
            }
            Err(e) => return Err(e),
        }
    }
    sweep_error.map_or(Ok((changed, complete)), Err)
}

fn apply_in_namespace(
    theirs: &File,
    home: &File,
    mountinfo: &str,
    change: &Change,
    mounted: Mounted,
    plan: Option<(bool, Cover)>,
    complete: &mut bool,
) -> anyhow::Result<anyhow::Result<bool>> {
    if spreads(mountinfo) != Some(false) {
        return Ok(Err(anyhow::anyhow!(
            "a process of the app shares its mounts with others"
        )));
    }
    if let Err(e) = enter(theirs).context("entering a namespace") {
        return Ok(Err(e));
    }
    let mounted = match change {
        Change::Record(relay) | Change::Names(relay) => {
            change_relay_here(change, relay, mounted, complete)
        }
        _ => (|| {
            if let Some((detach, cover)) = plan {
                if detach {
                    uncover_here()?;
                }
                cover_here(cover)?;
            }
            Ok(true)
        })(),
    };
    // A thread that cannot come back must stop visiting namespaces.
    enter(home).context("returning from a namespace")?;
    Ok(mounted.context("changing what is at the resolver's socket"))
}

fn is_exited_error(err: &io::Error) -> bool {
    err.kind() == io::ErrorKind::NotFound || err.raw_os_error() == Some(libc::ESRCH)
}

fn parse_pid(process: &fs::DirEntry) -> Option<i32> {
    // Non-numeric `/proc` entries such as `self` and `net` are not PIDs.
    process.file_name().to_str()?.parse::<i32>().ok()
}

/// Real UID of a `/proc/<pid>` entry. Non-dumpable app processes can have
/// root-owned proc directories, so fall back to `/proc/<pid>/status`.
fn process_uid(proc_root: &Path, process: &fs::DirEntry, pid: i32) -> io::Result<Option<u32>> {
    let uid = match process.metadata() {
        Ok(meta) => meta.uid(),
        Err(e) if is_exited_error(&e) => return Ok(None),
        Err(e) => return Err(e),
    };
    if uid != 0 {
        return Ok(Some(uid));
    }
    let status = match fs::read(proc_root.join(pid.to_string()).join("status")) {
        Ok(status) => status,
        Err(e) if is_exited_error(&e) => return Ok(None),
        Err(e) => return Err(e),
    };
    crate::proc::real_uid(&status)
        .map(Some)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "missing real uid in status"))
}

fn has_running_process(uid: u32) -> bool {
    has_running_process_in(Path::new("/proc"), uid)
}

/// Fail closed on any `/proc` scan or read error other than a process exiting
/// mid-scan, so offline cleanup never skips an entry whose processes could not
/// be inspected.
fn has_running_process_in(proc_root: &Path, uid: u32) -> bool {
    let Ok(entries) = fs::read_dir(proc_root) else {
        // An unreadable `/proc` cannot rule out running processes.
        return true;
    };
    for entry in entries {
        let Ok(process) = entry else {
            // A directory read error leaves the scan incomplete.
            return true;
        };
        let Some(pid) = parse_pid(&process) else {
            continue;
        };
        match process_uid(proc_root, &process, pid) {
            Ok(Some(owner)) if owner == uid => return true,
            Ok(_) => {}
            Err(_) => return true,
        }
    }
    false
}

fn inspect_step<T>(
    result: io::Result<T>,
    strict: bool,
    context: &'static str,
    relay_skips: &mut u32,
) -> anyhow::Result<Option<T>> {
    match result {
        Ok(value) => Ok(Some(value)),
        Err(e) if is_exited_error(&e) => Ok(None),
        Err(e) if strict => Err(e).context(context),
        Err(_) => {
            *relay_skips = relay_skips.saturating_add(1);
            Ok(None)
        }
    }
}

/// Inspect a `/proc/<pid>` entry for a selected UID. Exited processes return
/// `Ok(None)`; operational read errors propagate unless the target only asks
/// for best-effort relay cleanup.
fn inspect_selected_process<'a>(
    process: &fs::DirEntry,
    changes: &'a HashMap<u32, Change>,
    strict: bool,
    relay_skips: &mut u32,
) -> anyhow::Result<Option<(File, String, &'a Change)>> {
    let Some(pid) = parse_pid(process) else {
        return Ok(None);
    };
    let proc_root = Path::new("/proc");
    let uid = match process_uid(proc_root, process, pid) {
        Ok(Some(uid)) => uid,
        Ok(None) => return Ok(None),
        Err(e) if strict => return Err(e).context("reading process owner"),
        Err(_) => {
            *relay_skips = relay_skips.saturating_add(1);
            return Ok(None);
        }
    };
    let Some(change) = changes.get(&uid) else {
        return Ok(None);
    };
    let strict_entry = !matches!(change, Change::RemoveRelay);
    // Held open, then looked at again: what is read of the pid from
    // here on is of this process, or it has ended.
    let Some(held) = inspect_step(
        Process::open(pid),
        strict_entry,
        "opening process",
        relay_skips,
    )?
    else {
        return Ok(None);
    };
    let Some(Some(owner)) = inspect_step(
        process_uid(proc_root, process, pid),
        strict_entry,
        "re-checking process owner",
        relay_skips,
    )?
    else {
        return Ok(None);
    };
    if owner != uid {
        return Ok(None);
    }
    let Some(theirs) = inspect_step(
        File::open(format!("/proc/{pid}/ns/mnt")),
        strict_entry,
        "opening process mount namespace",
        relay_skips,
    )?
    else {
        return Ok(None);
    };
    let Some(mountinfo) = inspect_step(
        fs::read_to_string(format!("/proc/{pid}/mountinfo")),
        strict_entry,
        "reading process mountinfo",
        relay_skips,
    )?
    else {
        return Ok(None);
    };
    if inspect_step(
        held.signal(0),
        strict_entry,
        "checking process liveness",
        relay_skips,
    )?
    .is_none()
    {
        return Ok(None);
    }
    Ok(Some((theirs, mountinfo, change)))
}

fn change_relay_here(
    change: &Change,
    relay: &Serving,
    mounted: Mounted,
    complete: &mut bool,
) -> anyhow::Result<bool> {
    let serving = relay.socket();
    let id = serving.as_ref().map(|socket| socket.id);
    // If the socket cannot be identified, the plan still has mount information.
    let covered = socket_id(SOCKET).ok();
    *complete &= id.is_some();
    let Some((detach, cover)) = change.plan(mounted, id, covered)? else {
        return Ok(false);
    };
    if detach {
        uncover_here()?;
    }
    if let Some(id) = id.filter(|_| cover == Cover::Relay)
        && record_here(id).is_err()
    {
        *complete = false;
        if matches!(change, Change::Names(_)) {
            cover_here(Cover::Null)?;
            return Ok(true);
        }
        return Ok(detach);
    }
    if cover == Cover::Null {
        cover_here(cover)?;
    }
    Ok(true)
}

pub(super) fn record_here(serving: SocketId) -> io::Result<()> {
    if socket_id(RELAY_SOCKET)? != serving {
        return Err(io::Error::other("the relay socket changed"));
    }
    if socket_id(SOCKET).ok() == Some(serving) {
        return Ok(());
    }
    cover_here(Cover::Relay)
}

pub(super) fn uncover_recording_here(serving: SocketId) -> io::Result<()> {
    // The socket can disappear when the relay closes.
    if socket_id(SOCKET).ok() == Some(serving) {
        uncover_here()?;
    }
    Ok(())
}

/// Put `cover` on the socket in the namespace the calling thread is in,
/// where nothing is on it.
pub fn cover_here(cover: Cover) -> io::Result<()> {
    let Some(source) = cover.source() else {
        return Ok(());
    };
    let (source, socket) = (CString::new(source)?, CString::new(SOCKET)?);
    let rc = unsafe {
        libc::mount(
            source.as_ptr(),
            socket.as_ptr(),
            std::ptr::null(),
            libc::MS_BIND,
            std::ptr::null(),
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// Uncover it. Detached rather than refused while the app holds the
/// stand-in open: the app could keep its own lookups from coming back.
fn uncover_here() -> io::Result<()> {
    let socket = CString::new(SOCKET)?;
    if unsafe { libc::umount2(socket.as_ptr(), libc::MNT_DETACH) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The mounts of an app process, as Android 15 lists them, cut short.
    const APP: &str = "\
14610 14609 254:5 / / ro,relatime master:1 - erofs /dev/block/dm-5 ro,seclabel
16380 14610 0:18 / /dev rw,nosuid,relatime master:2 - tmpfs tmpfs rw,seclabel,mode=755
16381 16380 0:19 / /dev/pts rw,relatime master:3 - devpts devpts rw,seclabel
16400 14610 0:21 / /proc rw,relatime master:9 - proc proc rw,gid=3009
";

    #[test]
    fn offline_removal_detaches_sandbox_covers_and_leaves_foreign_mounts() {
        let cleanup = Change::RemoveCovers;
        for cover in [
            Mounted::Known(Cover::Null),
            Mounted::Known(Cover::Relay),
            Mounted::StaleRelay,
        ] {
            assert_eq!(
                cleanup.plan(cover, None, None).unwrap(),
                Some((true, Cover::None))
            );
        }
        for cover in [Mounted::Known(Cover::None), Mounted::Other] {
            assert_eq!(cleanup.plan(cover, None, None).unwrap(), None);
        }
    }

    #[test]
    fn name_rules_replace_a_relay_cover_that_is_not_the_serving_socket() {
        let names = Change::Names(Serving::default());
        let cover = Mounted::Known(Cover::Relay);
        let current = Some((1, 2));
        assert_eq!(
            names.plan(cover, current, Some((1, 3))).unwrap(),
            Some((true, Cover::Relay))
        );
        assert_eq!(names.plan(cover, current, current).unwrap(), None);
        assert_eq!(
            names.plan(cover, None, current).unwrap(),
            Some((true, Cover::Null))
        );
    }

    #[test]
    fn what_is_on_the_socket_is_told_by_what_is_mounted_there() {
        assert_eq!(found(APP), Mounted::Known(Cover::None));
        assert_eq!(found(""), Mounted::Known(Cover::None));
        let with = |root: &str| {
            format!(
                "{APP}19010 16380 0:18 {root} /dev/socket/dnsproxyd rw,nosuid,relatime master:2 - tmpfs tmpfs rw,seclabel\n"
            )
        };
        assert_eq!(found(&with("/null")), Mounted::Known(Cover::Null));
        assert_eq!(
            found(&with("/socket/dnsproxyd_relay")),
            Mounted::Known(Cover::Relay)
        );
        // The socket of a daemon that has ended, or anything else.
        assert_eq!(
            found(&with("/socket/dnsproxyd_relay//deleted")),
            Mounted::StaleRelay
        );
        assert_eq!(found(&with("/zero")), Mounted::Other);
        // In the shared directory of sockets.
        assert_eq!(
            found(&with("/sockets/all/dnsproxyd_relay")),
            Mounted::Known(Cover::Relay)
        );
        assert_eq!(
            found(&with("/sockets/all/dnsproxyd_relay//deleted")),
            Mounted::StaleRelay
        );
        // Another socket, or a directory that only begins the same.
        let other = format!(
            "{APP}19010 16380 0:18 /null /dev/socket/dnsproxyd2 rw master:2 - tmpfs tmpfs rw\n"
        );
        assert_eq!(found(&other), Mounted::Known(Cover::None));
        // The last mounted there is the one in view.
        let twice = format!("{}{}", with("/null"), with("/socket/dnsproxyd_relay"))
            .replacen(APP, "", 1)
            .replacen(APP, "", 1);
        assert_eq!(found(&twice), Mounted::Known(Cover::Relay));
    }

    #[test]
    fn offline_cleanup_preserves_covers_required_by_saved_rules() {
        use super::super::tests::Fixture;
        use crate::store::net::RuleChange;

        let fixture = Fixture::new("offline-recording-covers");
        let writer = &fixture.writer;
        writer
            .put_sandbox_global(&[("network", "on"), ("network_record", "on")])
            .unwrap();
        for uid in 10100..=10107 {
            let settings = match uid {
                10105 => "",
                10107 => "network=off,network_record=off",
                _ => "network=off",
            };
            writer
                .put_sandbox(&Entry {
                    package: format!("com.example.app{uid}"),
                    install_id: format!("installation-{uid}"),
                    uid,
                    enabled: uid != 10104,
                    android_id: format!("{uid:016x}"),
                    saved_ops: String::new(),
                    saved_permissions: String::new(),
                    created: 1,
                    settings: settings.into(),
                })
                .unwrap();
        }
        for (uid, target) in [
            (10101, "host:t.example.com"),
            (10102, "domain:example.com"),
            (10103, "ip:203.0.113.7:443"),
            (10106, "future:example.com"),
        ] {
            writer
                .change_net_rule(
                    uid,
                    target,
                    RuleChange::Block {
                        created: 1,
                        manual: true,
                    },
                    &[],
                )
                .unwrap();
        }

        let selected = offline_recording_covers(&fixture.dir.join("bb.db")).unwrap();
        assert_eq!(
            selected
                .iter()
                .map(|target| target.entry.uid)
                .collect::<Vec<_>>(),
            [10100, 10103, 10107]
        );
        assert_eq!(
            Change::RemoveRelay
                .plan(Mounted::Known(Cover::Relay), None, None)
                .unwrap(),
            Some((true, Cover::None))
        );
    }

    #[test]
    fn restart_uncovers_linked_and_deleted_relays_without_a_listener() {
        let plan = Change::RemoveRelay;
        for root in [
            "/socket/dnsproxyd_relay",
            "/socket/dnsproxyd_relay//deleted",
        ] {
            let mounts = format!("{APP}19010 16380 0:18 {root} {SOCKET} rw - tmpfs tmpfs rw\n");
            assert_eq!(
                plan.plan(found(&mounts), None, None).unwrap(),
                Some((true, Cover::None))
            );
        }
        for root in ["/null", "/zero", "/socket/dnsproxyd_relay_other"] {
            let mounts = format!("{APP}19010 16380 0:18 {root} {SOCKET} rw - tmpfs tmpfs rw\n");
            assert_eq!(plan.plan(found(&mounts), None, None).unwrap(), None);
        }
        assert_eq!(plan.plan(found(APP), None, None).unwrap(), None);
    }

    #[test]
    fn recording_keeps_only_the_listener_of_this_generation() {
        let record = Change::Record(Serving::default());
        let this = Some((1, 2));
        let previous = Some((1, 1));
        assert_eq!(
            record
                .plan(Mounted::Known(Cover::Relay), this, this)
                .unwrap(),
            None
        );
        assert_eq!(
            record
                .plan(Mounted::Known(Cover::Relay), this, previous)
                .unwrap(),
            Some((true, Cover::Relay))
        );
        assert_eq!(
            record
                .plan(Mounted::Known(Cover::Relay), None, previous)
                .unwrap(),
            Some((true, Cover::None))
        );
        assert_eq!(
            record.plan(Mounted::StaleRelay, None, previous).unwrap(),
            Some((true, Cover::None))
        );
    }

    #[test]
    fn restart_replaces_a_deleted_relay_when_names_are_still_blocked() {
        let plan = Change::Set(Cover::Relay);
        assert_eq!(
            plan.plan(Mounted::StaleRelay, None, None).unwrap(),
            Some((true, Cover::Relay))
        );
        assert_eq!(
            plan.plan(Mounted::Known(Cover::Relay), None, None).unwrap(),
            None
        );
    }

    #[test]
    fn a_mount_spreads_from_a_shared_mount_only() {
        // An app's namespace receives mounts and passes none on.
        assert_eq!(spreads(APP), Some(false));
        // The first namespace, and a shell's: `/dev` is shared.
        let first = APP.replace("master:2", "shared:2");
        assert_eq!(spreads(&first), Some(true));
        // Shared and receiving at once.
        let both = APP.replace("master:2", "shared:7 master:2");
        assert_eq!(spreads(&both), Some(true));
        // It is the mount the socket is in that counts, not one above it
        // or beside it.
        let root_only = APP.replace("master:1", "shared:1");
        assert_eq!(spreads(&root_only), Some(false));
        let beside = APP.replace("master:3", "shared:3");
        assert_eq!(spreads(&beside), Some(false));
        // A mount over `/dev/socket` itself holds the socket.
        let deeper = format!("{APP}16390 16380 0:30 / /dev/socket rw shared:12 - tmpfs tmpfs rw\n");
        assert_eq!(spreads(&deeper), Some(true));
        // The last mounted on a point is the one in view.
        let over = format!("{first}16999 16380 0:40 / /dev rw master:2 - tmpfs tmpfs rw\n");
        assert_eq!(spreads(&over), Some(false));
        // Without `/dev`, the root holds it.
        assert_eq!(
            spreads("1 0 254:5 / / ro shared:1 - erofs /dev/block/dm-5 ro\n"),
            Some(true)
        );
        assert_eq!(spreads(""), None);
        assert_eq!(spreads("not a line of mounts\n"), None);
    }

    fn test_entry(uid: u32, package: &str) -> Entry {
        Entry {
            uid,
            package: package.into(),
            enabled: false,
            android_id: "0123456789abcdef".into(),
            saved_ops: String::new(),
            saved_permissions: String::new(),
            created: 0,
            settings: String::new(),
            install_id: "0123456789abcdef0123456789abcdef".into(),
        }
    }

    #[test]
    fn offline_removal_skips_uninstalled_package_under_reachable_user_dir() {
        let root =
            std::env::temp_dir().join(format!("bbd-resolver-uninstalled-{}", std::process::id()));
        if root.exists() {
            fs::remove_dir_all(&root).unwrap();
        }
        fs::create_dir_all(root.join("0")).unwrap();
        let entry = test_entry(10_412, "com.example.removed");

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(entry.clone(), Change::RemoveCovers)],
            |_| false,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert!(error.is_none());

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(entry, Change::RemoveCovers)],
            |uid| uid == 10_412,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert_eq!(error.unwrap().kind(), io::ErrorKind::NotFound);

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn offline_removal_keeps_error_when_user_dir_is_missing_or_entry_is_not_a_dir() {
        let root =
            std::env::temp_dir().join(format!("bbd-resolver-missing-user-{}", std::process::id()));
        if root.exists() {
            fs::remove_dir_all(&root).unwrap();
        }
        fs::create_dir_all(&root).unwrap();
        let missing_user = test_entry(10_412, "com.example.app");

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(missing_user, Change::RemoveCovers)],
            |_| false,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert_eq!(error.unwrap().kind(), io::ErrorKind::NotFound);

        fs::create_dir_all(root.join("0")).unwrap();
        fs::write(root.join("0/com.example.file"), "").unwrap();
        let not_a_dir = test_entry(10_413, "com.example.file");

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(not_a_dir, Change::RemoveCovers)],
            |_| false,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert!(error.is_some());

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn offline_removal_matches_surviving_shared_uid_sibling_and_preserves_sibling_errors() {
        let root =
            std::env::temp_dir().join(format!("bbd-resolver-sibling-{}", std::process::id()));
        if root.exists() {
            fs::remove_dir_all(&root).unwrap();
        }
        fs::create_dir_all(root.join("0")).unwrap();

        let target = Target {
            entry: test_entry(10_412, "com.example.primary"),
            siblings: vec!["com.example.primary".into(), "com.example.sibling".into()],
            change: Change::RemoveCovers,
        };
        let (changes, error) = verify_entries_with(
            &root,
            vec![target],
            |pkg, _, _| match pkg {
                "com.example.primary" => Err(io::Error::from(io::ErrorKind::NotFound)),
                "com.example.sibling" => Ok(true),
                _ => Ok(false),
            },
            |_| false,
        )
        .unwrap();
        assert!(changes.contains_key(&10_412));
        assert!(error.is_none());

        let target = Target {
            entry: test_entry(10_412, "com.example.primary"),
            siblings: vec!["com.example.sibling".into()],
            change: Change::RemoveCovers,
        };
        let (changes, error) = verify_entries_with(
            &root,
            vec![target],
            |pkg, _, _| match pkg {
                "com.example.primary" => Err(io::Error::from(io::ErrorKind::NotFound)),
                _ => Err(io::Error::from(io::ErrorKind::PermissionDenied)),
            },
            |_| false,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert_eq!(error.unwrap().kind(), io::ErrorKind::PermissionDenied);

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn offline_removal_skips_absent_secondary_profile_only_when_no_process_runs() {
        let root = std::env::temp_dir().join(format!(
            "bbd-resolver-secondary-profile-{}",
            std::process::id()
        ));
        if root.exists() {
            fs::remove_dir_all(&root).unwrap();
        }
        fs::create_dir_all(root.join("0")).unwrap();
        let uid = 10 * bb_common::PER_USER_RANGE + 10_412;

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(
                test_entry(uid, "com.example.work"),
                Change::RemoveCovers,
            )],
            |_| false,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert!(error.is_none());

        let (changes, error) = verify_entries(
            &root,
            vec![Target::single(
                test_entry(uid, "com.example.work"),
                Change::RemoveCovers,
            )],
            |running_uid| running_uid == uid,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert_eq!(error.unwrap().kind(), io::ErrorKind::NotFound);

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn running_process_scan_fails_closed_on_unreadable_proc() {
        let missing =
            std::env::temp_dir().join(format!("bbd-resolver-missing-proc-{}", std::process::id()));
        if missing.exists() {
            fs::remove_dir_all(&missing).unwrap();
        }
        assert!(has_running_process_in(&missing, 10_412));

        let empty =
            std::env::temp_dir().join(format!("bbd-resolver-empty-proc-{}", std::process::id()));
        if empty.exists() {
            fs::remove_dir_all(&empty).unwrap();
        }
        fs::create_dir_all(empty.join("self")).unwrap();
        assert!(!has_running_process_in(&empty, 10_412));
        fs::remove_dir_all(empty).unwrap();
    }

    #[test]
    fn replaced_primary_is_not_blocked_by_missing_old_sibling() {
        let root =
            std::env::temp_dir().join(format!("bbd-resolver-replaced-{}", std::process::id()));
        if root.exists() {
            fs::remove_dir_all(&root).unwrap();
        }
        fs::create_dir_all(root.join("0")).unwrap();

        let target = Target {
            entry: test_entry(10_412, "com.example.primary"),
            siblings: vec!["com.example.old_sibling".into()],
            change: Change::RemoveCovers,
        };
        let (changes, error) = verify_entries_with(
            &root,
            vec![target],
            |pkg, _, _| match pkg {
                "com.example.primary" => Ok(false),
                _ => Err(io::Error::from(io::ErrorKind::NotFound)),
            },
            |uid| uid == 10_412,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert!(error.is_none());

        // Inverse: a mismatched stale sibling must not mask a missing primary
        // while a process of the UID is still running.
        let inverse = Target {
            entry: test_entry(10_412, "com.example.primary"),
            siblings: vec!["com.example.stale_sibling".into()],
            change: Change::RemoveCovers,
        };
        let (changes, error) = verify_entries_with(
            &root,
            vec![inverse],
            |pkg, _, _| match pkg {
                "com.example.stale_sibling" => Ok(false),
                _ => Err(io::Error::from(io::ErrorKind::NotFound)),
            },
            |uid| uid == 10_412,
        )
        .unwrap();
        assert!(changes.is_empty());
        assert_eq!(error.unwrap().kind(), io::ErrorKind::NotFound);

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn offline_all_covers_includes_uncommitted_undo_journals() {
        let dir = std::env::temp_dir().join(format!("bbd-resolver-undo-{}", std::process::id()));
        if dir.exists() {
            fs::remove_dir_all(&dir).unwrap();
        }
        fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let store = crate::store::SandboxStore::open(&db).unwrap();
        store
            .stage_appops(&crate::store::AppOpsUndo {
                uid: 10_412,
                package: "com.example.pending".into(),
                install_id: "d".repeat(32),
                preimage: "android:camera=4".into(),
                attempts: 0,
            })
            .unwrap();
        drop(store);

        let targets = offline_all_covers(&db).unwrap();
        assert_eq!(targets.len(), 1);
        assert_eq!(targets[0].entry.uid, 10_412);
        assert_eq!(targets[0].entry.package, "com.example.pending");

        // An older disabled entry for the same UID must not mask a newer undo journal.
        let store = crate::store::SandboxStore::open(&db).unwrap();
        store
            .put_sandbox(&test_entry(10_412, "com.example.previous"))
            .unwrap();
        drop(store);
        let targets = offline_all_covers(&db).unwrap();
        assert_eq!(targets.len(), 2);
        assert!(targets.iter().any(|t| t.entry.install_id == "d".repeat(32)));

        let recording = offline_recording_covers(&db).unwrap();
        assert_eq!(recording.len(), 1);
        assert_eq!(recording[0].entry.install_id, "d".repeat(32));

        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn process_inspection_propagates_operational_errors_while_skipping_exits() {
        let mut skips = 0;
        assert!(
            inspect_step::<()>(
                Err(io::Error::from(io::ErrorKind::NotFound)),
                true,
                "opening process",
                &mut skips,
            )
            .unwrap()
            .is_none()
        );
        assert!(
            inspect_step::<()>(
                Err(io::Error::from_raw_os_error(libc::ESRCH)),
                true,
                "checking process liveness",
                &mut skips,
            )
            .unwrap()
            .is_none()
        );
        assert!(
            inspect_step::<()>(
                Err(io::Error::from_raw_os_error(libc::EACCES)),
                true,
                "opening process mount namespace",
                &mut skips,
            )
            .is_err()
        );
        assert_eq!(skips, 0);
        assert!(
            inspect_step::<()>(
                Err(io::Error::from_raw_os_error(libc::EACCES)),
                false,
                "opening process mount namespace",
                &mut skips,
            )
            .unwrap()
            .is_none()
        );
        assert_eq!(skips, 1);
    }

    #[test]
    fn remove_covers_leaves_foreign_resolver_mounts_untouched() {
        assert_eq!(
            Change::RemoveCovers
                .plan(Mounted::Other, None, None)
                .unwrap(),
            None
        );
        assert_eq!(
            Change::RemoveCovers
                .plan(Mounted::Known(Cover::Null), None, None)
                .unwrap(),
            Some((true, Cover::None))
        );
        assert_eq!(
            Change::RemoveCovers
                .plan(Mounted::StaleRelay, None, None)
                .unwrap(),
            Some((true, Cover::None))
        );
    }
}
