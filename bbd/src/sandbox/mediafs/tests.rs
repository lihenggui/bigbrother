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
    fs,
    io::{BufRead as _, BufReader, IoSlice, Read as _, Write as _},
    mem::{MaybeUninit, size_of},
    os::{
        fd::{AsFd as _, BorrowedFd, OwnedFd},
        unix::net::{UnixListener, UnixStream},
    },
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    thread,
    time::Duration,
};

use rustix::net::{SendAncillaryBuffer, SendAncillaryMessage, SendFlags, sendmsg};

use super::{
    broker::{list_over, open_fd_over},
    ops::{FsState, Names, Shared, handle_request},
    process::{Meta, mounted_dev_from, mounts_at_or_under, parse_meta},
    protocol::{
        FATTR_FH, FATTR_MODE, FATTR_SIZE, FUSE_BATCH_FORGET, FUSE_CREATE, FUSE_FORGET,
        FUSE_GETATTR, FUSE_GETATTR_FH, FUSE_LOOKUP, FUSE_MKDIR, FUSE_OPEN, FUSE_OPENDIR, FUSE_READ,
        FUSE_READDIR, FUSE_READDIRPLUS, FUSE_RELEASE, FUSE_RELEASEDIR, FUSE_RENAME, FUSE_RMDIR,
        FUSE_SETATTR, FUSE_UNLINK, FUSE_WRITE, FuseAttrOut, FuseBatchForgetIn, FuseCreateIn,
        FuseDirent, FuseDirentPlus, FuseEntryOut, FuseForgetIn, FuseForgetOne, FuseGetattrIn,
        FuseInHeader, FuseMkdirIn, FuseOpenIn, FuseOpenOut, FuseOutHeader, FuseReadIn,
        FuseReleaseIn, FuseRenameIn, FuseSetattrIn, FuseWriteIn, WireType, align8, as_bytes,
        read_struct,
    },
    tree::{MediaItem, MediaTree, NodeKey, NodeTable, Origin, join_rel, sanitize_rel},
};
use crate::{
    dir::Dir,
    sandbox::{folders::Folders, items::View},
    sync::lock,
};

mod shared;

static NEXT_UNIQUE: AtomicU64 = AtomicU64::new(1);

struct TempUpper {
    dir: PathBuf,
    state: Arc<FsState>,
}

