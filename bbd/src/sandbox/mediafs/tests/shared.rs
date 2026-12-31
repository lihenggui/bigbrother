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

//! The folders of the device's storage shared with the app.

use std::sync::{
    atomic::AtomicBool,
    mpsc::{Receiver, channel},
};

use super::*;

const FOLDER: &str = "Documents/Notes";

/// An app whose storage shows [`FOLDER`] of a made-up device.
struct SharedStorage {
    upper: TempUpper,
    device: PathBuf,
    state: Arc<FsState>,
}

impl SharedStorage {
    fn new(tag: &str) -> Self {
        Self::with_broker(tag, "/nonexistent/media_broker.sock".into())
    }

    fn with_broker(tag: &str, broker: PathBuf) -> Self {
        let upper = TempUpper::new(tag);
        let device = upper.dir.with_extension("device");
        fs::create_dir_all(device.join(FOLDER)).unwrap();
        fs::write(device.join(FOLDER).join("todo.txt"), b"milk").unwrap();
        fs::write(device.join("Documents/tax.txt"), b"secret").unwrap();
        Self::on(device, upper, broker)
    }

    /// Another app with the same folder.
    fn beside(&self, tag: &str) -> Self {
        let broker = "/nonexistent/media_broker.sock".into();
        Self::on(self.device.clone(), TempUpper::new(tag), broker)
    }

    fn on(device: PathBuf, upper: TempUpper, broker: PathBuf) -> Self {
        let folders = Folders::parse("Documents%2FNotes");
        let names = Names::new(device.clone(), device.join("Documents"));
        let state = Arc::new(FsState::new(
            "com.example.test".into(),
            10214,
            broker,
            Dir::open(&upper.dir).unwrap(),
            false,
            Shared::new(folders, device.clone(), names),
        ));
        Self {
            upper,
            device,
            state,
        }
    }

    fn real(&self, name: &str) -> PathBuf {
        self.device.join(FOLDER).join(name)
    }

    /// The inode of `path`, or the error of the lookup that fails.
    fn find(&self, path: &str) -> Result<u64, i32> {
        path.split('/')
            .filter(|name| !name.is_empty())
            .try_fold(1, |parent, name| {
                let (err, payload) = call_fuse(&self.state, FUSE_LOOKUP, parent, &cstr_body(name));
                if err != 0 {
                    return Err(-err);
                }
                Ok(read_struct::<FuseEntryOut>(&payload).unwrap().nodeid)
            })
    }

    fn names(&self, path: &str) -> Vec<String> {
        let ino = self.find(path).unwrap();
        let (err, payload) = call_fuse(&self.state, FUSE_OPENDIR, ino, &[]);
        assert_eq!(err, 0);
        let fh = read_struct::<FuseOpenOut>(&payload).unwrap().fh;
        let (err, raw) = call_fuse(&self.state, FUSE_READDIR, ino, &read_body(fh));
        assert_eq!(err, 0);
        let mut names = parse_dirent_names(&raw);
        names.retain(|name| name != "." && name != "..");
        names.sort();
        names
    }

    fn open(&self, path: &str, flags: i32) -> Result<(u64, u64), i32> {
        let ino = self.find(path)?;
        let open = FuseOpenIn {
            flags: flags as u32,
            open_flags: 0,
        };
        let (err, payload) = call_fuse(&self.state, FUSE_OPEN, ino, as_bytes(&open));
        if err != 0 {
            return Err(-err);
        }
        Ok((ino, read_struct::<FuseOpenOut>(&payload).unwrap().fh))
    }

    fn read(&self, (ino, fh): (u64, u64)) -> Vec<u8> {
        let (err, data) = call_fuse(&self.state, FUSE_READ, ino, &read_body(fh));
        assert_eq!(err, 0);
        data
    }

    fn write(&self, file: (u64, u64), data: &[u8]) -> i32 {
        self.write_at(file, 0, data)
    }

