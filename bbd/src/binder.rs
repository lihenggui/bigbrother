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

//! Calls to system services that hand out information about the user.
//!
//! Most of what an app learns about the user it does not read from a file:
//! it asks a system service over binder for the installed apps, the
//! clipboard, the location, the accounts. The kernel side sees every such
//! call as an interface name and a transaction code (`bb-ebpf`, `binder_ioctl`)
//! and reports the ones listed here.
//!
//! Which code is which method depends on the Android version and on the
//! manufacturer's additions, so the list below names methods, and the codes
//! are looked up on the device at startup: the app ships a small program
//! that prints them from the framework's own classes ([`load`]). A method
//! the device doesn't have is simply not watched.
//!
//! A recorded call is stored as `binder:<interface>/<method>`, followed by
//! `#<package>` for the calls that ask about one particular app, or by
//! `@<sensor type>` for a sensor turned on (see `sensors`). Reads of the few
//! system settings that identify the device are stored as
//! `setting:<table>/<name>`.
//!
//! Only the call is seen, not the answer: a record means the app asked, not
//! that it was given anything.

use std::collections::HashMap;

use bb_common::{
    BINDER_CODES, BINDER_KEY_HEAD, BINDER_KEY_LEN, BINDER_KEY_TAIL, BINDER_MAX_NAME,
    BINDER_MIN_NAME, BINDER_NO_ARGS, BINDER_UNNAMED_KEY, BINDER_VALUE_WORDS, BINDER_WAKE,
    BinderKey, BinderValue,
};

use crate::{record::ClipboardProbeKind, topic};

mod arguments;

/// The sensor connection's interface.
pub const CONNECTION: &str = "android.gui.SensorEventConnection";
/// `enableDisable(handle, enabled, samplingPeriodNs, maxBatchReportLatencyNs, reservedFlags)`.
pub const ENABLE_DISABLE: &str = "enableDisable";
/// `setEventRate(handle, samplingPeriodNs)`.
const SET_EVENT_RATE: &str = "setEventRate";
/// `destroy()`, sent when the app lets go of the connection.
const DESTROY: &str = "destroy";
/// The AIDL MediaDrm plugin HAL interface.
const DRM_PLUGIN: &str = "android.hardware.drm.IDrmPlugin";
/// `getPropertyByteArray(propertyName)` on `IDrmPlugin`.
const GET_PROPERTY_BYTE_ARRAY: &str = "getPropertyByteArray";

/// Put before the sensor's type in a stored call.
pub const SENSOR_MARK: char = '@';

/// What a call to a sensor connection asks for.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SensorRequest {
    /// Turn a sensor on, with one sample every `period_ns` (0: as fast as
    /// the sensor goes).
    Enable {
        handle: i32,
        period_ns: i64,
    },
    Disable {
        handle: i32,
    },
    /// Change the rate of a sensor that is on.
    Rate {
        handle: i32,
        period_ns: i64,
    },
    /// The connection closes, and every sensor on it with it.
    Close,
}

/// Prefix of a stored call.
pub const SCHEME: &str = "binder:";

/// What a watched call's arguments decide about what is stored of it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Rule {
    /// Stored as it is.
    Plain,
    /// The first argument is a uid. The framework asks these about the
    /// app's own uid on its behalf; only questions about others are kept.
    AboutUid,
    /// As `AboutUid`, for a uid that comes after arguments of a size that
    /// varies and is followed by this many bytes of fixed-size ones.
    AboutUidFromEnd(usize),
    /// The first argument is the name of the package asked about. The name
    /// is stored with the call; a call about the caller itself is dropped,
    /// since every app looks itself up as a matter of course, and so are
    /// `FRAMEWORK_LOOKUPS`.
    AboutPackage,
    /// Stored only as the read of a setting that identifies the device; see
    /// `CONTENT_PROVIDER`.
    SettingRead,
    /// A call to a sensor connection, which `sensors` keeps track of
    /// instead of it being stored as it is; see `Catalog::sensor_request`.
    Sensor,
    /// A request to be told of changes in the telephony state, stored only
    /// when it asks for the cell towers around the device.
    CellLocationEvents,
    /// A MediaDrm property lookup, stored only when it asks for `deviceUniqueId`.
    DrmDeviceId,
    /// A clipboard metadata check, aggregated apart from reads and writes.
    ClipboardProbe,
}

