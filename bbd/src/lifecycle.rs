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

//! Stop the module processes before their files are replaced or removed.

use std::{
    fs, io,
    io::{Read as _, Write as _},
    os::unix::fs::OpenOptionsExt as _,
    path::Path,
};

use anyhow::Context as _;

use crate::proc::{Process, real_uid};

pub fn stop(module: &Path) -> anyhow::Result<()> {
    // The module runs its processes as root.
    stop_in(module, Path::new("/data/adb/big_brother"), 0)
}

/// Fsyncs each path, a file for its contents or a directory for its entries.
pub fn sync(paths: &[std::path::PathBuf]) -> anyhow::Result<()> {
    for path in paths {
        fs::File::open(path)
            .and_then(|file| file.sync_all())
            .with_context(|| format!("could not sync {}", path.display()))?;
    }
    Ok(())
}

/// Stops the module processes run by `owner`, whose pid files are in `data`.
fn stop_in(module: &Path, data: &Path, owner: u32) -> anyhow::Result<()> {
    // The supervisor normally stops its child and waits for the records to flush.
    for (name, program) in [("supervisor", "supervise.sh"), ("bbd", "bin/bbd")] {
        let file = data.join(format!("{name}.pid"));
        let contents = match fs::read(&file) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            result => result?,
        };
        let program = module.join(program);
        let supervisor = name == "supervisor";
        let mut discarded = None;
        if let Some(pid) = recorded_pid(&contents) {
            stop_recorded(pid, &program, supervisor, owner)?;
        } else {
            // Written without fsync, a marker can be empty or zero-filled
            // after a power loss, or empty when storage ran out while the
            // process it names kept running.
            let mut stopped = 0;
            for pid in running(&program, supervisor).context("finding the module processes")? {
                if stop_recorded(pid, &program, supervisor, owner)? {
                    stopped += 1;
                }
            }
            discarded = Some(format!(
                "bbd: discarded unreadable {name}.pid; bytes={} stopped={stopped}",
                contents.len()
            ));
        }
        // The supervisor may already have removed its child's pid file.
        if let Err(e) = fs::remove_file(file)
            && e.kind() != io::ErrorKind::NotFound
        {
            return Err(e.into());
        }
        if let Some(line) = discarded {
            note(data, &line);
        }
    }
    Ok(())
}

/// The pid in a marker, if it holds one that can name a module process.
fn recorded_pid(contents: &[u8]) -> Option<i32> {
    let pid: i32 = std::str::from_utf8(contents).ok()?.trim().parse().ok()?;
    (pid > 1).then_some(pid)
}

fn stop_recorded(pid: i32, program: &Path, supervisor: bool, owner: u32) -> io::Result<bool> {
    match stop_one(pid, program, supervisor, owner) {
        Err(e) if matches!(e.raw_os_error(), Some(libc::ENOENT | libc::ESRCH)) => Ok(false),
        result => result,
    }
}

/// The processes whose command line is that of `program` as the module
/// starts it. `stop_one` checks each again before signalling it.
fn running(program: &Path, supervisor: bool) -> io::Result<Vec<i32>> {
    let path = program.as_os_str().as_encoded_bytes();
    let mut found = Vec::new();
    for pid in crate::proc::pids()? {
        let cmdline = match command_line(&Path::new("/proc").join(pid.to_string())) {
            Ok(cmdline) => cmdline,
            // One that ended since it was listed is not running.
            Err(e) if matches!(e.raw_os_error(), Some(libc::ENOENT | libc::ESRCH)) => continue,
            Err(e) => return Err(e),
        };
        if pid > 1 && matches_command(&cmdline, path, supervisor) {
            found.push(pid);
        }
    }
    Ok(found)
}

/// Also written to the module's log: the scripts that run this command
/// discard its output.
fn note(data: &Path, line: &str) {
    eprintln!("{line}");
    let written = fs::OpenOptions::new()
        .append(true)
        .create(true)
        .mode(0o600)
        .open(data.join("bbd.log"))
        .and_then(|mut log| writeln!(log, "{line}"));
    if let Err(e) = written {
        eprintln!("bbd: could not write to the module log: {e}");
    }
}

fn command_line(dir: &Path) -> io::Result<Vec<u8>> {
    let mut cmdline = Vec::new();
    fs::File::open(dir.join("cmdline"))?
        .take(8192)
        .read_to_end(&mut cmdline)?;
    Ok(cmdline)
}

