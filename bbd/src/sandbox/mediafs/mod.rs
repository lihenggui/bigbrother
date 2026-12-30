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

//! Dual-source FUSE filesystem for `storage=photos` sandboxes.
//!
//! Combines the app's writable private sandbox directory (upper layer) with a
//! read-only projection of authorized visual media fetched via the root-only
//! framework helper broker (lower layer), preserving original shared-storage
//! paths without rewriting `_data` or requiring an LSPosed hook.

#![warn(clippy::undocumented_unsafe_blocks)]

mod broker;
mod manager;
mod ops;
mod process;
mod protocol;
mod server;
mod tree;

#[cfg(test)]
mod tests;

pub use manager::{
    MediaFs, MediaFsDevs, broker_socket_path, clone_mounted_tree, mediafs_root, mounted_dev,
    teardown_all,
};
pub use server::{MediaFsArgs, run};
pub use tree::Origin;