/// A topic, the rule for its methods' arguments, and the methods.
type MethodGroup = (&'static str, Rule, &'static [&'static str]);

/// (interface, [(topic, rule, methods)]). Method names from several Android
/// versions are listed side by side; each device has some of them.
const WATCHED: &[(&str, &[MethodGroup])] = &[
    (
        "android.content.pm.IPackageManager",
        &[
            (
                topic::INSTALLED_APPS,
                Rule::Plain,
                &[
                    "getInstalledPackages",
                    "getInstalledApplications",
                    "getPackagesHoldingPermissions",
                ],
            ),
            (
                topic::INSTALLED_APPS,
                Rule::AboutUid,
                &["getPackagesForUid", "getNameForUid"],
            ),
            (
                topic::INSTALLED_APPS,
                Rule::AboutPackage,
                &[
                    "getPackageInfo",
                    "getApplicationInfo",
                    "getInstallerPackageName",
                    "getInstallSourceInfo",
                    "getPackageUid",
                    "isPackageAvailable",
                ],
            ),
        ],
    ),
    // Reads, listening for changes and writes are told apart by the app.
    // Metadata checks are aggregated separately so text fields do not crowd
    // the main timeline.
    (
        "android.content.IClipboard",
        &[
            (
                topic::CLIPBOARD,
                Rule::Plain,
                &[
                    "getPrimaryClip",
                    "addPrimaryClipChangedListener",
                    "setPrimaryClip",
                    "setPrimaryClipAsPackage",
                    "clearPrimaryClip",
                ],
            ),
            (
                topic::CLIPBOARD,
                Rule::ClipboardProbe,
                &[
                    "hasPrimaryClip",
                    "hasClipboardText",
                    "getPrimaryClipDescription",
                ],
            ),
        ],
    ),
    (
        "android.location.ILocationManager",
        &[(
            topic::LOCATION,
            Rule::Plain,
            &[
                "getLastLocation",
                "getCurrentLocation",
                "registerLocationListener",
                "registerLocationPendingIntent",
                "requestLocationUpdates",
                "registerGnssStatusCallback",
            ],
        )],
    ),
    (
        "android.net.wifi.IWifiManager",
        &[(
            topic::WIFI_INFO,
            Rule::Plain,
            &[
                "getScanResults",
                "getConnectionInfo",
                "getConfiguredNetworks",
                "getPrivilegedConfiguredNetworks",
            ],
        )],
    ),
    (
        "com.android.internal.telephony.IPhoneSubInfo",
        &[(
            topic::PHONE_IDENTITY,
            Rule::Plain,
            &[
                "getDeviceId",
                "getDeviceIdForPhone",
                "getDeviceIdWithFeature",
                "getImeiForSubscriber",
                "getSubscriberId",
                "getSubscriberIdForSubscriber",
                "getSubscriberIdWithFeature",
                "getIccSerialNumber",
                "getIccSerialNumberForSubscriber",
                "getIccSerialNumberWithFeature",
                "getLine1Number",
                "getLine1NumberForSubscriber",
            ],
        )],
    ),
    (
        "com.android.internal.telephony.ITelephony",
        &[
            (
                topic::PHONE_IDENTITY,
                Rule::Plain,
                &[
                    "getDeviceId",
                    "getDeviceIdWithFeature",
                    "getImeiForSlot",
                    "getMeidForSlot",
                    "getLine1NumberForDisplay",
                    "getUiccCardsInfo",
                    "getUiccSlotsInfo",
                ],
            ),
            // The cell towers in range locate the device.
            (
                topic::LOCATION,
                Rule::Plain,
                &[
                    "getAllCellInfo",
                    "getCellLocation",
                    "requestCellInfoUpdate",
                    "getNeighboringCellInfo",
                ],
            ),
        ],
    ),
    (
        "android.accounts.IAccountManager",
        &[(
            topic::ACCOUNTS,
            Rule::Plain,
            &[
                "getAccounts",
                "getAccountsAsUser",
                "getAccountsForPackage",
                "getAccountsByTypeForPackage",
                "getAccountsByFeatures",
                "getAccountsAndVisibilityForPackage",
            ],
        )],
    ),
    (
        "android.app.IActivityManager",
        &[(
            topic::RUNNING_APPS,
            Rule::Plain,
            &[
                "getRunningAppProcesses",
                "getServices",
                "getTasks",
                "getRecentTasks",
            ],
        )],
    ),
    (
        "android.app.IActivityTaskManager",
        &[(
            topic::RUNNING_APPS,
            Rule::Plain,
            &["getTasks", "getRecentTasks"],
        )],
    ),
    (
        "android.app.usage.IUsageStatsManager",
        &[(
            topic::USAGE_STATS,
            Rule::Plain,
            &["queryUsageStats", "queryEvents", "queryConfigurationStats"],
        )],
    ),
    (
        "com.android.internal.view.IInputMethodManager",
        &[(
            topic::ENABLED_SERVICES,
            Rule::Plain,
            &[
                "getEnabledInputMethodList",
                "getInputMethodList",
                "getEnabledInputMethodListLegacy",
                "getInputMethodListLegacy",
                "getCurrentInputMethodInfoAsUser",
            ],
        )],
    ),
    (
        "android.gui.SensorServer",
        &[(
            topic::SENSORS,
            Rule::Plain,
            &["createSensorEventConnection"],
        )],
    ),
    // Never stored as it is; see `sensors`. Only turning a sensor on is
    // stored as a call; turning it off and the connection's other methods
    // end what `sensors` keeps of it.
    (
        CONNECTION,
        &[(topic::SENSORS, Rule::Sensor, &[ENABLE_DISABLE])],
    ),
    // Never stored under this name; see `CONTENT_PROVIDER`.
    (
        CONTENT_PROVIDER,
        &[(topic::ANDROID_ID, Rule::SettingRead, &["CALL"])],
    ),
    (
        "android.view.accessibility.IAccessibilityManager",
        &[(
            topic::ENABLED_SERVICES,
            Rule::Plain,
            &[
                "getEnabledAccessibilityServiceList",
                "getInstalledAccessibilityServiceList",
            ],
        )],
    ),
    // An accessibility service taking a picture of the screen, or of one
    // window. Its reading of the screen otherwise is told by the system's
    // own record (`screen`), not by these calls, which a cache spares.
    (
        "android.accessibilityservice.IAccessibilityServiceConnection",
        &[(
            topic::SCREEN_CAPTURE,
            Rule::Plain,
            &["takeScreenshot", "takeScreenshotOfWindow"],
        )],
    ),
    // The app starting the screen capture the user agreed to: called on
    // the object the system hands it once the user agrees. How long the
    // capture lasted is kept by `screen`.
    (
        "android.media.projection.IMediaProjection",
        &[(topic::SCREEN_CAPTURE, Rule::Plain, &["start"])],
    ),
    // A display of the app's own. How long it was there is kept by `screen`.
    (
        "android.hardware.display.IDisplayManager",
        &[(
            topic::VIRTUAL_DISPLAY,
            Rule::Plain,
            &["createVirtualDisplay"],
        )],
    ),
    // SIM cards' details, which hold the ICCID and the phone number.
    (
        "com.android.internal.telephony.ISub",
        &[(
            topic::PHONE_IDENTITY,
            Rule::Plain,
            &[
                "getAllSubInfoList",
                "getActiveSubscriptionInfo",
                "getActiveSubscriptionInfoForIccId",
                "getActiveSubscriptionInfoForSimSlotIndex",
                "getActiveSubscriptionInfoList",
                "getAccessibleSubscriptionInfoList",
                "getAvailableSubscriptionInfoList",
                "getOpportunisticSubscriptions",
                "getSubscriptionsInGroup",
                "getSubscriptionInfoListAssociatedWithUser",
                "getPhoneNumber",
                "getPhoneNumberFromFirstAvailableSource",
            ],
        )],
    ),
    // Most apps listen here for calls or for the signal; only listening
    // for the cell towers, which follow the device around, is recorded.
    (
        "com.android.internal.telephony.ITelephonyRegistry",
        &[(
            topic::LOCATION,
            Rule::CellLocationEvents,
            &["listenWithEventList"],
        )],
    ),
    // How much each app sent and received, which Android hands out under
    // the same access as usage statistics.
    (
        "android.net.INetworkStatsSession",
        &[
            (
                topic::USAGE_STATS,
                Rule::Plain,
                &[
                    "getSummaryForAllUid",
                    "getTaggedSummaryForAllUid",
                    "getRelevantUids",
                ],
            ),
            // One uid's history, which apps also ask of their own: after
            // the network template, the uid, then the set, the tag and the
            // fields, and for an interval its start and end.
            (
                topic::USAGE_STATS,
                Rule::AboutUidFromEnd(3 * 4),
                &["getHistoryForUid"],
            ),
            (
                topic::USAGE_STATS,
                Rule::AboutUidFromEnd(3 * 4 + 2 * 8),
                &["getHistoryIntervalForUid"],
            ),
        ],
    ),
    // MediaDrm AIDL HAL (hardware/interfaces/drm/aidl/.../IDrmPlugin.aidl).
    // Only reads of `deviceUniqueId` are recorded.
    (
        DRM_PLUGIN,
        &[(topic::DRM_ID, Rule::DrmDeviceId, &[GET_PROPERTY_BYTE_ARRAY])],
    ),
];

/// Interfaces written in C++, which the device can't be asked about: their
/// codes are taken from the Android sources, where these have not moved
/// since the interface was introduced. (interface, method, code, rule).
const FIXED: &[(&str, &str, u32, Rule)] = &[
    // The first step of listening to any sensor
    // (frameworks/native/libs/sensor/ISensorServer.cpp).
    (
        "android.gui.SensorServer",
        "createSensorEventConnection",
        2,
        Rule::Plain,
    ),
    // frameworks/native/libs/sensor/ISensorEventConnection.cpp, the same
    // from Android 11 to 16.
    (CONNECTION, ENABLE_DISABLE, 2, Rule::Sensor),
    (CONNECTION, SET_EVENT_RATE, 3, Rule::Sensor),
    // Frozen v1 VINTF AIDL transaction code
    // (hardware/interfaces/drm/aidl/aidl_api/android.hardware.drm/1/.../IDrmPlugin.aidl).
    (DRM_PLUGIN, GET_PROPERTY_BYTE_ARRAY, 11, Rule::DrmDeviceId),
];

/// The one call watched although it carries no interface name: closing a
/// sensor connection sends an empty parcel. The kernel side reports such
/// calls by code alone (`BINDER_UNNAMED_KEY`), and `sensors` keeps only
/// those that went to a connection it knows.
const UNNAMED: (&str, &str, u32, Rule) = (CONNECTION, DESTROY, 6, Rule::Sensor);

/// Every content provider is called through this one interface; what is
/// wanted from it is the reads of system settings, which go to the settings
/// provider as `call("GET_<table>", "<name>")`. Its codes are constants of
/// the interface itself, which the catalog program prints by their name.
const CONTENT_PROVIDER: &str = "android.content.IContentProvider";

/// Prefix of a stored settings read.
pub const SETTING_SCHEME: &str = "setting:";

/// (table, name, topic) of the settings that identify the device or tell
/// whether it is being debugged.
const SETTINGS: &[(&str, &str, &str)] = &[
    ("secure", "android_id", topic::ANDROID_ID),
    ("secure", "bluetooth_name", topic::DEVICE_NAME),
    ("secure", "bluetooth_address", topic::MAC_ADDRESS),
    ("global", "device_name", topic::DEVICE_NAME),
    ("global", "adb_enabled", topic::DEBUGGING),
    ("secure", "adb_enabled", topic::DEBUGGING),
    ("system", "adb_enabled", topic::DEBUGGING),
    ("global", "adb_wifi_enabled", topic::DEBUGGING),
    ("global", "development_settings_enabled", topic::DEBUGGING),
    ("secure", "development_settings_enabled", topic::DEBUGGING),
    ("system", "development_settings_enabled", topic::DEBUGGING),
    ("secure", "default_input_method", topic::ENABLED_SERVICES),
    (
        "secure",
        "default_device_input_method",
        topic::ENABLED_SERVICES,
    ),
];

/// Packages the framework itself looks up inside every app's process: the
/// platform package for its resources, and the WebView implementation when
/// an app first shows a web page. Asking about these says nothing about the
/// app.
const FRAMEWORK_LOOKUPS: &[&str] = &[
    "android",
    "com.google.android.webview",
    "com.android.webview",
];

/// Apps that only a rooted or modified device has: root managers, tools
/// that hide root from other apps, and hooking frameworks. An app asking
/// whether one of these is installed is checking the device for root, which
/// says more than that it looked at the installed apps. Only fixed package
/// names can be listed; Magisk can be installed under a random one.
const ROOT_APPS: &[&str] = &[
    // Root managers.
    "com.topjohnwu.magisk",
    "io.github.huskydg.magisk",
    "io.github.vvb2060.magisk",
    "me.weishu.kernelsu",
    "me.bmax.apatch",
    "eu.chainfire.supersu",
    "com.koushikdutta.superuser",
    "com.noshufou.android.su",
    "com.noshufou.android.su.elite",
    "com.thirdparty.superuser",
    "com.yellowes.su",
    "me.phh.superuser",
    "com.kingroot.kinguser",
    "com.kingo.root",
    "com.smedialink.oneclickroot",
    "com.zhiqupk.root.global",
    "com.alephzain.framaroot",
    // Tools that hide root.
    "com.devadvance.rootcloak",
    "com.devadvance.rootcloakplus",
    "com.amphoras.hidemyroot",
    "com.amphoras.hidemyrootadfree",
    "com.formyhm.hideroot",
    "com.formyhm.hiderootPremium",
    "com.zachspong.temprootremovejb",
    "com.ramdroid.appquarantine",
    "com.tsng.hidemyapplist",
    // Hooking frameworks.
    "de.robv.android.xposed.installer",
    "org.meowcat.edxposed.manager",
    "org.lsposed.manager",
    "com.saurik.substrate",
    // Need root to work.
    "stericson.busybox",
    "com.chelpus.lackypatch",
    "com.dimonvideo.luckypatcher",
];

/// Put before the package name in a stored call about a package that was
/// not installed at the time: `.../getPackageInfo#!com.example`. Package
/// names cannot hold it.
const ABSENT: char = '!';

/// The package a stored call asked about, if it names one.
pub fn asked_package(subject: &str) -> Option<&str> {
    subject
        .strip_prefix(SCHEME)?
        .split_once('#')
        .map(|(_, package)| package)
}

/// As [`asked_package`], also for one that was not installed as far as the
/// daemon knew.
pub fn looked_up_package(subject: &str) -> Option<&str> {
    asked_package(subject).map(|package| package.strip_prefix(ABSENT).unwrap_or(package))
}

/// A stored call about a package, marked as asking about one that is not
/// installed.
pub fn mark_absent(subject: &str) -> Option<String> {
    let (call, package) = subject.split_once('#')?;
    Some(format!("{call}#{ABSENT}{package}"))
}

/// The interfaces to ask the device about.
pub fn interfaces() -> impl Iterator<Item = &'static str> {
    WATCHED.iter().map(|(interface, _)| *interface)
}

fn topic_of_method(interface: &str, method: &str) -> Option<&'static str> {
    let (_, groups) = WATCHED.iter().find(|(name, _)| *name == interface)?;
    groups
        .iter()
        .find(|(_, _, methods)| methods.contains(&method))
        .map(|(topic, ..)| *topic)
}

