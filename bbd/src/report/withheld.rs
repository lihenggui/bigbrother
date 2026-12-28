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
//! Which requests got nothing because the app's isolation was in force.
//!
//! Only what an item is sure to keep from an app counts. A request that came
//! before the item was seen in force, in the same second, or in a mode that
//! gives the app some of the data, counts as any other, and so does one that
//! is known to have been answered with data.

use std::collections::{HashMap, HashSet};

use rusqlite::{
    Connection,
    functions::{Aggregate, Context, FunctionFlags},
};

use crate::{
    binder::looked_up_package,
    record::{Category, MODE_VIA_PROVIDER, Mode},
    sandbox_item::{FILES_HELD, Item, VISIBLE_HELD},
    sandbox_recent::CLIPBOARD_WRITES,
    store::Reader,
    topic,
};

/// A set of items, as bits.
pub(super) type Items = u16;

const FILES: Items = 1;
const MEDIA: Items = 1 << 1;
const CONTACTS: Items = 1 << 2;
const MESSAGES: Items = 1 << 3;
const CALENDAR: Items = 1 << 4;
const ACCOUNTS: Items = 1 << 5;
const CLIPBOARD: Items = 1 << 6;
const LOCATION: Items = 1 << 7;
const CAMERA: Items = 1 << 8;
const MICROPHONE: Items = 1 << 9;
const DEVICE_IDS: Items = 1 << 10;
const INSTALLED_APPS: Items = 1 << 11;
const NEARBY_DEVICES: Items = 1 << 12;

const NAMES: [(Items, &str); 13] = [
    (FILES, FILES_HELD),
    (MEDIA, Item::Storage.name()),
    (CONTACTS, Item::Contacts.name()),
    (MESSAGES, Item::Messages.name()),
    (CALENDAR, Item::Calendar.name()),
    (ACCOUNTS, Item::Accounts.name()),
    (CLIPBOARD, Item::Clipboard.name()),
    (LOCATION, Item::Location.name()),
    (CAMERA, Item::Camera.name()),
    (MICROPHONE, Item::Microphone.name()),
    (DEVICE_IDS, Item::DeviceIds.name()),
    (INSTALLED_APPS, Item::InstalledApps.name()),
    (NEARBY_DEVICES, Item::NearbyDevices.name()),
];

/// The media library's collections, empty for an app whose storage is isolated.
const MEDIA_LIBRARY: &str = "content://media/";

/// The items that keep from an app what a record is about: none (`Some(0)`)
/// where no item is sure to. `None` for a record of something that gets the
/// app no data. What an app finds out by running a program or reading a file
/// of the system is not kept from it by the items here.
fn items_of(cat: Category, path: &str, topic: Option<&str>, mode: Mode) -> Option<Items> {
    Some(match (cat, topic) {
        // A file that a provider opened for the app was chosen for it.
        (Category::Storage | Category::Provider, _) if mode & MODE_VIA_PROVIDER != 0 => 0,
        (Category::Storage, _) => FILES,
        (Category::Provider, _) if path.starts_with(MEDIA_LIBRARY) => MEDIA,
        (Category::Personal | Category::Service | Category::Permission, Some(topic)) => {
            if CLIPBOARD_WRITES.contains(&path) {
                return None;
            }
            items_of_topic(topic)
        }
        _ => 0,
    })
}

fn items_of_topic(topic: &str) -> Items {
    match topic {
        topic::CONTACTS => CONTACTS,
        topic::MESSAGES | topic::CALL_LOG => MESSAGES,
        topic::CALENDAR => CALENDAR,
        topic::ACCOUNTS => ACCOUNTS,
        topic::CLIPBOARD => CLIPBOARD,
        topic::LOCATION | topic::WIFI_INFO => LOCATION,
        topic::CAMERA => CAMERA,
        topic::MICROPHONE => MICROPHONE,
        topic::ANDROID_ID | topic::PHONE_IDENTITY => DEVICE_IDS,
        topic::INSTALLED_APPS | topic::APP_PROBE | topic::USAGE_STATS => INSTALLED_APPS,
        topic::NEARBY_DEVICES => NEARBY_DEVICES,
        _ => 0,
    }
}

/// Accesses of one app that are recorded as one.
#[derive(Clone, Copy)]
pub(super) struct Accesses {
    pub uid: u32,
    pub cat: Category,
    pub ok: i64,
    /// Most entries one of them returned, or -1 if not known how many.
    pub items: i64,
    pub first_ts: i64,
    pub last_ts: i64,
}

