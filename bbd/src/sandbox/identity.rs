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

//! What a sandboxed app is told about the device by the system server.
//!
//! Its ANDROID_ID and the list of installed apps are answered inside
//! system_server, where only a hook can change them (`SandboxHook` in the
//! app's LSPosed module). So are the grants to files the app was given
//! through the system (a document or a folder it was let pick): the
//! providers that open those files, outside the sandbox, ask system_server
//! whether the app holds a grant. While its storage is isolated, an app is
//! held to the grants of the moment, made as the user picks a file, and
//! not to those kept across restarts (persisted), which reach the real
//! files around the sandbox however long ago they were made. The daemon
//! and the hook share two files:
//!
//! - The list, written here: one `<uid> <android id>` line per sandboxed
//!   app the hook answers for; an `items <uid> <item>[,<item>]` line
//!   naming the hook's items that are on for it
//!   ([`HOOKED`](super::items::HOOKED)), `none` if there are none, but for
//!   an app that has `device_ids` and `installed_apps` and no other: a uid
//!   without the line has those; and a `withhold <uid>
//!   <permission>[,<permission>]` line naming the permissions the hook
//!   answers it does not hold ([`Item::withheld`]), `none` if there are
//!   none. A hook reads a uid without that line, as a daemon from before
//!   it wrote the list, as one withheld the advertising ID's permission
//!   with `device_ids`. A `self_ops <uid> <op>[,<op>]` line names the app
//!   ops held ignored that the app itself is told its permission allows
//!   ([`self_ops`]). The hook reads the list again when it changes, so
//!   an app enters and leaves the sandbox without a restart of the system.
//! - The status, written by the hook when system_server starts: which of
//!   its hooks are in place, and the boot it wrote that in.
//!
//! The hook is optional. Without LSPosed the list is written and nobody
//! reads it; the rest of the sandbox works, and `bbd sandbox status` shows
//! this part as inactive.

use std::{
    collections::BTreeMap,
    fs,
    io::{self, Write as _},
    os::unix::fs::{OpenOptionsExt as _, PermissionsExt as _},
    path::PathBuf,
};

use anyhow::Context as _;

use super::answers::{self, HookHealth, HookState};
use super::{
    Effect, Entry, Global, HookStatus, Resumed, Snapshot, Status, appops,
    folders::Folders,
    items::{KEPT, OpMode, Settings},
    items_of,
};
use crate::{
    dir::Dir,
    proc::boot_id,
    sandbox_item::{Item, Mode, VisibleApps},
    sync::read,
};

/// Keep in sync with `SandboxHook.kt`.
const LIST: &str = "/data/system/big_brother_sandbox";
const STATUS: &str = "/data/system/big_brother_sandbox.status";
/// The `system` user, which system_server runs as.
const SYSTEM_UID: u32 = 1000;
pub(super) const ACK_WAIT: std::time::Duration = std::time::Duration::from_secs(2);

pub struct Identity {
    user_data: Option<PathBuf>,
    pins: std::cell::RefCell<Vec<Dir>>,
    revision: String,
    /// What the list says, or is to say once written: the line of each uid
    /// the hook answers for.
    listed: BTreeMap<u32, Listed>,
    updates: Option<BTreeMap<u32, Option<Listed>>>,
    list: PathBuf,
    status: PathBuf,
    #[cfg(test)]
    writes: std::sync::Arc<std::sync::atomic::AtomicUsize>,
}

/// What the list says of a uid.
#[derive(Clone, Debug, PartialEq, Eq)]
struct Listed {
    package: String,
    install_id: String,
    android_id: String,
    clipboard_key: Option<String>,
    visible: Option<VisibleApps>,
    /// The items the hook carries out for it, in the order of
    /// [`HOOKED`](super::items::HOOKED).
    items: Vec<Item>,
    /// The permissions the hook answers it does not hold.
    withheld: Vec<&'static str>,
    /// The app ops of [`self_ops`].
    self_ops: Vec<&'static str>,
    /// The folders shared with it, in which it keeps the access the user
    /// gives it in Android's file picker.
    folders: Folders,
}

/// The app ops held ignored for `entry`, less those already off when it was
/// isolated. Apps that check the op along with its permission would
/// otherwise ask for a permission they hold, again and again.
fn self_ops(entry: &Entry, items: &Settings) -> Vec<&'static str> {
    let off = appops::turned_off(entry);
    items
        .op_targets()
        .into_iter()
        .filter(|(op, mode)| *mode == OpMode::Ignored && !off.contains(op))
        .map(|(op, _)| op)
        .collect()
}