/// The static spelling of the watched method `method` of `WATCHED[id]`, and
/// its rule. `None` if the method is not watched.
fn watched_method(id: usize, method: &str) -> Option<(&'static str, Rule)> {
    WATCHED.get(id)?.1.iter().find_map(|(_, rule, methods)| {
        methods
            .iter()
            .find(|name| **name == method)
            .map(|name| (*name, *rule))
    })
}

/// What a stored call reveals. `None` if `subject` is not a watched call.
pub fn topic_of(subject: &str) -> Option<&'static str> {
    if let Some(setting) = subject.strip_prefix(SETTING_SCHEME) {
        let (table, name) = setting.split_once('/')?;
        return SETTINGS
            .iter()
            .find(|(t, n, _)| *t == table && *n == name)
            .map(|(.., topic)| *topic);
    }
    let call = subject.strip_prefix(SCHEME)?;
    let (call, package) = call
        .split_once('#')
        .map_or((call, None), |(call, package)| (call, Some(package)));
    let call = call.split_once(SENSOR_MARK).map_or(call, |(call, _)| call);
    let (interface, method) = call.rsplit_once('/')?;
    let topic = topic_of_method(interface, method)?;
    let Some(package) = package.filter(|_| topic == topic::INSTALLED_APPS) else {
        return Some(topic);
    };
    let (absent, package) = match package.strip_prefix(ABSENT) {
        Some(package) => (true, package),
        None => (false, package),
    };
    Some(if ROOT_APPS.contains(&package) {
        topic::ROOT_CHECK
    } else if absent {
        // An app has no reason to ask about one that isn't there, unless it
        // is going down a list to see which of them the device has.
        topic::APP_PROBE
    } else {
        topic
    })
}

