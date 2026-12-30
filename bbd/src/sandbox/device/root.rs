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

//! The mounts of root managers and of their modules. Every app inherits them
//! from zygote, in a mount namespace of its own, so they can be taken out of it
//! while the rest of the system keeps them.

use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
    fs, io,
};

use rustix::mount::{UnmountFlags, unmount};

/// Where root managers keep their files.
const THEIRS: &str = "/data/adb/";
/// Where the daemon keeps its own.
const OURS: &str = "/data/adb/big_brother/";
/// The same place as [`THEIRS`] within the filesystem of `/data`.
const THEIRS_IN_DATA: &str = "/adb/";
/// What they name as the source of a mount.
const SOURCES: [&str; 3] = ["magisk", "KSU", "APatch"];
/// How Magisk names the tmpfs it builds the directories of modules in.
const WORKER: &str = "worker";
/// The app needs these whatever is said to be mounted on them.
const NEEDED: [&str; 7] = ["/", "/data", "/dev", "/proc", "/storage", "/sys", "/apex"];

/// A line of `/proc/<pid>/mountinfo`.
struct Mount<'a> {
    id: &'a str,
    parent: &'a str,
    device: &'a str,
    root: &'a str,
    point: &'a str,
    shared: bool,
    kind: &'a str,
    source: &'a str,
    options: &'a str,
}

impl<'a> Mount<'a> {
    fn parse(line: &'a str) -> Option<Self> {
        let (mount, filesystem) = line.split_once(" - ")?;
        let mut mount = mount.split(' ');
        let mut filesystem = filesystem.split(' ');
        Some(Self {
            id: mount.next()?,
            parent: mount.next()?,
            device: mount.next()?,
            root: mount.next()?,
            point: mount.next()?,
            shared: mount.any(|field| field.starts_with("shared:")),
            kind: filesystem.next()?,
            source: filesystem.next()?,
            options: filesystem.next()?,
        })
    }
}

/// Finds the mounts of root managers.
#[derive(Default)]
pub struct Finder {
    /// The devices of the images modules are kept in, once they were read.
    images: Option<HashSet<String>>,
}

impl Finder {
    /// Detach the mounts of root managers in the mount namespace of the calling
    /// thread, which has the mounts `mountinfo`. Stops when `go_on` fails.
    pub fn detach(
        &mut self,
        mountinfo: &str,
        go_on: impl Fn() -> io::Result<()>,
    ) -> io::Result<()> {
        let images = match &mut self.images {
            Some(images) => images,
            // Modules are mounted as the system starts, before the daemon.
            none => none.insert(images(&fs::read_to_string("/proc/1/mountinfo")?)),
        };
        let found = find(mountinfo, images)?;
        for point in found.points.iter().rev() {
            go_on()?;
            let flags = UnmountFlags::DETACH | UnmountFlags::NOFOLLOW;
            unmount(&*unescaped(point), flags)?;
        }
        match found.needed {
            Some(point) => Err(io::Error::other(format!(
                "the app needs the one at {point}"
            ))),
            None => Ok(()),
        }
    }
}

/// The devices of the filesystems mounted only where root managers keep their
/// files. A module can also have a directory of the system mounted there, whose
/// filesystem is mounted as a whole at its own place.
fn images(mountinfo: &str) -> HashSet<String> {
    let mounts = || mountinfo.lines().filter_map(Mount::parse);
    let theirs = |mount: &Mount<'_>| mount.point.starts_with(THEIRS);
    let systems: HashSet<_> = mounts()
        .filter(|mount| (mount.root == "/" || mount.point == "/data") && !theirs(mount))
        .map(|mount| mount.device)
        .collect();
    mounts()
        .filter(|mount| {
            theirs(mount) && !mount.point.starts_with(OURS) && !systems.contains(mount.device)
        })
        .map(|mount| mount.device.to_owned())
        .collect()
}