impl TempUpper {
    fn new(tag: &str) -> Self {
        let dir = std::env::temp_dir().join(format!(
            "bb_mediafs_test_{tag}_{}_{}",
            std::process::id(),
            NEXT_UNIQUE.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let state = Arc::new(FsState::new(
            "com.example.test".into(),
            10214,
            PathBuf::from("/nonexistent/media_broker.sock"),
            Dir::open(&dir).unwrap(),
            true,
            Shared::default(),
        ));
        state.set_media_for_test(MediaTree::default());
        Self { dir, state }
    }
}

impl Drop for TempUpper {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

fn call_fuse(state: &Arc<FsState>, opcode: u32, nodeid: u64, body: &[u8]) -> (i32, Vec<u8>) {
    let (mut reader, writer) = UnixStream::pair().unwrap();
    reader
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let unique = NEXT_UNIQUE.fetch_add(1, Ordering::Relaxed);
    let hdr = FuseInHeader {
        len: (size_of::<FuseInHeader>() + body.len()) as u32,
        opcode,
        unique,
        nodeid,
        uid: 10214,
        gid: 1023,
        pid: 1234,
        padding: 0,
    };
    let mut req = Vec::with_capacity(hdr.len as usize);
    req.extend_from_slice(as_bytes(&hdr));
    req.extend_from_slice(body);
    let dev = Arc::new(OwnedFd::from(writer));
    handle_request(&dev, state, &req);
    drop(dev);
    let mut resp = Vec::new();
    reader.read_to_end(&mut resp).unwrap();
    let out_hdr = read_struct::<FuseOutHeader>(&resp).expect("valid FuseOutHeader");
    assert_eq!(out_hdr.unique, unique);
    assert_eq!(out_hdr.len as usize, resp.len());
    (out_hdr.error, resp[size_of::<FuseOutHeader>()..].to_vec())
}

fn call_fuse_noreply(state: &Arc<FsState>, opcode: u32, nodeid: u64, body: &[u8]) {
    let (_reader, writer) = UnixStream::pair().unwrap();
    let hdr = FuseInHeader {
        len: (size_of::<FuseInHeader>() + body.len()) as u32,
        opcode,
        unique: NEXT_UNIQUE.fetch_add(1, Ordering::Relaxed),
        nodeid,
        uid: 10214,
        gid: 1023,
        pid: 1234,
        padding: 0,
    };
    let mut req = Vec::with_capacity(hdr.len as usize);
    req.extend_from_slice(as_bytes(&hdr));
    req.extend_from_slice(body);
    handle_request(&Arc::new(OwnedFd::from(writer)), state, &req);
}

fn body_with_cstr<T: WireType>(val: &T, name: &str) -> Vec<u8> {
    let mut buf = as_bytes(val).to_vec();
    buf.extend_from_slice(name.as_bytes());
    buf.push(0);
    buf
}

fn cstr_body(name: &str) -> Vec<u8> {
    let mut buf = name.as_bytes().to_vec();
    buf.push(0);
    buf
}

#[test]
fn rename_over_open_file_then_ftruncate_truncates_original_not_replacement() {
    let env = TempUpper::new("rename_ftruncate");
    fs::write(env.dir.join("destination"), b"original-data").unwrap();
    fs::write(env.dir.join("temporary"), b"replacement-data-must-stay").unwrap();

    // 1. Lookup and open "destination".
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("destination"));
    assert_eq!(err, 0);
    let dst_entry = read_struct::<FuseEntryOut>(&payload).unwrap();
    let open_in = FuseOpenIn {
        flags: libc::O_RDWR as u32,
        open_flags: 0,
    };
    let (err, payload) = call_fuse(&env.state, FUSE_OPEN, dst_entry.nodeid, as_bytes(&open_in));
    assert_eq!(err, 0);
    let open_out = read_struct::<FuseOpenOut>(&payload).unwrap();

    // 2. Rename "temporary" over "destination".
    let ren = FuseRenameIn { newdir: 1 };
    let mut ren_body = as_bytes(&ren).to_vec();
    ren_body.extend_from_slice(b"temporary\0destination\0");
    let (err, _) = call_fuse(&env.state, FUSE_RENAME, 1, &ren_body);
    assert_eq!(err, 0);

    // 3. ftruncate(fd, 0) via FATTR_FH on the original open handle.
    let mut set_in = read_struct::<FuseSetattrIn>(&[0; size_of::<FuseSetattrIn>()]).unwrap();
    set_in.valid = FATTR_SIZE | FATTR_FH;
    set_in.fh = open_out.fh;
    set_in.size = 0;
    let (err, payload) = call_fuse(
        &env.state,
        FUSE_SETATTR,
        dst_entry.nodeid,
        as_bytes(&set_in),
    );
    assert_eq!(err, 0);
    let attr_out = read_struct::<FuseAttrOut>(&payload).unwrap();
    assert_eq!(attr_out.attr.size, 0);

    // The replacement file at "destination" must remain untouched.
    assert_eq!(
        fs::read(env.dir.join("destination")).unwrap(),
        b"replacement-data-must-stay"
    );

    let rel_in = FuseReleaseIn {
        fh: open_out.fh,
        flags: 0,
        release_flags: 0,
        lock_owner: 0,
    };
    let (err, _) = call_fuse(
        &env.state,
        FUSE_RELEASE,
        dst_entry.nodeid,
        as_bytes(&rel_in),
    );
    assert_eq!(err, 0);
}

#[test]
fn open_unlink_read_getattr_and_release_preserves_unlinked_inode_until_release() {
    let env = TempUpper::new("open_unlink");
    fs::write(env.dir.join("temp.txt"), b"hello-unlinked").unwrap();

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("temp.txt"));
    assert_eq!(err, 0);
    let entry = read_struct::<FuseEntryOut>(&payload).unwrap();

    let open_in = FuseOpenIn {
        flags: libc::O_RDONLY as u32,
        open_flags: 0,
    };
    let (err, payload) = call_fuse(&env.state, FUSE_OPEN, entry.nodeid, as_bytes(&open_in));
    assert_eq!(err, 0);
    let open_out = read_struct::<FuseOpenOut>(&payload).unwrap();

    // Unlink while handle is still open.
    let (err, _) = call_fuse(&env.state, FUSE_UNLINK, 1, &cstr_body("temp.txt"));
    assert_eq!(err, 0);
    assert!(!env.dir.join("temp.txt").exists());

    // Reading and getattr via fh (and without fh) must still succeed.
    let read_in = FuseReadIn {
        fh: open_out.fh,
        offset: 0,
        size: 64,
        read_flags: 0,
        lock_owner: 0,
        flags: 0,
        padding: 0,
    };
    let (err, data) = call_fuse(&env.state, FUSE_READ, entry.nodeid, as_bytes(&read_in));
    assert_eq!(err, 0);
    assert_eq!(data, b"hello-unlinked");

    let ga_in = FuseGetattrIn {
        getattr_flags: FUSE_GETATTR_FH,
        dummy: 0,
        fh: open_out.fh,
    };
    let (err, payload) = call_fuse(&env.state, FUSE_GETATTR, entry.nodeid, as_bytes(&ga_in));
    assert_eq!(err, 0);
    assert_eq!(read_struct::<FuseAttrOut>(&payload).unwrap().attr.size, 14);

    // Releasing and forgetting reclaims the node.
    let rel_in = FuseReleaseIn {
        fh: open_out.fh,
        flags: 0,
        release_flags: 0,
        lock_owner: 0,
    };
    assert_eq!(
        call_fuse(&env.state, FUSE_RELEASE, entry.nodeid, as_bytes(&rel_in)).0,
        0
    );
    let forget = FuseForgetIn { nlookup: 1 };
    call_fuse_noreply(&env.state, FUSE_FORGET, entry.nodeid, as_bytes(&forget));
    assert_eq!(lock(&env.state.nodes).node_count(), 1);
}

#[test]
fn directory_rename_updates_cached_descendant_paths() {
    let env = TempUpper::new("dir_rename");
    fs::create_dir_all(env.dir.join("old_dir")).unwrap();
    fs::write(env.dir.join("old_dir/child.txt"), b"descendant").unwrap();

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("old_dir"));
    assert_eq!(err, 0);
    let dir_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, dir_ino, &cstr_body("child.txt"));
    assert_eq!(err, 0);
    let child_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;

    let ren = FuseRenameIn { newdir: 1 };
    let mut ren_body = as_bytes(&ren).to_vec();
    ren_body.extend_from_slice(b"old_dir\0new_dir\0");
    assert_eq!(call_fuse(&env.state, FUSE_RENAME, 1, &ren_body).0, 0);

    // Previously looked-up descendant must still resolve via its original inode.
    let ga_in = FuseGetattrIn {
        getattr_flags: 0,
        dummy: 0,
        fh: 0,
    };
    let (err, payload) = call_fuse(&env.state, FUSE_GETATTR, child_ino, as_bytes(&ga_in));
    assert_eq!(err, 0);
    assert_eq!(read_struct::<FuseAttrOut>(&payload).unwrap().attr.size, 10);
}