    fn write_at(&self, file: (u64, u64), offset: u64, data: &[u8]) -> i32 {
        self.write_as(libc::O_RDWR, file, offset, data)
    }

    /// With the flags the app has the file open with.
    fn write_as(&self, flags: i32, (ino, fh): (u64, u64), offset: u64, data: &[u8]) -> i32 {
        let write = FuseWriteIn {
            fh,
            offset,
            size: data.len() as u32,
            write_flags: 0,
            lock_owner: 0,
            flags: flags as u32,
            padding: 0,
        };
        let mut body = as_bytes(&write).to_vec();
        body.extend_from_slice(data);
        -call_fuse(&self.state, FUSE_WRITE, ino, &body).0
    }

    /// As the kernel does it for `truncate` and for an open with `O_TRUNC`.
    fn resize(&self, ino: u64, size: u64) -> i32 {
        let mut resize: FuseSetattrIn = read_struct(&[0; size_of::<FuseSetattrIn>()]).unwrap();
        resize.valid = FATTR_SIZE;
        resize.size = size;
        -call_fuse(&self.state, FUSE_SETATTR, ino, as_bytes(&resize)).0
    }

    /// As the kernel does it for `ftruncate`.
    fn resize_open(&self, (ino, fh): (u64, u64), size: u64) -> i32 {
        let mut resize: FuseSetattrIn = read_struct(&[0; size_of::<FuseSetattrIn>()]).unwrap();
        resize.valid = FATTR_SIZE | FATTR_FH;
        resize.size = size;
        resize.fh = fh;
        -call_fuse(&self.state, FUSE_SETATTR, ino, as_bytes(&resize)).0
    }

    /// The size `fstat` tells of an open file.
    fn size(&self, ino: u64) -> Result<u64, i32> {
        let (err, payload) = call_fuse(&self.state, FUSE_GETATTR, ino, &[]);
        if err != 0 {
            return Err(-err);
        }
        Ok(read_struct::<FuseAttrOut>(&payload).unwrap().attr.size)
    }

    fn close(&self, (ino, fh): (u64, u64)) {
        let release = FuseReleaseIn {
            fh,
            flags: 0,
            release_flags: 0,
            lock_owner: 0,
        };
        assert_eq!(
            call_fuse(&self.state, FUSE_RELEASE, ino, as_bytes(&release)).0,
            0
        );
    }

    fn create(&self, dir: &str, name: &str) -> Result<(u64, u64), i32> {
        self.create_in(self.find(dir)?, name)
    }

    fn create_in(&self, dir: u64, name: &str) -> Result<(u64, u64), i32> {
        let create = FuseCreateIn {
            flags: libc::O_RDWR as u32,
            mode: 0o600,
            umask: 0,
            open_flags: 0,
        };
        let body = body_with_cstr(&create, name);
        let (err, payload) = call_fuse(&self.state, FUSE_CREATE, dir, &body);
        if err != 0 {
            return Err(-err);
        }
        let ino = read_struct::<FuseEntryOut>(&payload).unwrap().nodeid;
        let open = read_struct::<FuseOpenOut>(&payload[size_of::<FuseEntryOut>()..]).unwrap();
        Ok((ino, open.fh))
    }

    fn mkdir(&self, dir: &str, name: &str) -> i32 {
        let body = body_with_cstr(
            &FuseMkdirIn {
                mode: 0o700,
                umask: 0,
            },
            name,
        );
        -call_fuse(&self.state, FUSE_MKDIR, self.find(dir).unwrap(), &body).0
    }

    fn remove(&self, opcode: u32, dir: &str, name: &str) -> i32 {
        -call_fuse(
            &self.state,
            opcode,
            self.find(dir).unwrap(),
            &cstr_body(name),
        )
        .0
    }

    fn rename(&self, (dir, name): (&str, &str), (new_dir, new_name): (&str, &str)) -> i32 {
        let rename = FuseRenameIn {
            newdir: self.find(new_dir).unwrap(),
        };
        let mut body = body_with_cstr(&rename, name);
        body.extend_from_slice(&cstr_body(new_name));
        -call_fuse(&self.state, FUSE_RENAME, self.find(dir).unwrap(), &body).0
    }
}