/// What the list says of `entry`, to which `items` apply; `None` if the
/// hook has nothing to do for it.
fn listed(entry: &Entry, items: &Settings) -> Option<Listed> {
    let mut hooked = items.hooked();
    // Ineligible apps (secondary users or shared UIDs) have no ask key; leave
    // them out of the clipboard hook so Android rules apply as reported.
    if items.clipboard_key().is_none() {
        hooked.retain(|&item| item != Item::Clipboard);
    }
    let withheld = items.withheld_permissions();
    let self_ops = self_ops(entry, items);
    let any = !hooked.is_empty() || !withheld.is_empty() || !self_ops.is_empty();
    any.then(|| Listed {
        package: entry.package.clone(),
        install_id: entry.install_id.clone(),
        android_id: entry.android_id.clone(),
        clipboard_key: items.clipboard_key().map(str::to_owned),
        visible: match items.mode(Item::InstalledApps) {
            Mode::Allow(apps) => Some(apps),
            _ => None,
        },
        items: hooked,
        withheld,
        self_ops,
        folders: items.folders().clone(),
    })
}

/// The items of a uid the list has no `items` line for: those there were
/// before storage, and what a hook from then still reads it as.
const UNNAMED: [Item; 2] = [Item::DeviceIds, Item::InstalledApps];

impl Identity {
    /// The list for the sandboxed apps in `snapshot`, to which `global`
    /// applies, as the daemon starts.
    ///
    /// From then on an app's line changes only as that app is enabled,
    /// changed or disabled, and is not worked out again from the global
    /// settings: those change before the apps that follow them, which
    /// change one after another, and a change that fails half way must
    /// leave the lines of the apps it did not reach, or undid, as they
    /// were.
    pub fn new(snapshot: &Snapshot, global: &Global) -> Self {
        let global = read(global);
        let listed = read(snapshot)
            .values()
            .filter_map(|entry| Some((entry.uid, listed(entry, &items_of(entry, &global))?)))
            .collect();
        Self {
            listed,
            user_data: Some(crate::dir::user_de_root().to_path_buf()),
            pins: Default::default(),
            revision: String::new(),
            updates: None,
            list: LIST.into(),
            status: STATUS.into(),
            #[cfg(test)]
            writes: Default::default(),
        }
    }

    fn live_status(&self) -> Option<String> {
        // A missing or unverifiable status cannot establish that the hook is active.
        let text = fs::read_to_string(&self.status).ok()?;
        let pid: u32 = text
            .lines()
            .find_map(|l| l.strip_prefix("pid="))?
            .parse()
            .ok()?;
        let boot = boot_id().ok()?;
        if !text
            .lines()
            .any(|s| s.strip_prefix("boot=") == Some(boot.as_str()))
        {
            return None;
        }
        let comm = fs::read_to_string(format!("/proc/{pid}/comm")).ok()?;
        (comm.trim() == "system_server").then_some(text)
    }

    fn acknowledged(&self, text: &str) -> bool {
        text.lines().any(|line| line == "list=1")
            && text.lines().find_map(|l| l.strip_prefix("revision="))
                == Some(self.revision.as_str())
    }

    /// Write the list with `line` as the line of `uid`, or without one.
    /// Kept only once written, so that what is kept is what the hook reads.
    fn write(&mut self, uid: u32, line: Option<Listed>) -> anyhow::Result<()> {
        if let Some(updates) = &mut self.updates {
            updates.insert(uid, line);
            return Ok(());
        }
        let mut listed = self.listed.clone();
        Self::set_line(&mut listed, uid, line);
        self.publish(listed)
    }

    fn set_line(listed: &mut BTreeMap<u32, Listed>, uid: u32, line: Option<Listed>) {
        if let Some(line) = line {
            listed.insert(uid, line);
        } else {
            listed.remove(&uid);
        }
    }