#[test]
fn repeated_root_opendir_always_returns_all_private_entries() {
    let env = TempUpper::new("root_readdir");
    fs::write(env.dir.join("alpha.txt"), b"1").unwrap();
    fs::write(env.dir.join("beta.txt"), b"2").unwrap();
    fs::create_dir_all(env.dir.join("Pictures")).unwrap();

    for _ in 0..3 {
        let (err, payload) = call_fuse(&env.state, FUSE_OPENDIR, 1, &[]);
        assert_eq!(err, 0);
        let fh = read_struct::<FuseOpenOut>(&payload).unwrap().fh;

        let rd = FuseReadIn {
            fh,
            offset: 0,
            size: 4096,
            read_flags: 0,
            lock_owner: 0,
            flags: 0,
            padding: 0,
        };
        let (err, raw) = call_fuse(&env.state, FUSE_READDIR, 1, as_bytes(&rd));
        assert_eq!(err, 0);
        let names = parse_dirent_names(&raw);
        assert!(names.contains(&"alpha.txt".to_owned()), "got {names:?}");
        assert!(names.contains(&"beta.txt".to_owned()), "got {names:?}");
        assert!(names.contains(&"Pictures".to_owned()), "got {names:?}");

        let rel = FuseReleaseIn {
            fh,
            flags: 0,
            release_flags: 0,
            lock_owner: 0,
        };
        assert_eq!(
            call_fuse(&env.state, FUSE_RELEASEDIR, 1, as_bytes(&rel)).0,
            0
        );
    }
    // Plain READDIR must not retain zero-reference nodes in NodeTable.
    assert_eq!(lock(&env.state.nodes).node_count(), 1);
}

#[test]
fn readdirplus_and_batch_forget_account_for_lookup_references() {
    let env = TempUpper::new("readdirplus_forget");
    fs::write(env.dir.join("one.txt"), b"a").unwrap();
    fs::write(env.dir.join("two.txt"), b"b").unwrap();

    let (err, payload) = call_fuse(&env.state, FUSE_OPENDIR, 1, &[]);
    assert_eq!(err, 0);
    let fh = read_struct::<FuseOpenOut>(&payload).unwrap().fh;

    let rd = FuseReadIn {
        fh,
        offset: 0,
        size: 8192,
        read_flags: 0,
        lock_owner: 0,
        flags: 0,
        padding: 0,
    };
    let (err, raw) = call_fuse(&env.state, FUSE_READDIRPLUS, 1, as_bytes(&rd));
    assert_eq!(err, 0);
    let inos = parse_direntplus_inos(&raw);
    assert_eq!(inos.len(), 2);
    assert_eq!(lock(&env.state.nodes).node_count(), 3);

    let batch = FuseBatchForgetIn {
        count: inos.len() as u32,
        dummy: 0,
    };
    let mut body = as_bytes(&batch).to_vec();
    for ino in inos {
        let one = FuseForgetOne {
            nodeid: ino,
            nlookup: 1,
        };
        body.extend_from_slice(as_bytes(&one));
    }
    call_fuse_noreply(&env.state, FUSE_BATCH_FORGET, 0, &body);
    assert_eq!(lock(&env.state.nodes).node_count(), 1);
}