impl Accesses {
    /// The system says that the permission was used, or the query returned
    /// something. Whatever should have been in force was not.
    fn answered(&self) -> bool {
        self.ok > 0 && (self.cat == Category::Permission || self.items != 0)
    }
}

/// What was in force during each of the requests of one kind. Those that
/// succeeded tell whether it was kept from the app, and only without any do
/// the refused ones.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct Held {
    succeeded: Option<Items>,
    refused: Option<Items>,
}

impl Held {
    pub(super) fn add(&mut self, items: Items, succeeded: bool) {
        let all = if succeeded {
            &mut self.succeeded
        } else {
            &mut self.refused
        };
        *all = Some(all.unwrap_or(Items::MAX) & items);
    }

    /// Whether one of `items` kept the data from the app every time.
    pub(super) fn by(self, items: Items) -> bool {
        self.succeeded.or(self.refused).unwrap_or_default() & items != 0
    }
}

/// Whether the requests of one kind got nothing, by the rule of [`Held`].
#[derive(Clone, Copy, Debug, Default)]
pub(super) struct Requests {
    succeeded: Option<bool>,
    refused: Option<bool>,
}

impl Requests {
    pub(super) fn add(&mut self, withheld: bool, succeeded: bool) {
        let all = if succeeded {
            &mut self.succeeded
        } else {
            &mut self.refused
        };
        *all = Some(all.unwrap_or(true) && withheld);
    }

    pub(super) fn withheld(self) -> bool {
        self.succeeded.or(self.refused).unwrap_or_default()
    }
}

/// `held(uid, cat, ok, items, first_ts, last_ts)`: [`HeldRows`] of the rows of a group.
const HELD_COLUMN: &str =
    "held(access.uid, access.cat, access.ok, access.items, access.first_ts, access.last_ts)";

/// For each item, when one of the requests a group of rows is about last came
/// while it was in force, when one last got through without it, and whether
/// one was refused without it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct HeldRows {
    with: [i64; NAMES.len()],
    without: [i64; NAMES.len()],
    /// The items without which a request was refused.
    refused_without: Items,
    succeeded: bool,
}

/// What isolation did to the requests of a group of rows.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct Kept {
    /// The app got nothing, any of the times.
    pub every: bool,
    /// If it got nothing some of the times: when it last got something.
    pub got: Option<i64>,
    /// When it last got nothing for being isolated.
    pub last: Option<i64>,
}

impl HeldRows {
    /// Adds a row of accesses from `first_ts` to `last_ts`. Those of an item
    /// that came into force in between are known to have got through at the
    /// first.
    fn add(&mut self, in_force: &InForce, row: &Accesses) {
        let at_last = in_force.during(&Accesses {
            first_ts: row.last_ts,
            ..*row
        });
        let all_along = in_force.during(row);
        for (last, (item, _)) in self.with.iter_mut().zip(NAMES) {
            if at_last & item != 0 {
                *last = row.last_ts.max(*last);
            }
        }
        if row.ok == 0 {
            self.refused_without |= !all_along;
            return;
        }
        self.succeeded = true;
        for (last, (item, _)) in self.without.iter_mut().zip(NAMES) {
            if at_last & item == 0 {
                *last = row.last_ts.max(*last);
            } else if all_along & item == 0 {
                *last = row.first_ts.max(*last);
            }
        }
    }

    /// What `item` did to the requests.
    pub(super) fn by(&self, item: Items) -> Kept {
        let Some(at) = NAMES.iter().position(|&(named, _)| named == item) else {
            return Kept::default();
        };
        let time = |last: i64| Some(last).filter(|&last| last > 0);
        let Some(last) = time(self.with[at]) else {
            return Kept::default();
        };
        let got = time(self.without[at]);
        let refused = !self.succeeded && self.refused_without & item != 0;
        Kept {
            every: got.is_none() && !refused,
            got,
            last: Some(last),
        }
    }

    fn to_blob(self) -> Vec<u8> {
        self.with
            .iter()
            .chain(&self.without)
            .chain(&[i64::from(self.refused_without), i64::from(self.succeeded)])
            .flat_map(|n| n.to_le_bytes())
            .collect()
    }

    pub(super) fn from_blob(blob: &[u8]) -> Option<Self> {
        let (times, flags) = blob.as_chunks().0.split_at_checked(2 * NAMES.len())?;
        let &[refused_without, succeeded] = flags else {
            return None;
        };
        let mut held = Self {
            refused_without: Items::try_from(i64::from_le_bytes(refused_without)).ok()?,
            succeeded: i64::from_le_bytes(succeeded) != 0,
            ..Self::default()
        };
        for (last, bytes) in held.with.iter_mut().chain(&mut held.without).zip(times) {
            *last = i64::from_le_bytes(*bytes);
        }
        Some(held)
    }
}