impl Drop for SharedStorage {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.device);
    }
}

fn read_body(fh: u64) -> Vec<u8> {
    let read = FuseReadIn {
        fh,
        offset: 0,
        size: 4096,
        read_flags: 0,
        lock_owner: 0,
        flags: 0,
        padding: 0,
    };
    as_bytes(&read).to_vec()
}

/// A media broker that answers every request with a descriptor of `file`, or
/// without one with `END`, and passes the requests on.
fn broker(tag: &str, file: Option<PathBuf>) -> (PathBuf, Receiver<String>) {
    let sock = std::env::temp_dir().join(format!("bb_broker_{tag}_{}.sock", std::process::id()));
    let _ = fs::remove_file(&sock);
    let listener = UnixListener::bind(&sock).unwrap();
    let (requests, received) = channel();
    thread::spawn(move || {
        for conn in listener.incoming() {
            let mut conn = conn.unwrap();
            let mut line = String::new();
            BufReader::new(&conn).read_line(&mut line).unwrap();
            // First, for the test to find it once it has the answer.
            if requests.send(line.trim_end().to_owned()).is_err() {
                break;
            }
            match &file {
                Some(file) => send_fds(&conn, b"FD\n", &[fs::File::open(file).unwrap().as_fd()]),
                None => conn.write_all(b"END\n").unwrap(),
            }
        }
    });
    (sock, received)
}

/// Wait for the media library to be told of `name` in [`FOLDER`].
fn expect_scan(received: &Receiver<String>, name: &str) {
    assert_eq!(
        received.recv_timeout(Duration::from_secs(5)).unwrap(),
        format!("SCAN 10214 com.example.test {FOLDER}/{name}")
    );
}

#[test]
fn shows_a_shared_folder_and_nothing_beside_it() {
    let app = SharedStorage::new("shared_shows");
    assert_eq!(app.names(""), ["Documents"]);
    assert_eq!(app.names("Documents"), ["Notes"]);
    assert_eq!(app.names(FOLDER), ["todo.txt"]);
    assert_eq!(app.find("Documents/tax.txt"), Err(libc::ENOENT));
    let file = app
        .open("Documents/Notes/todo.txt", libc::O_RDONLY)
        .unwrap();
    assert_eq!(app.read(file), b"milk");
}

#[test]
fn what_the_app_does_in_a_shared_folder_reaches_the_device() {
    let app = SharedStorage::new("shared_writes");
    let file = app.open("Documents/Notes/todo.txt", libc::O_RDWR).unwrap();
    assert_eq!(app.write(file, b"eggs"), 0);
    app.close(file);
    assert_eq!(fs::read(app.real("todo.txt")).unwrap(), b"eggs");

    let file = app.create(FOLDER, "new.txt").unwrap();
    assert_eq!(app.write(file, b"new"), 0);
    app.close(file);
    assert_eq!(fs::read(app.real("new.txt")).unwrap(), b"new");

    assert_eq!(app.mkdir(FOLDER, "Old"), 0);
    assert_eq!(
        app.rename((FOLDER, "new.txt"), ("Documents/Notes/Old", "kept.txt")),
        0
    );
    assert_eq!(fs::read(app.real("Old/kept.txt")).unwrap(), b"new");
    assert_eq!(app.remove(FUSE_RMDIR, FOLDER, "Old"), libc::ENOTEMPTY);
    assert_eq!(
        app.remove(FUSE_UNLINK, "Documents/Notes/Old", "kept.txt"),
        0
    );
    assert_eq!(app.remove(FUSE_RMDIR, FOLDER, "Old"), 0);
    assert!(!app.real("Old").exists());
    // Nothing of it went to the app's own storage.
    assert_eq!(fs::read_dir(&app.upper.dir).unwrap().count(), 0);
}