    fn publish(&mut self, listed: BTreeMap<u32, Listed>) -> anyhow::Result<()> {
        let active = self
            .live_status()
            .is_some_and(|text| text.lines().any(|line| line == "list=1"));
        let revision = self.write_list(&listed)?;
        self.revision = revision;
        if active {
            let until = std::time::Instant::now() + ACK_WAIT;
            loop {
                if self.live_status().is_some_and(|s| self.acknowledged(&s)) {
                    break;
                }
                if std::time::Instant::now() >= until {
                    self.revision = self.write_list(&self.listed)?;
                    anyhow::bail!("the system hook did not load the new sandbox list");
                }
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
        }
        self.listed = listed;
        Ok(())
    }

    fn write_list(&self, apps: &BTreeMap<u32, Listed>) -> anyhow::Result<String> {
        #[cfg(test)]
        self.writes
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        if apps.is_empty() {
            // No list: nothing is sandboxed.
            self.pins.borrow_mut().clear();
            return match fs::remove_file(&self.list) {
                Err(e) if e.kind() != io::ErrorKind::NotFound => {
                    Err(e).context("removing the sandbox list")
                }
                _ => Ok("none".into()),
            };
        }
        // Renamed into place, so that the hook never reads half a list.
        let revision = super::new_android_id()?;
        let mut owners = String::new();
        let mut pins = Vec::new();
        if let Some(root) = &self.user_data {
            use std::fmt::Write as _;
            writeln!(owners, "boot {}", boot_id()?)?;
            for (uid, item) in apps {
                let (dir, id) = super::dirs::pin_install(root, &item.package, *uid, false)?;
                anyhow::ensure!(
                    id == item.install_id,
                    "installation changed while publishing hook policy"
                );
                let stat = dir.stat()?;
                writeln!(
                    owners,
                    "owner {uid} {} {} {}",
                    item.package, stat.st_dev, stat.st_ino
                )?;
                pins.push(dir);
            }
        }
        let temporary = self.list.with_extension("new");
        // Created, not opened: the directory is the system's to write in,
        // and what it may have put under this name is not written through.
        let _ = fs::remove_file(&temporary);
        fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .custom_flags(libc::O_NOFOLLOW)
            .mode(0o600)
            .open(&temporary)
            .and_then(|mut file| {
                writeln!(file, "# {revision}")?;
                writeln!(file, "{}", audio_header(apps))?;
                file.write_all(owners.as_bytes())?;
                file.write_all(list_text(apps).as_bytes())?;
                file.set_permissions(fs::Permissions::from_mode(0o600))?;
                // system_server is not root, so a 0600 list must belong to it.
                // Unprivileged host tests run as their own uid and skip fchown.
                if unsafe { libc::geteuid() } == 0 {
                    std::os::unix::fs::fchown(&file, Some(SYSTEM_UID), Some(SYSTEM_UID))?;
                }
                Ok(())
            })
            .and_then(|()| fs::rename(&temporary, &self.list))
            .context("writing the sandbox list")?;
        self.pins.replace(pins);
        Ok(revision)
    }
}

fn audio_header(apps: &BTreeMap<u32, Listed>) -> String {
    format!("# audio {}", audio_state(apps))
}

/// Digests of the microphone permissions and `DUMP` withheld across `apps`,
/// written as `<mic> <dump>` (`none` when empty). Android 16's AudioService
/// only needs microphone changes; earlier builds purge libbinder's cache,
/// which also clears cached `DUMP` answers.
fn audio_state(apps: &BTreeMap<u32, Listed>) -> String {
    format!(
        "{} {}",
        withheld_digest(apps, Item::Microphone.withheld()),
        withheld_digest(apps, &[super::items::DUMP]),
    )
}

fn withheld_digest(apps: &BTreeMap<u32, Listed>, interesting: &[&str]) -> String {
    const OFFSET: u128 = 0x6c62_272e_07bb_0142_62b8_2175_6295_c58d;
    const PRIME: u128 = 0x0000_0000_0100_0000_0000_0000_0000_013b;
    let mut hash = OFFSET;
    let mut any = false;
    for (uid, listed) in apps {
        for perm in &listed.withheld {
            if interesting.contains(perm) {
                any = true;
                for byte in uid.to_le_bytes().into_iter().chain(perm.bytes()).chain([0]) {
                    hash ^= u128::from(byte);
                    hash = hash.wrapping_mul(PRIME);
                }
            }
        }
    }
    if any {
        format!("{hash:032x}")
    } else {
        "none".into()
    }
}

/// The list as the hook reads it (`parseSandboxList` in `SandboxRules.kt`).
fn list_text(apps: &BTreeMap<u32, Listed>) -> String {
    let mut text = String::new();
    for (uid, listed) in apps {
        text.push_str(&format!("{uid} {}\n", listed.android_id));
        if let Some(key) = &listed.clipboard_key {
            text.push_str(&format!("ask {uid} {key}\n"));
        }
        if let Some(apps) = &listed.visible {
            text.push_str(&format!("visible {uid} {}\n", apps.names()));
        }
        if listed.items != UNNAMED {
            let items: Vec<&str> = listed.items.iter().map(|item| item.name()).collect();
            let items = if items.is_empty() {
                "none".to_string()
            } else {
                items.join(",")
            };
            text.push_str(&format!("items {uid} {items}\n"));
        }
        let withheld = if listed.withheld.is_empty() {
            "none".to_string()
        } else {
            listed.withheld.join(",")
        };
        text.push_str(&format!("withhold {uid} {withheld}\n"));
        if !listed.self_ops.is_empty() {
            text.push_str(&format!("self_ops {uid} {}\n", listed.self_ops.join(",")));
        }
        if !listed.folders.is_empty() {
            text.push_str(&format!("folders {uid} {}\n", listed.folders.to_text()));
        }
    }
    text
}

impl Effect for Identity {
    fn name(&self) -> &'static str {
        "identity"
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.write(entry.uid, listed(entry, items))
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.write(entry.uid, None)
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        _: &[String],
        before: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        if listed(entry, before) == listed(entry, after) {
            return Ok(());
        }
        self.write(entry.uid, listed(entry, after))
    }

    fn begin_updates(&mut self, _change: &super::effect::GlobalUpdate) {
        self.updates = Some(BTreeMap::new());
    }