fn is_theirs(mount: &Mount<'_>, images: &HashSet<String>) -> bool {
    SOURCES.contains(&mount.source)
        || (mount.kind == "tmpfs" && mount.source == WORKER)
        || mount.root.starts_with(THEIRS_IN_DATA)
        || mount.point.starts_with(THEIRS)
        || (mount.kind == "overlay" && mount.options.contains(THEIRS))
        || images.contains(mount.device)
}

/// The mounts of root managers in a namespace.
#[derive(Debug, Default, PartialEq, Eq)]
struct Found<'a> {
    /// Where to detach a mount, in the order they were made: at each place as
    /// often as there are mounts on it. Those further below go with it.
    points: Vec<&'a str>,
    /// The place of one that has to stay ([`NEEDED`]).
    needed: Option<&'a str>,
}

/// Find the mounts of root managers. Fails if detaching them would reach other
/// processes.
fn find<'a>(mountinfo: &'a str, images: &HashSet<String>) -> io::Result<Found<'a>> {
    let mut found = Found::default();
    let mounts = || mountinfo.lines().filter_map(Mount::parse);
    let shared: HashSet<_> = mounts()
        .filter(|mount| mount.shared)
        .map(|mount| mount.id)
        .collect();
    // The mounts that are detached, each with the place it is at.
    let mut detached = HashMap::new();
    // A mount comes after the one it is on.
    for mount in mounts() {
        let on = detached.get(mount.parent).copied();
        // One on top of another at the same place has to be detached by itself.
        let covers = on == Some(mount.point);
        if on.is_none() && !is_theirs(&mount, images) {
            continue;
        }
        if on.is_none() && NEEDED.contains(&mount.point) {
            found.needed = Some(mount.point);
            continue;
        }
        if on.is_some() && !covers {
            // Below a place that is detached: nothing is left to do at its own.
            detached.insert(mount.id, "");
            continue;
        }
        if shared.contains(mount.parent) {
            return Err(io::Error::other("its mounts are shared with others"));
        }
        found.points.push(mount.point);
        detached.insert(mount.id, mount.point);
    }
    Ok(found)
}

