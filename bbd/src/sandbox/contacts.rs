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
    packages::{Packages, app_id_of, user_of},
    sandbox_item::{Item, Mode},
};

// Three opportunities to renew before expiry. Neither clock runs during suspend.
const RENEW: Duration = Duration::from_secs(10);
const RETRY: Duration = Duration::from_secs(2);
const LEASE: Duration = Duration::from_secs(30);
const MAX_APPS: usize = 128;

pub(super) fn eligible(uid: u32, packages: &[String]) -> bool {
    user_of(uid) == 0 && packages.len() == 1
}

pub(super) fn require_capacity(
    writer: &crate::store::SandboxStore,
    packages: &Packages,
    global: &Settings,
    adding: Option<u32>,
) -> anyhow::Result<()> {
    // Reserve a slot for disabled entries too. Returning to Jail must not
    // displace another app, whether the selection was inherited or explicit.
    let selected = writer
        .sandbox_entries()?
        .into_iter()
        .filter(|entry| {
            eligible(entry.uid, packages.packages_of(app_id_of(entry.uid)))
                && (Some(entry.uid) == adding
                    || matches!(
                        Settings::parse(&entry.settings)
                            .get(Item::Contacts)
                            .unwrap_or_else(|| global.mode(Item::Contacts)),
                        Mode::SelectedContacts(_)
                    ))
        })
        .count();
    anyhow::ensure!(selected <= MAX_APPS, "too many apps with selected contacts");
    Ok(())
}

#[derive(Clone, PartialEq, Eq)]
struct Rule {
    created: i64,
    row: String,
}

type Rules = BTreeMap<u32, Rule>;
type Exchange = dyn Fn(&[String], bool) -> Option<BTreeSet<u32>> + Send;

pub(crate) struct Contacts {
    exchange: Box<Exchange>,
    rules: Rules,
    batch: Option<Rules>,
    acknowledged: Option<(BTreeSet<u32>, Instant)>,
    next: Option<Instant>,
    wait_for_deny: bool,
    clear_until: Option<Instant>,
}

impl Contacts {
    pub(crate) fn new(bridge: Bridge) -> Self {
        Self {
            exchange: Box::new(move |rows, publish| bridge.contact_scopes(rows, publish)),
            rules: BTreeMap::new(),
            batch: None,
            acknowledged: None,
            next: None,
            wait_for_deny: false,
            clear_until: None,
        }
    }

    fn rule(entry: &Entry, packages: &[String], items: &Settings) -> Option<Rule> {
        let mode = items.mode(Item::Contacts);
        if !eligible(entry.uid, packages) || !matches!(mode, Mode::SelectedContacts(_)) {
            return None;
        }
        Some(Rule {
            created: entry.created,
            row: format!(
                "{} {} {} {mode}",
                entry.uid, entry.package, entry.install_id
            ),
        })
    }