#[test]
fn media_files_are_read_only_and_private_files_are_writable() {
    let env = TempUpper::new("media_ro");
    let mut tree = MediaTree::default();
    tree.insert(
        "DCIM/Camera/photo.jpg".into(),
        MediaItem {
            kind: 'I',
            id: 99,
            size: 2018,
            mtime: 1_700_000_000,
        },
    );
    env.state.set_media_for_test(tree);

    let (err, p1) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
    assert_eq!(err, 0);
    let dcim = read_struct::<FuseEntryOut>(&p1).unwrap().nodeid;
    let (err, p2) = call_fuse(&env.state, FUSE_LOOKUP, dcim, &cstr_body("Camera"));
    assert_eq!(err, 0);
    let cam = read_struct::<FuseEntryOut>(&p2).unwrap().nodeid;
    let (err, p3) = call_fuse(&env.state, FUSE_LOOKUP, cam, &cstr_body("photo.jpg"));
    assert_eq!(err, 0);
    let photo = read_struct::<FuseEntryOut>(&p3).unwrap();
    assert_eq!(Origin::from_ino(photo.nodeid), Origin::Media);

    // Attempting write-open, create-over, or unlink on media must return EROFS.
    let wr_open = FuseOpenIn {
        flags: libc::O_WRONLY as u32,
        open_flags: 0,
    };
    assert_eq!(
        call_fuse(&env.state, FUSE_OPEN, photo.nodeid, as_bytes(&wr_open)).0,
        -libc::EROFS
    );
    let create_in = FuseCreateIn {
        flags: (libc::O_WRONLY | libc::O_CREAT) as u32,
        mode: 0o660,
        umask: 0,
        open_flags: 0,
    };
    assert_eq!(
        call_fuse(
            &env.state,
            FUSE_CREATE,
            cam,
            &body_with_cstr(&create_in, "photo.jpg")
        )
        .0,
        -libc::EROFS
    );
    assert_eq!(
        call_fuse(&env.state, FUSE_UNLINK, cam, &cstr_body("photo.jpg")).0,
        -libc::EROFS
    );

    // Creating a new private file inside the same synthetic directory succeeds.
    let (err, _) = call_fuse(
        &env.state,
        FUSE_CREATE,
        cam,
        &body_with_cstr(&create_in, "note.txt"),
    );
    assert_eq!(err, 0);
    assert!(env.dir.join("DCIM/Camera/note.txt").is_file());
    let mk_in = super::protocol::FuseMkdirIn {
        mode: 0o770,
        umask: 0,
    };
    assert_eq!(
        call_fuse(&env.state, FUSE_MKDIR, 1, &body_with_cstr(&mk_in, "NewDir")).0,
        0
    );
}

#[test]
fn inode_low_two_bits_encode_origin_and_reallocate_on_key_change() {
    let mut table = NodeTable::new();
    let priv_ino = table.lookup_or_alloc(
        "Pictures/a.txt",
        Origin::Private,
        NodeKey::Private { dev: 1, ino: 10 },
    );
    let media_ino = table.lookup_or_alloc(
        "DCIM/Camera/photo.jpg",
        Origin::Media,
        NodeKey::Media { kind: 'I', id: 7 },
    );
    let synth_ino =
        table.lookup_or_alloc("Download/OPPO 互联", Origin::Synthetic, NodeKey::Synthetic);

    assert_eq!(Origin::from_ino(priv_ino), Origin::Private);
    assert_eq!(Origin::from_ino(media_ino), Origin::Media);
    assert_eq!(Origin::from_ino(synth_ino), Origin::Synthetic);

    // Replacing a media file with a new ID allocates a fresh inode.
    let replaced = table.lookup_or_alloc(
        "DCIM/Camera/photo.jpg",
        Origin::Media,
        NodeKey::Media { kind: 'I', id: 8 },
    );
    assert_ne!(replaced, media_ino);
    assert_eq!(Origin::from_ino(replaced), Origin::Media);
}

#[test]
fn sanitize_rel_and_join_rel_reject_unsafe_paths() {
    assert_eq!(
        sanitize_rel("Download/OPPO 互联/video.mp4").as_deref(),
        Some("Download/OPPO 互联/video.mp4")
    );
    for bad in [
        "",
        "/DCIM/a.jpg",
        "DCIM/a.jpg/",
        "DCIM/../secret.jpg",
        "DCIM/./a.jpg",
        "DCIM/a\tb.jpg",
        "Android/data/com.example/a.jpg",
        "Android/obb/com.example/a.jpg",
        "Android/media/com.example/a.jpg",
    ] {
        assert!(sanitize_rel(bad).is_none(), "should reject {bad:?}");
    }
    assert_eq!(join_rel("DCIM", "Camera").as_deref(), Some("DCIM/Camera"));
    assert!(join_rel("DCIM", "..").is_none());
    assert!(join_rel("DCIM", "a/b").is_none());
}

