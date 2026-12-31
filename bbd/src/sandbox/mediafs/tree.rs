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

//! In-memory visual media projection tree and reference-counted FUSE inode table.

use std::collections::{BTreeSet, HashMap};

use rustix::fs::Stat;

/// Origin of a file or directory inside a FUSE mount.
///
/// Encoded in the low 2 bits of every non-root FUSE inode number so kernel
/// file-open events can distinguish sandbox-private files from projected
/// device media without extra BPF maps. Root (`ino == 1`) is special.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u64)]
pub enum Origin {
    Private = 0,
    Media = 1,
    Synthetic = 2,
    /// In a shared folder: the device's own.
    Shared = 3,
}

impl Origin {
    pub fn from_ino(ino: u64) -> Self {
        match ino & 3 {
            1 => Self::Media,
            2 => Self::Synthetic,
            3 => Self::Shared,
            _ => Self::Private,
        }
    }

    /// Whether it is a file of the device, not one of the app's sandbox.
    pub fn is_device(self) -> bool {
        matches!(self, Self::Media | Self::Shared)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MediaItem {
    pub kind: char,
    pub id: u64,
    pub size: u64,
    pub mtime: u64,
}

#[derive(Default, Clone, Debug, PartialEq, Eq)]
pub struct MediaTree {
    pub files: HashMap<String, MediaItem>,
    pub dirs: HashMap<String, BTreeSet<String>>,
}

impl MediaTree {
    pub fn insert(&mut self, rel: String, item: MediaItem) {
        let Some(clean) = sanitize_rel(&rel) else {
            return;
        };
        let parts: Vec<&str> = clean.split('/').collect();
        let mut parent = String::new();
        for (i, part) in parts.iter().enumerate() {
            self.dirs
                .entry(parent.clone())
                .or_default()
                .insert((*part).to_owned());
            if i + 1 < parts.len() {
                if !parent.is_empty() {
                    parent.push('/');
                }
                parent.push_str(part);
                self.dirs.entry(parent.clone()).or_default();
            }
        }
        self.files.insert(clean, item);
    }
}

/// Reject path traversal, NUL/control bytes, leading/trailing slashes, and
/// `Android/{data,obb,media}` subtrees before inserting into the projection.
pub fn sanitize_rel(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.starts_with('/') || raw.ends_with('/') {
        return None;
    }
    if raw.bytes().any(|b| matches!(b, 0 | b'\t' | b'\n' | b'\r')) {
        return None;
    }
    let parts: Vec<&str> = raw.split('/').collect();
    if parts
        .iter()
        .any(|p| p.is_empty() || *p == "." || *p == "..")
    {
        return None;
    }
    if parts.len() >= 2 && parts[0] == "Android" && matches!(parts[1], "data" | "obb" | "media") {
        return None;
    }
    Some(parts.join("/"))
}

pub fn join_rel(parent: &str, name: &str) -> Option<String> {
    if name.is_empty() || name == "." || name == ".." || name.contains(['/', '\0']) {
        return None;
    }
    if parent.is_empty() {
        Some(name.to_owned())
    } else {
        Some(format!("{parent}/{name}"))
    }
}

/// Stable identity key for a backing object so replacing a file at the same
/// path allocates a fresh inode rather than aliasing the replaced inode.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NodeKey {
    Root,
    Private { dev: u64, ino: u64 },
    Shared(FileId),
    Media { kind: char, id: u64 },
    Synthetic,
}

/// A file on the device's storage, whatever its name.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct FileId {
    dev: u64,
    ino: u64,
}

impl FileId {
    pub fn of(stat: &Stat) -> Self {
        Self {
            dev: stat.st_dev,
            ino: stat.st_ino,
        }
    }
}

#[derive(Clone, Debug)]
pub struct Node {
    /// Current path relative to the mount root, or `None` once unlinked or replaced.
    pub rel: Option<String>,
    pub origin: Origin,
    pub key: NodeKey,
    pub nlookup: u64,
    pub open_handles: u64,
}

impl Node {
    /// The file it stands for, if that is in a shared folder.
    pub fn shared(&self) -> Option<FileId> {
        match self.key {
            NodeKey::Shared(file) => Some(file),
            _ => None,
        }
    }
}

pub struct NodeTable {
    next_seq: u64,
    nodes: HashMap<u64, Node>,
    by_path: HashMap<String, u64>,
}

impl NodeTable {
    pub fn new() -> Self {
        let mut nodes = HashMap::new();
        let mut by_path = HashMap::new();
        nodes.insert(
            1,
            Node {
                rel: Some(String::new()),
                origin: Origin::Private,
                key: NodeKey::Root,
                nlookup: 1,
                open_handles: 0,
            },
        );
        by_path.insert(String::new(), 1);
        Self {
            next_seq: 2,
            nodes,
            by_path,
        }
    }

    pub fn get(&self, ino: u64) -> Option<Node> {
        self.nodes.get(&ino).cloned()
    }

    /// Look up an already-tracked inode for `rel` without allocating or retaining
    /// a zero-reference entry. Returns `None` if not currently tracked.
    pub fn peek_existing(&self, rel: &str, origin: Origin, key: NodeKey) -> Option<u64> {
        let &ino = self.by_path.get(rel)?;
        let existing = self.nodes.get(&ino)?;
        (existing.origin == origin && existing.key == key).then_some(ino)
    }