#[test]
fn files_beside_a_shared_folder_stay_the_apps_own() {
    let app = SharedStorage::new("shared_beside");
    let file = app.create("Documents", "own.txt").unwrap();
    assert_eq!(app.write(file, b"own"), 0);
    app.close(file);
    assert_eq!(
        fs::read(app.upper.dir.join("Documents/own.txt")).unwrap(),
        b"own"
    );
    assert!(!app.device.join("Documents/own.txt").exists());
    assert_eq!(app.names("Documents"), ["Notes", "own.txt"]);
    // Moving between them is as between two file systems.
    assert_eq!(
        app.rename(("Documents", "own.txt"), (FOLDER, "own.txt")),
        libc::EXDEV
    );
    assert_eq!(
        app.rename((FOLDER, "todo.txt"), ("Documents", "todo.txt")),
        libc::EXDEV
    );
}

#[test]
fn the_shared_folder_itself_and_the_way_to_it_stay() {
    let app = SharedStorage::new("shared_itself");
    assert_ne!(app.remove(FUSE_RMDIR, "Documents", "Notes"), 0);
    assert_ne!(app.remove(FUSE_RMDIR, "", "Documents"), 0);
    assert_ne!(app.rename(("Documents", "Notes"), ("Documents", "Mine")), 0);
    assert_ne!(app.rename(("", "Documents"), ("", "Papers")), 0);
    assert!(app.real("todo.txt").exists());
}

#[test]
fn links_in_a_shared_folder_lead_nowhere() {
    let app = SharedStorage::new("shared_links");
    std::os::unix::fs::symlink(app.device.join("Documents/tax.txt"), app.real("tax")).unwrap();
    std::os::unix::fs::symlink(app.device.join("Documents"), app.real("up")).unwrap();
    assert_eq!(app.find("Documents/Notes/tax"), Err(libc::ENOENT));
    assert_eq!(app.find("Documents/Notes/up"), Err(libc::ENOENT));
}

#[test]
fn a_photo_is_read_without_its_location_and_kept_or_replaced_as_a_whole() {
    let without = std::env::temp_dir().join(format!("bb_redacted_{}.jpg", std::process::id()));
    fs::write(&without, b"no place").unwrap();
    let (sock, received) = broker("redacted", Some(without.clone()));
    let app = SharedStorage::with_broker("shared_photo", sock.clone());
    let photo = app.real("a b.JPG");
    fs::write(&photo, b"at home!").unwrap();

    let file = app.open("Documents/Notes/a b.JPG", libc::O_RDONLY).unwrap();
    assert_eq!(app.read(file), b"no place");
    app.close(file);

    // Changed in the middle, it could keep its location from being found.
    let file = app.open("Documents/Notes/a b.JPG", libc::O_RDWR).unwrap();
    assert_eq!(app.read(file), b"no place");
    assert_eq!(app.write_at(file, 2, b"??"), libc::EPERM);
    assert_eq!(app.resize(file.0, 4), libc::EPERM);
    assert_eq!(fs::read(&photo).unwrap(), b"at home!");
    assert_eq!(app.write_at(file, 8, b" more"), 0);
    assert_eq!(fs::read(&photo).unwrap(), b"at home! more");

    // Written anew it is the app's own, and read as it is.
    assert_eq!(app.resize(file.0, 0), 0);
    assert_eq!(app.write(file, b"taken here"), 0);
    assert_eq!(app.write_at(file, 6, b"HERE"), 0);
    assert_eq!(app.read(file), b"taken HERE");
    app.close(file);
    let requests = received
        .try_iter()
        .filter(|request| request.starts_with("SHARED"))
        .count();
    assert_eq!(requests, 2);
    let file = app.open("Documents/Notes/a b.JPG", libc::O_RDONLY).unwrap();
    assert_eq!(app.read(file), b"taken HERE");
    app.close(file);
    assert!(
        received
            .try_iter()
            .all(|request| !request.starts_with("SHARED"))
    );
    let _ = fs::remove_file(sock);
    let _ = fs::remove_file(without);
}