/// Whether `pid` was a module process that had to be stopped.
fn stop_one(pid: i32, expected: &Path, supervisor: bool, owner: u32) -> io::Result<bool> {
    let process = Process::open(pid)?;
    let dir = Path::new("/proc").join(pid.to_string());
    if process.exited(0)? {
        return Ok(false);
    }
    // The real uid: /proc shows the directory of any non-dumpable process as
    // root's. An unreadable status fails the stop rather than pass for another
    // owner, which would leave the process running without its pid file.
    if real_uid(&fs::read(dir.join("status"))?) != Some(owner) {
        return Ok(false);
    }
    let cmdline = command_line(&dir)?;
    if !matches_command(
        &cmdline,
        expected.as_os_str().as_encoded_bytes(),
        supervisor,
    ) {
        return Ok(false);
    }
    process.signal(libc::SIGTERM)?;
    if !process.exited(5000)? {
        process.signal(libc::SIGKILL)?;
        if !process.exited(1000)? {
            return Err(io::ErrorKind::TimedOut.into());
        }
    }
    Ok(true)
}

/// The module starts both with no further arguments: a process with more,
/// such as a diagnostic `bbd run --db ...`, is not one of its own.
fn matches_command(cmdline: &[u8], path: &[u8], supervisor: bool) -> bool {
    let cmdline = cmdline.strip_suffix(b"\0").unwrap_or(cmdline);
    let args: Vec<&[u8]> = cmdline.split(|b| *b == 0).collect();
    let is_shell = |name: &[u8]| matches!(name, b"sh" | b"ash" | b"mksh");
    match args.as_slice() {
        [command, argument] if !supervisor => *command == path && *argument == b"run",
        [command, script] if supervisor => is_shell(program(command)) && *script == path,
        [command, shell, script] if supervisor => {
            matches!(program(command), b"busybox" | b"toybox") && is_shell(shell) && *script == path
        }
        _ => false,
    }
}