    fn publish_updates(&mut self) -> anyhow::Result<()> {
        let Some(updates) = &mut self.updates else {
            return Ok(());
        };
        if updates.is_empty() {
            return Ok(());
        }
        let mut listed = self.listed.clone();
        for (uid, line) in std::mem::take(updates) {
            Self::set_line(&mut listed, uid, line);
        }
        if listed != self.listed {
            self.publish(listed)?;
        }
        Ok(())
    }

    fn end_updates(&mut self) {
        self.updates = None;
    }

    fn resume(&mut self, apps: &[Resumed]) {
        // The list left on the disk may be from a daemon that stopped half
        // way through a change.
        self.listed = apps
            .iter()
            .filter_map(|app| Some((app.entry.uid, listed(&app.entry, &app.items)?)))
            .collect();
        self.revision = self.write_list(&self.listed).unwrap_or_else(|e| {
            eprintln!("bbd: sandbox: {e:#}");
            String::new()
        });
        // A process that started before the hook had this boot's list was
        // given the groups of the permissions it withholds. Once the hook
        // has the list and leaves them out, a restarted one is not.
        if self.live_status().is_none() {
            return;
        }
        let until = std::time::Instant::now() + ACK_WAIT;
        let status = loop {
            if let Some(status) = self.live_status().filter(|s| self.acknowledged(s)) {
                break status;
            }
            if std::time::Instant::now() >= until {
                eprintln!("bbd: sandbox: the system hook did not load the sandbox list");
                return;
            }
            std::thread::sleep(std::time::Duration::from_millis(20));
        };
        // An older hook gives them all the same.
        if parse_status(&status, &boot_id().unwrap_or_default(), true).groups {
            for app in apps {
                let groups = app.items.withheld_groups();
                if !groups.is_empty() {
                    super::sweep::end_grouped(&app.entry, &groups);
                }
            }
        }
    }

    fn forget(&mut self, uid: u32) {
        if self.write(uid, None).is_err() {
            eprintln!("bbd: cannot retire sandbox hook entry");
        }
    }

    fn report(&self, status: &mut Status) {
        // Without the boot ID, the granular status must default to unavailable.
        let boot = boot_id().unwrap_or_default();
        let Some(text) = self.live_status() else {
            status.hook = HookStatus::default();
            return;
        };
        status.hook = parse_status(&text, &boot, self.acknowledged(&text));
        if status.hook.health.clipboard_hook == HookState::Working {
            let elapsed = crate::clock::clock_ns(libc::CLOCK_BOOTTIME) / 1_000_000;
            status.clipboard_choices = answers::clipboard_choices(&text, elapsed);
        }
        for answer in parse_kept(&text) {
            let index = KEPT.iter().position(|name| *name == answer.permission);
            if let Some(index) =
                index.filter(|_| crate::proc::process_alive(answer.pid, answer.start))
            {
                status.kept_answers.entry(answer.uid).or_default()[index] = true;
            }
        }
    }
}

/// That the process `pid`, which started at `start`, was told `uid` holds
/// `permission`, as the hook saw it given (`KeptAnswers.kt`).
#[derive(Debug, PartialEq, Eq)]
struct KeptAnswer {
    uid: u32,
    permission: String,
    pid: u32,
    start: u64,
}

/// The `kept=` lines of the status: `<uid> <permission> <pid> <start>`.
fn parse_kept(text: &str) -> Vec<KeptAnswer> {
    text.lines()
        .filter_map(|line| line.strip_prefix("kept="))
        .filter_map(|answer| {
            let mut fields = answer.split(' ');
            let answer = KeptAnswer {
                uid: fields.next()?.parse().ok()?,
                permission: fields.next()?.to_string(),
                pid: fields.next()?.parse().ok()?,
                start: fields.next()?.parse().ok()?,
            };
            fields.next().is_none().then_some(answer)
        })
        .collect()
}