#[test]
fn broker_list_validates_request_and_requires_end_sentinel() {
    let (client, server) = UnixStream::pair().unwrap();
    let handle = thread::spawn(move || {
        let mut reader = BufReader::new(server);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert_eq!(line, "LIST 10214 com.example.gallery\n");
        let mut s = reader.into_inner();
        let _ = s.write_all(
            b"MEDIA\tI\t10\t2048\t1700000001\tDCIM/Camera/a.jpg\n\
              MEDIA\tV\t20\t91738\t1700000002\tDownload/OPPO \xE4\xBA\x92\xE8\x81\x94/v.mp4\n\
              END\n",
        );
    });
    let tree = list_over(client, 10214, "com.example.gallery").unwrap();
    handle.join().unwrap();
    assert_eq!(tree.files.len(), 2);
    assert_eq!(tree.files["Download/OPPO 互联/v.mp4"].id, 20);

    // Truncated stream without END must be rejected.
    let (client2, mut server2) = UnixStream::pair().unwrap();
    let handle2 = thread::spawn(move || {
        let mut line = String::new();
        let _ = BufReader::new(&mut server2).read_line(&mut line);
        let _ = server2.write_all(b"MEDIA\tI\t10\t2048\t1700000001\tDCIM/Camera/a.jpg\n");
    });
    assert!(list_over(client2, 10214, "com.example.gallery").is_err());
    handle2.join().unwrap();

    // Explicit ERR must be rejected.
    let (client3, mut server3) = UnixStream::pair().unwrap();
    let handle3 = thread::spawn(move || {
        let mut line = String::new();
        let _ = BufReader::new(&mut server3).read_line(&mut line);
        let _ = server3.write_all(b"MEDIA\tI\t10\t2048\t1700000001\tDCIM/Camera/a.jpg\nERR\n");
    });
    assert!(list_over(client3, 10214, "com.example.gallery").is_err());
    handle3.join().unwrap();
}

#[test]
fn broker_open_fd_handles_split_reply_and_rejects_multiple_fds() {
    // Split stream framing ("F" with SCM_RIGHTS, then "D\n" in a second write).
    let (client, server) = UnixStream::pair().unwrap();
    let handle = thread::spawn(move || {
        let mut reader = BufReader::new(server);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert_eq!(line, "OPEN 10214 com.example.gallery I 10\n");
        let mut s = reader.into_inner();
        let (r_end, mut w_end) = UnixStream::pair().unwrap();
        let _ = w_end.write_all(b"redacted-media-bytes");
        drop(w_end);
        send_fds(&s, b"F", &[r_end.as_fd()]);
        let _ = s.write_all(b"D\n");
    });
    let received = open_fd_over(client, 10214, "com.example.gallery", 'I', 10).unwrap();
    handle.join().unwrap();
    let mut content = String::new();
    fs::File::from(received)
        .read_to_string(&mut content)
        .unwrap();
    assert_eq!(content, "redacted-media-bytes");

    // Multiple descriptors in a single SCM_RIGHTS header must be rejected and closed.
    let (client2, server2) = UnixStream::pair().unwrap();
    let handle2 = thread::spawn(move || {
        let mut reader = BufReader::new(server2);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        let s = reader.into_inner();
        let (r1, _w1) = UnixStream::pair().unwrap();
        let (r2, _w2) = UnixStream::pair().unwrap();
        send_fds(&s, b"FD\n", &[r1.as_fd(), r2.as_fd()]);
    });
    assert!(open_fd_over(client2, 10214, "com.example.gallery", 'I', 10).is_err());
    handle2.join().unwrap();
}

#[test]
fn mountinfo_helpers_identify_nested_mounts_and_fuse_device() {
    let mountinfo = "\
100 25 254:1 /adb/big_brother/mediafs /data/adb/big_brother/mediafs rw,relatime - f2fs /dev/dm-1 rw\n\
101 100 0:142 / /data/adb/big_brother/mediafs/10214-abc rw,nosuid,nodev - fuse fuse rw\n\
102 25 254:1 /other /data/adb/big_brother/mediafs_other rw,relatime shared:5 - f2fs /dev/dm-1 rw\n";
    let root = Path::new("/data/adb/big_brother/mediafs");
    let found = mounts_at_or_under(mountinfo, root);
    assert_eq!(
        found,
        vec![
            "/data/adb/big_brother/mediafs".to_owned(),
            "/data/adb/big_brother/mediafs/10214-abc".to_owned()
        ]
    );
    assert_eq!(
        mounted_dev_from(mountinfo, &root.join("10214-abc")),
        Some((0, 142))
    );
    assert_eq!(mounted_dev_from(mountinfo, root), None);
    assert_eq!(align8(9), 16);
}