    /// Look up or allocate an inode and increment its kernel lookup refcount by 1.
    pub fn lookup_or_alloc(&mut self, rel: &str, origin: Origin, key: NodeKey) -> u64 {
        if let Some(&ino) = self.by_path.get(rel)
            && let Some(existing) = self.nodes.get_mut(&ino)
        {
            if existing.origin == origin && existing.key == key {
                existing.nlookup = existing.nlookup.saturating_add(1);
                return ino;
            }
            self.detach_node(ino);
        }
        let seq = self.next_seq;
        self.next_seq += 1;
        let ino = (seq << 2) | (origin as u64);
        self.by_path.insert(rel.to_owned(), ino);
        self.nodes.insert(
            ino,
            Node {
                rel: Some(rel.to_owned()),
                origin,
                key,
                nlookup: 1,
                open_handles: 0,
            },
        );
        ino
    }

    /// The file in a shared folder last found at `rel`.
    pub fn shared_at(&self, rel: &str) -> Option<FileId> {
        self.by_path
            .get(rel)
            .and_then(|ino| self.nodes.get(ino)?.shared())
    }

    pub fn forget(&mut self, ino: u64, nlookup: u64) {
        if ino == 1 {
            return;
        }
        let reclaim = if let Some(node) = self.nodes.get_mut(&ino) {
            node.nlookup = node.nlookup.saturating_sub(nlookup);
            node.nlookup == 0 && node.open_handles == 0
        } else {
            false
        };
        if reclaim {
            self.reclaim(ino);
        }
    }

    pub fn add_open(&mut self, ino: u64) {
        if let Some(node) = self.nodes.get_mut(&ino) {
            node.open_handles = node.open_handles.saturating_add(1);
        }
    }

    pub fn remove_open(&mut self, ino: u64) {
        if ino == 1 {
            return;
        }
        let reclaim = if let Some(node) = self.nodes.get_mut(&ino) {
            node.open_handles = node.open_handles.saturating_sub(1);
            node.nlookup == 0 && node.open_handles == 0
        } else {
            false
        };
        if reclaim {
            self.reclaim(ino);
        }
    }

    /// Detach `rel` from the pathname table (for unlink/rmdir or replacement),
    /// keeping the node alive until its lookup and open references reach zero.
    pub fn detach_path(&mut self, rel: &str) {
        if let Some(ino) = self.by_path.remove(rel) {
            self.detach_node(ino);
        }
    }

    /// Update pathname bindings for a renamed node and its descendants of the
    /// same layer, detaching any lower-layer nodes under either path.
    pub fn rename_path(&mut self, old_rel: &str, new_rel: &str) {
        if old_rel == new_rel {
            return;
        }
        // Detach any node currently bound to `new_rel` or beneath it.
        self.detach_subtree(new_rel);

        let prefix = format!("{old_rel}/");
        let affected: Vec<(String, u64, Origin)> = self
            .by_path
            .iter()
            .filter(|(p, _)| *p == old_rel || p.starts_with(&prefix))
            .filter_map(|(p, &ino)| {
                let origin = self.nodes.get(&ino)?.origin;
                Some((p.clone(), ino, origin))
            })
            .collect();

        for (old_p, _, _) in &affected {
            self.by_path.remove(old_p);
        }
        for (old_p, ino, origin) in affected {
            if matches!(origin, Origin::Media | Origin::Synthetic) {
                self.detach_node(ino);
                continue;
            }
            let updated = if old_p == old_rel {
                new_rel.to_owned()
            } else {
                format!("{new_rel}{}", &old_p[old_rel.len()..])
            };
            if let Some(node) = self.nodes.get_mut(&ino) {
                node.rel = Some(updated.clone());
            }
            self.by_path.insert(updated, ino);
        }
    }

    fn detach_subtree(&mut self, root: &str) {
        let prefix = format!("{root}/");
        let victims: Vec<(String, u64)> = self
            .by_path
            .iter()
            .filter(|(p, _)| *p == root || p.starts_with(&prefix))
            .map(|(p, &ino)| (p.clone(), ino))
            .collect();
        for (path, ino) in victims {
            self.by_path.remove(&path);
            self.detach_node(ino);
        }
    }

    /// Detach any Media or Synthetic nodes whose entry vanished or changed
    /// ID, but for the directories that `leads` to a shared folder.
    pub fn sync_with_media(&mut self, tree: &MediaTree, leads: impl Fn(&str) -> bool) {
        let stale: Vec<u64> = self
            .nodes
            .iter()
            .filter_map(|(&ino, node)| {
                let rel = node.rel.as_deref()?;
                match node.origin {
                    Origin::Private | Origin::Shared => None,
                    Origin::Media => match tree.files.get(rel) {
                        Some(item)
                            if node.key
                                == NodeKey::Media {
                                    kind: item.kind,
                                    id: item.id,
                                } =>
                        {
                            None
                        }
                        _ => Some(ino),
                    },
                    Origin::Synthetic => {
                        (!tree.dirs.contains_key(rel) && !leads(rel)).then_some(ino)
                    }
                }
            })
            .collect();
        for ino in stale {
            self.detach_node(ino);
        }
    }

    #[cfg(test)]
    pub fn node_count(&self) -> usize {
        self.nodes.len()
    }

    fn detach_node(&mut self, ino: u64) {
        if ino == 1 {
            return;
        }
        let reclaim = if let Some(node) = self.nodes.get_mut(&ino) {
            if let Some(rel) = node.rel.take()
                && self.by_path.get(&rel) == Some(&ino)
            {
                self.by_path.remove(&rel);
            }
            node.nlookup == 0 && node.open_handles == 0
        } else {
            false
        };
        if reclaim {
            self.nodes.remove(&ino);
        }
    }

    fn reclaim(&mut self, ino: u64) {
        if let Some(node) = self.nodes.remove(&ino)
            && let Some(rel) = node.rel
            && self.by_path.get(&rel) == Some(&ino)
        {
            self.by_path.remove(&rel);
        }
    }
}
