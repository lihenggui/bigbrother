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

//! Admission failures stay visible until a later launch verifies the mounts.
//!
//! Rapid retries immediately after a failure are refused during a short
//! backoff cooldown so crashing services do not thrash the mount worker. Once
//! the cooldown expires (or an external event calls [`AdmissionHealth::recover`]),
//! the next launch automatically retries mounting so transient failures heal on
//! their own.

use std::{
    sync::{Arc, atomic::Ordering},
    time::{Duration, Instant},
};

use super::{Gated, Shared, required};
use crate::{
    sandbox::{
        Entry, Status,
        items::{Mounts, Part},
    },
    sync::{lock, read},
};

const TIMEOUT_COOLDOWN: Duration = Duration::from_secs(5);
const SETUP_COOLDOWN: Duration = Duration::from_secs(15);
/// Looking for the file system with the shared folders costs next to nothing.
const VIEW_COOLDOWN: Duration = Duration::from_secs(1);
const MAX_COOLDOWN: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, Default)]
pub(super) struct AdmissionHealth {
    failure: Option<Part>,
    failures: u32,
    retry_after: Option<Instant>,
    retry: bool,
    missed_stop: bool,
    lacks_view: bool,
}

impl AdmissionHealth {
    pub(super) fn cause(&self) -> Option<Part> {
        self.failure
            .or(self.missed_stop.then_some(Part::MountStartFailed))
    }

    pub(super) fn refuses_start(&self) -> bool {
        self.refuses_start_at(Instant::now())
    }

    pub(super) fn refuses_start_at(&self, now: Instant) -> bool {
        self.failure.is_some() && !self.retry && self.retry_after.is_some_and(|until| now < until)
    }

    pub(super) fn fail(&mut self, cause: Part) {
        self.fail_at(cause, Instant::now());
    }

    pub(super) fn fail_at(&mut self, cause: Part, now: Instant) {
        self.failure = Some(cause);
        self.lacks_view = false;
        self.failures = self.failures.saturating_add(1);
        self.retry = false;
        let base = if cause == Part::MountTimedOut {
            TIMEOUT_COOLDOWN
        } else {
            SETUP_COOLDOWN
        };
        let shift = self.failures.saturating_sub(1).min(4);
        let delay = base.saturating_mul(1u32 << shift).min(MAX_COOLDOWN);
        self.retry_after = Some(now + delay);
    }

    /// The last failure was for want of the file system with the shared folders.
    pub(super) fn lacks_view(&mut self) {
        if self.failure.is_some() {
            self.lacks_view = true;
            self.retry_after = Some(Instant::now() + VIEW_COOLDOWN);
        }
    }

    /// That file system is there again. A failure for want of it is over, and
    /// must not keep the processes with the one before from being ended.
    pub(super) fn view_ready(&mut self) {
        if self.lacks_view {
            let missed_stop = self.missed_stop;
            self.admitted();
            self.missed_stop = missed_stop;
        } else {
            self.recover();
        }
    }

    pub(super) fn recover(&mut self) {
        if self.failure.is_some() {
            // Keep the failure visible and sweeps disabled until a launch
            // verifies the new conditions.
            self.retry = true;
            self.retry_after = None;
        }
    }

    pub(super) fn missed_stop(&mut self) {
        self.missed_stop = true;
    }

    pub(super) fn admitted(&mut self) {
        self.failure = None;
        self.failures = 0;
        self.retry_after = None;
        self.retry = false;
        self.missed_stop = false;
        self.lacks_view = false;
    }
}

impl Shared {
    pub(super) fn mounts_ready(&self, entry: &Entry, mounts: Mounts) -> bool {
        self.open.load(Ordering::Acquire)
            && read(&self.apps).get(&entry.uid).is_some_and(|app| {
                app.install_id == entry.install_id
                    && app.mounts == mounts
                    && lock(&app.health).cause().is_none()
            })
    }

    pub(super) fn refuse(&self, uid: u32, prepared: &Arc<Gated>, cause: Option<Part>) -> bool {
        let apps = read(&self.apps);
        let Some(app) = apps
            .get(&uid)
            .filter(|app| required((app.mounts, app.resolver)))
        else {
            return false;
        };
        // A changed policy still needs its own mounts. Refuse this start
        // without assigning the previous policy's failure to the new one.
        if Arc::ptr_eq(app, prepared)
            && let Some(cause) = cause
        {
            lock(&app.health).fail(cause);
        }
        true
    }

    pub(super) fn recover_uid(&self, uid: u32) {
        if let Some(app) = read(&self.apps).get(&uid) {
            lock(&app.health).recover();
        }
    }

    pub(super) fn view_ready(&self, uid: u32) {
        if let Some(app) = read(&self.apps).get(&uid) {
            lock(&app.health).view_ready();
        }
    }

    pub(super) fn report_gate(&self, status: &mut Status) {
        status.gate = self.open.load(Ordering::Acquire);
        status.dns_names = status.gate && self.relay.alive();
        self.report_mounts(status);
    }

    pub(super) fn report_mounts(&self, status: &mut Status) {
        for (&uid, app) in read(&self.apps).iter() {
            let health = lock(&app.health);
            let closed = !status.gate && app.mounts.required();
            if let Some(cause) = health.cause().or(closed.then_some(Part::MountStartFailed)) {
                status.mount_failures.insert(uid, cause);
            } else {
                status.gated_uids.insert(uid);
            }
            if app.mounts.required() && (closed || health.refuses_start()) {
                status.mount_launch_refused.insert(uid);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn admission_failure_auto_retries_after_cooldown_and_clears_missed_stop() {
        let mut health = AdmissionHealth::default();
        let t0 = Instant::now();
        health.missed_stop();
        assert_eq!(health.cause(), Some(Part::MountStartFailed));

        health.fail_at(Part::MountTimedOut, t0);
        assert!(health.refuses_start_at(t0));
        assert!(health.refuses_start_at(t0 + Duration::from_secs(4)));
        assert!(!health.refuses_start_at(t0 + TIMEOUT_COOLDOWN));

        // Consecutive failures back off exponentially up to MAX_COOLDOWN.
        health.fail_at(Part::MountSetupFailed, t0);
        assert!(health.refuses_start_at(t0 + Duration::from_secs(29)));
        assert!(!health.refuses_start_at(t0 + Duration::from_secs(30)));

        // For want of the shared folders only until they are there.
        health.lacks_view();
        assert!(health.refuses_start() && health.cause().is_some());
        health.view_ready();
        assert!(!health.refuses_start());
        assert_eq!(health.cause(), Some(Part::MountStartFailed));

        // Another failure stays until a launch succeeds.
        health.fail_at(Part::MountSetupFailed, t0);
        health.view_ready();
        assert_eq!(health.cause(), Some(Part::MountSetupFailed));

        // A successful launch clears both failure state and missed_stop.
        health.admitted();
        assert_eq!(health.cause(), None);
        assert!(!health.refuses_start_at(t0));
    }
}
