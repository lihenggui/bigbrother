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

//! Tells the media library what the app changed in a shared folder, for the
//! gallery and other apps to find it. On a thread of its own: neither the app
//! nor its list of photos waits for the library.

use std::{
    collections::BTreeSet,
    io,
    sync::{Arc, Condvar, Mutex, PoisonError},
    thread,
    time::Duration,
};

use super::{FsState, lock};
use crate::sandbox::mediafs::broker;

/// Paths kept at most. With more, the folders they are in are gone through.
const MOST: usize = 4096;
/// The helper restarts within a few seconds when it ends.
const TRIES: u32 = 3;
const PAUSE: Duration = Duration::from_secs(3);

#[derive(Default)]
pub struct Library {
    news: Mutex<News>,
    has_news: Condvar,
}

#[derive(Default)]
struct News {
    changed: BTreeSet<String>,
    stopped: bool,
}

impl Library {
    /// The paths changed since the last call, once there are any; `None` when
    /// it is over.
    fn next(&self) -> Option<BTreeSet<String>> {
        let news = self
            .has_news
            .wait_while(lock(&self.news), |news| {
                news.changed.is_empty() && !news.stopped
            })
            .unwrap_or_else(PoisonError::into_inner);
        let mut news = news;
        (!news.stopped).then(|| std::mem::take(&mut news.changed))
    }

    /// Wait before trying again. Whether to go on.
    fn pause(&self) -> bool {
        let (news, _) = self
            .has_news
            .wait_timeout_while(lock(&self.news), PAUSE, |news| !news.stopped)
            .unwrap_or_else(PoisonError::into_inner);
        !news.stopped
    }
}

impl FsState {
    /// If `rel` is in a shared folder, have the media library take up what is
    /// there now, or that nothing is.
    pub(super) fn changed(&self, rel: String) {
        if !self.shared.holds(&rel) {
            return;
        }
        let mut news = lock(&self.library.news);
        if news.changed.len() >= MOST {
            news.changed = self.shared.folders().map(str::to_owned).collect();
        } else {
            news.changed.insert(rel);
        }
        self.library.has_news.notify_all();
    }

    pub fn start_library_worker(self: &Arc<Self>) -> io::Result<thread::JoinHandle<()>> {
        let state = self.clone();
        thread::Builder::new()
            .name("mediafs-library".into())
            .spawn(move || {
                while let Some(changed) = state.library.next() {
                    for rel in changed {
                        state.tell_library(&rel);
                    }
                }
            })
    }

    pub fn stop_library_worker(&self) {
        lock(&self.library.news).stopped = true;
        self.library.has_news.notify_all();
    }

    fn tell_library(&self, rel: &str) {
        for _ in 0..TRIES {
            // Not told, the library finds the file at the latest when it goes
            // through the storage after the next start.
            if broker::scan(&self.broker_sock, self.app_uid, &self.pkg, rel).is_ok()
                || !self.library.pause()
            {
                return;
            }
        }
    }
}