#[test]
fn stale_media_cache_expires_on_read_without_serving_old_metadata() {
    let env = TempUpper::new("stale_expiry");
    let mut tree = MediaTree::default();
    tree.insert(
        "DCIM/photo.jpg".into(),
        MediaItem {
            kind: 'I',
            id: 101,
            size: 1234,
            mtime: 1_700_000_000,
        },
    );
    env.state.set_media_for_test(tree);

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
    assert_eq!(err, 0);
    let dcim_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, dcim_ino, &cstr_body("photo.jpg"));
    assert_eq!(err, 0);
    let photo_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;

    // Age cached snapshot past STALE_EXPIRY (30s). Even with no refresh worker running,
    // subsequent GETATTR and LOOKUP must expire the cache instead of serving old metadata.
    env.state.age_media_for_test(Duration::from_secs(60));
    let ga_in = FuseGetattrIn {
        getattr_flags: 0,
        dummy: 0,
        fh: 0,
    };
    let (err, _) = call_fuse(&env.state, FUSE_GETATTR, photo_ino, as_bytes(&ga_in));
    assert_eq!(err, -libc::ENOENT);
    let (err, _) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
    assert_eq!(err, -libc::ENOENT);
}

#[test]
fn direct_lookup_waits_for_initial_broker_snapshot() {
    with_broker_listing_first_photo("init_lookup", |_, state| {
        // Direct LOOKUP before any OPENDIR must wait briefly for the initial snapshot.
        let (err, payload) = call_fuse(state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
        assert_eq!(err, 0);
        let dcim_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
        let (err, payload) = call_fuse(state, FUSE_LOOKUP, dcim_ino, &cstr_body("first.jpg"));
        assert_eq!(err, 0);
        let photo = read_struct::<FuseEntryOut>(&payload).unwrap();
        assert_eq!(photo.attr.size, 4096);
    });
}

#[test]
fn a_private_directory_with_media_in_it_is_not_removed() {
    with_broker_listing_first_photo("merged_rmdir", |dir, state| {
        fs::create_dir(dir.join("DCIM")).unwrap();
        // The private directory is found with no media listed yet.
        let (err, _) = call_fuse(state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
        assert_eq!(err, 0);
        let (err, _) = call_fuse(state, FUSE_RMDIR, 1, &cstr_body("DCIM"));
        assert_eq!(err, -libc::ENOTEMPTY);
        assert!(dir.join("DCIM").exists());
    });
}

/// Run `check` on an empty private directory over a broker that lists one
/// photo, `DCIM/first.jpg`, when first asked.
fn with_broker_listing_first_photo(tag: &str, check: impl FnOnce(&Path, &Arc<FsState>)) {
    let dir = std::env::temp_dir().join(format!(
        "bb_mediafs_{tag}_{}_{}",
        std::process::id(),
        NEXT_UNIQUE.fetch_add(1, Ordering::Relaxed)
    ));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let sock_path = dir.join("broker.sock");
    let listener = UnixListener::bind(&sock_path).unwrap();
    let server = thread::spawn(move || {
        let (mut conn, _) = listener.accept().unwrap();
        let mut line = String::new();
        let _ = BufReader::new(&conn).read_line(&mut line);
        assert_eq!(line.trim(), "LIST 10214 com.example.test");
        conn.write_all(b"MEDIA\tI\t55\t4096\t1700000000\tDCIM/first.jpg\nEND\n")
            .unwrap();
        let _ = conn.shutdown(std::net::Shutdown::Write);
    });

    let state = Arc::new(FsState::new(
        "com.example.test".into(),
        10214,
        sock_path,
        Dir::open(&dir).unwrap(),
        true,
        Shared::default(),
    ));
    let refresh = state.start_refresh_worker().unwrap();

    check(&dir, &state);

    state.stop_refresh_worker();
    refresh.join().unwrap();
    server.join().unwrap();
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn private_files_are_found_without_asking_for_a_media_listing() {
    let env = TempUpper::new("private_lookup");
    fs::create_dir(env.dir.join("DCIM")).unwrap();
    fs::write(env.dir.join("DCIM/own.jpg"), b"own").unwrap();
    let mut tree = MediaTree::default();
    tree.insert(
        "DCIM/own.jpg".into(),
        MediaItem {
            kind: 'I',
            id: 101,
            size: 1234,
            mtime: 1_700_000_000,
        },
    );
    env.state.set_media_for_test(tree);
    env.state.age_media_for_test(Duration::from_secs(60));

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
    assert_eq!(err, 0);
    let dir = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, dir, &cstr_body("own.jpg"));
    assert_eq!(err, 0);
    let own = read_struct::<FuseEntryOut>(&payload).unwrap();
    assert_eq!(own.attr.size, 3);
    assert!(!env.state.refresh_requested_for_test());

    // A name the app has no file of its own for still needs one.
    let (err, _) = call_fuse(&env.state, FUSE_LOOKUP, dir, &cstr_body("other.jpg"));
    assert_eq!(err, -libc::ENOENT);
    assert!(env.state.refresh_requested_for_test());
}

#[test]
fn renaming_merged_directory_moves_private_entries_without_corrupting_media() {
    let env = TempUpper::new("merged_rename");
    fs::create_dir_all(env.dir.join("Album")).unwrap();
    fs::write(env.dir.join("Album/note.txt"), b"private").unwrap();

    let mut tree = MediaTree::default();
    tree.insert(
        "Album/shot.jpg".into(),
        MediaItem {
            kind: 'I',
            id: 77,
            size: 800,
            mtime: 1_700_000_000,
        },
    );
    env.state.set_media_for_test(tree);

    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("Album"));
    assert_eq!(err, 0);
    let album_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, album_ino, &cstr_body("note.txt"));
    assert_eq!(err, 0);
    let note_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, album_ino, &cstr_body("shot.jpg"));
    assert_eq!(err, 0);
    let shot_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;

    let ren = FuseRenameIn { newdir: 1 };
    let mut ren_body = as_bytes(&ren).to_vec();
    ren_body.extend_from_slice(b"Album\0AlbumMoved\0");
    assert_eq!(call_fuse(&env.state, FUSE_RENAME, 1, &ren_body).0, 0);

    // Private descendant moved with the renamed private directory.
    let ga_in = FuseGetattrIn {
        getattr_flags: 0,
        dummy: 0,
        fh: 0,
    };
    let (err, payload) = call_fuse(&env.state, FUSE_GETATTR, note_ino, as_bytes(&ga_in));
    assert_eq!(err, 0);
    assert_eq!(read_struct::<FuseAttrOut>(&payload).unwrap().attr.size, 7);

    // Old cached media inode was detached rather than rewritten to "AlbumMoved/shot.jpg".
    let (err, _) = call_fuse(&env.state, FUSE_GETATTR, shot_ino, as_bytes(&ga_in));
    assert_eq!(err, -libc::ENOENT);
    // Original lower-layer media path still resolves cleanly under "Album/shot.jpg".
    let (err, payload) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("Album"));
    assert_eq!(err, 0);
    let new_album_ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
    let (err, payload) = call_fuse(
        &env.state,
        FUSE_LOOKUP,
        new_album_ino,
        &cstr_body("shot.jpg"),
    );
    assert_eq!(err, 0);
    assert_eq!(
        read_struct::<FuseEntryOut>(&payload).unwrap().attr.size,
        800
    );
}

