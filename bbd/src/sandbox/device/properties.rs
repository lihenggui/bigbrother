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

//! The system properties that tell of the state of the device.
//!
//! A property is read from the file of its SELinux context. An app gets a
//! directory mounted over that of these files, with hard links to them, so that
//! it sees every other property change. The files that would tell it something
//! are copies. They are copied even if they say nothing yet, or a running app
//! would see debugging being turned on. A copy is never written to again: when
//! the file has changed by the next start, a new copy takes its place.
//!
//! Apps that are told the same share a directory.

use std::{
    collections::{HashMap, HashSet},
    ffi::OsStr,
    fs::{self, File},
    io::{self, Read as _},
    os::unix::fs::{FileExt as _, PermissionsExt as _},
    path::{Path, PathBuf},
    time::Duration,
};

use anyhow::Context as _;
use rustix::fs::{XattrFlags, fgetxattr, fsetxattr};

use super::{
    SELINUX_LABEL, area,
    mirror::{Name, PENDING, mirror},
};
use crate::{chip::Chip, dir::make_private, sandbox::items::Hidden};

pub const PROPERTIES: &str = "/dev/__properties__";

/// Only root can enter it. [`Told::name`] names the directories in it.
const COPIES: &str = "/dev/properties";

/// The files Android 15 and later mount over the others for some apps, for
/// which a few properties have another value.
const OVERRIDES: &str = "appcompat_override";

/// How deep the directory of the properties is.
const DEPTH: u32 = 1;

/// How often to read a file if a value in it is being written, which takes the
/// system less than a microsecond.
const READS: u32 = 5;

const PAGE: usize = 4096;

/// A property that tells of a state of the device.
struct Telling {
    name: &'static str,
    context: &'static str,
    of: Hidden,
    plain: Plain,
}

/// What a property says when a state is hidden.
enum Plain {
    /// What it says on a phone without that state, if not this value.
    Without(fn(&str) -> Option<String>),
    Of(fn(&Chip) -> &'static str),
}

const TELLING: [Telling; 14] = [
    debugging("init.svc.adbd", INIT_STATUS, |value| {
        other(value, "stopped")
    }),
    debugging("sys.usb.config", USB_CONTROL, without_adb_or_mtp),
    debugging("sys.usb.state", USB_CONTROL, without_adb_or_mtp),
    debugging("service.adb.tcp.port", ADBD_CONFIG, |value| {
        other(value, "")
    }),
    // The functions the port gets when the system starts.
    debugging("persist.sys.usb.config", SYSTEM, without_adb),
    Telling {
        name: "ro.dalvik.vm.native.bridge",
        context: "u:object_r:dalvik_config_prop:s0",
        of: Hidden::ROOT,
        plain: Plain::Without(without_zygisk),
    },
    bootloader("ro.boot.verifiedbootstate", |value| other(value, "green")),
    bootloader("ro.boot.flash.locked", |value| other(value, "1")),
    bootloader("ro.boot.vbmeta.device_state", |value| {
        other(value, "locked")
    }),
    bootloader("ro.boot.veritymode", |value| other(value, "enforcing")),
    bootloader("ro.boot.warranty_bit", |value| other(value, "0")),
    bootloader("ro.boot.realmebootstate", |value| other(value, "green")),
    chip("ro.soc.manufacturer", |chip| chip.manufacturer),
    chip("ro.soc.model", |chip| chip.model),
];

const INIT_STATUS: &str = "u:object_r:init_service_status_prop:s0";
const USB_CONTROL: &str = "u:object_r:usb_control_prop:s0";
const ADBD_CONFIG: &str = "u:object_r:adbd_config_prop:s0";
const SYSTEM: &str = "u:object_r:system_prop:s0";

const fn debugging(
    name: &'static str,
    context: &'static str,
    plain: fn(&str) -> Option<String>,
) -> Telling {
    let of = Hidden::DEBUGGING;
    Telling {
        name,
        context,
        of,
        plain: Plain::Without(plain),
    }
}

const fn bootloader(name: &'static str, plain: fn(&str) -> Option<String>) -> Telling {
    let (context, of) = ("u:object_r:bootloader_prop:s0", Hidden::BOOTLOADER);
    Telling {
        name,
        context,
        of,
        plain: Plain::Without(plain),
    }
}

const fn chip(name: &'static str, of: fn(&Chip) -> &'static str) -> Telling {
    Telling {
        name,
        context: "u:object_r:soc_prop:s0",
        of: Hidden::CHIP,
        plain: Plain::Of(of),
    }
}

fn other(value: &str, plain: &str) -> Option<String> {
    (value != plain).then(|| plain.into())
}

/// The functions of the USB port without debugging, or `None` if it is not
/// among them.
fn without_adb(functions: &str) -> Option<String> {
    let others: Vec<_> = functions.split(',').filter(|name| *name != "adb").collect();
    (others.len() < functions.split(',').count()).then(|| others.join(","))
}

/// The system falls back to MTP for a port left without a function.
fn without_adb_or_mtp(functions: &str) -> Option<String> {
    without_adb(functions).map(|others| match others.as_str() {
        "" => "mtp".into(),
        _ => others,
    })
}

/// Magisk puts its library before that of the system, if there is one.
fn without_zygisk(library: &str) -> Option<String> {
    let system = library.strip_prefix("libzygisk.so")?;
    Some(if system.is_empty() { "0" } else { system }.into())
}

/// The contexts whose files are copied to hide `hidden`.
fn contexts(hidden: Hidden) -> impl Iterator<Item = &'static str> {
    let mut before = "";
    TELLING
        .iter()
        .filter(move |telling| hidden.has(telling.of))
        .map(|telling| telling.context)
        .filter(move |context| std::mem::replace(&mut before, context) != *context)
}