impl Aggregate<HeldRows, Vec<u8>> for InForce {
    fn init(&self, _: &mut Context<'_>) -> rusqlite::Result<HeldRows> {
        Ok(HeldRows::default())
    }

    fn step(&self, ctx: &mut Context<'_>, held: &mut HeldRows) -> rusqlite::Result<()> {
        let row = Accesses {
            uid: ctx.get(0)?,
            cat: Category::from_code(ctx.get(1)?).unwrap_or(Category::Storage),
            ok: ctx.get(2)?,
            items: ctx.get(3)?,
            first_ts: ctx.get(4)?,
            last_ts: ctx.get(5)?,
        };
        held.add(self, &row);
        Ok(())
    }

    fn finalize(&self, _: &mut Context<'_>, held: Option<HeldRows>) -> rusqlite::Result<Vec<u8>> {
        Ok(held.unwrap_or_default().to_blob())
    }
}

/// When which items were in force for each app.
#[derive(Clone, Debug, Default)]
pub(super) struct InForce {
    spans: HashMap<u32, Vec<(i64, i64, Items)>>,
    /// The apps that each isolated app could see at any time.
    visible: HashMap<u32, HashSet<String>>,
}

impl InForce {
    fn is_empty(&self) -> bool {
        self.spans.is_empty()
    }

    pub(super) fn covers(&self, uid: u32) -> bool {
        self.spans.contains_key(&uid)
    }

    /// The items that keep from an app what a record is about, as
    /// [`items_of`]. None does with an app it could see, whenever that was.
    pub(super) fn items_of(
        &self,
        uid: u32,
        cat: Category,
        path: &str,
        topic: Option<&str>,
        mode: Mode,
    ) -> Option<Items> {
        let items = items_of(cat, path, topic, mode)?;
        let kept = items != INSTALLED_APPS || !self.asks_about_visible(uid, path);
        Some(if kept { items } else { 0 })
    }

    fn asks_about_visible(&self, uid: u32, path: &str) -> bool {
        looked_up_package(path).is_some_and(|app| {
            self.visible
                .get(&uid)
                .is_some_and(|apps| apps.contains(app))
        })
    }

    /// Whether isolation does not keep from an isolated app what a record is
    /// about, although it does keep other data of the same kind.
    pub(super) fn lets_through(&self, uid: u32, path: &str) -> bool {
        self.covers(uid) && (CLIPBOARD_WRITES.contains(&path) || self.asks_about_visible(uid, path))
    }

    /// [`HELD_COLUMN`], unless no app was isolated.
    pub(super) fn column(&self) -> Option<&'static str> {
        (!self.is_empty()).then_some(HELD_COLUMN)
    }

    /// Makes [`HELD_COLUMN`] available to the queries of `conn`.
    pub(super) fn register(&self, conn: &Connection) -> rusqlite::Result<()> {
        if self.is_empty() {
            return Ok(());
        }
        conn.create_aggregate_function(
            "held",
            6,
            FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC,
            self.clone(),
        )
    }

    /// The items in force all the time from the first to the last access.
    /// They may have come into force after an access of the same second, or
    /// ceased to be before one.
    pub(super) fn during(&self, row: &Accesses) -> Items {
        let Some(spans) = self.spans.get(&row.uid).filter(|_| !row.answered()) else {
            return 0;
        };
        spans
            .iter()
            .filter(|&&(started, ended, _)| started < row.first_ts && row.last_ts < ended)
            .fold(0, |items, span| items | span.2)
    }

    pub(super) fn of(reader: &Reader) -> Self {
        let mut spans: HashMap<u32, Vec<(i64, i64, Items)>> = HashMap::new();
        let mut visible: HashMap<u32, HashSet<String>> = HashMap::new();
        for span in reader.held() {
            for app in span
                .items
                .iter()
                .filter_map(|item| item.strip_prefix(VISIBLE_HELD))
            {
                visible.entry(span.uid).or_default().insert(app.to_owned());
            }
            let items = NAMES
                .iter()
                .filter(|(_, name)| span.items.contains(*name))
                .fold(0, |items, (bit, _)| items | bit);
            spans.entry(span.uid).or_default().push((
                span.started,
                span.ended.unwrap_or(i64::MAX),
                items,
            ));
        }
        Self { spans, visible }
    }
}