/// The map key the kernel side computes for an interface name, or `None`
/// for a name too short or too long to be watched (see `bb_common`).
pub fn key(interface: &str) -> Option<BinderKey> {
    let units: Vec<u16> = interface.encode_utf16().collect();
    let len = u32::try_from(units.len()).ok()?;
    if !(BINDER_MIN_NAME..=BINDER_MAX_NAME).contains(&len) {
        return None;
    }
    let bytes: Vec<u8> = units.iter().flat_map(|unit| unit.to_le_bytes()).collect();
    let mut key = [0u8; BINDER_KEY_LEN];
    key[..4].copy_from_slice(&len.to_ne_bytes());
    key[4..4 + BINDER_KEY_HEAD].copy_from_slice(&bytes[..BINDER_KEY_HEAD]);
    key[4 + BINDER_KEY_HEAD..].copy_from_slice(&bytes[bytes.len() - BINDER_KEY_TAIL..]);
    Some(key)
}

/// The watched methods this device has, by transaction code.
#[derive(Default)]
pub struct Catalog {
    /// (index into `WATCHED`, code) -> method name and rule.
    methods: HashMap<(u32, u32), (&'static str, Rule)>,
    /// The one call watched by code alone, if its interface is watched:
    /// (index into `WATCHED`, code).
    unnamed: Option<(u32, u32)>,
    /// How many of them the device reported, as opposed to `FIXED`.
    reflected: usize,
}

impl Catalog {
    /// From the output of the app's `BinderCatalog`: one line per method of
    /// each interface, `<interface>\t<code>\t<method>`.
    pub fn parse(output: &str) -> Self {
        let mut methods = HashMap::new();
        for line in output.lines() {
            let mut fields = line.split('\t');
            let (Some(interface), Some(code), Some(method)) =
                (fields.next(), fields.next(), fields.next())
            else {
                continue;
            };
            let Some(id) = WATCHED.iter().position(|(name, _)| *name == interface) else {
                continue;
            };
            let Ok(code) = code.parse::<u32>() else {
                continue;
            };
            if let Some(watched) = watched_method(id, method)
                && code < BINDER_CODES
            {
                methods.insert((id as u32, code), watched);
            }
        }
        let reflected = methods.len();
        for (interface, method, code, rule) in FIXED {
            if let Some(id) = WATCHED.iter().position(|(name, _)| name == interface) {
                methods.insert((id as u32, *code), (*method, *rule));
            }
        }
        let (interface, method, code, rule) = UNNAMED;
        let unnamed = WATCHED
            .iter()
            .position(|(name, _)| *name == interface)
            .map(|id| (id as u32, code));
        if let Some(key) = unnamed {
            methods.insert(key, (method, rule));
        }
        Self {
            methods,
            unnamed,
            reflected,
        }
    }