/// Whether the file of `context` is copied for some app.
pub fn is_copied(context: &str) -> bool {
    contexts(Hidden::ALL).any(|copied| copied == context)
}

/// What an app reads in the properties.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Told {
    pub hidden: Hidden,
    /// The chip to name, if the device's own is hidden.
    chip: Option<&'static Chip>,
}

impl Told {
    pub fn new(hidden: Hidden, chip: Option<&'static Chip>) -> Self {
        Self {
            hidden,
            chip: chip.filter(|_| hidden.has(Hidden::CHIP)),
        }
    }

    /// The name of the directory that says so.
    fn name(self) -> String {
        let number = self.hidden.number();
        match self.chip {
            Some(chip) => format!("{number}-{}", chip.id),
            None => number.to_string(),
        }
    }
}

/// A property file as the system has it.
#[derive(PartialEq, Eq)]
struct Real {
    content: Vec<u8>,
    /// Its SELinux label, which decides who may read it.
    label: Vec<u8>,
}

/// The file at `path`, or `None` if this system has none.
fn read(path: &Path) -> io::Result<Option<Real>> {
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    };
    let mut content = Vec::with_capacity(file.metadata()?.len() as usize + 1);
    file.read_to_end(&mut content)?;
    let mut label = vec![0; 256];
    let length = match fgetxattr(&file, SELINUX_LABEL, &mut label[..]) {
        Ok(length) => length,
        // A filesystem without labels, as in the tests.
        Err(rustix::io::Errno::NODATA | rustix::io::Errno::OPNOTSUPP) => 0,
        Err(e) => return Err(e.into()),
    };
    label.truncate(length);
    Ok(Some(Real { content, label }))
}

