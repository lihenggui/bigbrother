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

//! Selected contacts are an expiring view in the provider. The provider and the
//! resident helper can disappear independently without changing Android grants.

use std::{
    collections::{BTreeMap, BTreeSet},
    time::{Duration, Instant},
};

use super::{Effect, Entry, Resumed, Sandbox, Status, items::Settings};
use crate::{
    helper::Bridge,
    packages::user_of,
    sandbox_item::{Item, Mode},
};

// Three opportunities to renew before expiry. Neither clock runs during suspend.
const RENEW: Duration = Duration::from_secs(10);
const RETRY: Duration = Duration::from_secs(2);
const LEASE: Duration = Duration::from_secs(30);
const MAX_APPS: usize = 128;

pub(super) fn require_capacity(
    writer: &crate::store::SandboxStore,
    uid: u32,
) -> anyhow::Result<()> {
    // Reserve capacity for disabled entries so re-enabling cannot displace another app.
    let others = writer
        .sandbox_entries()?
        .into_iter()
        .filter(|e| {
            e.uid != uid
                && matches!(
                    Settings::parse(&e.settings).get(Item::Contacts),
                    Some(Mode::SelectedContacts(_))
                )
        })
        .count();
    anyhow::ensure!(others < MAX_APPS, "too many apps with selected contacts");
    Ok(())
}

type Exchange = dyn Fn(&[String], bool) -> Option<BTreeSet<u32>> + Send;

pub(crate) struct Contacts {
    exchange: Box<Exchange>,
    rules: BTreeMap<u32, String>,
    next: Option<Instant>,
    wait_for_deny: bool,
    clear_until: Option<Instant>,
}

impl Contacts {
    pub(crate) fn new(bridge: Bridge) -> Self {
        Self {
            exchange: Box::new(move |rows, publish| bridge.contact_scopes(rows, publish)),
            rules: BTreeMap::new(),
            next: None,
            wait_for_deny: false,
            clear_until: None,
        }
    }

    fn rule(entry: &Entry, items: &Settings) -> Option<String> {
        let mode = items.mode(Item::Contacts);
        if user_of(entry.uid) != 0 || !matches!(mode, Mode::SelectedContacts(_)) {
            return None;
        }
        Some(format!(
            "{} {} {} {mode}",
            entry.uid, entry.package, entry.install_id
        ))
    }

    fn replace(&mut self, uid: u32, rule: Option<String>) {
        if self.rules.get(&uid) == rule.as_ref() {
            return;
        }
        match rule {
            Some(rule) => {
                self.rules.insert(uid, rule);
            }
            None => {
                self.rules.remove(&uid);
            }
        }
        self.renew_contacts();
    }

    fn send(&self, publish: bool) -> Option<BTreeSet<u32>> {
        (self.exchange)(
            &self
                .rules
                .values()
                .take(MAX_APPS)
                .cloned()
                .collect::<Vec<_>>(),
            publish,
        )
    }
}

impl Effect for Contacts {
    fn name(&self) -> &'static str {
        "contact selection"
    }

    fn prepare_change(
        &mut self,
        _: &mut Entry,
        before: Option<&Settings>,
        after: Option<&Settings>,
    ) -> anyhow::Result<Option<String>> {
        // Delay removal on the forward transition only. On rollback no finish_change
        // may follow, so the reversed update has to restore the previous view at once.
        self.wait_for_deny = before
            .is_some_and(|s| matches!(s.mode(Item::Contacts), Mode::SelectedContacts(_)))
            && after.is_some_and(|s| s.mode(Item::Contacts) == Mode::On);
        Ok(None)
    }

    fn enable(&mut self, entry: &mut Entry, _: &[String], items: &Settings) -> anyhow::Result<()> {
        self.replace(entry.uid, Self::rule(entry, items));
        Ok(())
    }

    fn update(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        _: &Settings,
        after: &Settings,
    ) -> anyhow::Result<()> {
        // Keep the old view until AppOps has taken over when switching to deny.
        if !std::mem::take(&mut self.wait_for_deny) {
            self.enable(entry, packages, after)?;
        }
        Ok(())
    }

    fn disable(&mut self, entry: &mut Entry, _: &[String], _: &Settings) -> anyhow::Result<()> {
        self.forget(entry.uid);
        Ok(())
    }

    fn finish_change(&mut self, entry: &Entry, items: Option<&Settings>) {
        self.replace(entry.uid, items.and_then(|items| Self::rule(entry, items)));
    }

    fn resume(&mut self, apps: &[Resumed]) {
        self.rules = apps
            .iter()
            .filter_map(|a| Some((a.entry.uid, Self::rule(&a.entry, &a.items)?)))
            .collect();
        if !self.rules.is_empty() {
            self.renew_contacts();
        }
    }

    fn forget(&mut self, uid: u32) {
        self.replace(uid, None);
    }

    fn contacts_renewal(&self) -> Option<Instant> {
        self.next
    }

    fn renew_contacts(&mut self) {
        // A missing helper or hook is reported by a fresh probe below. Never
        // turn it into a persistent denial or a reason to stop an application.
        let now = Instant::now();
        let acknowledged = self.send(true).is_some();
        self.next = if !self.rules.is_empty() {
            self.clear_until = Some(now + LEASE);
            Some(now + if acknowledged { RENEW } else { RETRY })
        } else if !acknowledged && self.clear_until.is_some_and(|end| now < end) {
            Some(now + RETRY)
        } else {
            self.clear_until = None;
            None
        };
    }

    fn report(&self, status: &mut Status) {
        if self.rules.is_empty() {
            return;
        }
        if let Some(uids) = self.send(false) {
            status.contacts_uids = uids;
        } else {
            status.contacts_unknown = true;
        }
    }
}