#[test]
fn setattr_strips_special_mode_bits_on_files_and_directories() {
    let env = TempUpper::new("setattr_mode");
    fs::write(env.dir.join("file.bin"), b"data").unwrap();
    fs::create_dir(env.dir.join("subdir")).unwrap();

    let (err, p_file) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("file.bin"));
    assert_eq!(err, 0);
    let file_ino = read_struct::<FuseEntryOut>(&p_file).unwrap().nodeid;

    let mut set_in = read_struct::<FuseSetattrIn>(&[0; size_of::<FuseSetattrIn>()]).unwrap();
    set_in.valid = FATTR_MODE;
    set_in.mode = 0o7755;
    let (err, payload) = call_fuse(&env.state, FUSE_SETATTR, file_ino, as_bytes(&set_in));
    assert_eq!(err, 0);
    let file_mode = read_struct::<FuseAttrOut>(&payload).unwrap().attr.mode & 0o7777;
    assert_eq!(file_mode, 0o0755);

    let (err, p_dir) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("subdir"));
    assert_eq!(err, 0);
    let dir_ino = read_struct::<FuseEntryOut>(&p_dir).unwrap().nodeid;

    set_in.mode = 0o7750;
    let (err, payload) = call_fuse(&env.state, FUSE_SETATTR, dir_ino, as_bytes(&set_in));
    assert_eq!(err, 0);
    let dir_mode = read_struct::<FuseAttrOut>(&payload).unwrap().attr.mode;
    assert_eq!(dir_mode & (libc::S_ISUID | libc::S_ISVTX), 0);
    assert_eq!(dir_mode & 0o0777, 0o0750);
}