/// The content of a file with the properties as `told`. `None` if a value was
/// being written as it was read.
fn plain(context: &str, real: &[u8], told: Told) -> io::Result<Option<Vec<u8>>> {
    let mut content = real.to_vec();
    let theirs = |telling: &&Telling| telling.context == context && told.hidden.has(telling.of);
    for telling in TELLING.iter().filter(theirs) {
        let Some(found) = area::find(&content, telling.name)? else {
            continue;
        };
        let Some(value) = area::value(&content, found) else {
            return Ok(None);
        };
        let value = match telling.plain {
            Plain::Without(plain) => plain(value),
            Plain::Of(of) => told.chip.map(|chip| of(chip).into()),
        };
        if let Some(value) = value
            && !area::set(&mut content, found, &value)
        {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    Ok(Some(content))
}

/// The directories that are mounted for apps.
pub struct Copies {
    system: PathBuf,
    copies: PathBuf,
    /// Those whose directory has its links.
    linked: HashSet<Told>,
    /// The file each copy was made from.
    kept: HashMap<PathBuf, Real>,
}

impl Default for Copies {
    fn default() -> Self {
        Self::new(PROPERTIES.into(), COPIES.into())
    }
}

impl Copies {
    fn new(system: PathBuf, copies: PathBuf) -> Self {
        Self {
            system,
            copies,
            linked: HashSet::new(),
            kept: HashMap::new(),
        }
    }

    /// The directory for an app that is `told` this, up to date. `overridden`
    /// if the system mounted [`OVERRIDES`] for it.
    pub fn directory(&mut self, told: Told, overridden: bool) -> anyhow::Result<PathBuf> {
        let top = self.copies.join(told.name());
        if !self.linked.contains(&told) {
            make_private(&self.copies).context("making room for the copies")?;
            let copied: Vec<_> = contexts(told.hidden).map(OsStr::new).collect();
            // An app may have a copy open that a daemon before this one made.
            let name = |path: &Path| match path.file_name() {
                Some(name) if copied.contains(&name) => Name::Keep,
                _ => Name::Link,
            };
            mirror(&self.system, &top, &name, DEPTH).context("linking the property files")?;
        }
        let (system, directory) = match overridden {
            true => (self.system.join(OVERRIDES), top.join(OVERRIDES)),
            false => (self.system.clone(), top),
        };
        let mut any = false;
        for context in contexts(told.hidden) {
            any |= self
                .copy(
                    context,
                    &system.join(context),
                    directory.join(context),
                    told,
                )
                .context("copying a property file")?;
        }
        anyhow::ensure!(any, "there are no property files");
        self.linked.insert(told);
        Ok(directory)
    }

    /// Bring the copy of one file up to date. `false` if the system has none.
    fn copy(
        &mut self,
        context: &str,
        system: &Path,
        copy: PathBuf,
        told: Told,
    ) -> io::Result<bool> {
        for _ in 0..READS {
            let Some(real) = read(system)? else {
                return Ok(false);
            };
            if self.kept.get(&copy) == Some(&real) {
                return Ok(true);
            }
            if let Some(content) = plain(context, &real.content, told)? {
                let pending = copy.with_file_name(PENDING);
                write(&pending, &content, &real.label)?;
                fs::rename(&pending, &copy)?;
                self.kept.insert(copy, real);
                return Ok(true);
            }
            std::thread::sleep(Duration::from_millis(1));
        }
        Err(io::Error::other("a value was being written each time"))
    }
}

/// What is hidden by the directory with the root `root` in mountinfo.
pub fn hidden_by(root: &str) -> Option<Hidden> {
    let directory = root.strip_prefix(COPIES.strip_prefix("/dev")?)?;
    let number = directory.strip_prefix('/')?.split(['/', '-']).next()?;
    Hidden::from_number(number.parse().ok()?)
}

fn write(path: &Path, content: &[u8], label: &[u8]) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    let file = File::create_new(path)?;
    file.set_len(content.len() as u64)?;
    // Most of a property file is empty. Pages not written take no memory.
    for (page, content) in content.chunks(PAGE).enumerate() {
        if content.iter().any(|&byte| byte != 0) {
            file.write_all_at(content, (page * PAGE) as u64)?;
        }
    }
    if !label.is_empty() {
        fsetxattr(&file, SELINUX_LABEL, label, XattrFlags::empty())?;
    }
    // The daemon's umask leaves it unreadable for apps.
    file.set_permissions(fs::Permissions::from_mode(0o444))
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::MetadataExt as _;

    use super::{super::area::tests::Builder, *};

    const DALVIK: &str = "u:object_r:dalvik_config_prop:s0";
    const BOOTLOADER: &str = "u:object_r:bootloader_prop:s0";
    const SOC: &str = "u:object_r:soc_prop:s0";
    const LOCALE: &str = "u:object_r:locale_prop:s0";

    fn value(content: &[u8], name: &str) -> String {
        let found = area::find(content, name).unwrap().unwrap();
        area::value(content, found).unwrap().to_owned()
    }

    /// What `name` says in a copy of a file where it says `before`.
    fn copied(context: &str, name: &str, before: &str, hidden: Hidden) -> String {
        let file = Builder::new(8192).add(name, before).build();
        value(&plain(context, &file, told(hidden)).unwrap().unwrap(), name)
    }

    fn told(hidden: Hidden) -> Told {
        Told::new(hidden, Some(Chip::stand_in()))
    }

    #[test]
    fn debugging_is_taken_out_of_the_functions_wherever_it_is() {
        for (functions, others) in [
            ("adb", Some("")),
            ("mtp,adb", Some("mtp")),
            ("adb,mtp", Some("mtp")),
            ("rndis,adb,midi", Some("rndis,midi")),
            ("mtp", None),
            ("adbx", None),
            ("", None),
        ] {
            assert_eq!(without_adb(functions).as_deref(), others, "{functions}");
        }
    }

    #[test]
    fn a_copy_says_what_a_phone_without_the_state_says() {
        let (debugging, root, bootloader) = (Hidden::DEBUGGING, Hidden::ROOT, Hidden::BOOTLOADER);
        for (context, name, before, hidden, after) in [
            (
                INIT_STATUS,
                "init.svc.adbd",
                "running",
                debugging,
                "stopped",
            ),
            (USB_CONTROL, "sys.usb.config", "adb", debugging, "mtp"),
            (
                USB_CONTROL,
                "sys.usb.state",
                "rndis,adb",
                debugging,
                "rndis",
            ),
            (USB_CONTROL, "sys.usb.configfs", "1", debugging, "1"),
            (ADBD_CONFIG, "service.adb.tcp.port", "5555", debugging, ""),
            (SYSTEM, "persist.sys.usb.config", "adb", debugging, ""),
            (SYSTEM, "persist.sys.usb.config", "ptp", debugging, "ptp"),
            (
                DALVIK,
                "ro.dalvik.vm.native.bridge",
                "libzygisk.so",
                root,
                "0",
            ),
            (
                DALVIK,
                "ro.dalvik.vm.native.bridge",
                "libzygisk.solibhoudini.so",
                root,
                "libhoudini.so",
            ),
            (
                DALVIK,
                "ro.dalvik.vm.native.bridge",
                "libhoudini.so",
                root,
                "libhoudini.so",
            ),
            (
                BOOTLOADER,
                "ro.boot.verifiedbootstate",
                "orange",
                bootloader,
                "green",
            ),
            (BOOTLOADER, "ro.boot.flash.locked", "0", bootloader, "1"),
            (
                BOOTLOADER,
                "ro.boot.vbmeta.device_state",
                "unlocked",
                bootloader,
                "locked",
            ),
            (BOOTLOADER, "ro.boot.hardware", "qcom", bootloader, "qcom"),
            (SOC, "ro.soc.manufacturer", "Google", Hidden::CHIP, "QTI"),
            (SOC, "ro.soc.model", "Tensor", Hidden::CHIP, "MSM8998"),
        ] {
            assert_eq!(copied(context, name, before, hidden), after, "{name}");
            // Not hidden, it is as the system has it.
            assert_eq!(
                copied(context, name, before, Hidden::ALL.without(hidden)),
                before,
                "{name}"
            );
        }
    }

    #[test]
    fn a_property_a_phone_does_not_have_is_not_added() {
        let file = Builder::new(4096).add("ro.boot.hardware", "qcom").build();
        assert_eq!(
            plain(BOOTLOADER, &file, told(Hidden::ALL))
                .unwrap()
                .unwrap(),
            file
        );
    }

    #[test]
    fn a_file_in_another_layout_is_an_error_and_not_a_copy() {
        assert!(plain(INIT_STATUS, &[0; 4096], told(Hidden::ALL)).is_err());
        assert!(plain(INIT_STATUS, &[], told(Hidden::ALL)).is_err());
    }

    #[test]
    fn a_value_being_written_has_the_file_read_again() {
        let mut services = Builder::new(4096).add("init.svc.adbd", "running").build();
        let found = area::find(&services, "init.svc.adbd").unwrap().unwrap();
        services[found.serial_at()] |= area::DIRTY as u8;
        assert!(
            plain(INIT_STATUS, &services, told(Hidden::ALL))
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn a_directory_is_recognised_by_its_root_in_mountinfo() {
        let without_chip = Hidden::ALL.without(Hidden::CHIP);
        assert_eq!(hidden_by("/properties/7"), Some(without_chip));
        for hidden in [Hidden::ALL, Hidden::CHIP, without_chip] {
            let root = format!("/properties/{}", told(hidden).name());
            assert_eq!(hidden_by(&root), Some(hidden), "{root}");
        }
        assert_eq!(
            hidden_by("/properties/1/appcompat_override"),
            Some(Hidden::DEBUGGING)
        );
        for other in [
            "/__properties__/appcompat_override",
            "/properties/16",
            "/properties",
            "/",
        ] {
            assert_eq!(hidden_by(other), None, "{other}");
        }
    }

    struct System(PathBuf);

    impl System {
        fn new(name: &str) -> Self {
            let root = std::env::temp_dir().join(format!("bbd-{name}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&root); // left by a run that was ended
            let system = Self(root);
            fs::create_dir_all(system.file("").join(OVERRIDES)).unwrap();
            for directory in ["", OVERRIDES] {
                let directory = system.file(directory);
                fs::write(directory.join(LOCALE), "en").unwrap();
                fs::write(directory.join(INIT_STATUS), services("running")).unwrap();
            }
            system
        }

        fn file(&self, name: &str) -> PathBuf {
            self.0.join("system").join(name)
        }

        fn copies(&self) -> Copies {
            Copies::new(self.0.join("system"), self.0.join("copies"))
        }
    }

    impl Drop for System {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0); // in the system's temporary directory
        }
    }

    fn services(adbd: &str) -> Vec<u8> {
        Builder::new(4 * PAGE).add("init.svc.adbd", adbd).build()
    }

    fn adbd_in(directory: &Path) -> String {
        value(
            &fs::read(directory.join(INIT_STATUS)).unwrap(),
            "init.svc.adbd",
        )
    }

    fn inode(path: &Path) -> u64 {
        fs::metadata(path).unwrap().ino()
    }

    #[test]
    fn an_app_gets_links_to_the_files_and_copies_of_those_that_tell() {
        let system = System::new("properties");
        let mut copies = system.copies();
        for (overridden, of) in [(false, ""), (true, OVERRIDES)] {
            let directory = copies.directory(told(Hidden::ALL), overridden).unwrap();
            assert_eq!(
                inode(&directory.join(LOCALE)),
                inode(&system.file(of).join(LOCALE))
            );
            assert_eq!(adbd_in(&directory), "stopped");
            let mode = fs::metadata(directory.join(INIT_STATUS)).unwrap().mode();
            assert_eq!(mode & 0o777, 0o444);
        }
        // With debugging shown, that file is a link too.
        let shown = copies.directory(told(Hidden::ROOT), false);
        assert!(shown.is_err(), "no file tells of root here");
        assert_eq!(adbd_in(&system.file("")), "running");
    }

    #[test]
    fn a_copy_is_made_anew_only_when_the_file_has_changed() {
        let system = System::new("properties-anew");
        let mut copies = system.copies();
        let directory = copies.directory(told(Hidden::DEBUGGING), false).unwrap();
        let copy = directory.join(INIT_STATUS);
        let (first, open) = (inode(&copy), File::open(&copy).unwrap());
        copies.directory(told(Hidden::DEBUGGING), false).unwrap();
        assert_eq!(inode(&copy), first);

        let with = Builder::new(4 * PAGE).add("init.svc.adbd", "running");
        let changed = with.add("init.svc.zygote", "running").build();
        fs::write(system.file(INIT_STATUS), changed).unwrap();
        // A daemon that starts takes the directory over.
        let mut copies = system.copies();
        copies.directory(told(Hidden::DEBUGGING), false).unwrap();
        assert_ne!(inode(&copy), first);
        assert_eq!(
            value(&fs::read(&copy).unwrap(), "init.svc.zygote"),
            "running"
        );
        let mut held = vec![0; 4 * PAGE];
        open.read_exact_at(&mut held, 0).unwrap();
        assert_eq!(value(&held, "init.svc.adbd"), "stopped");
    }
}