#[test]
fn a_photo_that_cannot_be_read_without_its_location_is_refused() {
    let app = SharedStorage::new("shared_refused");
    fs::write(app.real("home.jpg"), b"at home").unwrap();
    assert!(
        app.open("Documents/Notes/home.jpg", libc::O_RDONLY)
            .is_err()
    );
    // Nor is it read under a name of another kind.
    for name in ["home.txt", "home.mp4", "home"] {
        assert_eq!(
            app.rename((FOLDER, "home.jpg"), (FOLDER, name)),
            libc::EPERM
        );
    }
    assert_eq!(app.rename((FOLDER, "home.jpg"), (FOLDER, "h.jpeg")), 0);
    // Shared storage would open the photo by this name too.
    fs::write(app.real("h.jp\u{200b}eg"), b"at home").unwrap();
    assert_eq!(
        app.find("Documents/Notes/h.jp\u{200b}eg"),
        Err(libc::ENOENT)
    );
    assert_eq!(app.create(FOLDER, "new.jp\u{200b}g"), Err(libc::EINVAL));
}

#[test]
fn a_photo_of_the_apps_own_is_free_to_change() {
    let app = SharedStorage::new("shared_own");
    let file = app.create(FOLDER, "shot.jpg").unwrap();
    assert_eq!(app.write(file, b"taken here"), 0);
    assert_eq!(app.write(file, b"T"), 0);
    app.close(file);
    // As an app saves: under another name until it is whole.
    assert_eq!(app.rename((FOLDER, "shot.jpg"), (FOLDER, "shot.tmp")), 0);
    assert_eq!(app.rename((FOLDER, "shot.tmp"), (FOLDER, "shot.jpg")), 0);
    let file = app
        .open("Documents/Notes/shot.jpg", libc::O_RDONLY)
        .unwrap();
    assert_eq!(app.read(file), b"Taken here");
    app.close(file);

    // One that takes its place is not.
    fs::write(app.real("home.jpg"), b"at home").unwrap();
    assert_eq!(app.rename((FOLDER, "home.jpg"), (FOLDER, "shot.jpg")), 0);
    assert!(
        app.open("Documents/Notes/shot.jpg", libc::O_RDONLY)
            .is_err()
    );
    assert_eq!(
        app.rename((FOLDER, "shot.jpg"), (FOLDER, "shot.tmp")),
        libc::EPERM
    );
}

#[test]
fn a_photo_another_app_writes_to_is_not_the_apps_own() {
    let app = SharedStorage::new("shared_not_own");
    let shot = "Documents/Notes/shot.jpg";
    // As a camera makes one, to be filled in a moment.
    fs::write(app.real("shot.jpg"), b"").unwrap();
    let file = app.open(shot, libc::O_WRONLY | libc::O_TRUNC).unwrap();
    assert_eq!(app.resize(file.0, 0), 0);
    app.close(file);
    fs::write(app.real("shot.jpg"), b"at home").unwrap();
    assert!(app.open(shot, libc::O_RDONLY).is_err());

    let file = app.create(FOLDER, "edited.jpg").unwrap();
    assert_eq!(app.write(file, b"edited"), 0);
    app.close(file);
    fs::write(app.real("edited.jpg"), b"edited at home").unwrap();
    assert!(
        app.open("Documents/Notes/edited.jpg", libc::O_RDONLY)
            .is_err()
    );
}

