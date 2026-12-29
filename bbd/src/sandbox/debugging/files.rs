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

//! The property files an app is given in place of the system's as it starts:
//! copies in which USB debugging is off.
//!
//! A property is read from the file of its SELinux context. A file is replaced
//! even if it says nothing of debugging yet, or a running app would see it
//! being turned on. The copy does not change while the app runs.

use std::{fs::File, io, io::Read as _};

use rustix::fs::fgetxattr;

use super::{SELINUX_LABEL, area};

pub const PROPERTIES: &str = "/dev/__properties__";

const ADBD: &str = "init.svc.adbd";
const TCP_PORT: &str = "service.adb.tcp.port";
/// The functions the port gets when the system starts.
const PERSISTENT: &str = "persist.sys.usb.config";

/// The contexts whose files show debugging and may be read by apps, each with
/// the properties that show it.
const TELLING: [(&str, &[&str]); 4] = [
    ("u:object_r:init_service_status_prop:s0", &[ADBD]),
    (
        "u:object_r:usb_control_prop:s0",
        &["sys.usb.config", "sys.usb.state"],
    ),
    ("u:object_r:adbd_config_prop:s0", &[TCP_PORT]),
    ("u:object_r:system_prop:s0", &[PERSISTENT]),
];

/// A property file as the system has it.
#[derive(Clone, PartialEq, Eq)]
pub struct Real {
    pub content: Vec<u8>,
    /// Its SELinux label, which decides who may read it.
    pub label: Vec<u8>,
}

/// The functions of the USB port without debugging, or `None` if it is not
/// among them.
fn without_adb(functions: &str) -> Option<String> {
    let others: Vec<_> = functions.split(',').filter(|name| *name != "adb").collect();
    (others.len() < functions.split(',').count()).then(|| others.join(","))
}

/// What the property `name` says with debugging off, if not `value`.
fn turned_off(name: &str, value: &str) -> Option<String> {
    match name {
        ADBD => (value != "stopped").then(|| "stopped".into()),
        TCP_PORT => (!value.is_empty()).then(String::new),
        PERSISTENT => without_adb(value),
        // The system falls back to MTP for a port left without a function.
        _ => without_adb(value).map(|others| match others.as_str() {
            "" => "mtp".into(),
            _ => others,
        }),
    }
}

/// Turn debugging off in a copy of a property file. `false` if a value was
/// being written as the file was read.
fn turn_off(content: &mut [u8], names: &[&str]) -> io::Result<bool> {
    for name in names {
        let Some(found) = area::find(content, name)? else {
            continue;
        };
        let Some(value) = area::value(content, found) else {
            return Ok(false);
        };
        if let Some(value) = turned_off(name, value)
            && !area::set(content, found, &value)
        {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    Ok(true)
}

/// The content of `real`, the file of `context`, with debugging off. `None` if
/// a value was being written as it was read.
pub fn turned_off_in(context: &str, real: &Real) -> io::Result<Option<Vec<u8>>> {
    let names = TELLING.iter().find(|(telling, _)| *telling == context);
    let (_, names) = names.ok_or(io::ErrorKind::NotFound)?;
    let mut content = real.content.clone();
    Ok(turn_off(&mut content, names)?.then_some(content))
}

/// The file at `path` in the calling thread's mount namespace, or `None` if
/// this system has none.
pub fn read(path: &str) -> io::Result<Option<Real>> {
    let mut file = match File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    };
    let mut content = Vec::with_capacity(file.metadata()?.len() as usize + 1);
    file.read_to_end(&mut content)?;
    let mut label = vec![0; 256];
    let length = fgetxattr(&file, SELINUX_LABEL, &mut label[..])?;
    label.truncate(length);
    Ok(Some(Real { content, label }))
}

/// The contexts of the files that are replaced.
pub fn contexts() -> impl Iterator<Item = &'static str> {
    TELLING.iter().map(|(context, _)| *context)
}

/// The path of the file of `context`, as mountinfo shows it.
pub fn path_of(context: &str) -> String {
    format!("{PROPERTIES}/{context}")
}

pub fn is_replaced(context: &str) -> bool {
    contexts().any(|replaced| replaced == context)
}

#[cfg(test)]
mod tests {
    use super::{super::area::tests::Builder, *};

    fn off(names: &[&str], content: &[u8]) -> Vec<Option<String>> {
        let mut content = content.to_vec();
        assert!(turn_off(&mut content, names).unwrap());
        names
            .iter()
            .map(|name| {
                area::find(&content, name)
                    .unwrap()
                    .map(|found| area::value(&content, found).unwrap().to_owned())
            })
            .collect()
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
    fn a_copy_says_what_the_system_says_with_debugging_off() {
        let usb = Builder::new(8192)
            .add("sys.usb.config", "adb")
            .add("sys.usb.configfs", "1")
            .add("sys.usb.state", "rndis,adb")
            .build();
        assert_eq!(
            off(
                &["sys.usb.config", "sys.usb.state", "sys.usb.configfs"],
                &usb
            ),
            [Some("mtp".into()), Some("rndis".into()), Some("1".into())]
        );
        let services = Builder::new(8192)
            .add(ADBD, "running")
            .add("init.svc.zygote", "running")
            .build();
        assert_eq!(off(&[ADBD], &services), [Some("stopped".into())]);
        let port = Builder::new(4096).add(TCP_PORT, "5555").build();
        assert_eq!(off(&[TCP_PORT], &port), [Some(String::new())]);
        for (kept, off_again) in [("adb", ""), ("mtp,adb", "mtp"), ("ptp", "ptp")] {
            let system = Builder::new(8192)
                .add("persist.sys.fuse", "true")
                .add(PERSISTENT, kept)
                .build();
            assert_eq!(off(&[PERSISTENT], &system), [Some(off_again.into())]);
        }
    }

    #[test]
    fn a_copy_of_a_file_that_says_nothing_of_debugging_is_the_file() {
        let port = Builder::new(4096).add("service.adb.transport", "").build();
        let mut copy = port.clone();
        assert!(turn_off(&mut copy, &[TCP_PORT]).unwrap());
        assert_eq!(copy, port);
    }

    #[test]
    fn a_file_in_another_layout_is_an_error_and_not_a_copy() {
        assert!(turn_off(&mut vec![0; 4096], &[ADBD]).is_err());
        assert!(turn_off(&mut [], &[ADBD]).is_err());
    }

    #[test]
    fn a_value_being_written_has_the_file_read_again() {
        let mut services = Builder::new(4096).add(ADBD, "running").build();
        let found = area::find(&services, ADBD).unwrap().unwrap();
        services[found.serial_at()] |= area::DIRTY as u8;
        assert!(!turn_off(&mut services, &[ADBD]).unwrap());
    }
}