/// A live hook can report installation errors before it acknowledges a list.
fn parse_status(text: &str, boot_id: &str, acknowledged: bool) -> HookStatus {
    let value = |key: &str| {
        text.lines()
            .filter_map(|line| line.split_once('='))
            .find(|(name, _)| name.trim() == key)
            .map(|(_, value)| value.trim())
    };
    if boot_id.is_empty() || value("boot") != Some(boot_id) {
        return HookStatus::default();
    }

    let ready = acknowledged && value("list") == Some("1");
    let state = |key: &str| {
        let installed = match value(&format!("{key}_health")) {
            Some("working") => HookState::Working,
            Some("degraded") => HookState::Degraded,
            Some(_) => HookState::Incompatible,
            None => match value(key) {
                // A current legacy writer has loaded the scope, even if its hook did not attach.
                Some("1") => HookState::Working,
                // Older hooks folded list readiness into `0` without a `*_health` line;
                // when `list` is unread, we cannot claim the hook is incompatible.
                Some(_) if value("list") != Some("1") => HookState::Degraded,
                Some(_) => HookState::Incompatible,
                // The hook loaded at boot is older than the part, as after an
                // update: a restart loads one that has it.
                None => return HookState::NotLoaded,
            },
        };
        if installed == HookState::Working && !ready {
            HookState::Degraded
        } else {
            installed
        }
    };
    let mut status: HookStatus = HookHealth {
        android_id_hook: state("android_id"),
        app_list_hook: state("app_list"),
        visible_apps_hook: state("visible_apps"),
        uri_grants_hook: state("uri_grants"),
        clipboard_hook: state("clipboard"),
        ad_id_hook: state("ad_id"),
        permissions_hook: state("permissions"),
        legacy_access_hook: state("legacy_access"),
        projection_hook: state("projection"),
        groups_hook: state("groups"),
        kept_answers_hook: state("kept_answers"),
        self_ops_hook: state("self_ops"),
        usb_state_hook: state("usb_state"),
        accessibility_hook: state("accessibility"),
        app_names_hook: state("app_names"),
    }
    .into();
    // A hook loaded before it had audioserver take its answers has no line.
    status.audio_answers = ready && value("audio_answers") == Some("1");
    status
}

#[cfg(test)]
impl Identity {
    pub(super) fn writes(&self) -> std::sync::Arc<std::sync::atomic::AtomicUsize> {
        self.writes.clone()
    }