#[test]
fn a_photo_saved_under_another_name_first_stays_the_apps_own() {
    let app = SharedStorage::new("shared_saved");
    let shot = "Documents/Notes/shot.jpg";
    let file = app.create(FOLDER, "shot.jpg.tmp").unwrap();
    assert_eq!(app.write(file, b"taken here"), 0);
    assert_eq!(app.write_at(file, 10, b" today"), 0);
    app.close(file);
    assert_eq!(
        app.rename((FOLDER, "shot.jpg.tmp"), (FOLDER, "shot.jpg")),
        0
    );
    // The kernel lets go of what it has not used for a while.
    let ino = app.find(shot).unwrap();
    let all = FuseForgetIn { nlookup: u64::MAX };
    call_fuse_noreply(&app.state, FUSE_FORGET, ino, as_bytes(&all));

    let file = app.open(shot, libc::O_RDWR).unwrap();
    assert_eq!(app.read(file), b"taken here today");
    assert_eq!(app.write(file, b"T"), 0);
    assert_eq!(app.resize_open(file, 10), 0);
    app.close(file);
    assert_eq!(
        app.rename((FOLDER, "shot.jpg"), (FOLDER, "shot.jpg.bak")),
        0
    );
    assert_eq!(fs::read(app.real("shot.jpg.bak")).unwrap(), b"Taken here");
}

#[test]
fn a_photo_does_not_become_the_apps_own_by_its_length() {
    let app = SharedStorage::new("shared_length");
    let shot = "Documents/Notes/shot.jpg";
    let file = app.create(FOLDER, "shot.jpg").unwrap();
    assert_eq!(app.write(file, b"0123456789"), 0);
    app.close(file);
    fs::write(app.real("shot.jpg"), b"at home").unwrap();
    let file = app.open(shot, libc::O_WRONLY).unwrap();
    assert_eq!(app.write_at(file, 7, b"789"), 0);
    app.close(file);
    assert_eq!(fs::read(app.real("shot.jpg")).unwrap(), b"at home789");
    assert!(app.open(shot, libc::O_RDONLY).is_err());
}

#[test]
fn a_photo_keeps_its_name_until_it_is_opened() {
    let sock = std::env::temp_dir().join(format!("bb_broker_slow_{}.sock", std::process::id()));
    let _ = fs::remove_file(&sock);
    let listener = UnixListener::bind(&sock).unwrap();
    let app = SharedStorage::with_broker("shared_swap", sock.clone());
    fs::write(app.real("screen.jpg"), b"no place").unwrap();
    fs::write(app.real("home.jpg"), b"at home!").unwrap();
    let screen = app.real("screen.jpg");
    let (asked, was_asked) = channel();
    let (answer, may_answer) = channel();
    // Looks at the file twice, as the media provider does: for a location, and
    // if there is none, to open it.
    let provider = thread::spawn(move || {
        let (mut conn, _) = listener.accept().unwrap();
        BufReader::new(&mut conn)
            .read_line(&mut String::new())
            .unwrap();
        assert_eq!(fs::read(&screen).unwrap(), b"no place");
        asked.send(()).unwrap();
        may_answer.recv().unwrap();
        let file = fs::File::open(&screen).unwrap();
        send_fds(&conn, b"FD\n", &[file.as_fd()]);
    });
    let other = app.beside("shared_swap_other");
    thread::scope(|scope| {
        let read = scope.spawn(|| {
            let file = app.open("Documents/Notes/screen.jpg", libc::O_RDONLY);
            app.read(file.unwrap())
        });
        was_asked.recv().unwrap();
        let swap = scope.spawn(|| other.rename((FOLDER, "home.jpg"), (FOLDER, "screen.jpg")));
        thread::sleep(Duration::from_millis(50));
        // What is no photo does not wait for that.
        let file = app.create(FOLDER, "new.txt").unwrap();
        app.close(file);
        assert_eq!(app.rename((FOLDER, "new.txt"), (FOLDER, "list.txt")), 0);
        assert_eq!(
            app.resize(app.find("Documents/Notes/list.txt").unwrap(), 9),
            0
        );
        answer.send(()).unwrap();
        assert_eq!(read.join().unwrap(), b"no place");
        assert_eq!(swap.join().unwrap(), 0);
    });
    provider.join().unwrap();
    let _ = fs::remove_file(sock);
}

