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

//! Unix domain socket client for the resident framework helper's media broker.

use std::{
    io::{self, BufRead as _, BufReader, Write as _},
    mem::{size_of, zeroed},
    os::{
        fd::{AsRawFd as _, FromRawFd as _, OwnedFd},
        unix::net::UnixStream,
    },
    path::Path,
    thread,
    time::Duration,
};

use super::tree::{MediaItem, MediaTree};

const CONNECT_RETRIES: u32 = 5;
const RETRY_DELAY: Duration = Duration::from_millis(100);
const IO_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_OPEN_REPLY_BYTES: usize = 32;

fn connect_with_retry(sock_path: &Path) -> io::Result<UnixStream> {
    let mut last_err = None;
    for attempt in 0..CONNECT_RETRIES {
        match UnixStream::connect(sock_path) {
            Ok(stream) => {
                stream.set_read_timeout(Some(IO_TIMEOUT))?;
                stream.set_write_timeout(Some(IO_TIMEOUT))?;
                return Ok(stream);
            }
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
                ) && attempt + 1 < CONNECT_RETRIES =>
            {
                last_err = Some(e);
                thread::sleep(RETRY_DELAY);
            }
            Err(e) => return Err(e),
        }
    }
    Err(last_err.unwrap_or_else(|| io::Error::from(io::ErrorKind::ConnectionRefused)))
}

/// Request a complete visual media listing from the broker.
///
/// The snapshot is accepted only when the broker finishes with an explicit
/// `END` sentinel; an unexpected EOF or `ERR` discards all partial rows.
pub fn list(sock_path: &Path, uid: u32, pkg: &str) -> io::Result<MediaTree> {
    let stream = connect_with_retry(sock_path)?;
    list_over(stream, uid, pkg)
}

pub(super) fn list_over(mut stream: UnixStream, uid: u32, pkg: &str) -> io::Result<MediaTree> {
    let req = format!("LIST {uid} {pkg}\n");
    stream.write_all(req.as_bytes())?;
    stream.flush()?;
    let reader = BufReader::new(stream);
    let mut tree = MediaTree::default();
    for line in reader.lines() {
        let line = line?;
        if line == "END" {
            return Ok(tree);
        }
        if line == "ERR" {
            return Err(io::Error::other("media broker returned ERR"));
        }
        if let Some(rest) = line.strip_prefix("MEDIA\t") {
            let parts: Vec<&str> = rest.splitn(5, '\t').collect();
            if parts.len() != 5 {
                continue;
            }
            let Some(kind) = parts[0].chars().next().filter(|c| matches!(c, 'I' | 'V')) else {
                continue;
            };
            let (Ok(id), Ok(size), Ok(mtime)) = (
                parts[1].parse::<u64>(),
                parts[2].parse::<u64>(),
                parts[3].parse::<u64>(),
            ) else {
                continue;
            };
            if id == 0 {
                continue;
            }
            tree.insert(
                parts[4].to_owned(),
                MediaItem {
                    kind,
                    id,
                    size,
                    mtime,
                },
            );
        }
    }
    Err(io::Error::new(
        io::ErrorKind::UnexpectedEof,
        "media broker stream ended without END",
    ))
}

/// Request a redacted, read-only media file descriptor via `SCM_RIGHTS`.
pub fn open_fd(sock_path: &Path, uid: u32, pkg: &str, kind: char, id: u64) -> io::Result<OwnedFd> {
    let stream = connect_with_retry(sock_path)?;
    open_fd_over(stream, uid, pkg, kind, id)
}

pub(super) fn open_fd_over(
    mut stream: UnixStream,
    uid: u32,
    pkg: &str,
    kind: char,
    id: u64,
) -> io::Result<OwnedFd> {
    let req = format!("OPEN {uid} {pkg} {kind} {id}\n");
    stream.write_all(req.as_bytes())?;
    stream.flush()?;
    recv_fd(stream.as_raw_fd())
}

fn recv_fd(sock_fd: i32) -> io::Result<OwnedFd> {
    let mut reply = Vec::with_capacity(MAX_OPEN_REPLY_BYTES);
    let mut received_fds: Vec<OwnedFd> = Vec::new();
    let mut truncated = false;

    while reply.len() < MAX_OPEN_REPLY_BYTES {
        let mut chunk = [0u8; MAX_OPEN_REPLY_BYTES];
        let remaining = MAX_OPEN_REPLY_BYTES - reply.len();
        let mut iov = libc::iovec {
            iov_base: chunk.as_mut_ptr().cast(),
            iov_len: remaining,
        };
        let mut cmsg_buf = [0u64; 16];
        let mut msg: libc::msghdr = unsafe { zeroed() };
        msg.msg_iov = &raw mut iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsg_buf.as_mut_ptr().cast();
        msg.msg_controllen = size_of::<[u64; 16]>() as _;

        let rn = unsafe { libc::recvmsg(sock_fd, &raw mut msg, libc::MSG_CMSG_CLOEXEC) };
        if rn < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        collect_scm_rights(&msg, &mut received_fds);
        if (msg.msg_flags & libc::MSG_CTRUNC) != 0 {
            truncated = true;
        }
        if rn == 0 {
            break;
        }
        reply.extend_from_slice(&chunk[..rn as usize]);
        if reply.contains(&b'\n') {
            break;
        }
    }

    if truncated {
        return Err(io::Error::other("truncated SCM_RIGHTS message"));
    }
    if reply != b"FD\n" {
        return Err(io::Error::from_raw_os_error(libc::EACCES));
    }
    if received_fds.len() != 1 {
        return Err(io::Error::other("unexpected SCM_RIGHTS descriptor count"));
    }
    Ok(received_fds.remove(0))
}

fn collect_scm_rights(msg: &libc::msghdr, out: &mut Vec<OwnedFd>) {
    let mut cmsg = unsafe { libc::CMSG_FIRSTHDR(msg) };
    while !cmsg.is_null() {
        let level = unsafe { (*cmsg).cmsg_level };
        let typ = unsafe { (*cmsg).cmsg_type };
        if level == libc::SOL_SOCKET && typ == libc::SCM_RIGHTS {
            let base = unsafe { libc::CMSG_LEN(0) } as usize;
            let len = unsafe { (*cmsg).cmsg_len } as usize;
            let count = len.saturating_sub(base) / size_of::<i32>();
            let data_ptr = unsafe { libc::CMSG_DATA(cmsg) };
            for i in 0..count {
                let mut raw_fd: i32 = -1;
                unsafe {
                    std::ptr::copy_nonoverlapping(
                        data_ptr.add(i * size_of::<i32>()),
                        (&raw mut raw_fd).cast::<u8>(),
                        size_of::<i32>(),
                    );
                }
                if raw_fd >= 0 {
                    out.push(unsafe { OwnedFd::from_raw_fd(raw_fd) });
                }
            }
        }
        cmsg = unsafe { libc::CMSG_NXTHDR(msg, cmsg) };
    }
}