impl Sandbox {
    pub fn next_contacts_renewal(&self) -> Option<Instant> {
        self.effects
            .iter()
            .filter_map(|effect| effect.contacts_renewal())
            .min()
    }

    pub fn refresh_contacts(&mut self) {
        if let Some(due) = self.next_contacts_renewal() {
            self.renew_contacts(due);
        }
    }

    pub fn renew_contacts(&mut self, now: Instant) {
        for effect in &mut self.effects {
            if effect.contacts_renewal().is_some_and(|due| due <= now) {
                effect.renew_contacts();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sandbox::tests::Fixture;
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };

    #[test]
    fn rolls_back_a_selection_when_a_later_effect_fails() {
        use crate::{
            sandbox::tests::Recorder,
            test_sync::{Rc, RefCell},
        };
        let mut f = Fixture::new("contacts-rollback");
        let log = Rc::new(RefCell::new(Vec::new()));
        let mut failing = Recorder::new("later", &log);
        failing.fail_update = true;
        let mut contacts = Contacts::new(Bridge::new());
        let history = Arc::new(std::sync::Mutex::new(Vec::new()));
        let calls = history.clone();
        contacts.exchange = Box::new(move |rows, publish| {
            assert!(publish);
            calls.lock().unwrap().push(rows.len());
            Some(BTreeSet::new())
        });
        let mut sandbox = f.sandbox_with(vec![Box::new(contacts), failing]);
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
            .unwrap();
        let change = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
        assert!(
            sandbox
                .configure(&f.writer, &mut f.packages, "com.app", 0, &change)
                .is_err()
        );
        assert!(sandbox.next_contacts_renewal().is_none());
        assert_eq!(*history.lock().unwrap(), [1, 0]);
        assert_eq!(f.writer.sandbox_entry(10100).unwrap().unwrap().settings, "");
    }

    #[test]
    fn renews_only_selected_installations_and_never_reuses_an_old_readback() {
        let mut f = Fixture::new("contacts-renew");
        let writes = Arc::new(AtomicUsize::new(0));
        let sent = writes.clone();
        let mut contacts = Contacts::new(Bridge::new());
        contacts.exchange = Box::new(move |rows, publish| {
            if publish {
                sent.fetch_add(1, Ordering::Relaxed);
            }
            if sent.load(Ordering::Relaxed) == 4 {
                assert!(rows.is_empty());
                Some(BTreeSet::new())
            } else if sent.load(Ordering::Relaxed) == 1 {
                assert_eq!(rows.len(), 1);
                Some(BTreeSet::from([10100]))
            } else {
                None
            }
        });
        let mut sandbox = f.sandbox_with(vec![Box::new(contacts)]);
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
            .unwrap();
        assert_eq!(writes.load(Ordering::Relaxed), 0);
        let change = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
        sandbox
            .configure(&f.writer, &mut f.packages, "com.app", 0, &change)
            .unwrap();
        sandbox
            .configure(&f.writer, &mut f.packages, "com.app", 0, &change)
            .unwrap();
        assert_eq!(writes.load(Ordering::Relaxed), 1);
        assert!(sandbox.status().contacts_uids.contains(&10100));
        sandbox.renew_contacts(sandbox.next_contacts_renewal().unwrap());
        assert!(sandbox.status().contacts_uids.is_empty());
        assert!(sandbox.status().contacts_unknown);
        sandbox
            .disable(&f.writer, &mut f.packages, "com.app", 0)
            .unwrap();
        assert_eq!(writes.load(Ordering::Relaxed), 3);
        assert!(sandbox.next_contacts_renewal().is_some());
        sandbox.refresh_contacts();
        sandbox.refresh_contacts();
        assert_eq!(writes.load(Ordering::Relaxed), 4);
        assert!(sandbox.next_contacts_renewal().is_none());
    }
}
