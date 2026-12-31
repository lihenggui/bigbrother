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

//! The photos and videos in shared folders, which can say where they were
//! taken.
//!
//! The app reads one through the media provider, which leaves that out. A
//! file with only what the app wrote is its own, and it reads that as it is.
//! With one of another app it can do all but what would hide the location
//! from the provider: give it a name of another kind, or change bytes in the
//! middle of it.

use crate::sandbox::folders::folded;

/// How the media provider looks for the location in a file, which it tells
/// from the end of the name.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// By what the file contains, whichever of the names it has.
    Photo,
    Video,
}

const PHOTOS: [&str; 18] = [
    "jpg", "jpeg", "jpe", "heic", "heif", "hif", "png", "webp", "dng", "cr2", "nef", "nrw", "arw",
    "rw2", "orf", "pef", "srw", "raf",
];
const VIDEOS: [&str; 10] = [
    "mp4", "m4v", "mp4v", "mpeg4", "f4v", "3gp", "3gpp", "3g2", "3gp2", "3gpp2",
];

/// The kind of file the name of `rel` stands for, if it is one that can say
/// where it was taken.
pub fn kind_of(rel: &str) -> Option<Kind> {
    end_of(rel).and_then(|end| kind_named(&end.to_ascii_lowercase()))
}

/// Whether `rel` only looks like another name than that of such a file:
/// `a.jp<U+200B>g` opens `a.jpg`.
pub fn is_disguised(rel: &str) -> bool {
    end_of(rel).is_some_and(|end| {
        !end.is_ascii() && kind_named(&folded(end).collect::<String>()).is_some()
    })
}

fn end_of(rel: &str) -> Option<&str> {
    let name = rel.rsplit('/').next().unwrap_or(rel);
    name.rsplit_once('.').map(|(_, end)| end)
}

fn kind_named(end: &str) -> Option<Kind> {
    if PHOTOS.contains(&end) {
        Some(Kind::Photo)
    } else if VIDEOS.contains(&end) {
        Some(Kind::Video)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_photo_is_known_by_any_name_that_opens_it() {
        assert_eq!(kind_of("DCIM/a b.JPG"), Some(Kind::Photo));
        assert_eq!(kind_of("a.jpg.Mp4"), Some(Kind::Video));
        for name in [
            "a.jp\u{200b}g",
            "a.\u{ad}JPG\u{feff}",
            "a.\u{17f}rw",
            "a.\u{212a}.\u{fe0f}heic",
        ] {
            assert!(is_disguised(name), "{name:?}");
        }
        for name in [
            "a.txt",
            "jpg",
            "a.jpg/b",
            "1.\u{7167}\u{7247}",
            "a\u{200b}.txt",
            "a.jpg\u{526f}\u{672c}",
        ] {
            assert!(kind_of(name).is_none() && !is_disguised(name), "{name:?}");
        }
        // Its own name, with something in it that shows nothing.
        assert!(!is_disguised("a\u{200b}.jpg"));
        assert_eq!(kind_of("a\u{200b}.jpg"), Some(Kind::Photo));
    }
}