/// A path as mountinfo has it, with blanks and backslashes in octal.
fn unescaped(path: &str) -> Cow<'_, str> {
    if !path.contains('\\') {
        return path.into();
    }
    path.replace("\\040", " ")
        .replace("\\011", "\t")
        .replace("\\012", "\n")
        .replace("\\134", "\\")
        .into()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn found(mountinfo: &str) -> Vec<&str> {
        let found = find(mountinfo, &images(mountinfo)).unwrap();
        assert_eq!(found.needed, None);
        found.points
    }

    const PHONE: &str = "\
1 0 254:1 / / ro master:1 - ext4 /dev/block/dm-0 ro
2 1 254:2 / /system_ext ro master:2 - ext4 /dev/block/dm-2 ro
3 1 254:3 / /vendor ro master:3 - ext4 /dev/block/dm-3 ro
4 3 0:40 / /vendor/overlay ro master:4 - overlay overlay ro,lowerdir=/product/overlay
5 1 254:5 / /data rw master:5 - f2fs /dev/block/dm-5 rw
6 5 254:5 /data /data/user/0 rw master:5 - f2fs /dev/block/dm-5 rw
7 1 0:20 / /apex rw master:7 - tmpfs tmpfs rw
";

    fn with(lines: &str) -> String {
        format!("{PHONE}{lines}")
    }

    #[test]
    fn a_phone_without_root_has_nothing_to_detach() {
        assert!(found(PHONE).is_empty());
    }

    #[test]
    fn finds_the_mounts_of_magisk_and_its_modules_without_those_on_them() {
        let mountinfo = with(
            "\
10 2 0:30 /system_ext/bin /system_ext/bin ro master:9 - tmpfs magisk rw
11 10 254:2 /bin/stagefright /system_ext/bin/stagefright ro master:2 - ext4 /dev/block/dm-2 ro
12 1 0:30 / /debug_ramdisk rw master:9 - tmpfs magisk rw
13 7 254:5 /adb/modules/a/tool /apex/com.a/bin/tool ro master:5 - f2fs /dev/block/dm-5 rw
14 1 0:31 / /system/fonts ro master:9 - tmpfs worker rw
",
        );
        assert_eq!(
            found(&mountinfo),
            [
                "/system_ext/bin",
                "/debug_ramdisk",
                "/apex/com.a/bin/tool",
                "/system/fonts"
            ]
        );
    }

    #[test]
    fn finds_the_overlays_and_the_image_of_kernelsu_and_apatch() {
        let mountinfo = with("\
10 5 7:9 / /data/adb/modules rw master:9 - ext4 /dev/block/loop9 rw
11 1 0:50 / /system ro master:9 - overlay KSU ro,lowerdir=/data/adb/modules/a/system:/system
12 3 0:51 / /vendor/etc ro master:9 - overlay overlay ro,lowerdir=/data/adb/modules/a/vendor/etc:/vendor/etc
13 2 7:9 /a/system_ext/app /system_ext/app ro master:9 - ext4 /dev/block/loop9 rw
14 1 0:52 / /product ro master:9 - tmpfs APatch rw
");
        assert_eq!(
            found(&mountinfo),
            [
                "/data/adb/modules",
                "/system",
                "/vendor/etc",
                "/system_ext/app",
                "/product"
            ]
        );
    }

    #[test]
    fn a_place_with_two_mounts_of_theirs_is_detached_twice() {
        let mountinfo = with(
            "\
10 1 0:30 / /system/bin ro - tmpfs magisk rw
11 10 0:30 /b /system/bin ro - tmpfs magisk rw
12 11 0:30 /c /system/bin/su ro - tmpfs magisk rw
",
        );
        assert_eq!(found(&mountinfo), ["/system/bin", "/system/bin"]);
    }

    #[test]
    fn leaves_the_partition_a_module_has_a_directory_of() {
        let mountinfo = with(
            "\
10 5 254:3 /etc /data/adb/modules/a/orig ro master:3 - ext4 /dev/block/dm-3 ro
11 5 254:5 /misc /data/adb/modules/a/misc rw master:5 - f2fs /dev/block/dm-5 rw
",
        );
        assert_eq!(
            found(&mountinfo),
            ["/data/adb/modules/a/orig", "/data/adb/modules/a/misc"]
        );
    }

    #[test]
    fn leaves_what_the_app_needs_and_tells_of_it() {
        let mountinfo = with(
            "\
10 1 0:50 / / ro - overlay KSU ro,lowerdir=/data/adb/modules/a
11 1 0:30 / /debug_ramdisk rw - tmpfs magisk rw
",
        );
        let found = find(&mountinfo, &images(&mountinfo)).unwrap();
        assert_eq!(found.points, ["/debug_ramdisk"]);
        assert_eq!(found.needed, Some("/"));
    }

    #[test]
    fn refuses_a_change_that_would_reach_other_processes() {
        let shared = "1 0 254:1 / / ro shared:1 - ext4 /dev/block/dm-0 ro\n\
                      2 1 0:30 / /debug_ramdisk rw - tmpfs magisk rw\n";
        assert!(find(shared, &HashSet::new()).is_err());
        let one_on_another = with(
            "\
10 1 0:30 / /system/bin ro shared:9 - tmpfs magisk rw
11 10 0:31 / /system/bin ro - tmpfs tmpfs rw
",
        );
        assert!(find(&one_on_another, &HashSet::new()).is_err());
    }

    #[test]
    fn reads_the_places_with_blanks_in_them() {
        assert_eq!(unescaped("/system/etc/hosts"), "/system/etc/hosts");
        assert_eq!(
            unescaped(r"/system/media/My\040Tone.ogg"),
            "/system/media/My Tone.ogg"
        );
        assert_eq!(unescaped(r"/a\134040"), r"/a\040");
    }
}
