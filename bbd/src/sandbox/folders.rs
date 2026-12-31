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

//! The folders of the device's shared storage an app keeps while its storage
//! is isolated, as the user chose them for it.

use super::dirs::is_drawn_name;

/// What an app may have at most, so that its settings and the list the hook
/// reads stay small.
const MOST: usize = 32;

/// Folders relative to `/storage/emulated/<user>`, in order, none of them
/// inside another.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Folders(Vec<String>);

/// Where a path of the app's storage is with regard to its folders.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Place {
    /// One of the folders.
    Folder,
    /// Below one of them.
    Inside,
    /// On the way to one of them.
    Above,
    Elsewhere,
}

impl Folders {
    pub const NONE: Self = Self(Vec::new());

    /// Read what [`Self::to_text`] writes. What cannot be shared is left out.
    pub fn parse(text: &str) -> Self {
        let mut folders = Self::default();
        for folder in text.split('+').filter_map(decode) {
            // As documented above: a settings row must stay readable.
            let _ = folders.share(&folder);
        }
        folders
    }

    /// The folders with every character that separates something in the
    /// settings or in the hook's list written as `%XX`.
    pub fn to_text(&self) -> String {
        let folders: Vec<String> = self.0.iter().map(|folder| encode(folder)).collect();
        folders.join("+")
    }

    /// Add `folder`; those inside it are part of it from then on.
    pub fn share(&mut self, folder: &str) -> anyhow::Result<()> {
        let folder = checked(folder)?;
        if matches!(self.place(&folder), Place::Folder | Place::Inside) {
            return Ok(());
        }
        self.0.retain(|other| !is_inside(other, &folder));
        anyhow::ensure!(
            self.0.len() < MOST,
            "an app can have at most {MOST} shared folders"
        );
        let at = self.0.partition_point(|other| *other < folder);
        self.0.insert(at, folder);
        Ok(())
    }