#[test]
fn mkdir_and_create_refuse_to_shadow_lower_media_entries() {
    let env = TempUpper::new("lower_conflicts");
    let mut tree = MediaTree::default();
    tree.insert(
        "DCIM/Camera/photo.jpg".into(),
        MediaItem {
            kind: 'I',
            id: 42,
            size: 1024,
            mtime: 1_700_000_000,
        },
    );
    env.state.set_media_for_test(tree);

    let mk_in = FuseMkdirIn {
        mode: 0o770,
        umask: 0,
    };
    // Synthetic directory already exists in the lower media layer.
    assert_eq!(
        call_fuse(&env.state, FUSE_MKDIR, 1, &body_with_cstr(&mk_in, "DCIM")).0,
        -libc::EEXIST
    );
    // Creating a regular file with the same name as a synthetic media directory fails with EISDIR.
    let create_in = FuseCreateIn {
        flags: (libc::O_WRONLY | libc::O_CREAT) as u32,
        mode: 0o660,
        umask: 0,
        open_flags: 0,
    };
    assert_eq!(
        call_fuse(
            &env.state,
            FUSE_CREATE,
            1,
            &body_with_cstr(&create_in, "DCIM")
        )
        .0,
        -libc::EISDIR
    );
    assert!(!env.dir.join("DCIM").exists());

    // Making a directory over an existing lower media file fails with EEXIST.
    let (err, p1) = call_fuse(&env.state, FUSE_LOOKUP, 1, &cstr_body("DCIM"));
    assert_eq!(err, 0);
    let dcim_ino = read_struct::<FuseEntryOut>(&p1).unwrap().nodeid;
    let (err, p2) = call_fuse(&env.state, FUSE_LOOKUP, dcim_ino, &cstr_body("Camera"));
    assert_eq!(err, 0);
    let cam_ino = read_struct::<FuseEntryOut>(&p2).unwrap().nodeid;
    assert_eq!(
        call_fuse(
            &env.state,
            FUSE_MKDIR,
            cam_ino,
            &body_with_cstr(&mk_in, "photo.jpg")
        )
        .0,
        -libc::EEXIST
    );
    assert!(!env.dir.join("DCIM/Camera/photo.jpg").exists());
}

#[test]
fn parse_meta_reads_what_a_server_shows_and_the_formats_without_it() {
    let photos = View {
        photos: true,
        folders: Folders::default(),
    };
    assert_eq!(
        parse_meta("4242\n987654\ncom.example.gallery\n"),
        Some(Meta {
            pid: 4242,
            start_ticks: 987_654,
            package: "com.example.gallery".into(),
            view: photos.clone(),
        })
    );
    assert_eq!(
        parse_meta("4242\n987654\ncom.example.gallery\nno_photos Music\n"),
        Some(Meta {
            pid: 4242,
            start_ticks: 987_654,
            package: "com.example.gallery".into(),
            view: View {
                photos: false,
                folders: Folders::parse("Music"),
            },
        })
    );
    assert_eq!(
        parse_meta("4242\ncom.example.gallery"),
        Some(Meta {
            pid: 4242,
            start_ticks: 0,
            package: "com.example.gallery".into(),
            view: photos,
        })
    );
    assert_eq!(parse_meta("0\n10\ncom.example.gallery"), None);
    assert_eq!(parse_meta("4242\nnot_ticks\ncom.example.gallery"), None);
    assert_eq!(parse_meta("4242\n10\n\n"), None);
    assert_eq!(parse_meta("4242\n10\ncom.example.gallery\nextra"), None);
}

fn parse_dirent_names(buf: &[u8]) -> Vec<String> {
    let mut names = Vec::new();
    let mut pos = 0;
    while pos + size_of::<FuseDirent>() <= buf.len() {
        let d = read_struct::<FuseDirent>(&buf[pos..]).unwrap();
        let start = pos + size_of::<FuseDirent>();
        let end = start + d.namelen as usize;
        names.push(String::from_utf8_lossy(&buf[start..end]).into_owned());
        pos += align8(size_of::<FuseDirent>() + d.namelen as usize);
    }
    names
}

fn parse_direntplus_inos(buf: &[u8]) -> Vec<u64> {
    let mut inos = Vec::new();
    let mut pos = 0;
    while pos + size_of::<FuseDirentPlus>() <= buf.len() {
        let dp = read_struct::<FuseDirentPlus>(&buf[pos..]).unwrap();
        inos.push(dp.entry_out.nodeid);
        pos += align8(size_of::<FuseDirentPlus>() + dp.dirent.namelen as usize);
    }
    inos
}

fn send_fds(sock: &UnixStream, payload: &[u8], fds: &[BorrowedFd<'_>]) {
    let mut space = [MaybeUninit::uninit(); rustix::cmsg_space!(ScmRights(2))];
    let mut control = SendAncillaryBuffer::new(&mut space);
    assert!(control.push(SendAncillaryMessage::ScmRights(fds)));
    let sent = sendmsg(
        sock,
        &[IoSlice::new(payload)],
        &mut control,
        SendFlags::empty(),
    );
    assert_eq!(sent.unwrap(), payload.len());
}