#[test]
fn a_file_is_made_in_a_folder_that_is_renamed_meanwhile() {
    let app = SharedStorage::new("shared_moving");
    assert_eq!(app.mkdir(FOLDER, "a"), 0);
    let folder = app.find("Documents/Notes/a").unwrap();
    let done = AtomicBool::new(false);
    let made = thread::scope(|scope| {
        scope.spawn(|| {
            while !done.load(Ordering::Relaxed) {
                assert_eq!(app.rename((FOLDER, "a"), (FOLDER, "b")), 0);
                assert_eq!(app.rename((FOLDER, "b"), (FOLDER, "a")), 0);
            }
        });
        let made = (0..400)
            .filter_map(|n| app.create_in(folder, &format!("{n}.txt")).ok())
            .map(|file| {
                app.close(file);
                file.0
            })
            .collect::<Vec<_>>();
        done.store(true, Ordering::Relaxed);
        made
    });
    assert!(!made.is_empty());
    for ino in made {
        assert_eq!(app.size(ino), Ok(0));
    }
}

#[test]
fn what_an_app_adds_goes_to_the_end_and_what_it_maps_to_its_place() {
    let app = SharedStorage::new("shared_append");
    let todo = "Documents/Notes/todo.txt";
    let append = libc::O_RDWR | libc::O_APPEND;
    let file = app.open(todo, append).unwrap();
    // Another app was faster.
    fs::write(app.real("todo.txt"), b"milk, tea").unwrap();
    assert_eq!(app.write_as(append, file, 4, b", rice"), 0);
    assert_eq!(app.write_as(0, file, 0, b"MILK"), 0);
    app.close(file);
    assert_eq!(fs::read(app.real("todo.txt")).unwrap(), b"MILK, tea, rice");
}

#[test]
fn a_folder_with_the_name_of_a_photo_is_renamed() {
    let app = SharedStorage::new("shared_named_folder");
    assert_eq!(app.mkdir(FOLDER, "best.jpg"), 0);
    assert_eq!(app.rename((FOLDER, "best.jpg"), (FOLDER, "best")), 0);
}

#[test]
fn a_file_deleted_or_replaced_while_open_is_still_the_one_opened() {
    let app = SharedStorage::new("shared_unlinked");
    let file = app.create(FOLDER, "journal").unwrap();
    assert_eq!(app.write(file, b"12345"), 0);
    assert_eq!(app.remove(FUSE_UNLINK, FOLDER, "journal"), 0);
    assert_eq!(app.size(file.0), Ok(5));
    assert_eq!(app.resize_open(file, 9), 0);
    assert_eq!(app.resize_open(file, 5), 0);
    assert_eq!(app.read(file), b"12345");
    app.close(file);

    let file = app.open("Documents/Notes/todo.txt", libc::O_RDWR).unwrap();
    let before = app.size(file.0).unwrap();
    // As another app saves.
    fs::write(app.real("draft"), b"a much longer list of things to do").unwrap();
    fs::rename(app.real("draft"), app.real("todo.txt")).unwrap();
    assert_eq!(app.size(file.0), Ok(before));
    app.close(file);
}

#[test]
fn the_media_library_is_told_of_a_changed_name_and_of_a_written_file_once_closed() {
    let (sock, received) = broker("scan", None);
    let app = SharedStorage::with_broker("shared_scan", sock.clone());
    let worker = app.state.start_library_worker().unwrap();
    // Reading changes nothing.
    let file = app
        .open("Documents/Notes/todo.txt", libc::O_RDONLY)
        .unwrap();
    app.read(file);
    app.close(file);
    let file = app.create(FOLDER, "new.txt").unwrap();
    app.write(file, b"new");
    app.close(file);
    expect_scan(&received, "new.txt");
    assert_eq!(app.rename((FOLDER, "new.txt"), (FOLDER, "newer.txt")), 0);
    expect_scan(&received, "new.txt");
    expect_scan(&received, "newer.txt");
    assert_eq!(app.remove(FUSE_UNLINK, FOLDER, "newer.txt"), 0);
    expect_scan(&received, "newer.txt");
    app.state.stop_library_worker();
    worker.join().unwrap();
    assert!(received.try_iter().next().is_none());
    let _ = fs::remove_file(sock);
}