    pub fn len(&self) -> usize {
        self.methods.len()
    }

    /// What to put in the kernel side's map.
    pub fn map_entries(&self) -> Vec<(BinderKey, BinderValue)> {
        let mut values: HashMap<u32, BinderValue> = HashMap::new();
        for (id, code) in self
            .methods
            .keys()
            .filter(|method| Some(**method) != self.unnamed)
        {
            values
                .entry(*id)
                .or_insert_with(|| map_value(*id, wakes(*id), skips_args(*id)))
                [1 + (*code / 64) as usize] |= 1 << (*code % 64);
        }
        let mut entries: Vec<(BinderKey, BinderValue)> = values
            .into_iter()
            .filter_map(|(id, value)| Some((key(WATCHED.get(id as usize)?.0)?, value)))
            .collect();
        if let Some((id, code)) = self.unnamed {
            let mut value = map_value(id, false, true);
            value[1 + (code / 64) as usize] |= 1 << (code % 64);
            entries.push((BINDER_UNNAMED_KEY, value));
        }
        entries
    }

    /// A clipboard metadata check, aggregated outside ordinary service calls.
    pub fn clipboard_probe(&self, interface: u32, code: u32) -> Option<ClipboardProbeKind> {
        let &(method, rule) = self.methods.get(&(interface, code))?;
        if rule != Rule::ClipboardProbe {
            return None;
        }
        match method {
            "hasPrimaryClip" => Some(ClipboardProbeKind::HasClip),
            "hasClipboardText" => Some(ClipboardProbeKind::HasText),
            "getPrimaryClipDescription" => Some(ClipboardProbeKind::Description),
            _ => None,
        }
    }

