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

use std::{
    ffi::OsStr,
    fs,
    os::unix::{ffi::OsStrExt as _, fs::symlink},
    path::PathBuf,
};

use super::{scan::FileKind, *};
use crate::store::{SandboxEntry, SandboxReader, SandboxStore};

struct StorageFixture {
    dir: PathBuf,
    db: PathBuf,
    uid: u32,
    gid: u32,
}

impl StorageFixture {
    fn new(name: &str) -> Self {
        let dir = std::env::temp_dir().join(format!(
            "bbd-test-sandbox-storage-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let db = dir.join("bb.db");
        let _ = SandboxStore::open(&db).unwrap();
        let (uid, gid) = unsafe { (libc::getuid(), libc::getgid()) };
        Self { dir, db, uid, gid }
    }

    fn media(&self, user: u32) -> PathBuf {
        let path = self.dir.join(format!("media-{user}"));
        fs::create_dir_all(&path).unwrap();
        path
    }

    fn add_entry(&self, package: &str, enabled: bool, install_id: &str) -> PathBuf {
        let writer = SandboxStore::open(&self.db).unwrap();
        let entry = SandboxEntry {
            uid: self.uid,
            package: package.into(),
            enabled,
            android_id: "0123456789abcdef".into(),
            saved_ops: String::new(),
            saved_permissions: String::new(),
            created: 1000,
            settings: String::new(),
            install_id: install_id.into(),
        };
        writer.put_sandbox(&entry).unwrap();
        writer
            .put_sandbox_packages(self.uid, &[package.to_string()])
            .unwrap();
        let user = user_of(self.uid);
        let media = self.media(user);
        let generation = format!("{}-{install_id}", self.uid);
        dirs::prepare_under(
            &media,
            (self.uid, self.gid),
            self.uid,
            self.gid,
            &generation,
        )
        .unwrap();
        let hidden = fs::read_dir(&media)
            .unwrap()
            .filter_map(|e| e.ok()?.file_name().into_string().ok())
            .find(|name| name.starts_with('.'))
            .unwrap();
        media.join(hidden).join(generation)
    }

    fn reader(&self) -> SandboxReader {
        SandboxReader::open(&self.db).unwrap()
    }

    fn media_fn(&self) -> impl Fn(u32) -> PathBuf + '_ {
        move |user| self.media(user)
    }
}

impl Drop for StorageFixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

#[test]
fn lists_and_summarizes_user_files_excluding_android_and_symlinks() {
    let f = StorageFixture::new("list-summary");
    let sandbox = f.add_entry(
        "com.example.social",
        true,
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    );
    let outside = f.dir.join("outside.txt");
    fs::write(&outside, "secret").unwrap();

    fs::write(sandbox.join("Pictures/photo.jpg"), "12345").unwrap();
    fs::write(sandbox.join("Download/report.pdf"), "12345678").unwrap();
    fs::create_dir_all(sandbox.join("Android/data/com.example.social")).unwrap();
    fs::write(
        sandbox.join("Android/data/com.example.social/private.db"),
        "app-private",
    )
    .unwrap();
    symlink(&outside, sandbox.join("Download/link.txt")).unwrap();
    symlink(&f.dir, sandbox.join("Pictures/link_dir")).unwrap();

    let user = user_of(f.uid);
    let media_fn = f.media_fn();
    let sum = summary(
        &f.reader(),
        Some(user),
        &media_fn,
        &Dir::is_fscrypt_locked,
        f.uid,
    )
    .unwrap();
    assert_eq!(sum.apps.len(), 1);
    assert!(sum.locked_users.is_empty());
    assert_eq!(sum.apps[0].file_count, 2);
    assert_eq!(sum.apps[0].total_bytes, 13);
    assert!(!sum.apps[0].truncated);
    assert_eq!(sum.apps[0].omitted, 0);

    let listed = list(
        &f.reader(),
        "com.example.social",
        user,
        None,
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(listed.files.len(), 2);
    let by_path: std::collections::BTreeMap<_, _> = listed
        .files
        .iter()
        .map(|file| (file.path.as_str(), file.kind))
        .collect();
    assert_eq!(by_path["Pictures/photo.jpg"], FileKind::Image);
    assert_eq!(by_path["Download/report.pdf"], FileKind::Document);
}

#[test]
fn exports_media_and_distinct_non_media_trees_without_collision() {
    let f = StorageFixture::new("export-trees");
    let sandbox = f.add_entry(
        "com.example.social",
        true,
        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    );
    let user = user_of(f.uid);
    let media = f.media(user);

    fs::write(sandbox.join("Pictures/cat.png"), "cat-v1").unwrap();
    fs::write(sandbox.join("Download/notes.txt"), "hello").unwrap();
    // Both `Download/Documents` (file) and `Documents/report.pdf` (dir) coexist safely.
    fs::write(sandbox.join("Download/Documents"), "not-a-dir").unwrap();
    fs::write(sandbox.join("Documents/report.pdf"), "pdf-body").unwrap();

    let first = export(
        &f.reader(),
        "com.example.social",
        user,
        None,
        None,
        Selection::All,
        false,
        &f.media_fn(),
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(first.exported, 4);
    assert_eq!(first.removed, 0);
    assert_eq!(first.kept, 0);
    assert_eq!(first.skipped, 0);
    assert!(!first.truncated);
    assert_eq!(
        fs::read_to_string(media.join("Pictures/BigBrother/com.example.social/cat.png")).unwrap(),
        "cat-v1"
    );
    assert_eq!(
        fs::read_to_string(media.join("Download/BigBrother/com.example.social/Download/notes.txt"))
            .unwrap(),
        "hello"
    );
    assert_eq!(
        fs::read_to_string(media.join("Download/BigBrother/com.example.social/Download/Documents"))
            .unwrap(),
        "not-a-dir"
    );
    assert_eq!(
        fs::read_to_string(
            media.join("Download/BigBrother/com.example.social/Documents/report.pdf")
        )
        .unwrap(),
        "pdf-body"
    );
    assert!(sandbox.join("Pictures/cat.png").exists());
}

#[test]
fn export_move_numbers_collisions_and_prunes_empty_custom_dirs() {
    let f = StorageFixture::new("export-move");
    let sandbox = f.add_entry(
        "com.example.social",
        true,
        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbc",
    );
    let user = user_of(f.uid);
    let media = f.media(user);

    fs::write(sandbox.join("Pictures/cat.png"), "cat-v1").unwrap();
    fs::create_dir_all(sandbox.join("Custom/sub")).unwrap();
    fs::write(sandbox.join("Custom/sub/.hidden"), "dot").unwrap();

    let media_fn = f.media_fn();
    export(
        &f.reader(),
        "com.example.social",
        user,
        None,
        None,
        Selection::All,
        false,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();

    fs::write(sandbox.join("Pictures/cat.png"), "cat-v2").unwrap();
    let second = export(
        &f.reader(),
        "com.example.social",
        user,
        None,
        None,
        Selection::All,
        true,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(second.exported, 2);
    assert_eq!(second.removed, 2);
    assert_eq!(second.kept, 0);
    assert_eq!(
        fs::read_to_string(media.join("Pictures/BigBrother/com.example.social/cat.png")).unwrap(),
        "cat-v1"
    );
    assert_eq!(
        fs::read_to_string(media.join("Pictures/BigBrother/com.example.social/cat (1).png"))
            .unwrap(),
        "cat-v2"
    );
    assert_eq!(
        fs::read_to_string(
            media.join("Download/BigBrother/com.example.social/Custom/sub/.hidden (1)")
        )
        .unwrap(),
        "dot"
    );
    assert!(!sandbox.join("Pictures/cat.png").exists());
    assert!(!sandbox.join("Custom").exists());
    assert!(sandbox.join("Pictures").is_dir());
    assert!(sandbox.join("Download").is_dir());
}

#[test]
fn export_move_keeps_source_when_open_for_writing_or_hard_linked() {
    let f = StorageFixture::new("export-move-busy");
    let sandbox = f.add_entry("com.example.busy", true, "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbd");
    let user = user_of(f.uid);
    let media = f.media(user);
    let media_fn = f.media_fn();

    let active = sandbox.join("Download/active.txt");
    fs::write(&active, "in-progress").unwrap();
    let _writer_guard = fs::OpenOptions::new().write(true).open(&active).unwrap();

    let linked = sandbox.join("Download/linked.txt");
    let alias = sandbox.join("Download/linked_alias.txt");
    fs::write(&linked, "shared-inode").unwrap();
    fs::hard_link(&linked, &alias).unwrap();

    let res = export(
        &f.reader(),
        "com.example.busy",
        user,
        None,
        None,
        Selection::Paths(vec![
            "Download/active.txt".into(),
            "Download/linked.txt".into(),
        ]),
        true,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(res.exported, 2);
    assert_eq!(res.removed, 0);
    assert_eq!(res.kept, 2);
    assert!(active.exists());
    assert!(linked.exists());
    assert_eq!(
        fs::read_to_string(media.join("Download/BigBrother/com.example.busy/Download/active.txt"))
            .unwrap(),
        "in-progress"
    );
    assert_eq!(
        fs::read_to_string(media.join("Download/BigBrother/com.example.busy/Download/linked.txt"))
            .unwrap(),
        "shared-inode"
    );
}

#[test]
fn export_refuses_symlinks_path_traversal_and_validates_all_paths_first() {
    let f = StorageFixture::new("export-security");
    let sandbox = f.add_entry("com.example.evil", true, "cccccccccccccccccccccccccccccccc");
    let user = user_of(f.uid);
    let media = f.media(user);
    let outside = f.dir.join("secret.txt");
    fs::write(&outside, "top-secret").unwrap();
    fs::write(sandbox.join("Download/valid.txt"), "keep-intact").unwrap();
    symlink(&outside, sandbox.join("Download/escape.txt")).unwrap();

    let media_fn = f.media_fn();
    // Invalid later path aborts before exporting or removing earlier valid selection.
    assert!(
        export(
            &f.reader(),
            "com.example.evil",
            user,
            None,
            None,
            Selection::Paths(vec!["Download/valid.txt".into(), "../outside.txt".into()]),
            true,
            &media_fn,
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    assert!(sandbox.join("Download/valid.txt").exists());
    assert!(!media.join("Download/BigBrother").exists());

    // Case-folded Android path is rejected before unlinking anything.
    assert!(
        clear(
            &f.reader(),
            "com.example.evil",
            user,
            None,
            None,
            Selection::Paths(vec!["Download/valid.txt".into(), "android/data/foo".into()]),
            &media_fn,
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    assert!(sandbox.join("Download/valid.txt").exists());

    // Symlink source is skipped rather than read.
    let res = export(
        &f.reader(),
        "com.example.evil",
        user,
        None,
        None,
        Selection::Paths(vec!["Download/escape.txt".into()]),
        true,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(res.exported, 0);
    assert_eq!(res.skipped, 1);
    assert_eq!(fs::read_to_string(&outside).unwrap(), "top-secret");
}

#[test]
fn export_refuses_planted_symlink_at_destination() {
    let f = StorageFixture::new("export-dest-symlink");
    let sandbox = f.add_entry("com.example.evil", true, "cccccccccccccccccccccccccccccccd");
    let user = user_of(f.uid);
    let media = f.media(user);
    fs::write(sandbox.join("Download/valid.txt"), "keep-intact").unwrap();

    let planted_dir = f.dir.join("planted");
    fs::create_dir(&planted_dir).unwrap();
    fs::create_dir_all(media.join("Download")).unwrap();
    symlink(&planted_dir, media.join("Download/BigBrother")).unwrap();
    assert!(
        export(
            &f.reader(),
            "com.example.evil",
            user,
            None,
            None,
            Selection::Paths(vec!["Download/valid.txt".into()]),
            false,
            &f.media_fn(),
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    assert!(fs::read_dir(&planted_dir).unwrap().next().is_none());
}

#[test]
fn clear_removes_files_and_symlinks_while_keeping_android_and_standard_dirs() {
    let f = StorageFixture::new("clear");
    let sandbox = f.add_entry("com.example.app", false, "dddddddddddddddddddddddddddddddd");
    let user = user_of(f.uid);
    let outside = f.dir.join("keep.txt");
    fs::write(&outside, "keep-me").unwrap();

    fs::write(sandbox.join("Pictures/a.jpg"), "aaa").unwrap();
    fs::create_dir_all(sandbox.join("Extra/nested")).unwrap();
    fs::write(sandbox.join("Extra/nested/b.bin"), "bbbb").unwrap();
    symlink(&outside, sandbox.join("Download/link")).unwrap();
    fs::create_dir_all(sandbox.join("Android/data/com.example.app")).unwrap();
    fs::write(sandbox.join("Android/data/com.example.app/keep"), "own").unwrap();
    // Case-variant top-level Android folder is also preserved on case-folded volumes.
    fs::create_dir_all(sandbox.join("android/media")).unwrap();
    fs::write(sandbox.join("android/media/keep"), "own2").unwrap();

    let media_fn = f.media_fn();
    let cleared = clear(
        &f.reader(),
        "com.example.app",
        user,
        None,
        None,
        Selection::All,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(cleared.deleted, 2);
    assert_eq!(cleared.freed_bytes, 7);
    assert!(!cleared.truncated);
    assert!(!sandbox.join("Pictures/a.jpg").exists());
    assert!(!sandbox.join("Extra").exists());
    assert!(!sandbox.join("Download/link").exists());
    assert_eq!(fs::read_to_string(&outside).unwrap(), "keep-me");
    assert_eq!(
        fs::read_to_string(sandbox.join("Android/data/com.example.app/keep")).unwrap(),
        "own"
    );
    assert_eq!(
        fs::read_to_string(sandbox.join("android/media/keep")).unwrap(),
        "own2"
    );
    assert!(sandbox.join("Pictures").is_dir());
    assert!(sandbox.join("Download").is_dir());
}

#[test]
fn reports_non_utf8_names_as_omitted_and_clears_them_losslessly() {
    let f = StorageFixture::new("non-utf8");
    let sandbox = f.add_entry("com.example.raw", true, "ddddddddddddddddddddddddddddddde");
    let user = user_of(f.uid);
    let media_fn = f.media_fn();
    let raw_file = sandbox
        .join("Download")
        .join(OsStr::from_bytes(b"bad\xff.bin"));
    fs::write(&raw_file, "bytes").unwrap();

    let listed = list(
        &f.reader(),
        "com.example.raw",
        user,
        None,
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(listed.files.is_empty());
    assert_eq!(listed.omitted, 1);

    let exported = export(
        &f.reader(),
        "com.example.raw",
        user,
        None,
        None,
        Selection::All,
        false,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(exported.exported, 0);
    assert_eq!(exported.skipped, 1);

    let cleared = clear(
        &f.reader(),
        "com.example.raw",
        user,
        None,
        None,
        Selection::All,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(cleared.deleted, 1);
    assert_eq!(cleared.freed_bytes, 5);
    assert!(!raw_file.exists());
}

#[test]
fn reports_truncation_on_depth_and_wide_directory_budget() {
    let f = StorageFixture::new("depth");
    let sandbox = f.add_entry("com.example.deep", true, "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
    let mut cur = sandbox.join("Download");
    for i in 0..=scan::MAX_DEPTH + 2 {
        cur = cur.join(format!("d{i}"));
    }
    fs::create_dir_all(&cur).unwrap();
    fs::write(cur.join("deep.txt"), "x").unwrap();
    fs::write(sandbox.join("Download/top.txt"), "ok").unwrap();

    let user = user_of(f.uid);
    let media_fn = f.media_fn();
    let listed = list(
        &f.reader(),
        "com.example.deep",
        user,
        None,
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(listed.truncated);
    assert_eq!(listed.files.len(), 1);
    assert_eq!(listed.files[0].path, "Download/top.txt");

    let exported = export(
        &f.reader(),
        "com.example.deep",
        user,
        None,
        None,
        Selection::All,
        false,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(exported.truncated);

    let cleared = clear(
        &f.reader(),
        "com.example.deep",
        user,
        None,
        None,
        Selection::All,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(cleared.truncated);

    for i in 0..10 {
        fs::write(sandbox.join(format!("Pictures/p{i}.jpg")), "x").unwrap();
    }
    let dir = Dir::open(&sandbox).unwrap();
    let limited = scan::scan_sandbox_with_budget(&dir, 100, 4).unwrap();
    assert!(limited.truncated);
    assert!(limited.files.len() <= 4);
}

#[test]
fn distinguishes_locked_storage_from_absent_sandbox_directory() {
    let f = StorageFixture::new("locked-vs-absent");
    let writer = SandboxStore::open(&f.db).unwrap();
    writer
        .put_sandbox(&SandboxEntry {
            uid: f.uid,
            package: "com.example.unlaunched".into(),
            enabled: true,
            android_id: "0123456789abcdef".into(),
            saved_ops: String::new(),
            saved_permissions: String::new(),
            created: 1000,
            settings: String::new(),
            install_id: "1".repeat(32),
        })
        .unwrap();
    let user = user_of(f.uid);
    let media = f.media(user);
    let media_fn = f.media_fn();

    // Unlocked media without `Android/` and with ordinary files still reports Absent (not locked).
    fs::create_dir(media.join("Download")).unwrap();
    let listed = list(
        &f.reader(),
        "com.example.unlaunched",
        user,
        None,
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(listed.files.is_empty());

    // Kernel-locked fscrypt directory reports Locked cleanly.
    let always_locked = |_: &Dir| Ok(true);
    assert!(
        list(
            &f.reader(),
            "com.example.unlaunched",
            user,
            None,
            None,
            &media_fn,
            &always_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    let sum = summary(&f.reader(), Some(user), &media_fn, &always_locked, f.uid).unwrap();
    assert!(sum.apps.is_empty());
    assert_eq!(sum.locked_users, vec![user]);
}

#[test]
fn paths_json_preserves_carriage_returns_and_newlines() {
    let raw = r#"["Download/note\r.txt","Pictures/line\nbreak.jpg"]"#;
    let parsed = read_paths_json(raw.as_bytes()).unwrap();
    assert_eq!(
        parsed,
        vec![
            "Download/note\r.txt".to_string(),
            "Pictures/line\nbreak.jpg".to_string(),
        ]
    );
}

#[test]
fn selective_clear_and_deduplicated_export_handle_edge_cases() {
    let f = StorageFixture::new("selective");
    let sandbox = f.add_entry("com.example.sel", true, "ffffffffffffffffffffffffffffffff");
    let user = user_of(f.uid);
    let media = f.media(user);
    fs::write(sandbox.join("Pictures/one.jpg"), "111").unwrap();
    fs::write(sandbox.join("Pictures/two.jpg"), "2222").unwrap();

    let media_fn = f.media_fn();
    let exported = export(
        &f.reader(),
        "com.example.sel",
        user,
        None,
        None,
        Selection::Paths(vec!["Pictures/one.jpg".into(), "Pictures/one.jpg".into()]),
        false,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(exported.exported, 1);
    assert!(
        media
            .join("Pictures/BigBrother/com.example.sel/one.jpg")
            .exists()
    );
    assert!(
        !media
            .join("Pictures/BigBrother/com.example.sel/one (1).jpg")
            .exists()
    );

    let cleared = clear(
        &f.reader(),
        "com.example.sel",
        user,
        None,
        None,
        Selection::Paths(vec![
            "Pictures/one.jpg".into(),
            "Pictures/missing.jpg".into(),
        ]),
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(cleared.deleted, 1);
    assert_eq!(cleared.freed_bytes, 3);
    assert!(!sandbox.join("Pictures/one.jpg").exists());
    assert!(sandbox.join("Pictures/two.jpg").exists());
}

#[test]
fn uid_filter_targets_exact_sandbox_when_package_reinstalled_under_new_uid() {
    let f = StorageFixture::new("uid-filter");
    let sandbox = f.add_entry("com.example.app", false, "11111111111111111111111111111111");
    fs::write(sandbox.join("Download/old.txt"), "old").unwrap();

    // Simulate a newer enabled installation of the same package under a different UID.
    let new_uid = f.uid + 1;
    let writer = SandboxStore::open(&f.db).unwrap();
    writer
        .put_sandbox(&SandboxEntry {
            uid: new_uid,
            package: "com.example.app".into(),
            enabled: true,
            android_id: "fedcba9876543210".into(),
            saved_ops: String::new(),
            saved_permissions: String::new(),
            created: 2000,
            settings: String::new(),
            install_id: "22222222222222222222222222222222".into(),
        })
        .unwrap();

    let user = user_of(f.uid);
    let media_fn = f.media_fn();

    // Without uid_filter, resolution picks the newer enabled entry (which has no files yet).
    let latest = list(
        &f.reader(),
        "com.example.app",
        user,
        None,
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(latest.uid, new_uid);
    assert!(latest.files.is_empty());

    // With uid_filter = Some(f.uid), resolution targets the exact released sandbox.
    let old = list(
        &f.reader(),
        "com.example.app",
        user,
        Some(f.uid),
        None,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(old.uid, f.uid);
    assert_eq!(old.files.len(), 1);
    assert_eq!(old.files[0].path, "Download/old.txt");

    // Wrong UID fails cleanly instead of falling back to another sandbox.
    assert!(
        list(
            &f.reader(),
            "com.example.app",
            user,
            Some(f.uid + 99),
            None,
            &media_fn,
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
}

#[test]
fn retired_installation_remains_recoverable_by_exact_uid_and_install_id() {
    let f = StorageFixture::new("retired-recovery");
    let old_id = "11111111111111111111111111111111";
    let new_id = "22222222222222222222222222222222";
    let old_sandbox = f.add_entry("com.example.app", true, old_id);
    fs::write(old_sandbox.join("Download/old.txt"), "old").unwrap();

    // Replace the sandbox entry under the same UID with a new installation ID.
    let new_sandbox = f.add_entry("com.example.app", true, new_id);
    fs::write(new_sandbox.join("Download/new.txt"), "new").unwrap();

    let user = user_of(f.uid);
    let media_fn = f.media_fn();

    // Summary exposes both the live installation and the retired one with leftover files.
    let sum = summary(
        &f.reader(),
        Some(user),
        &media_fn,
        &Dir::is_fscrypt_locked,
        f.uid,
    )
    .unwrap();
    assert_eq!(sum.apps.len(), 2);
    assert!(
        sum.apps
            .iter()
            .any(|app| app.install_id == new_id && app.enabled)
    );
    assert!(
        sum.apps
            .iter()
            .any(|app| app.install_id == old_id && !app.enabled && app.file_count == 1)
    );

    // Pinned (uid, old_id) recovers ONLY the retired installation without touching the replacement.
    let retired = list(
        &f.reader(),
        "com.example.app",
        user,
        Some(f.uid),
        Some(old_id),
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert!(!retired.enabled);
    assert_eq!(retired.files.len(), 1);
    assert_eq!(retired.files[0].path, "Download/old.txt");

    let cleared_old = clear(
        &f.reader(),
        "com.example.app",
        user,
        Some(f.uid),
        Some(old_id),
        Selection::All,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(cleared_old.deleted, 1);
    assert!(new_sandbox.join("Download/new.txt").exists());
}

#[test]
fn unknown_install_id_fails_without_touching_replacement_files() {
    let f = StorageFixture::new("install-id-reject");
    let new_id = "22222222222222222222222222222222";
    let new_sandbox = f.add_entry("com.example.app", true, new_id);
    fs::write(new_sandbox.join("Download/new.txt"), "new").unwrap();

    let user = user_of(f.uid);
    let media_fn = f.media_fn();
    let wrong_id = "99999999999999999999999999999999";

    assert!(
        list(
            &f.reader(),
            "com.example.app",
            user,
            Some(f.uid),
            Some(wrong_id),
            &media_fn,
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    assert!(
        clear(
            &f.reader(),
            "com.example.app",
            user,
            Some(f.uid),
            Some(wrong_id),
            Selection::All,
            &media_fn,
            &Dir::is_fscrypt_locked,
            None,
            f.uid,
        )
        .is_err()
    );
    assert!(new_sandbox.join("Download/new.txt").exists());
}

#[test]
fn export_collision_truncates_long_utf8_filename_within_component_limit() {
    let long_stem = "图".repeat(83); // 249 bytes + ".jpg" (4 bytes) = 253 bytes
    let candidate = export::numbered_name(&long_stem, Some("jpg"), 1);
    assert!(candidate.len() <= 255);
    assert!(candidate.ends_with(" (1).jpg"));

    let f = StorageFixture::new("long-name-collision");
    let sandbox = f.add_entry("com.example.long", true, "44444444444444444444444444444444");
    let user = user_of(f.uid);
    let media_fn = f.media_fn();
    let name = format!("{long_stem}.jpg");
    fs::write(sandbox.join("Pictures").join(&name), "v1").unwrap();
    let first = export(
        &f.reader(),
        "com.example.long",
        user,
        None,
        None,
        Selection::All,
        false,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(first.exported, 1);

    // Second export collides and must succeed without ENAMETOOLONG.
    let second = export(
        &f.reader(),
        "com.example.long",
        user,
        None,
        None,
        Selection::All,
        true,
        &media_fn,
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(second.exported, 1);
    assert_eq!(second.removed, 1);
    assert!(second.exported_paths[0].ends_with(" (1).jpg"));
}

#[test]
fn export_preserves_partial_counts_when_later_file_fails() {
    let f = StorageFixture::new("export-partial");
    let sandbox = f.add_entry("com.example.part", true, "33333333333333333333333333333333");
    let user = user_of(f.uid);
    let media = f.media(user);
    fs::write(sandbox.join("Pictures/ok.jpg"), "image-bytes").unwrap();
    fs::write(sandbox.join("Download/fail.txt"), "doc-bytes").unwrap();

    // Plant a symlink only at Download/BigBrother so the first file exports cleanly
    // and the second fails mid-command.
    let planted_dir = f.dir.join("planted");
    fs::create_dir(&planted_dir).unwrap();
    fs::create_dir_all(media.join("Download")).unwrap();
    symlink(&planted_dir, media.join("Download/BigBrother")).unwrap();

    let res = export(
        &f.reader(),
        "com.example.part",
        user,
        Some(f.uid),
        None,
        Selection::Paths(vec!["Pictures/ok.jpg".into(), "Download/fail.txt".into()]),
        true,
        &f.media_fn(),
        &Dir::is_fscrypt_locked,
        None,
        f.uid,
    )
    .unwrap();
    assert_eq!(res.exported, 1);
    assert_eq!(res.removed, 1);
    assert!(res.partial_error.is_some());
    assert!(
        media
            .join("Pictures/BigBrother/com.example.part/ok.jpg")
            .exists()
    );
    assert!(sandbox.join("Download/fail.txt").exists());
}

#[test]
fn imports_only_complete_files_without_overwriting_or_following_links() {
    let fixture = StorageFixture::new("import");
    let path = fixture.add_entry("com.example.app", true, "cookie");
    let dir = Dir::open(&path).unwrap();
    let parent = Dir::open(path.parent().unwrap()).unwrap();
    let mut file = import::temporary(&parent).unwrap();
    assert!(import::copy(&b"\0\0\0\x03ab"[..], &mut file, None, &path).is_err());
    assert!(!path.join("demo.txt").exists());
    drop(file);
    let mut file = import::temporary(&parent).unwrap();
    let input = b"\0\0\0\x03a\0b\0\0\0\0";
    assert!(import::copy(&input[..], &mut Vec::new(), Some(4), &path).is_err());
    assert!(import::copy(&input[..10], &mut Vec::new(), None, &path).is_err());
    assert!(import::copy(&b"\0\x02\0\0"[..], &mut Vec::new(), None, &path).is_err());
    assert_eq!(
        import::copy(&input[..], &mut file, Some(3), &path).unwrap(),
        3
    );
    assert_eq!(
        import::copy(&b"\0\0\0\0"[..], &mut Vec::new(), Some(0), &path).unwrap(),
        0
    );
    std::os::unix::fs::symlink(fixture.dir.join("outside"), path.join("link")).unwrap();
    assert!(import::publish(&file, &dir, "link").is_err());
    assert!(!fixture.dir.join("outside").exists());
    import::publish(&file, &dir, "demo.txt").unwrap();
    let other = import::temporary(&parent).unwrap();
    assert!(import::publish(&other, &dir, "demo.txt").is_err());
    assert_eq!(fs::read(path.join("demo.txt")).unwrap(), b"a\0b");
    for invalid in [
        "",
        "Android",
        "..",
        "/tmp/name",
        "dir/file",
        "x\\y",
        ".hidden",
        "a\u{202e}b",
        "a\n",
        "test.",
    ] {
        assert!(import::validate_name(invalid).is_err());
    }
}

#[test]
fn imports_require_the_active_generation_and_isolated_storage_at_publication() {
    let f = StorageFixture::new("import-release");
    f.add_entry("com.example.app", true, "cookie");
    let read = f.reader();
    let target = import::Target {
        uid: f.uid,
        package: "com.example.app".into(),
        install_id: "cookie".into(),
        name: "sample".into(),
        size: None,
    };
    assert!(target.active(&read).is_ok());
    let store = SandboxStore::open(&f.db).unwrap();
    store.put_sandbox_global(&[("storage", "off")]).unwrap();
    assert!(target.active(&read).is_err());
    store.put_sandbox_global(&[("storage", "on")]).unwrap();
    f.add_entry("com.example.app", false, "cookie");
    assert!(target.active(&read).is_err());
    f.add_entry("com.example.app", true, "other");
    assert!(target.active(&read).is_err());
}

#[test]
fn alias_resolution_fails_closed_when_user_de_root_is_unavailable() {
    let f = StorageFixture::new("alias-fail-closed");
    f.add_entry("com.example.primary", true, "a".repeat(32).as_str());
    let store = SandboxStore::open(&f.db).unwrap();
    store
        .put_sandbox_packages(
            f.uid,
            &["com.example.primary".into(), "com.example.alias".into()],
        )
        .unwrap();
    let missing_root = f.dir.join("missing_user_de");
    let media_fn = f.media_fn();
    let user = user_of(f.uid);

    // Without a verifiable DE root, alias lookup must not fail open.
    assert!(
        list(
            &f.reader(),
            "com.example.alias",
            user,
            None,
            None,
            &media_fn,
            &Dir::is_fscrypt_locked,
            Some(&missing_root),
            f.uid,
        )
        .is_err()
    );
}