    /// Take `folder` away again.
    pub fn unshare(&mut self, folder: &str) -> anyhow::Result<()> {
        let folder = from_top(folder)?;
        let before = self.0.len();
        self.0.retain(|other| !same_name(other, folder));
        anyhow::ensure!(self.0.len() < before, "{folder} is not shared");
        Ok(())
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn iter(&self) -> impl Iterator<Item = &str> {
        self.0.iter().map(String::as_str)
    }

    pub fn place(&self, path: &str) -> Place {
        for folder in &self.0 {
            if same_name(folder, path) {
                return Place::Folder;
            }
            if is_inside(path, folder) {
                return Place::Inside;
            }
            if path.is_empty() || is_inside(folder, path) {
                return Place::Above;
            }
        }
        Place::Elsewhere
    }

    /// The names in the directory `path` that lead to a folder.
    pub fn names_in(&self, path: &str) -> Vec<&str> {
        let mut names: Vec<&str> = Vec::new();
        for folder in &self.0 {
            let rest = if path.is_empty() {
                Some(folder.as_str())
            } else {
                is_inside(folder, path).then(|| skip_components(folder, path.split('/').count()))
            };
            let Some(name) = rest.and_then(|rest| rest.split('/').next()) else {
                continue;
            };
            if !names.iter().any(|other| same_name(other, name)) {
                names.push(name);
            }
        }
        names
    }
}

/// Whether both name the same file in shared storage.
pub fn same_name(a: &str, b: &str) -> bool {
    folded(a).eq(folded(b))
}

/// The characters of `name` shared storage goes by: it takes no notice of
/// case, nor of a character that shows nothing.
pub fn folded(name: &str) -> impl Iterator<Item = char> {
    name.chars().filter(|&c| !shows_nothing(c)).flat_map(|c| {
        let ascii = match c {
            '\u{17f}' => "s",
            '\u{df}' | '\u{1e9e}' => "ss",
            '\u{fb00}' => "ff",
            '\u{fb01}' => "fi",
            '\u{fb02}' => "fl",
            '\u{fb03}' => "ffi",
            '\u{fb04}' => "ffl",
            '\u{fb05}' | '\u{fb06}' => "st",
            _ => "",
        };
        let other = ascii.is_empty().then(|| c.to_lowercase());
        ascii.chars().chain(other.into_iter().flatten())
    })
}

/// Whether `c` is one of Unicode's default ignorable code points.
fn shows_nothing(c: char) -> bool {
    matches!(c,
        '\u{ad}' | '\u{34f}' | '\u{61c}' | '\u{115f}'..='\u{1160}' | '\u{17b4}'..='\u{17b5}'
        | '\u{180b}'..='\u{180f}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}'
        | '\u{2060}'..='\u{206f}' | '\u{3164}' | '\u{fe00}'..='\u{fe0f}' | '\u{feff}'
        | '\u{ffa0}' | '\u{fff0}'..='\u{fff8}' | '\u{1bca0}'..='\u{1bca3}'
        | '\u{1d173}'..='\u{1d17a}' | '\u{e0000}'..='\u{e0fff}')
}

/// Whether `path` is below `folder`.
fn is_inside(path: &str, folder: &str) -> bool {
    let mut parts = path.split('/');
    folder
        .split('/')
        .all(|name| parts.next().is_some_and(|part| same_name(part, name)))
        && parts.next().is_some()
}

fn skip_components(path: &str, count: usize) -> &str {
    path.splitn(count + 1, '/').nth(count).unwrap_or_default()
}

/// The path from the top of the storage of `folder`, which can also be named
/// as apps see it.
fn from_top(folder: &str) -> anyhow::Result<&str> {
    let folder = folder.trim_end_matches('/');
    let Some(absolute) = folder.strip_prefix('/') else {
        return Ok(folder);
    };
    let below = |top: &str| {
        let rest = absolute.strip_prefix(top)?;
        (rest.is_empty() || rest.starts_with('/')).then(|| rest.trim_start_matches('/'))
    };
    if let Some(rest) = below("sdcard") {
        return Ok(rest);
    }
    let of_user = below("storage/emulated").map(|rest| rest.split_once('/').unwrap_or((rest, "")));
    match of_user {
        Some((user, rest)) if user.bytes().all(|b| b.is_ascii_digit()) => Ok(rest),
        _ => anyhow::bail!("only a folder of the device's own storage can be shared"),
    }
}

/// `folder` from the top of the storage, if it may be shared: any but the
/// whole storage, and `Android` and the directory of the sandboxes, where
/// apps keep files of their own.
fn checked(folder: &str) -> anyhow::Result<String> {
    let folder = from_top(folder)?;
    anyhow::ensure!(!folder.is_empty(), "the whole storage cannot be shared");
    anyhow::ensure!(folder.len() <= 1024, "the path of the folder is too long");
    anyhow::ensure!(
        folder
            .split('/')
            .all(|name| !matches!(name, "" | "." | "..") && name.len() <= 255)
            && !folder.chars().any(char::is_control),
        "not the path of a folder"
    );
    let first = folder.split('/').next().unwrap_or_default();
    anyhow::ensure!(
        !same_name(first, "Android") && !is_drawn_name(&folded(first).collect::<String>()),
        "{first} cannot be shared: apps keep files of their own in it"
    );
    Ok(folder.to_owned())
}

/// `path` with every byte that could separate something written as `%XX`.
pub fn encode(path: &str) -> String {
    let mut text = String::with_capacity(path.len());
    for byte in path.bytes() {
        if byte.is_ascii_alphanumeric() || b"/._-".contains(&byte) {
            text.push(char::from(byte));
        } else {
            text.push_str(&format!("%{byte:02X}"));
        }
    }
    text
}

fn decode(text: &str) -> Option<String> {
    let mut bytes = Vec::with_capacity(text.len());
    let mut rest = text.bytes();
    while let Some(byte) = rest.next() {
        if byte == b'%' {
            let high = char::from(rest.next()?).to_digit(16)?;
            let low = char::from(rest.next()?).to_digit(16)?;
            bytes.push(u8::try_from(high * 16 + low).ok()?);
        } else {
            bytes.push(byte);
        }
    }
    String::from_utf8(bytes).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn folders(names: &[&str]) -> Folders {
        let mut folders = Folders::default();
        for name in names {
            folders.share(name).unwrap();
        }
        folders
    }

    #[test]
    fn a_folder_inside_a_shared_one_is_part_of_it() {
        let mut some = folders(&["Documents/Notes", "DCIM", "Documents/Work"]);
        some.share("dcim/Camera").unwrap();
        assert_eq!(
            some.iter().collect::<Vec<_>>(),
            ["DCIM", "Documents/Notes", "Documents/Work"]
        );
        some.share("documents/").unwrap();
        assert_eq!(some.iter().collect::<Vec<_>>(), ["DCIM", "documents"]);
    }

    #[test]
    fn refuses_the_whole_storage_and_what_apps_keep_there() {
        let mut none = Folders::default();
        for folder in [
            "",
            "/",
            "/sdcard/",
            "/storage/emulated/0",
            "/storage/1234-ABCD/DCIM",
            "/data/media/0/DCIM",
            "/sdcards/DCIM",
            "Android",
            "/sdcard/Android",
            "android/DATA/com.example",
            "Andr\u{200b}oid/media",
            "Android/media",
            ".0a1b2c3d",
            ".0a1b2c3d/10214-ff",
            "..",
            "DCIM/../Android",
            "DCIM//Camera",
            "a\nb",
        ] {
            assert!(none.share(folder).is_err(), "{folder:?}");
        }
        assert!(none.is_empty());
        none.share("Androids").unwrap();
        none.share(".notes").unwrap();
    }

    #[test]
    fn a_folder_can_be_named_as_apps_see_it() {
        let mut some = Folders::default();
        some.share("/sdcard/DCIM/").unwrap();
        some.share("/storage/emulated/0/Music").unwrap();
        assert_eq!(some, folders(&["DCIM", "Music"]));
        some.unshare("/storage/emulated/0/DCIM").unwrap();
        assert_eq!(some, folders(&["Music"]));
    }

    #[test]
    fn a_text_keeps_every_name() {
        let some = folders(&["Notes, 2026+ 100%", "日记/私人", "DCIM"]);
        let text = some.to_text();
        assert!(
            text.bytes()
                .all(|b| b.is_ascii_graphic() && !b",= ".contains(&b)),
            "{text}"
        );
        assert_eq!(Folders::parse(&text), some);
        assert_eq!(Folders::parse(""), Folders::default());
        assert_eq!(
            Folders::parse("Android+%zz+%F+%FF+DCIM"),
            folders(&["DCIM"])
        );
    }

    #[test]
    fn places_do_not_depend_on_case() {
        let some = folders(&["Documents/Notes"]);
        assert_eq!(some.place("documents/NOTES"), Place::Folder);
        assert_eq!(some.place("Documents/Notes/a/b"), Place::Inside);
        assert_eq!(some.place("Documents/Notes2"), Place::Elsewhere);
        assert_eq!(some.place("DOCUMENTS"), Place::Above);
        assert_eq!(some.place(""), Place::Above);
        assert_eq!(some.place("DCIM"), Place::Elsewhere);
        // Nor on a character that shows nothing.
        assert_eq!(some.place("Docu\u{ad}ments/Notes/a"), Place::Inside);
        assert_eq!(Folders::default().place(""), Place::Elsewhere);
    }

    #[test]
    fn a_directory_names_the_way_to_each_folder_once() {
        let some = folders(&["Documents/Notes", "Documents/Work/2026", "DCIM"]);
        assert_eq!(some.names_in(""), ["DCIM", "Documents"]);
        assert_eq!(some.names_in("documents"), ["Notes", "Work"]);
        assert_eq!(some.names_in("Documents/Work"), ["2026"]);
        assert!(some.names_in("DCIM").is_empty());
    }

    #[test]
    fn takes_away_only_what_is_shared() {
        let mut some = folders(&["DCIM", "Music"]);
        some.unshare("dcim").unwrap();
        assert!(some.unshare("Music/Albums").is_err());
        assert_eq!(some, folders(&["Music"]));
    }

    #[test]
    fn the_number_of_folders_is_limited() {
        let mut some = Folders::default();
        for i in 0..MOST {
            some.share(&format!("folder {i}")).unwrap();
        }
        assert!(some.share("one more").is_err());
        some.share("folder 1").unwrap();
    }
}