    /// A call to a sensor connection, which `sensors` keeps track of rather
    /// than it being stored as it is. `None` for any other call, or one whose
    /// arguments can't be read.
    pub fn sensor_request(&self, interface: u32, code: u32, args: &[u8]) -> Option<SensorRequest> {
        let &(method, rule) = self.methods.get(&(interface, code))?;
        if rule != Rule::Sensor {
            return None;
        }
        arguments::sensor_request(method, args)
    }

    /// What to store for a call reported by the kernel side. `args` is the
    /// start of the call's arguments; `own_uids` and `own_packages` are the
    /// caller's: its process's uid and, for an isolated process, also its
    /// app's. `None` for a call that isn't watched or that is about the
    /// caller.
    pub fn subject(
        &self,
        interface: u32,
        code: u32,
        args: &[u8],
        own_uids: &[u32],
        own_packages: &[String],
    ) -> Option<String> {
        let &(method, rule) = self.methods.get(&(interface, code))?;
        let name = WATCHED.get(interface as usize)?.0;
        let call = || format!("{SCHEME}{name}/{method}");
        match rule {
            Rule::Plain => Some(call()),
            Rule::AboutUid => not_about_own_uid(arguments::uid_argument(args), own_uids).then(call),
            Rule::AboutUidFromEnd(after) => {
                let asked = arguments::trailing_uid_argument(args, after);
                not_about_own_uid(asked, own_uids).then(call)
            }
            Rule::AboutPackage => about_a_package(call(), args, own_packages),
            Rule::SettingRead => arguments::setting_read(args),
            Rule::Sensor => None,
            Rule::CellLocationEvents => arguments::listens_to_cell_location(args).then(call),
            Rule::DrmDeviceId => arguments::is_drm_device_id(args).then(call),
            Rule::ClipboardProbe => None,
        }
    }
}

/// Whether a call about the uid `asked` is kept: unless it is one of the
/// caller's own. A uid that can't be read may be another app's.
fn not_about_own_uid(asked: Option<u32>, own_uids: &[u32]) -> bool {
    !asked.is_some_and(|uid| own_uids.contains(&uid))
}

/// `call` with the package it asked about, or as it is if the name can't
/// be read. `None` for the caller itself and for `FRAMEWORK_LOOKUPS`.
fn about_a_package(mut call: String, args: &[u8], own_packages: &[String]) -> Option<String> {
    let Some(package) = arguments::package_argument(args) else {
        return Some(call);
    };
    if own_packages.contains(&package) || FRAMEWORK_LOOKUPS.contains(&package.as_str()) {
        return None;
    }
    call.push('#');
    call.push_str(&package);
    Some(call)
}

/// A map value for the interface `id`, with no code watched yet.
/// Whether calls to the interface `id` wake the daemon at once.
fn wakes(id: u32) -> bool {
    WATCHED
        .get(id as usize)
        .is_some_and(|(name, _)| *name == CONNECTION)
}

/// Whether no watched method of `id` needs parcel arguments.
fn skips_args(id: u32) -> bool {
    WATCHED.get(id as usize).is_some_and(|(_, groups)| {
        groups
            .iter()
            .all(|(_, rule, _)| matches!(rule, Rule::Plain | Rule::ClipboardProbe))
    })
}

/// Calls to the sensor connection wake the daemon at once (`BINDER_WAKE`):
/// turning a sensor on starts a session, whose process is then checked
/// while it runs. Closing a connection, the call without a name, need not.
fn map_value(id: u32, wake: bool, no_args: bool) -> BinderValue {
    let mut value = [0u64; BINDER_VALUE_WORDS];
    value[0] = u64::from(id);
    if wake {
        value[0] |= BINDER_WAKE;
    }
    if no_args {
        value[0] |= BINDER_NO_ARGS;
    }
    value
}

// ---- asking the device ------------------------------------------------------

/// Read the device's transaction codes through the shared framework helper.
pub async fn load(
    bridge: &crate::helper::Bridge,
    wait: std::time::Duration,
) -> anyhow::Result<Catalog> {
    let catalog = Catalog::parse(&bridge.load_catalog(interfaces(), wait).await?);
    anyhow::ensure!(
        catalog.reflected > 0,
        "the catalog program found none of the watched methods"
    );
    Ok(catalog)
}

#[cfg(test)]
mod test_parcels;
#[cfg(test)]
mod tests;