    /// Written in `dir` rather than where the hook reads it.
    pub(super) fn at(self, dir: &std::path::Path) -> Self {
        Self {
            user_data: None,
            list: dir.join("list"),
            status: dir.join("status"),
            ..self
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{sandbox::items::HOOKED, sandbox_item::Mode};

    fn entry(uid: u32, android_id: &str) -> Entry {
        Entry {
            uid,
            package: "com.app".into(),
            enabled: true,
            android_id: android_id.into(),
            saved_ops: String::new(),
            install_id: String::new(),
            saved_permissions: String::new(),
            created: 0,
            settings: String::new(),
        }
    }

    fn test_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("bbd-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// The list without its headers and the app ops, which have a test of
    /// their own.
    fn list_body(path: &std::path::Path) -> String {
        fs::read_to_string(path)
            .unwrap_or_default()
            .lines()
            .filter(|line| !line.starts_with("# ") && !line.starts_with("self_ops "))
            .map(|line| format!("{line}\n"))
            .collect()
    }

    #[test]
    fn the_list_names_every_sandboxed_uid_with_its_android_id() {
        let dir = test_dir("identity-list");
        let mut identity = Identity::new(&Snapshot::default(), &Global::default()).at(&dir);
        let list = || list_body(&dir.join("list"));

        let all = Settings::all_on();
        let mut first = entry(1_010_100, "00000000000000aa");
        identity.enable(&mut first, &[], &all).unwrap();
        let mut second = entry(10100, "00000000000000bb");
        identity.enable(&mut second, &[], &all).unwrap();
        let withheld = all.withheld_permissions().join(",");
        assert_eq!(
            list(),
            format!(
                "10100 00000000000000bb\nitems 10100 device_ids,installed_apps,storage,debug_state,accessibility_state\n\
                 withhold 10100 {withheld}\n\
                 1010100 00000000000000aa\nitems 1010100 device_ids,installed_apps,storage,debug_state,accessibility_state\n\
                 withhold 1010100 {withheld}\n"
            )
        );
        let mode = fs::metadata(dir.join("list")).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);

        identity.disable(&mut second, &[], &all).unwrap();
        assert_eq!(
            list(),
            format!(
                "1010100 00000000000000aa\nitems 1010100 device_ids,installed_apps,storage,debug_state,accessibility_state\n\
                 withhold 1010100 {withheld}\n"
            )
        );
        identity.resume(&[]);
        assert!(!dir.join("list").exists());
        // Nothing to remove is not an error.
        identity.disable(&mut first, &[], &all).unwrap();
        fs::remove_dir_all(dir).unwrap();
    }

    /// The default settings with `pairs`, and off every item but the device
    /// identifiers and the installed apps that the list names a line for.
    fn ids_and_apps(pairs: &[(Item, Mode)]) -> Settings {
        let mut own = Settings::default();
        for item in [
            Item::Storage,
            Item::Contacts,
            Item::Messages,
            Item::Calendar,
            Item::Accounts,
            Item::Clipboard,
            Item::Location,
            Item::Camera,
            Item::Microphone,
            Item::BodySensors,
            Item::NearbyDevices,
            Item::NotificationContent,
            Item::ScreenContent,
            Item::DebugState,
            Item::AccessibilityState,
        ] {
            own.set(item, Some(Mode::Off)).unwrap();
        }
        for (item, mode) in pairs {
            own.set(*item, Some(mode.clone())).unwrap();
        }
        own.over(&Settings::default())
    }

    #[test]
    fn only_the_hooks_items_that_are_on_are_listed() {
        let dir = test_dir("identity-items");
        let mut identity = Identity::new(&Snapshot::default(), &Global::default()).at(&dir);
        let list = || list_body(&dir.join("list"));
        let with = ids_and_apps;

        let mut app = entry(10100, "00000000000000aa");
        identity
            .enable(&mut app, &[], &with(&[(Item::InstalledApps, Mode::Off)]))
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 device_ids\nwithhold 10100 com.google.android.gms.permission.AD_ID,android.permission.READ_PRIVILEGED_PHONE_STATE,android.permission.LOCAL_MAC_ADDRESS,android.permission.DUMP\n"
        );
        let both_off = with(&[
            (Item::InstalledApps, Mode::Off),
            (Item::DeviceIds, Mode::Off),
        ]);
        let only_ids = with(&[(Item::InstalledApps, Mode::Off)]);
        identity
            .update(&mut app, &[], &only_ids, &both_off)
            .unwrap();
        assert!(!dir.join("list").exists());
        let only_apps = with(&[(Item::DeviceIds, Mode::Off)]);
        identity
            .update(&mut app, &[], &both_off, &only_apps)
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 installed_apps\nwithhold 10100 android.permission.READ_NETWORK_USAGE_HISTORY,android.permission.DUMP,android.permission.READ_LOGS,android.permission.READ_DROPBOX_DATA\n"
        );

        // As the daemon starts, the apps it loaded are listed as their
        // settings over the global ones say, also by a write that comes
        // before they are taken up again (a uid taken out first).
        app.settings = "device_ids=off,storage=off,contacts=off,messages=off,calendar=off,\
             clipboard_accounts=off,location=off,camera=off,microphone=off,body_sensors=off,\
             nearby_devices=off,notification_content=off,screen_content=off,debug_state=off,\
             accessibility_state=off"
            .into();
        let snapshot = Snapshot::default();
        snapshot.write().unwrap().insert(app.uid, app.clone());
        let global = Global::default();
        let mut started = Identity::new(&snapshot, &global).at(&dir);
        started
            .disable(&mut entry(10200, "00000000000000bb"), &[], &both_off)
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 installed_apps\nwithhold 10100 android.permission.READ_NETWORK_USAGE_HISTORY,android.permission.DUMP,android.permission.READ_LOGS,android.permission.READ_DROPBOX_DATA\n"
        );
        // An app with only permissions withheld is listed with no item.
        let only_accounts = with(&[
            (Item::InstalledApps, Mode::Off),
            (Item::DeviceIds, Mode::Off),
            (Item::Accounts, Mode::On),
        ]);
        started
            .enable(&mut entry(10300, "00000000000000cc"), &[], &only_accounts)
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 installed_apps\nwithhold 10100 android.permission.READ_NETWORK_USAGE_HISTORY,android.permission.DUMP,android.permission.READ_LOGS,android.permission.READ_DROPBOX_DATA\n\
             10300 00000000000000cc\nitems 10300 none\nwithhold 10300 android.permission.GET_ACCOUNTS_PRIVILEGED,android.permission.DUMP\n"
        );
        started
            .disable(&mut entry(10300, "00000000000000cc"), &[], &only_accounts)
            .unwrap();
        // Taken up again, with what applies to them.
        let mut global = Settings::default();
        global.set(Item::InstalledApps, Some(Mode::Off)).unwrap();
        started.resume(&[Resumed {
            items: Settings::parse(&app.settings).over(&global),
            entry: app,
            packages: vec![],
        }]);
        assert!(!dir.join("list").exists());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn an_app_with_its_storage_isolated_is_listed_for_it() {
        let dir = test_dir("identity-storage");
        let mut identity = Identity::new(&Snapshot::default(), &Global::default()).at(&dir);
        let list = || list_body(&dir.join("list"));
        let only = |on: &[Item]| {
            let mut own = Settings::default();
            for item in Item::ALL {
                let mode = if on.contains(&item) {
                    Mode::On
                } else {
                    Mode::Off
                };
                own.set(item, Some(mode)).unwrap();
            }
            own.over(&Settings::default())
        };

        let mut app = entry(10100, "00000000000000aa");
        identity
            .enable(&mut app, &[], &only(&[Item::Storage]))
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 storage\nwithhold 10100 none\n"
        );
        identity
            .update(
                &mut app,
                &[],
                &only(&[Item::Storage]),
                &only(&[Item::Storage, Item::DeviceIds]),
            )
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 device_ids,storage\nwithhold 10100 com.google.android.gms.permission.AD_ID,android.permission.READ_PRIVILEGED_PHONE_STATE,android.permission.LOCAL_MAC_ADDRESS,android.permission.DUMP\n"
        );
        identity
            .update(
                &mut app,
                &[],
                &only(&[Item::Storage, Item::DeviceIds]),
                &only(&[Item::DeviceIds]),
            )
            .unwrap();
        assert_eq!(
            list(),
            "10100 00000000000000aa\nitems 10100 device_ids\nwithhold 10100 com.google.android.gms.permission.AD_ID,android.permission.READ_PRIVILEGED_PHONE_STATE,android.permission.LOCAL_MAC_ADDRESS,android.permission.DUMP\n"
        );
        identity
            .update(&mut app, &[], &only(&[Item::DeviceIds]), &only(&[]))
            .unwrap();
        assert!(!dir.join("list").exists());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_ops_held_ignored_are_listed_but_those_turned_off_before() {
        let dir = test_dir("identity-self-ops");
        let mut identity = Identity::new(&Snapshot::default(), &Global::default()).at(&dir);
        let line = || {
            fs::read_to_string(dir.join("list"))
                .unwrap()
                .lines()
                .find(|line| line.starts_with("self_ops "))
                .map(str::to_owned)
        };
        let ids = ids_and_apps(&[(Item::InstalledApps, Mode::Off)]);
        let with = |pairs: &[(Item, Mode)]| {
            let mut own = ids.clone();
            own.set(Item::DeviceIds, Some(Mode::Off)).unwrap();
            for (item, mode) in pairs {
                own.set(*item, Some(mode.clone())).unwrap();
            }
            own
        };
        let mut app = entry(10100, "00000000000000aa");
        app.saved_ops = "android:read_contacts=1/0,android:write_contacts=1/1".into();

        let contacts = with(&[(Item::Contacts, Mode::On)]);
        identity.enable(&mut app, &[], &contacts).unwrap();
        assert_eq!(
            line().as_deref(),
            Some("self_ops 10100 android:write_contacts")
        );
        // Left to the app in the foreground, the op is not ignored.
        let camera = with(&[(Item::Camera, Mode::Foreground), (Item::Accounts, Mode::On)]);
        identity.update(&mut app, &[], &contacts, &camera).unwrap();
        assert_eq!(
            line().as_deref(),
            Some("self_ops 10100 android:get_accounts")
        );
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn audio_header_changes_only_when_microphone_withheld_changes() {
        let dir = test_dir("identity-audio-header");
        let mut identity = Identity::new(&Snapshot::default(), &Global::default()).at(&dir);
        let header = || {
            fs::read_to_string(dir.join("list"))
                .unwrap()
                .lines()
                .find(|line| line.starts_with("# audio "))
                .unwrap()
                .to_owned()
        };
        let only = |on: &[Item]| {
            let mut own = Settings::default();
            for item in Item::ALL {
                let mode = if on.contains(&item) {
                    Mode::On
                } else {
                    Mode::Off
                };
                own.set(item, Some(mode)).unwrap();
            }
            own.over(&Settings::default())
        };

        let mut app = entry(10100, "00000000000000aa");
        let storage = only(&[Item::Storage]);
        let loc = only(&[Item::Location]);
        let loc_apps = only(&[Item::Location, Item::InstalledApps]);
        let loc_mic = only(&[Item::Location, Item::Microphone]);
        let loc_apps_mic = only(&[Item::Location, Item::InstalledApps, Item::Microphone]);

        identity.enable(&mut app, &[], &storage).unwrap();
        assert_eq!(header(), "# audio none none");
        identity.update(&mut app, &[], &storage, &loc).unwrap();
        let with_dump = header();
        let (mic_part, dump_part) = with_dump
            .strip_prefix("# audio ")
            .unwrap()
            .split_once(' ')
            .unwrap();
        assert_eq!(mic_part, "none");
        assert_ne!(dump_part, "none");
        // Adding another item that also withholds DUMP keeps both digests identical.
        identity.update(&mut app, &[], &loc, &loc_apps).unwrap();
        assert_eq!(header(), with_dump);
        identity.update(&mut app, &[], &loc_apps, &loc_mic).unwrap();
        let with_mic = header();
        let (mic_part2, dump_part2) = with_mic
            .strip_prefix("# audio ")
            .unwrap()
            .split_once(' ')
            .unwrap();
        assert_ne!(mic_part2, "none");
        assert_eq!(dump_part2, dump_part);
        identity
            .update(&mut app, &[], &loc_mic, &loc_apps_mic)
            .unwrap();
        assert_eq!(header(), with_mic);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn the_list_is_written_as_the_hook_reads_it() {
        let cases = crate::protocol_cases::sandbox_list();
        for case in crate::protocol_cases::of(&cases, &["line"]) {
            let apps: BTreeMap<u32, Listed> = case
                .all("app")
                .map(|app| {
                    let mut parts = app.split('/');
                    let uid = parts.next().unwrap().parse().unwrap();
                    let android_id = parts.next().unwrap().to_string();
                    let named: Vec<&str> = parts.collect();
                    let value = |key: &str| named.iter().find_map(|part| part.strip_prefix(key));
                    let listed = Listed {
                        package: String::new(),
                        install_id: String::new(),
                        android_id,
                        clipboard_key: value("ask=").map(str::to_owned),
                        visible: value("visible=").map(|names| {
                            let Mode::Allow(apps) = Mode::parse(&format!("allow:{names}")).unwrap()
                            else {
                                unreachable!()
                            };
                            apps
                        }),
                        items: HOOKED
                            .into_iter()
                            .filter(|item| named.contains(&item.name()))
                            .collect(),
                        // Named as they are: a permission has dots and an
                        // app op a colon, an item neither.
                        withheld: named
                            .iter()
                            .filter(|name| {
                                !["visible=", "self_ops=", "folders="]
                                    .iter()
                                    .any(|key| name.starts_with(key))
                                    && (name.contains('.') || name.contains(':'))
                            })
                            .map(|name| {
                                Item::ALL
                                    .into_iter()
                                    .flat_map(Item::withheld)
                                    .find(|permission| *permission == name)
                                    .unwrap()
                            })
                            .copied()
                            .collect(),
                        self_ops: value("self_ops=")
                            .into_iter()
                            .flat_map(|ops| ops.split('+'))
                            .map(|name| {
                                Item::ALL
                                    .into_iter()
                                    .flat_map(Item::ops)
                                    .find(|op| **op == name)
                                    .unwrap()
                            })
                            .copied()
                            .collect(),
                        folders: value("folders=")
                            .map(|folders| Folders::parse(&folders.replace("%2F", "/")))
                            .unwrap_or_default(),
                    };
                    (uid, listed)
                })
                .collect();
            if let Some(expected_audio) = case.get("audio") {
                assert_eq!(
                    format!("{}\n{}", audio_header(&apps), list_text(&apps)),
                    case.line
                );
                assert_eq!(audio_state(&apps).replace(' ', "/"), expected_audio);
            } else {
                assert_eq!(list_text(&apps), case.line);
            }
        }
    }

    #[test]
    fn the_status_is_read_as_the_hook_writes_it() {
        let cases = crate::protocol_cases::sandbox_status();
        for case in crate::protocol_cases::of(&cases, &["line"])
            .into_iter()
            .chain(crate::protocol_cases::of(&cases, &["read"]))
        {
            let now = case.get("now").or(case.get("boot")).unwrap();
            let expected = |key: &str| match case.get(key).unwrap() {
                "working" => HookState::Working,
                "incompatible" => HookState::Incompatible,
                "degraded" => HookState::Degraded,
                "not_loaded" => HookState::NotLoaded,
                state => panic!("unexpected hook state {state}"),
            };
            let mut status: HookStatus = HookHealth {
                android_id_hook: expected("android_id"),
                app_list_hook: expected("app_list"),
                visible_apps_hook: case
                    .get("visible_apps")
                    .map_or(HookState::NotLoaded, |_| expected("visible_apps")),
                uri_grants_hook: expected("uri_grants"),
                clipboard_hook: expected("clipboard"),
                ad_id_hook: expected("ad_id"),
                permissions_hook: expected("permissions"),
                legacy_access_hook: expected("legacy_access"),
                projection_hook: expected("projection"),
                groups_hook: expected("groups"),
                kept_answers_hook: expected("kept_answers"),
                self_ops_hook: case
                    .get("self_ops")
                    .map_or(HookState::NotLoaded, |_| expected("self_ops")),
                usb_state_hook: case
                    .get("usb_state")
                    .map_or(HookState::NotLoaded, |_| expected("usb_state")),
                accessibility_hook: case
                    .get("accessibility")
                    .map_or(HookState::NotLoaded, |_| expected("accessibility")),
                app_names_hook: case
                    .get("app_names")
                    .map_or(HookState::NotLoaded, |_| expected("app_names")),
            }
            .into();
            status.audio_answers = case.get("audio_answers") == Some("1");
            assert_eq!(
                parse_status(&case.line, now, case.get("ack") != Some("0")),
                status,
                "{:?}",
                case.line
            );
            let choices = answers::clipboard_choices(&case.line, 1);
            let mut lines = Vec::new();
            for (uid, pair) in &choices {
                if let Some(choice) = pair.read {
                    let action = if choice.allowed { "allow" } else { "deny" };
                    lines.push(format!("{uid} read {action} {}", choice.until_ms));
                }
                if let Some(choice) = pair.write {
                    let action = if choice.allowed { "allow" } else { "deny" };
                    lines.push(format!("{uid} write {action} {}", choice.until_ms));
                }
            }
            assert_eq!(lines.join(";"), case.get("choice").unwrap_or(""));
            let kept: Vec<String> = parse_kept(&case.line)
                .into_iter()
                .map(|a| format!("{} {} {} {}", a.uid, a.permission, a.pid, a.start))
                .collect();
            assert_eq!(
                kept.join(";"),
                case.get("kept").unwrap_or(""),
                "{:?}",
                case.line
            );
        }
    }
}