    fn replace(&mut self, uid: u32, rule: Option<Rule>) {
        if self.batch.is_some() || self.rules.get(&uid) == rule.as_ref() {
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

    fn apply_batch(&mut self) {
        if let Some(rules) = self.batch.as_ref()
            && *rules != self.rules
        {
            self.rules.clone_from(rules);
            self.renew_contacts();
        }
    }

    fn send(&self, publish: bool) -> Option<BTreeSet<u32>> {
        // Auto-isolation can add apps after the global list was saved.
        // A newly allocated low UID must not evict an older installation.
        // Excess followers have no acknowledgement and are reported as unmet.
        let mut rules: Vec<_> = self.rules.values().collect();
        if rules.len() > MAX_APPS {
            rules.sort_by_key(|rule| rule.created);
            rules.truncate(MAX_APPS);
        }
        let rows: Vec<_> = rules.into_iter().map(|rule| rule.row.clone()).collect();
        (self.exchange)(&rows, publish)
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

    fn enable(
        &mut self,
        entry: &mut Entry,
        packages: &[String],
        items: &Settings,
    ) -> anyhow::Result<()> {
        self.replace(entry.uid, Self::rule(entry, packages, items));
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
        // Only the pending removal needs finishing. Rebuilding here would
        // bypass the package check made by enable or the global batch.
        if !items.is_some_and(|s| matches!(s.mode(Item::Contacts), Mode::SelectedContacts(_))) {
            self.forget(entry.uid);
        }
    }

    fn begin_updates(&mut self, change: &super::effect::GlobalUpdate) {
        let (before, after) = (change.before, change.after);
        let (from, to) = (before.mode(Item::Contacts), after.mode(Item::Contacts));
        let selecting = matches!(to, Mode::SelectedContacts(_));
        if from == to || !(selecting || matches!(from, Mode::SelectedContacts(_))) {
            return;
        }
        // Publish a complete view before AppOps releases any contact read.
        // Going back to empty lists, keep the view until every denial is in place.
        let rules = crate::sync::read(change.entries)
            .values()
            .filter_map(|entry| {
                Some((
                    entry.uid,
                    Self::rule(
                        entry,
                        change.packages.packages_of(app_id_of(entry.uid)),
                        &super::items_of(entry, after),
                    )?,
                ))
            })
            .collect();
        self.batch = Some(rules);
        if selecting && !matches!(from, Mode::SelectedContacts(_)) {
            self.apply_batch();
        }
    }

    fn publish_updates(&mut self) -> anyhow::Result<()> {
        self.apply_batch();
        Ok(())
    }

    fn end_updates(&mut self) {
        self.batch = None;
    }

    fn resume(&mut self, apps: &[Resumed]) {
        let had_rules = !self.rules.is_empty();
        self.rules = apps
            .iter()
            .filter_map(|a| Some((a.entry.uid, Self::rule(&a.entry, &a.packages, &a.items)?)))
            .collect();
        if had_rules || !self.rules.is_empty() {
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
        // A missing helper or hook is reported as unmet/unknown. Never turn it
        // into a persistent denial or a reason to stop an application.
        let now = Instant::now();
        let active = self.send(true);
        let acknowledged = active.is_some();
        self.acknowledged = if self.rules.is_empty() {
            None
        } else {
            active.map(|uids| (uids, now))
        };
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
        if let Some((uids, at)) = &self.acknowledged
            && at.elapsed() < LEASE
        {
            status.contacts_uids.clone_from(uids);
        } else {
            status.contacts_unknown = true;
        }
    }

    fn report_live(&self, status: &mut Status) {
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
    fn unsupported_followers_never_schedule_publication_on_change_enable_or_restart() {
        let mut f = Fixture::new("contacts-unsupported-batch");
        let effect = || {
            let mut contacts = Contacts::new(Bridge::new());
            contacts.exchange = Box::new(|_, _| panic!("no eligible installation"));
            Box::new(contacts)
        };
        let mut sandbox = f.sandbox_with(vec![effect()]);
        sandbox
            .enable(&f.writer, &mut f.packages, "com.shared.one", 0, 1000)
            .unwrap();
        let global = BTreeMap::from([(Item::Contacts, Mode::parse("selected:").unwrap())]);
        sandbox
            .set_global(&f.writer, &mut f.packages, &global)
            .unwrap();
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 10, 1000)
            .unwrap();
        let change = |mode| BTreeMap::from([(Item::Contacts, mode)]);
        for choice in [Some(Mode::Off), None] {
            sandbox
                .configure(
                    &f.writer,
                    &mut f.packages,
                    "com.shared.one",
                    0,
                    &change(choice),
                )
                .unwrap();
        }
        let mut restarted = f.sandbox_with(vec![effect()]);
        restarted.resume(&f.writer, &mut f.packages);
        assert!(restarted.next_contacts_renewal().is_none());
    }

    #[test]
    fn global_changes_replace_the_whole_view_once_and_restore_it_on_commit_failure() {
        let mut f = Fixture::new("contacts-global-batch");
        std::fs::write(
            f.dir.join("packages.list"),
            "com.app 10100 0 /d x\ncom.second 10101 0 /d x\n",
        )
        .unwrap();
        let history = Arc::new(std::sync::Mutex::new(Vec::new()));
        let calls = history.clone();
        let mut contacts = Contacts::new(Bridge::new());
        contacts.exchange = Box::new(move |rows, publish| {
            let uids: BTreeSet<u32> = rows
                .iter()
                .map(|r| r.split_once(' ').unwrap().0.parse().unwrap())
                .collect();
            if publish {
                calls.lock().unwrap().push(uids.clone());
            }
            Some(uids)
        });
        let mut sandbox = f.sandbox_with(vec![Box::new(contacts)]);
        for name in ["com.app", "com.second"] {
            sandbox
                .enable(&f.writer, &mut f.packages, name, 0, 1000)
                .unwrap();
        }
        let global = |value| BTreeMap::from([(Item::Contacts, Mode::parse(value).unwrap())]);
        sandbox
            .set_global(&f.writer, &mut f.packages, &global("selected:"))
            .unwrap();
        let both = BTreeSet::from([10100, 10101]);
        assert_eq!(sandbox.status().contacts_uids, both);
        assert_eq!(*history.lock().unwrap(), [both]);
        sandbox
            .configure(
                &f.writer,
                &mut f.packages,
                "com.second",
                0,
                &BTreeMap::from([(Item::Contacts, Some(Mode::On))]),
            )
            .unwrap();
        let one = BTreeSet::from([10100]);
        assert_eq!(sandbox.status().contacts_uids, one);
        history.lock().unwrap().clear();
        let _fault = crate::sandbox::tests::reject_global_commit(&f);
        assert!(
            sandbox
                .set_global(&f.writer, &mut f.packages, &global("on"))
                .is_err()
        );
        assert_eq!(sandbox.status().contacts_uids, one);
        assert_eq!(*history.lock().unwrap(), [BTreeSet::new(), one]);
        assert_eq!(f.writer.sandbox_global().unwrap(), "contacts=selected:");
    }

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

    #[test]
    fn cached_report_uses_last_renewal_without_probing_the_provider() {
        let mut f = Fixture::new("contacts-cached-report");
        let probes = Arc::new(AtomicUsize::new(0));
        let calls = probes.clone();
        let mut contacts = Contacts::new(Bridge::new());
        contacts.exchange = Box::new(move |rows, publish| {
            if !publish {
                calls.fetch_add(1, Ordering::Relaxed);
            }
            let uids: BTreeSet<u32> = rows
                .iter()
                .map(|r| r.split_once(' ').unwrap().0.parse().unwrap())
                .collect();
            Some(uids)
        });
        let mut sandbox = f.sandbox_with(vec![Box::new(contacts)]);
        sandbox
            .enable(&f.writer, &mut f.packages, "com.app", 0, 1000)
            .unwrap();
        let change = BTreeMap::from([(Item::Contacts, Mode::parse("selected:"))]);
        sandbox
            .configure(&f.writer, &mut f.packages, "com.app", 0, &change)
            .unwrap();

        let cached = sandbox.status_cached();
        assert!(cached.contacts_uids.contains(&10100));
        assert!(!cached.contacts_unknown);
        assert_eq!(probes.load(Ordering::Relaxed), 0);

        let live = sandbox.status();
        assert!(live.contacts_uids.contains(&10100));
        assert_eq!(probes.load(Ordering::Relaxed), 1);
    }
}
