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

//! Route control requests on the sandbox thread.

use super::{Sandbox, uid_of};
use crate::{
    control::{self, Request},
    packages::Packages,
    store::SandboxStore,
};

impl Sandbox {
    /// Answer a request line from `bbd.ctl`.
    pub fn answer(&mut self, line: &str, writer: &SandboxStore, packages: &mut Packages) -> String {
        let request = match Request::parse(line) {
            Ok(request) => request,
            Err(e) => return control::failure(&e),
        };
        self.keep_found(writer);
        self.prepare_request(&request, writer, packages);
        let answer = self.dispatch(request, writer, packages);
        self.note_recording(writer);
        answer.unwrap_or_else(|e| control::failure(&format!("{e:#}")))
    }

    fn prepare_request(
        &mut self,
        request: &Request,
        writer: &SandboxStore,
        packages: &mut Packages,
    ) {
        if !self.appops_undo.is_empty() {
            match request {
                Request::SandboxEnable { package, user }
                | Request::SandboxDisable { package, user, .. }
                | Request::SandboxSet { package, user, .. }
                | Request::SandboxShare { package, user, .. }
                | Request::SandboxUnshare { package, user, .. } => {
                    if let Ok(uid) = self.uid_of_entry(writer, packages, package, *user) {
                        self.retry_appops(writer, uid);
                    }
                }
                Request::SandboxDisableAll => {
                    for uid in self.appops_undo.keys().copied().collect::<Vec<_>>() {
                        self.retry_appops(writer, uid);
                    }
                }
                _ => {}
            }
        }
        if !matches!(request, Request::SandboxStatus) {
            self.release_reassigned(writer, packages);
        }
    }

    fn dispatch(
        &mut self,
        request: Request,
        writer: &SandboxStore,
        packages: &mut Packages,
    ) -> anyhow::Result<String> {
        match request {
            Request::SandboxEnable { package, user } => self
                .enable(writer, packages, &package, user, crate::clock::now())
                .map(control::success),
            Request::SandboxDisable {
                package,
                user,
                uid,
                install_id,
            } => self
                .disable_matching(writer, packages, &package, user, uid, install_id.as_deref())
                .map(control::success),
            Request::SandboxDisableAll => Ok(control::success(self.disable_all(writer))),
            Request::SandboxList => {
                self.drain_request_hits(writer);
                self.list(writer, packages).map(control::success)
            }
            Request::SandboxStatus => Ok(control::success(self.status())),
            Request::SandboxSet {
                package,
                user,
                settings,
            } => self
                .configure(writer, packages, &package, user, &settings)
                .map(control::success),
            Request::SandboxShare {
                package,
                user,
                folder,
            } => self
                .change_folders(writer, packages, &package, user, |folders| {
                    folders.share(&folder)
                })
                .map(control::success),
            Request::SandboxUnshare {
                package,
                user,
                folder,
            } => self
                .change_folders(writer, packages, &package, user, |folders| {
                    folders.unshare(&folder)
                })
                .map(control::success),
            Request::SandboxGlobal => Ok(control::success(self.global_items())),
            Request::SandboxSetGlobal { settings } => self
                .set_global(writer, packages, &settings)
                .map(control::success),
            Request::SandboxAuto => Ok(control::success(self.auto_switch())),
            Request::SandboxSetAuto { on } => {
                self.set_auto(writer, packages, on).map(control::success)
            }
            Request::NetBlock {
                package,
                user,
                target,
                manual,
            } => self
                .net_block(writer, packages, &package, user, &target, manual)
                .map(control::success),
            Request::NetUnblock {
                package,
                user,
                target,
            } => self
                .net_unblock(writer, packages, &package, user, &target)
                .map(control::success),
            Request::NetClear { package, user } => uid_of(packages, &package, user)
                .and_then(|uid| writer.request_net_clear(uid, crate::clock::now()))
                .map(|deleted| control::success(serde_json::json!({"deleted": deleted}))),
        }
    }
}