fn program(command: &[u8]) -> &[u8] {
    command.rsplit(|b| *b == b'/').next().unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use std::{
        io::{BufRead as _, BufReader},
        os::unix::{fs::DirBuilderExt as _, process::ExitStatusExt as _},
        path::PathBuf,
        process::{Child, Command, Stdio},
        sync::mpsc::channel,
    };

    use super::*;

    struct Scratch(PathBuf);

    impl Scratch {
        fn new(name: &str) -> Self {
            let path = std::env::temp_dir().join(format!("bbd-stop-{name}-{}", std::process::id()));
            fs::DirBuilder::new().mode(0o700).create(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn syncs_files_and_directories_and_names_a_path_it_cannot_open() {
        let scratch = Scratch::new("sync");
        let marker = scratch.0.join("boot_pending");
        fs::write(&marker, "").unwrap();
        sync(&[marker, scratch.0.clone()]).unwrap();

        let missing = scratch.0.join("missing");
        let error = sync(std::slice::from_ref(&missing)).unwrap_err();
        assert!(format!("{error:#}").contains(&*missing.to_string_lossy()));
    }

    #[test]
    fn discards_a_stale_thread_marker_without_stopping_its_process() {
        let scratch = Scratch::new("thread");
        let marker = scratch.0.join("supervisor.pid");
        std::thread::scope(|scope| {
            let (ready, tid) = channel();
            let (keep_alive, finish) = channel::<()>();
            scope.spawn(move || {
                ready.send(unsafe { libc::gettid() }).unwrap();
                let _ = finish.recv();
            });
            let tid = tid.recv().unwrap();
            assert_ne!(tid as u32, std::process::id());
            fs::write(&marker, tid.to_string()).unwrap();
            stop_in(&scratch.0, &scratch.0, own_uid()).unwrap();
            assert!(Path::new(&format!("/proc/{tid}/status")).exists());
            assert_eq!(
                Process::open(tid).err().and_then(|e| e.raw_os_error()),
                Some(libc::ESRCH)
            );
            assert!(!marker.exists());
            drop(keep_alive);
        });
    }

    /// A shell running `script` until its input is closed.
    fn run_until_closed(script: &Path) -> Child {
        fs::write(script, "printf 'ready\\n'\nread -r unused\n").unwrap();
        let mut child = Command::new("/bin/sh")
            .arg(script)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let mut ready = String::new();
        BufReader::new(child.stdout.take().unwrap())
            .read_line(&mut ready)
            .unwrap();
        assert_eq!(ready, "ready\n");
        child
    }

    /// The real uid of the test's own processes.
    fn own_uid() -> u32 {
        unsafe { libc::getuid() }
    }

    #[test]
    fn stops_only_the_recognized_supervisor_of_the_expected_owner() {
        let scratch = Scratch::new("leader");
        let marker = scratch.0.join("supervisor.pid");
        for (name, owner, stops) in [
            ("supervise.sh", own_uid(), true),
            ("unrelated.sh", own_uid(), false),
            ("supervise.sh", own_uid().wrapping_add(1), false),
        ] {
            let mut child = run_until_closed(&scratch.0.join(name));
            fs::write(&marker, child.id().to_string()).unwrap();

            let result = stop_in(&scratch.0, &scratch.0, owner);
            let stopped = child.try_wait().unwrap();
            drop(child.stdin.take());
            child.wait().unwrap();
            result.unwrap();
            assert!(!marker.exists());
            let expected = stops.then_some(libc::SIGTERM);
            assert_eq!(
                stopped.and_then(|status| status.signal()),
                expected,
                "{name} {owner}"
            );
        }
    }

    #[test]
    fn reads_only_a_pid_above_one_from_a_marker() {
        assert_eq!(recorded_pid(b"4242\n"), Some(4242));
        for unreadable in [
            &b""[..],
            b"\0\0\0\0\n",
            &[0; 32],
            b"1\n",
            b"0",
            b"-7",
            b"42x",
            b"\xff\xfe",
        ] {
            assert_eq!(recorded_pid(unreadable), None, "{unreadable:?}");
        }
    }

    #[test]
    fn discards_unreadable_markers_and_notes_them_in_the_log() {
        let scratch = Scratch::new("unreadable");
        fs::write(scratch.0.join("supervisor.pid"), [0; 32]).unwrap();
        fs::write(scratch.0.join("bbd.pid"), b"\xff\xfe\n").unwrap();

        stop_in(&scratch.0, &scratch.0, own_uid()).unwrap();

        assert!(!scratch.0.join("supervisor.pid").exists());
        assert!(!scratch.0.join("bbd.pid").exists());
        assert_eq!(
            fs::read_to_string(scratch.0.join("bbd.log")).unwrap(),
            "bbd: discarded unreadable supervisor.pid; bytes=32 stopped=0\n\
             bbd: discarded unreadable bbd.pid; bytes=3 stopped=0\n"
        );
    }

    #[test]
    fn stops_the_supervisor_an_unreadable_marker_no_longer_names() {
        let scratch = Scratch::new("unnamed");
        let marker = scratch.0.join("supervisor.pid");
        let mut child = run_until_closed(&scratch.0.join("supervise.sh"));

        // Another owner's process with that command line is left running.
        fs::write(&marker, [0; 6]).unwrap();
        stop_in(&scratch.0, &scratch.0, own_uid().wrapping_add(1)).unwrap();
        assert!(child.try_wait().unwrap().is_none());

        fs::write(&marker, "").unwrap();
        let result = stop_in(&scratch.0, &scratch.0, own_uid());
        let stopped = child.try_wait().unwrap();
        drop(child.stdin.take());
        child.wait().unwrap();
        result.unwrap();

        assert_eq!(
            stopped.and_then(|status| status.signal()),
            Some(libc::SIGTERM)
        );
        assert!(!marker.exists());
        assert_eq!(
            fs::read_to_string(scratch.0.join("bbd.log")).unwrap(),
            "bbd: discarded unreadable supervisor.pid; bytes=6 stopped=0\n\
             bbd: discarded unreadable supervisor.pid; bytes=0 stopped=1\n"
        );
    }

    #[test]
    fn stop_recognizes_the_supervisor_from_android_or_the_root_manager_shell() {
        let path = b"/module/supervise.sh";
        assert!(matches_command(
            b"/system/bin/sh\0/module/supervise.sh\0",
            path,
            true
        ));
        assert!(matches_command(
            b"/data/adb/magisk/busybox\0ash\0/module/supervise.sh\0",
            path,
            true
        ));
        assert!(!matches_command(
            b"sh\0-c\0/module/supervise.sh\0",
            path,
            true
        ));
        assert!(!matches_command(b"log\0/module/supervise.sh\0", path, true));
        assert!(!matches_command(
            b"/system/bin/sh\0/module/supervise.sh\0again\0",
            path,
            true
        ));
    }

    #[test]
    fn stop_recognizes_only_the_daemon_the_module_starts() {
        let path = b"/module/bin/bbd";
        assert!(matches_command(b"/module/bin/bbd\0run\0", path, false));
        assert!(matches_command(b"/module/bin/bbd\0run", path, false));
        assert!(!matches_command(
            b"/module/bin/bbd\0run\0--db\0/data/local/tmp/bb.db\0",
            path,
            false
        ));
        assert!(!matches_command(b"/module/bin/bbd\0stats\0", path, false));
        assert!(!matches_command(b"/other/bin/bbd\0run\0", path, false));
    }
}
