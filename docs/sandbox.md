# The sandbox

The sandbox is what the app calls Jail. A sandboxed app keeps running and its
permissions show as granted, but its reads of the device's files, the user's
personal data and the device's identity get an empty or made-up answer. Its
network can be blocked too.

This document describes how that works. The [user guide](guide.md#jail) covers
the app, [commands.md](commands.md#jail) the command line, and
[SECURITY.md](../SECURITY.md) the threat model and safeguards. In the examples,
`$bbd` is the path of `bbd` on the device. The commands go to the running daemon
(`bbd.ctl`, one JSON line each way).

Enabling and disabling end the app's running processes, so that its next start
has the new view.

## What a sandboxed app gets

| | What the app gets | How | Needs |
| --- | --- | --- | --- |
| Shared storage | A directory of its own in place of `/storage/emulated/<user>`, empty at first, which it can write to. Its own `Android/data`, `obb` and `media` directories stay. Other volumes (SD cards) are empty. A file chosen for it in the system's file picker is open to it for that use only, and a [shared folder](#shared-folders) until it is no longer shared. | Mounts made in the app's mount namespace as it starts; a hook in system_server for the files picked through the system | root; LSPosed or Vector for picked files |
| Kernel information | Another [processor](#the-processor), with the device's number of cores and instructions | The same mounts | root |
| Contacts | An empty list by default or [selected contact details](#selected-contacts) | App ops for an empty list, a read-only view for selected details | root, plus LSPosed or Vector for selected details |
| Personal data | No access to calendar, messages, call log, accounts, location, clipboard, camera, microphone, body sensors, media, usage statistics, nearby devices | App ops set to "ignored" for the app's uid; for an approximate location, the precise location permission revoked | root |
| Other apps' notifications, the screen | Nothing. Its notification listeners and accessibility services lose their access until the app leaves the sandbox | The access is revoked and restored | root |
| Identity | A stable ANDROID_ID per app, an advertising ID of zeros and a filtered list of installed apps with optional exceptions | Hooks in system_server | LSPosed or Vector |
| State of the device | USB debugging off, no root, a locked bootloader and no accessibility service of another app on. All of them keep working | [Several](#the-state-of-the-device): mounts as the app starts, the packet filter, and hooks in system_server for settings, broadcasts and accessibility services | root, plus LSPosed or Vector for the hooks |
| Network | No connection. Packets to other devices are refused at once and name lookups fail; connections within the device work. Off by default | A rule in the kernel's packet filter, which looks the socket's uid up in a list; a mount over the socket of the system's resolver in the app's processes | root |

The mounts, the app ops and the packet filter work without LSPosed or Vector.
`bbd sandbox status` says which parts are in place on the device.
`bbd sandbox list` names, for each app, the items that are on but not in effect
and the part each lacks: the mounts, the app ops (read back after they are set,
and whenever the system changes them), a hook, or the packet filter. While the
helper checks an app after restarting, `appops_checking` marks its Android
restrictions as pending readback. When readback fails or expires, Jail reports
that the Android restriction could not be verified. An item is in effect only
with all its parts: the device identifiers, for one, need the ANDROID_ID and
advertising ID hooks and the phone-state app ops. The permission hook is a part
of an item only for an app the system grants a permission the item withholds
(see below). Storage without the hook for picked files is the exception: the
app has storage of its own but keeps the files it was let pick before. The list
names the hook, and the app shows the item as partly in effect. The same goes
for `installed_apps` without the hook that leaves names out of other answers, and
for `debug_state` while the app can reach a port of debugging.

The sandbox applies to a uid. Packages that share a uid are sandboxed
together, and `enable` names them. The sandbox stays with a verified
installation of any package sharing its installation identifier.

An app's sandbox directory is `/data/media/<user>/<name>/<uid>-<installation>`. It is
kept when the app leaves the sandbox and when the module is removed, as it
holds what the app saved. The ANDROID_ID is kept too, so an app that is
sandboxed again is the same device to its servers.

An app can read its own mounts, which show the path of its sandbox directory
and the source of each tmpfs. Neither names the project: the tmpfs mounts have
the usual source, `tmpfs`, and `<name>` is a hidden directory named at random
when the first app is sandboxed. The daemon finds it again by a file in it that
only root can see. Root creates a random installation identifier in a
privileged extended attribute on the package's device-encrypted data directory.
Enabling the sandbox requires that the identifier can be read back. Replacing
the installation gives it fresh settings, storage and identity. If an Android
user's data directory is temporarily unavailable on restart, the daemon retains
the entry and retries when it can verify the installation again. Superseded
installation records are archived in the root-only database.

## Items

Each item is on, off (the app gets what the system gives it) or in one of the
modes in the table. `foreground` works like Android's "only while using the app".

| Item | On | Modes |
| --- | --- | --- |
| `storage` | Shared storage of its own; an empty media library; picked files for that use only | off, on, selected_photos, photos |
| `cpu_info` | [Another chip](#the-processor) in place of the device's | off, on, `chip:<id>` |
| `contacts` | No contacts by default, or read-only access to selected details | off, on, [selected](#selected-contacts) |
| `messages` | No messages or call log | off, on |
| `calendar` | No calendar | off, on |
| `clipboard` | An empty clipboard, and the text [the user pastes](#pasting) | off, on, ask (per app) |
| `accounts` | No accounts | off, on |
| `location` | No location; with coarse, an approximate one only, as with precise location turned off | off, on, coarse, foreground |
| `camera` | No camera image | off, on, foreground |
| `microphone` | Silence; the sound of other apps and of calls cannot be recorded | off, on, foreground |
| `body_sensors` | No body sensor or activity data, nor, from Android 16, heart rate, skin temperature or oxygen saturation | off, on |
| `device_ids` | An ANDROID_ID of its own; an advertising ID of zeros; no phone number, phone state or MAC addresses | off, on |
| `installed_apps` | System apps, packages with the same app ID and any selected apps. No usage statistics | off, on, `allow:pkg.one+pkg.two` |
| `nearby_devices` | No Bluetooth or Wi-Fi devices nearby | off, on |
| `notification_content` | No notification access: other apps' notifications cannot be read; its own still show | off, on |
| `screen_content` | Its accessibility services off: what is on screen cannot be read or acted on; the screen is captured only with Android's consent | off, on |
| `debug_state` | USB debugging, wireless debugging and developer options shown as off; the ports of debugging refused | off, on |
| `root_state` | No mounts or files of a root manager and its modules, and no `su` from them | off, on |
| `bootloader_state` | System properties of a locked bootloader | off, on |
| `accessibility_state` | No accessibility service of another app shown as on | off, on |
| `network` | No network: connections fail at once, and no name is looked up | off, on |
| `network_record` | Nothing is kept from the app: where it connects is recorded | off, on |

An app follows the global settings, except for the items it has a mode of its own
for. Every item is on by default, except `network` and `network_record`, which
are off. An app keeps its own settings when it leaves the sandbox.

In the app's **Jail › Global settings**, two one-tap presets apply every
non-network item in a single `bbd sandbox global` update without changing
`network`, `network_record` or a chosen chip: **Balanced** sets `camera`, `microphone`, and
`location` to `foreground`, sets `storage` to `selected_photos` on Android 14+
(or `on` on Android 13 and earlier), and sets every other privacy item to `on`;
**Strict** sets every privacy item to `on`.

```sh
$bbd sandbox global camera=off microphone=off
$bbd sandbox set com.example.app camera=on location=coarse
$bbd sandbox set com.example.app storage=selected_photos
$bbd sandbox set com.example.app storage=photos
$bbd sandbox set com.example.app microphone=foreground
$bbd sandbox set com.example.app camera=global   # follows the global settings again
$bbd sandbox set com.example.app network=on      # no network
```

### Photos and videos

`selected_photos` (Android 14+) keeps storage isolated and leaves the photos and
videos chosen in Android's permission picker readable. Android clears earlier
choices while `storage=on` holds the selected-media op ignored, so they are made
again after switching from `on`. On Android 13 and earlier, which have no
selected-media permission, the mode is the same as `on`.

`photos` (Android 13+) leaves photo and video reads to Android's permissions and
keeps the ops for audio, media location and broad storage ignored. The authorized
photos and videos also appear read-only at their original paths, with location
metadata redacted. Other files stay hidden, and writes go to the app's sandbox
directory. An app that targets Android 12 or earlier reads `MediaStore` through
`READ_EXTERNAL_STORAGE` and gets no media library. On Android 12 the mode is the
same as `on`.

### Shared folders

```sh
$bbd sandbox share com.example.app Documents/Notes
$bbd sandbox unshare com.example.app Documents/Notes
```

A shared folder is the device's own, at its own path in the app's storage. The
app reads, creates, changes, renames and deletes files in it, as with a folder
chosen in Android's folder picker, and the media library is told of each change.
Everything else the app writes goes to its sandbox directory; between the two, a
file is copied, not renamed, as between volumes. The folders apply in every mode of
`storage` but `off`. A change of them restarts the app.

An app can have up to 32 folders of the internal storage. The whole storage and
`Android` cannot be shared.

Photos and videos of other apps are read as Android gives them to an app without
the media location permission. The app can replace such a file as a whole, append
to it, rename it or delete it. Writing into the middle of one, shortening it and
giving it the name of another kind of file fail with `EPERM`. The app reads and
changes what it wrote itself like any other file, until the device restarts or
the folders change; from then on those photos count as another app's.

File locks hold among the app's own processes. In the file picker's provider,
grants the app keeps for files and folders apply again while a shared folder
contains them; this needs the hook in system_server. As on any device, a photo
opened through such a grant has its location.

An app with shared folders is not started while the file system that shows them
is missing. The daemon starts that file system again within seconds, and waits
longer when it keeps ending.

### Selected contacts

The [guide](guide.md#contacts) describes how to select contacts. Before a list is
started, Big Brother checks that the contacts provider can filter requests; the
check reads no contacts. An app keeps its own list even when it matches the
global list. Either preset clears the global list and keeps individual lists.

The picker reads the primary user's contacts when it opens. It keeps the
values in memory and saves only references to selected fields. If a field
changes, select it again to share the new value.
Read-only access requires the LSPosed or Vector hook in the system contacts
provider. The app must have its own UID on the primary user and Android
permission to read contacts. An app that shares its UID or belongs to
another Android user gets the empty list when it follows a global selection.

The CLI uses `contacts=on` for the ordinary empty list enforced by app ops.
`contacts=off` leaves access to Android. The provider returns no rows for
`contacts=selected:` without any references.

```sh
$bbd sandbox global "contacts=selected:$name+$phone"
$bbd sandbox set com.example.app "contacts=selected:$phone"
$bbd sandbox set com.example.app contacts=global
```

Each selected field is a ContactsContract.Data row. Add the row references
after `selected:`, separated by `+`. `ContactGrant.forRow` produces a
reference from the row ID, raw contact ID, contact ID, data version, MIME
type and value. The saved reference contains the row ID and the first 128 bits
of a SHA-256 digest. Treat these references as private. A change to any of
those fields invalidates the reference. Each list can contain up to 48
rows. Up to 128 primary-user installations can use selections. Saving a
global selection counts followers and individual selections, including
apps temporarily outside Jail.

Without a matching name the view uses a selected detail for display. The hook
answers common list, detail, filter and lookup queries from the validated
rows. It supports a subset of provider selections. Unsupported queries return
no rows. Photos, files, notes and edits are unavailable in this view, and
`android:write_contacts` stays ignored at the app-op layer. If a provider
query fails to build the filtered view, the hook returns an empty cursor and
keeps blocking writes while reporting the selection as inactive.

When the hook is unavailable, an app with Android contacts access can read
the full address book, though writes remain blocked by app ops. This includes
startup and recovery. The existing
provider crash guard skips hook installation after three starts within five
minutes. The hook can return on a later provider start outside that window.
While a selection is active, the helper holds a reference to the provider
and watches for its death. The provider drops its selection on helper death
or after 30 seconds of awake time without a renewal. The daemon renews every
10 seconds while a selection is active and requests a refresh when the
helper or provider restarts. Removing the last selection sends a clear
immediately. A failed clear is retried until the lease expires.

A new query sees the updated view. Previously
returned data, including open cursors and app caches, cannot be withdrawn.

`bbd sandbox list --json` checks the live provider for each selection.
An unmet `contacts_hook` indicates a missing or inactive selection.
`contacts_unknown` means the check could not be completed. The check covers
the policy in the contacts provider.

### Installed apps

By default, Jail hides other user-installed apps. It leaves system apps
and packages that share the caller's app ID visible. If an isolated app
needs to find a companion app, you can make an exception for that package.
Android's visibility rules still apply, and Jail still blocks access to
usage statistics.

The global list applies to all isolated apps that follow this setting, including
apps added later. An app keeps a list of its own even when it matches the global
list.

With `bbd`, use `allow:` followed by the exact package names separated by `+`.

```sh
$bbd sandbox global installed_apps=allow:com.example.reader+com.example.picker
$bbd sandbox set com.example.app installed_apps=allow:com.example.reader
$bbd sandbox set com.example.app installed_apps=on       # no exceptions
$bbd sandbox set com.example.app installed_apps=global   # follow the global list
```

All packages sharing a uid use the same list. Package names are
case-sensitive and remain on the list across reinstalls. The names and
`+` separators together can occupy up to 16 KiB.

Use `on` for an empty list of exceptions. Both global presets set this
item to `on`, which clears the global list. With `off`, Android alone
controls package visibility and access to usage statistics.

### Pasting

With `clipboard=on` the guard holds the clipboard app op at ignored, so Android
answers every read of the app with an empty clipboard. The hook adds two answers
of its own for an app with its own UID on user 0, while the app has the focus and
the screen is unlocked. The daemon names these apps with `android:read_clipboard`
in their `self_ops` line.

- The app gets the clip it copied itself.
- For a clip of another app, the presence probes tell only that there is text to
  paste, which a text field needs to offer **Paste**. The time they give for the
  clip is when this app first asked about it. A read returns empty at once and
  shows a system button, "Paste into" and the name of the app. A tap on it lets
  the app read the text of this clip for 10 seconds, without its label, styles,
  links and files.

After the tap the hook tells the app's clipboard listeners that the clip changed,
because browsers keep what they last read until then. 100 ms later it sends the
app `KEYCODE_PASTE`, and text fields and web pages paste. An app with a paste
button of its own reads the clipboard when the user taps that button again. If
nothing has read the clip after 700 ms, the system button asks for that tap.

The button lies above the keyboard and above windows of other apps. It takes no
tap in its first 400 ms and none through another window. It disappears after
6 seconds, on a touch elsewhere, or when the app loses the focus. If the app reads
the same clip again, the button comes back after 2 seconds at the earliest, and
that wait doubles each time the user ignores it. It does not appear in the first
second after the app opened, when many apps read the clipboard by themselves.

### Clipboard consent

For an app with its own UID on user 0, run
`bbd sandbox set com.example.app clipboard=ask`. Any other app gets an
empty clipboard when it follows a global Ask. The hook verifies the
caller against its list, checks the user, screen lock and focus, and
asks Android whether the caller can see a clip. On Android 14 and later,
it also checks that both the requested and effective device are the
default device. Supported content is one plain String of 1 to 512 UTF-16
units with no sensitive marking, rich content, URI, intent or unknown
extras. Presence probes return only a generic description. Clipboard writes
(`setPrimaryClip` and `clearPrimaryClip`) are also gated in Ask mode: plain
single-item text clips show a sanitized preview truncated at 512 UTF-16 units,
sensitive clips show a redacted placeholder, and multi-item, URI, or intent
clips show a non-text placeholder. Privileged `SET_CLIP_SOURCE` callers using
`setPrimaryClipAsPackage` are outside the scope of this prompt.

The dialog runs on a dedicated looper. It displays the app and
requested content immediately and defaults to once. The hook allows
two seconds for setup. Opening the dialog starts a 15-second countdown
for the user. A tap on Allow within that time resumes the original call
without a second deadline. A busy, denied, expired or unsupported read
returns empty. A synchronous read can stall an app or cause an ANR on its
main thread.

Only one caller can wait for a decision. Remembered decisions for other
apps take no waiting slot. The caller waits outside both the consent
monitor and the system clipboard lock. A new primary clip, a change of
the requesting installation or a reset of its Ask setting invalidates
the question. Updating another app does not. The original read runs once
on approval. Under the ClipboardService lock the active-owner
check binds the approval to the previewed clip and recipient before any
URI grant. The app receives a fresh plain-text copy and can retain it.

The secure touch window covers the display without taking input focus.
A focusable dialog would require an app waiting on its main thread to
acknowledge a focus change. The duration controls stay in the same window.
Screen lock, loss of foreground eligibility and Back dismiss the question.
The optional Back callbacks use the system navigation action and leave
input handling to Android. A callback from an earlier window cannot
cancel its replacement. On devices missing those callbacks, use the
on-screen buttons to answer.

Allow and Deny can apply once, for 5 minutes, for 1 hour or until revoked,
tracked separately for reads and writes. Silence, dismissal and an
unsuccessful delivery never save a grant. A remembered read answer covers later
eligible plain text, even if the contents change. A remembered write answer
covers later foreground clipboard writes and clears. Every allowed read still
checks the foreground caller, unlocked device, content type, native access and
clipboard identity. Temporary answers use elapsed time and expire on reboot or
when an update replaces the hook. Repeated use never extends the deadline.

When Ask is selected, including a second tap, or the app reenters Jail, the
daemon creates a new random key. It stores this key with the app's settings and
publishes an `ask <uid> <key>` line in the verified list. Only the sandbox
worker reads and saves permanent answers in `big_brother_hook/clipboard` under
the system directory, with the uid, key, operation (`read` or `write`) and
decision. It restores only matching keys. A late disk read cannot overwrite a
newer decision. A changed installation or key takes priority even if the
original request has just completed. The live hook status includes
`clipboard_choice=<uid> <read|write> <allow|deny> <elapsed deadline in ms>`.
Zero means until revoked. The app displays the active decisions in Jail.

The hook checks the private ClipboardService methods before installation.
Android 12 and 13 keep a clipboard per user. The hook passes the
attribution tag through when present on Android 13. Android 14 and
later also use a device ID. On Android 12 and 12L the hook watches writes in
`setPrimaryClipInternalLocked`. From Android 13 it watches
`setPrimaryClipInternalNoClassifyLocked` to include writes that skip
classification. If the required methods are missing or incompatible,
or the hook fails, Android handles clipboard access and Jail reports the status.
A transient window error denies that request. Repeated display failures
degrade the hook.

With `ask` the guard gives the clipboard app op its saved mode back, and a denial
set in Android stays in force. The `clipboard_accounts` setting of older versions sets both `clipboard` and
`accounts` when it is read; saving writes the two separately.

### Adding documents

The file browser sends selected documents from the current user to the
root of an active app's isolated storage. Up to 32 documents can be selected
and names can be edited before confirmation. The app receives copies and
can change, keep or share them. It receives no picker grants. Apps that only
look in MediaStore may never find files in this directory.

`bbd sandbox storage import` runs as a separate CLI with a binary stdin
pipe. All integers are unsigned 32-bit big endian. First come version 1,
the length of a UTF-8 JSON header (at most 16 KiB), and the header with
`uid`, `package`, `install_id`, `name` and optional byte count `size`.
Each block starts with its length, up to 64 KiB. A zero length and stream
EOF complete the transfer. The CLI rejects incomplete files, unexpected
sizes, files above 2 GiB and insufficient free space.

An unnamed temporary inode in the keeper directory is closed on failure.
The CLI verifies the live single-package installation, session, storage
policy and generation before publishing with a single no-replace link.
An advisory lock serializes case-insensitive checks between importers.
The sandbox database writer reservation covers only final validation and
publication. Content is never passed to the daemon. Filesystems lacking
unnamed temporary files or hard links cannot import. After the final frame,
cancellation or an interrupted reply can leave a complete copy. Check
the refreshed listing before repeating the operation.

### Applying changes

A change takes effect at once. The app's processes are ended when its mounts
change (`storage`, `cpu_info`, `debug_state`, `root_state`,
`bootloader_state`) or when an item that was off is turned on, so that data
read before does not stay in memory. Turning `accessibility_state` off ends
them too, because an app can keep the answers it got while it was on. Making
location coarse also ends them if the app had precise location, because Android
ends an app when it revokes a permission.

`network`, `network_record` and blocked destinations end no process: open
connections are refused from then on, and the running processes lose the
resolver. A change of the global settings applies to every sandboxed app that
follows them, or to none. With every item off, nothing is mounted, changed or
answered for the app.

## Newly installed apps

A switch in the global settings, off by default, puts every app installed
after it is turned on in the sandbox, with the global settings, before the
app first starts:

```sh
$bbd sandbox auto on    # or off; without an argument, says which it is
```

`bbd sandbox global --json` reports it as `auto`.

- Turning it on leaves every app installed then as it is, for every Android
  user, then and later. Apps that came with the system, and those a system
  update adds, are never put in.
- An app installed afterwards is put in for each user it is installed for,
  and for a user it is installed for later. Each is put in once: an app taken
  out of the sandbox stays out. `bbd sandbox list --json` reports when
  auto-isolation put an enabled app in the sandbox as `auto_isolated_at`
  (omitted for apps added manually or disabled).
- An update is not a new app. An app uninstalled and installed again is.
  Packages that share an app id count as one app, for as long as any of
  them is installed. A replacement installation gets its own entry even
  if Android gives it the same uid. Re-enabling the same verified
  installation keeps its settings and ANDROID_ID.
- Static shared libraries and SDK libraries are left alone, including the
  static libraries Play installs with Chrome or WebView updates. The app
  ops helper reads the package manager's library flags once per new
  package with a data directory. A lookup that cannot classify the
  package is retried within the same limit as an isolation attempt.
- An app given the uid of one uninstalled while it was in the sandbox is
  put in once that one is taken out, with an entry of its own.

Android writes its package list (`/data/system/packages.list`) when it
installs, updates or removes an app, and then makes the app's data
directory for each user (`/data/user_de/<user>/<package>`). While the
switch is on, the daemon watches for both (inotify) and puts the new app in
the sandbox. What wakes it is a file renamed or written into
`/data/system` and a directory made in `/data/user_de` or in a user's
directory there; what an app does inside its own data directory does not.

The installer can request a launch immediately. With a restriction enabled
in the global settings and the gate available, the gate holds an ordinary
zygote start of a UID the daemon has not dealt with yet. The daemon ends
that start if it is still waiting for isolation. Android can still be
waiting for the ended launch to attach, so a new tap may need to wait for
its startup timeout. With all restrictions off, including when only
connection recording is on, auto-isolation does not hold starts.

`bbd sandbox status` reports whether the hold is active as `new_apps_held`.
The kernel uses the UIDs and app IDs from the last scan, and the gate also
checks installation ownership when it applies mounts. If the kernel cannot
store what the daemon knows (more than 1024 uids of apps installed since
the switch was turned on, counted per Android user), the daemon releases
new starts and continues finding apps through the watch. Apps installed
while no daemon runs are processed by its first look.

A look gives library queries up to 4 seconds total and starts no more
isolations after that budget. An isolation in progress finishes or rolls
back, and apps that could not be attempted are looked at again after
2 seconds. A temporary failure gets one retry after 10 seconds. The daemon
also releases starts after 30 seconds of deferral, or as soon as it finds
an error that needs a change outside the daemon, such as an unsupported
restriction or a missing profile directory. A released app can start
without isolation. The daemon can try again after a package or profile
change, a helper recovery, or a change to the global settings. The user
can also enable Jail for the app directly.

`bbd sandbox status` reports how many new apps are waiting for a first
attempt or a timed retry (`new_apps_pending`), and how many could not be
isolated and were released (`new_apps_failed`). Jail's global settings
show both counts.

What the daemon knows of the installed apps is kept in the database, and
forgotten when the switch is turned off. While it is off, nothing is
watched, and a start of an app that is not sandboxed reads one value more.
While it is on, such a start of an app installed before costs a bit test,
and one of an app installed since a hash lookup more.

## How it works

### The gate

zygote gives each app process a mount namespace of its own, mounts the app's
view of storage in it, and then calls `setresuid` to become the app. No code
of the app has run by then, and nothing is mounted for it afterwards: this
is the one moment at which what the app sees can be replaced.

An eBPF program on `setresuid` (`gate_setresuid`) stops a child of zygote that
is about to take a sandboxed uid with `storage`, `cpu_info`, `debug_state`,
`root_state` or `bootloader_state` on, and reports it to the daemon. The mount
worker, a thread of the daemon that does nothing else, enters the child's
mount namespace and makes the sandbox's mounts. The process then continues.
Apps that are not sandboxed pay for one hash lookup when they start, and the
read of the switch for [newly installed apps](#newly-installed-apps).

A start is held for a few milliseconds.

The kernel journals the PID and its start time before stopping it. An
independent reader ends a stop after three seconds, or when the mount
worker exits. A start that still requires mounts is ended. A start whose
policy needs no mounts is resumed. So is one that needs them only to hide [the
state of the device](#the-state-of-the-device), and Jail reports the items as
not in effect. A single slow mount does not close the gate: the reader
disposes of that start and waits briefly for the worker to return, replacing
the worker thread if it stays unresponsive or cannot leave an app's mount
namespace. If worker replacement hits its limit or the gate ring fails, the
gate closes and the daemon exits cleanly so the supervisor can restart it. The
next daemon also checks the journal for starts left stopped by a crash.

While the kernel gate is attached, it ends a start registered for required
mounts if it cannot hold the start for the daemon. The daemon also ends a
missed start if it can verify the process generation. A UID whose required mount
fails cannot start with that isolation enabled. Jail shows the
cause and how to let the app start by turning off the affected items or
removing it from Jail. Mounts are tried on the next launch after the
mount settings change, an installed package version changes, the
daemon starts, or storage becomes accessible at unlock. A recorded
failure keeps the daemon from restarting the running app on its own.
A recording cover by itself never holds the app. The deadline timer is
armed only while a start is held.

### What was withheld

A record tells what an app asked for, and not what an isolated app got for an
answer. The daemon therefore writes down, in `sandbox.db`, when each item was in
force for each app: from the time it finds every part of the item in place, to
the last time it did. It looks once a minute and after each change, then every
second for up to 10 s until the system reports the app ops again. It writes
when something changed, when it stops, and otherwise every 30 minutes, so that
after the daemon was killed it is known until when the items were in force. When
the clock is set back, the times that come again are forgotten, and what comes
into force counts only from after the latest record.

`bbd apps`, `files`, `history`, `timeline` and `app-timeline` report a request
as `withheld` when the item for that data was in force from before the first
access of the record to after its last one. These count as obtained:

- what was asked for in a mode that gives the app some of the data (`coarse`,
  `photos`).
- files, for an app with shared folders.
- a lookup of an app that was among the exceptions to `installed_apps` at any
  time in the last 90 days.
- a permission the system says was used, and a query that returned something.
- a file the user picked for the app.

A withheld list of installed apps still has the system's apps, the app itself
and the exceptions, and a withheld list of accounts has those the app manages
or other apps let it see.

`files` adds `obtained_ts`, when the app last got something, if the last access
was withheld or refused. `withheld_ts` is when it was last kept from what it had
got before. Records are kept by the hour, so both can be off by up to an hour
where isolation came into force or ended within one.

### The processor

With `cpu_info` on, an app finds another chip in place of the device's: the
Snapdragon 835, or the one chosen with `chip:<id>`. The chips are listed in
`bbd/src/chip.rs`.

| Where | What the app finds | How |
| --- | --- | --- |
| `/proc/cpuinfo` | The device's cores and their instructions (`Features`). On `arm64`, the four numbers that identify a core (`CPU implementer`, `CPU variant`, `CPU part`, `CPU revision`) are the chip's. Model, vendor, hardware and serial number are left out | A file mounted over it |
| `/sys/devices/system/cpu/cpu<n>/regs/identification/midr_el1` | The same four numbers | A file mounted over it |
| `/sys/devices/system/cpu/cpufreq/policy<n>/cpuinfo_max_freq` | The highest frequency of the chip's cores in that place | A file mounted over it |
| `ro.soc.manufacturer`, `ro.soc.model` | The chip's | [Property files](#system-properties) of its own |

Every chip has eight cores. On a device with more or fewer, each core gets the
identity of the one at the same place in the order, and the fastest core always
that of the chip's fastest.

Programs choose code for a core by the numbers that identify it, and some assume
instructions from them that `Features` does not list. The Snapdragon 835 has only
the first version of the 64-bit instruction set, which every `arm64` device runs.
`exceeding_chips` in `bbd sandbox status --json` lists the chips with
instructions the device lacks. Apps can crash with those, and the app marks them.

`ro.board.platform` and `ro.hardware` stay as they are: Android looks for the
graphics driver by these names in the app's own process. `Build.SOC_MODEL` is
read before the app starts and names the device's chip.

### The state of the device

Four items hide what was done to the device. The table lists what an app finds
with each of them on.

| Item | Where | What the app finds | How |
| --- | --- | --- | --- |
| `debug_state` | The settings `adb_enabled`, `adb_wifi_enabled` and `development_settings_enabled` | `0`, if the setting exists | The hook on the settings provider |
| | The broadcast `android.hardware.usb.action.USB_STATE` | No `adb`; `mtp` if nothing else is left, as with debugging off | A hook on the delivery of broadcasts, including the sticky one |
| | `init.svc.adbd`, `service.adb.tcp.port`, `sys.usb.config`, `sys.usb.state`, `persist.sys.usb.config` | `stopped`, no port, no `adb` | [Property files](#system-properties) of its own |
| | `/dev/socket` | No `adbd` | A second directory with links to the other sockets, mounted as the app starts |
| | The TCP ports adbd listens on | Connection refused | [The packet filter](#the-packet-filter) |
| `root_state` | Mounts of the root manager and its modules, and the files in them, such as `su` | None | [Detached](#root-mounts) as the app starts |
| | `ro.dalvik.vm.native.bridge` | The system's own library | Property files of its own |
| `bootloader_state` | `ro.boot.verifiedbootstate`, `ro.boot.flash.locked`, `ro.boot.vbmeta.device_state`, `ro.boot.veritymode` and two properties of manufacturers | A locked bootloader and a verified system | Property files of its own |
| `accessibility_state` | `AccessibilityManager.getEnabledAccessibilityServiceList`; the settings that name services, such as `enabled_accessibility_services` | No service but its own | Hooks on the accessibility manager and the settings provider |

Debugging, root and the accessibility services keep working. An app can still
ask whether accessibility is on (`AccessibilityManager.isEnabled`), because apps
adapt to a screen reader by that. Hardware key attestation reports the bootloader
as it is.

If a step fails, the app starts anyway. `bbd sandbox list` names `device_state`
while a process of the app can tell the state, and `debug_ports` while the ports
can be reached.

#### System properties

Property files are mapped from `/dev/__properties__`, one for each SELinux
context. An app gets a directory mounted over it that has links to the files,
and copies of the few in which a property is changed. It sees the other
properties in a copy as they were at its start. The daemon makes a new copy only
when a file has changed. Apps with the same items on and the same chip share a
directory.

An app is a child of zygote and inherits the property files zygote has mapped,
which a mount does not reach. bionic keeps the addresses of its mappings in
tables. The daemon empties the entries of the copied files in that process's
tables, and does so only while the app is held at its start. The process then
maps each file again the next time it asks for a property in it, and gets the
copy.

#### Root mounts

Every app inherits the mounts of the root manager and its modules from zygote.
The daemon finds them in the app's `mountinfo` by their source (`magisk`, `KSU`,
`APatch`), by a root or an overlay directory in `/data/adb`, or by the image the
modules are kept in, and detaches them in the app's mount namespace. The app
then has the system's own files in those places: what a module replaces, such as
a font, is the original again. Nothing is detached on a mount that is shared
with other processes.

### Photo, video and folder projection

For `storage=photos` on Android 13+ and for an app with shared folders, the
daemon runs a per-app FUSE server (`bbd mediafs`) in its own isolated `MS_SLAVE`
mount namespace, so no pre-mounts appear in `zygote` or app mount tables. When
the app starts, the gate enters that namespace to clone the mount with
`open_tree`, then moves it onto `/storage/emulated/<user>` in the app's mount
namespace. If the FUSE mount is unavailable, an app with shared folders is not
started, as the folders would look empty to it. Other apps get the isolated
sandbox directory.

Each FUSE instance merges two layers: the app's writable sandbox directory on
top, and a read-only view of authorized photos and videos beneath it at their
original relative paths (excluding `Android/data`, `obb` and `media`). Shared
folders take the place of both layers at their paths. A root-only Unix socket in
the resident framework helper lists `MediaStore` rows and opens their
descriptors only when the requested package belongs to the UID, the UID holds
the full runtime photo or video grant, and at least one package in that UID
holds it without `FLAG_REVOKED_COMPAT` and with raw app op `MODE_ALLOWED`. Every
descriptor is redacted through `MediaProvider` so location metadata stays
stripped regardless of file ownership.

The server reaches the files of a shared folder through the system's own view of
the storage (`/mnt/user/<user>/emulated/<user>`), which gives new files the owner
and mode of any others. Each path is resolved from the folder with `openat2` and
may not leave it or pass a symbolic link. Photos and videos are opened for
reading through the helper's redacted descriptors, except those with nothing but
the app's own data in them, which it created or emptied and wrote anew. Until it
is started again, the server remembers the last 8,192 such files with their
length; one that has another length by now was written by another app and is
redacted. `MediaProvider` finds an open photo by its name, so while one is being
opened, a rename of a photo or a directory in a shared folder by any isolated app
waits, for up to six seconds.
After a change, the helper has `MediaProvider` scan the path.

`bbd mediafs` double-forks into PID 1 so active mounts stay connected across
`bbd run` restarts, records its PID and kernel start time to guard against PID
reuse, and is detached before `uninstall.sh` removes module data. While any app
has such a view, the daemon periodically checks each server's liveness,
respawns crashed servers with capped backoff, and restarts processes still
holding a dead or fallback mount once the new FUSE instance is up. Non-root
inode numbers encode the backing layer in their low two bits so the tracer
records opens of real device media under `/storage/emulated/<user>/...` and
ignores sandbox-private files and synthetic directories.

### App ops

System services ask the system's app ops whether a uid may have the data
behind a permission. With an op "ignored" the caller gets an empty answer
rather than an error, and the permission still shows as granted. (An op
"errored" would give an error instead, but the system keeps the ops of
runtime permissions at "ignored" whatever is set.) The guard in the
daemon's resident `FrameworkHelper` sets the ops of enabled items and
checks them when Android reports a change. When a permission is granted,
Android allows its op in several steps, and the app can read the data after
the first. The helper therefore sets a reported op again at once, after
reading its mode, and checks everything the app is held to a second later,
when the changes have settled. Whatever can end the app's processes waits for
that check. An op changed back more than ten times in ten seconds is left to
the check too. The helper also checks once a minute
while it holds restrictions for any app. With no guarded UIDs, the guard
waits for new work with no timer. After a helper restart, the daemon sends
the committed restrictions back for verification.

The helper skips modes that already match and keeps reapplying ordinary
app ops whenever Android resets them. All-files mode changes, runtime
permission revocations, and disabling notification listeners or
accessibility services can end processes or unbind services. For each of
these restrictions, the helper retries at most three times per UID in any
ten-minute period. If the conflict continues, Jail shows the restriction as
unavailable. The helper tracks the budget in memory. It resets when the UID's
targets change, the app leaves Jail, or its installation is replaced.
MediaProvider authorizes all-files access in its own process, outside the
app's storage mounts. Changing that app op can make Android end processes
with the same app ID in every user. Before a write, the helper checks for
running processes with that app ID in other users. If a copy is running or
the check fails, the helper leaves the mode alone and reports the restriction
as unavailable. A restore that needs a change keeps the saved mode for retry.
A copy that starts after the check can still be caught by Android's kill.
Jail also reports all-files access as unavailable if the helper cannot
read which packages request it.

An item left to the app in the foreground has its ops held at
"foreground" instead, which the system keeps for the ops of runtime
permissions as it keeps "ignored": the app gets the data while it is in
the foreground and nothing in the background. For location these are the
coarse and the precise location ops; the Wi-Fi scan op goes with the
coarse location one, under which the system keeps its mode.
While the permission is denied, the system keeps its op ignored. That gives
the app no more than "foreground" would, so it counts as held.

Some apps check the op along with its permission, and ask for the
permission again while the op is ignored. The [hook](#the-hook) answers an
app about its own held ops as its permissions say.

No mode of the app ops makes location approximate: with the precise
location op ignored, the location service still takes the app for one
with precise location and gives it none at all. Location made coarse is
the system's own approximate location instead. The helper revokes the
precise location permission (`ACCESS_FINE_LOCATION`) of every package of
the app that requests it, keeps the approximate one, and marks it as the
user's choice not to be asked again, as Android's settings do. If the
system or user grants it while location is coarse, the helper records the
choice and attempts to revoke it again within the retry budget. A user
revocation clears the fixed mark. When location is no longer coarse, the
helper restores the user's latest choice. Android's settings show precise
location as turned off while the restriction is effective.

What the ops were, and whether the precise location permission was granted
and with which of the user's choices, is kept in the database and put back
when the app leaves the sandbox or location is no longer coarse. When an
app enters the sandbox, the daemon writes the original values before the
helper applies the restrictions. With the mode of an op of a runtime
permission, the helper notes the mode the system gave the op for whether
the permission was granted (allowed, in the foreground only, or ignored).
If the user granted or revoked the
permission while the app was in the sandbox, the op is given the
system's mode for the permission as it is then, not the one saved. A
permission revoked meanwhile loses the `REVOKED_COMPAT` mark Android gave
it while its op was held, unless the user had it so before. The
permission is written down as perhaps taken before the helper takes it, so
that a daemon that stopped in between still gives it back. Removing the
module takes every app out first. Where the
daemon cannot (the root manager removes the module at the next boot, before
the daemon starts) or does not get every app out, the uninstall script runs
`AppOpsGuard --recover` once the system is up. The recovery commands come
from `bbd sandbox-restore-lines`. A root-only recovery directory
under `/data/adb/big_brother_recovery` retains each pending request and the
helper. Each restored item is checked and journaled. The helper rechecks the
installation before changing an app op or permission. After stopping the
daemon, uninstall also removes the module's IPv4 and IPv6 packet-filter
chains and detaches its resolver covers in running app namespaces.

Disabling the module also gives back the AppOps modes, runtime permissions,
notification listener access, and accessibility access saved by Jail. The
boot guard schedules recovery for the current boot and exits before starting
the daemon. If the module is turned off in Magisk or KernelSU, recovery runs
on the next normal boot. Both managers skip a disabled module's own
`post-fs-data.sh` and `service.sh`, so the module registers a root-only
recovery hook in `/data/adb/service.d`. It exits immediately when the module
is enabled, and uninstall removes it. Manager safe modes can skip general
scripts too. In that case recovery runs on the next normal boot with the
module still disabled.
[Magisk boot scripts](https://topjohnwu.github.io/Magisk/guides.html#boot-scripts)
and [KernelSU boot scripts](https://kernelsu.org/guide/module.html#boot-scripts)
describe the two kinds of hooks.

The recovery worker waits for Android to finish booting. It retries pending
requests with increasing delays and leaves completed requests journaled for
the duration of the disable, including across reboots. Jail settings, records,
identities and sandbox files stay on disk. When the module starts again,
the daemon uses those settings to reapply Jail. Starting Jail retires any
pending disable recovery before it begins enforcing again.

### Notifications and the screen

The system hands what other apps' notifications say to the notification
listeners the user gave the access to, and what is on screen to the
accessibility services the user turned on, past any app op. With
`notification_content` or `screen_content` on, the helper takes that
access from every such service of the app, as the system's settings do,
and keeps it taken. The helper checks for regrants once a minute and
takes them back within the retry budget. Which
services had the access is saved with the entry (`saved_permissions`,
under the permission the system binds such services with), and the access
goes back to those services and no others: one the user never turned on
is not turned on by the sandbox. An app needs no such access to show
notifications of its own: those are not affected.

The access is taken and given back by the helper, through the
notification service and the `enabled_accessibility_services` setting.
The helper rereads the accessibility list around a write and merges changes
it observes. Android replaces the entire setting, so a change made between
the last read and the write can still be lost.
Android also takes an app's accessibility services when the app is
force-stopped.

Before changing an app's Android restrictions, the daemon saves the
installation's current AppOps modes, grants and service access in its
database. It commits the policy and clears this recovery record together.
If the command is interrupted, a helper restores and reads back the
saved values before the record can be cleared. The daemon tries a restore
up to three times, then only checks the values. A new explicit Jail change
for that app can retry the restore.

### The packet filter

The daemon keeps a chain of its own in the `filter` table of the kernel's
packet filter (netfilter), for IPv4 and for IPv6, which the `OUTPUT` chain
jumps to first. Its last rule asks an eBPF program (`network_refused`,
pinned at `/sys/fs/bpf/bb_network` for the rule to name) whether the
socket a packet is sent from belongs to a uid kept from the network, and a
packet that does is refused: TCP is answered with a reset, anything else
with an ICMP error, so that a connection fails at once rather than timing
out. What goes out over the loopback interface is passed: apps talk to
their own processes that way.

A rule before it, for the loopback interface, refuses the TCP ports adbd listens
on to apps with `debug_state` on (`adb_refused`, pinned at `/sys/fs/bpf/bb_adb`):
the one of `adb tcpip`, the one of wireless debugging, which changes each time,
and those `adb reverse` opens. An eBPF program reports when a socket of root or
the shell begins or ceases to listen, and only then does the daemon look the
ports up. If the program cannot be attached, the daemon looks every 30 seconds.
The rule is there only while adbd has such a port. If it cannot be written, the
app still starts and `debug_state` is reported as not in effect.

A second loopback rule (`local_refused`, pinned at `/sys/fs/bpf/bb_local`)
refuses outgoing TCP `SYN` packets from apps with `installed_apps` on when the
target port is listened on by a hidden third-party app. Connections to the
caller's own UID, system services and system apps, apps explicitly allowed via
`installed_apps=allow:...`, and explicit numeric loopback proxies configured on
the device pass through. Refusals record a minimal per-item timestamp in `sandbox_request` so Jail marks
`installed_apps` as requested.

After the network rule, `bb_sandbox` jumps to `:bb_lan`, which isolates
physical Wi-Fi and Ethernet local networks for apps with `nearby_devices` on
(`lan_refused`, pinned at `/sys/fs/bpf/bb_lan`). The daemon merges live
`getifaddrs` addresses (watched via `rtnetlink`) with Android's
`IConnectivityManager` transport classes so only verified physical Wi-Fi and
Ethernet interfaces enter `:bb_lan` (on-link subnets, link-local, mDNS, SSDP,
and broadcast). VPN tunnels and cellular interfaces are excluded, and explicit
numeric LAN proxies configured on the device pass through. `:bb_lan` is
replaced atomically via `iptables-restore --noflush` on network changes, and
refusals record a minimal timestamp in `sandbox_request` so Jail marks
`nearby_devices` as requested.

The uids are a map the program looks up, so a packet costs one rule and
one lookup however many apps are kept from the network, and taking the
network from an app or giving it back changes the map only. The rules are
written when the first app is listed and removed with the last: with no
app kept from the network, the packets of the device pass no rule of the
sandbox. netd, which owns the other chains of `OUTPUT`, leaves the jump
alone, also when it starts again.

netd changes its chains by handing the kernel the whole table, the sandbox's
rule included, and SELinux checks that netd may run the program the rule
names. It goes by the domain the program was loaded in, so a child of the
daemon enters `bpfloader`, the domain Android loads its own programs in, loads
`network_refused` there and pins it (`bbd/src/probes/filter.rs`). The device's
own policy lets netd run the programs of that domain.

The rules cover the app's own sockets. What the download manager or a browser
fetches for the app belongs to those apps.

### Destinations

`bbd net block` blocks single destinations for a sandboxed app: an address, one
port of an address, a name, or a name with every name under it. The rules are
kept when the app leaves the sandbox and apply again when it returns.

An address is refused by the same program of the packet filter: for an app
that has such rules, and for no other, it reads the destination of the
packet and looks it up among them. A name is refused where it is looked up
(see The resolver), and the addresses the app was already given for it are
refused with it, so that a connection it has, or an address it kept, does
not go on. The addresses already given to that installation are saved with
the rule and restored after a daemon restart. The Android resolver reply
carries no DNS TTL, so those address blocks expire one day after the
answer was seen. Two things follow from a name being more than one address and an
address more than one name: a name that shares an address with one the app
is kept from is not reached either, and an app that finds the address of a
name by itself, without the system's resolver, is not kept from it; the
connection is then recorded under the address, which it can be kept from.

Connections to the internet are recorded only for apps with `network_record`
on; for all others, the probes drop them in the kernel. A row covers one hour,
one address and one port. It holds the number of connections tried and refused
and, when the app uses the relay, the name the address was looked up under.
Without a relay cover, the connections are recorded by address and port. An app
has rows for some hundreds of destinations in an hour; what it connects to past
them is counted together. When a TCP connection ends, the kernel's own counts
of the bytes sent and received over it are read once and added to the row;
nothing is counted packet by packet, and other protocols have connection counts
only. The rows are kept 30 days, apart from the other records. The daily charts
follow the device's local dates. Each recorded UTC hour stays together in the
day in which the hour began.

### The resolver

Apps look names up through netd, over the socket `/dev/socket/dnsproxyd`. netd
sends the query from a socket of its own, which the rule for the app's uid does
not match, so an app could send data out inside the names it looks up.

For an app without network, `/dev/null` is therefore mounted over that socket in
the app's mount namespaces, and its lookups fail without a packet being sent.
A starting process is given the mount at the gate, with the other mounts
of the sandbox. An app connects anew for each lookup, so the processes it
already has are given the mount as the network is taken from the app, and
have it removed as the network is given back; none is ended. The gate is
told first either way, so that a process starting meanwhile is as the
others are about to be. A connection
to the resolver that the app opened before and kept open stays usable
until the process ends. netd makes the socket anew when it starts again,
and a mount on the one before goes with it; Android 15 ends every app when
netd is ended, and the processes that start then get the mount at the
gate.

The mount is made only in a namespace whose mounts do not pass to others,
which an app's are: in one that shares them, it would take the resolver
from every process. It shows among the app's own mounts as `/null` of
`/dev`.

A sandboxed app whose connections are recorded or that is kept from a
name can use the daemon's socket in place of netd's. The daemon passes
each allowed request on to
netd on a connection made with the app's uid as the effective one, so netd
chooses the network of the app and not of the daemon, and passes the
answer back; it remembers which name the app was given each address for,
and does not ask for a name the app is kept from. One request is taken on
a connection. The socket carries the SELinux labels of netd's, which lets
an app connect to it without a rule added to the policy, is open to the
group netd's is open to, and serves only the apps given it, a few lookups
of each at once: any process can find the socket, and an app kept from the
network is to have no resolver at all. Where
the daemon's domain may not label a socket so, `bbd sandbox status`
reports name rules as unavailable. Jail shows saved rules as unenforced when
the app has no working resolver cover. With the gate in place, a saved
name rule keeps DNS blocked while its relay is unavailable. The next
daemon replaces the cover when it can serve lookups.

For an app that uses the relay only to record connections, the cover is
optional. When recording is the only reason for telling the gate about a
start, the process keeps running as the cover is placed. An early lookup
can go directly to Android. A failed recording cover leaves lookups to
Android. If the relay stops serving, its covers are removed from those
running apps. If the daemon exits abruptly, the supervisor reads the
saved policies and detaches optional covers before it waits to restart
the daemon or gives up. The next daemon keeps a cover only if it leads
to its own live listener, replaces a stale cover if the relay is
serving, or removes the optional cover if the relay is unavailable.
`bbd sandbox list` reports missing domain names under `network_record`
when the app has no working relay.

On a kernel where starting apps cannot be held, the resolver is left to
the app; `bbd sandbox list` then names the mounts as missing for
`network`.

### The hook

`Settings.Secure.ANDROID_ID` and the list of installed apps are answered
inside system_server. The app's LSPosed or Vector module hooks the settings
provider's entry points (`ContentProvider.Transport.call` and `query`) and
the package manager's visibility check (`shouldFilterApplication`), and
answers by the calling uid, which Binder reports and an app cannot forge.

Other answers of the system name apps too. For an app with `installed_apps` on,
the hook leaves the hidden ones out of the settings that list accessibility
services, input methods and notification listeners, the accessibility services
that are on, the device administrators and, before Android 14, the input
methods. It also removes the name of a hidden VPN app from `NetworkInfo` and the
broadcasts that carry it. The package manager tells it which apps are hidden.
The status reports this as a part of its own (`app_names=1`,
`app_names_health=working`), and `bbd sandbox list` names `app_names_hook` where
it is missing.

The advertising ID is not Android's but Google Play services', which gives
it to an app that targets Android 13 or later only if the app holds the
`com.google.android.gms.permission.AD_ID` permission, and an ID of zeros
otherwise, as to every app once the user deleted the ID. Play services
asks the permission manager in system_server, and for an app with
`device_ids` on, the hook answers that it does not hold it
(`PermissionManagerService.checkPermission` and `checkUidPermission`).
Processes keep the answers to such checks; as the system does when a
permission changes, the hook has them forget the answers whenever the list
changes. Play services gives an app that targets an earlier Android its
ID without asking: to such an app, the hook makes Play services'
advertising ID service as if it were not there.

Some permissions give an app what the sandbox keeps from it whatever its
app ops. They are privileged, held by apps that came with the system. For
an app with the item on, the hook answers in the same checks that it does
not hold them:

| Item | Permission | What a service gives for it |
| --- | --- | --- |
| `device_ids` | `READ_PRIVILEGED_PHONE_STATE` | The phone's identifiers, its number, the SIM cards' details |
| `device_ids` | `LOCAL_MAC_ADDRESS` | The device's Wi-Fi and Bluetooth MAC addresses |
| `installed_apps` | `READ_NETWORK_USAGE_HISTORY` | The network use of every app |
| `accounts` | `GET_ACCOUNTS_PRIVILEGED` | The accounts of every app |
| `microphone` | `CAPTURE_AUDIO_OUTPUT`, `CAPTURE_MEDIA_OUTPUT`, `CAPTURE_VOICE_COMMUNICATION_OUTPUT`, `CALL_AUDIO_INTERCEPTION` | The sound other apps play and that of calls, which needs no microphone app op |
| `microphone` | `CAPTURE_AUDIO_HOTWORD` | The microphone for hotwords, under an app op of its own |
| `screen_content` | `CAPTURE_VIDEO_OUTPUT`, `CAPTURE_SECURE_VIDEO_OUTPUT`, `ADD_MIRROR_DISPLAY` | A copy of the screen on a virtual display, secure windows too |
| `screen_content` | `MANAGE_MEDIA_PROJECTION` | Screen capture it grants itself, with no consent asked |
| `screen_content` | `READ_FRAME_BUFFER` | Screenshots of the screen and of recent tasks |
| `installed_apps`, `location`, `notification_content` | `READ_LOGS`, `READ_DROPBOX_DATA` | Every app's log, and the system's reports of what crashed or stopped answering (DropBox): the apps run, the notifications posted, the places |
| `installed_apps`, `location`, `notification_content`, `accounts`, `clipboard`, `device_ids`, `debug_state`, `accessibility_state`, `nearby_devices`, `screen_content` | `DUMP` | The system services' dumps (`dumpsys`): the apps and their use, the last locations, the notifications, the accounts, the identifiers, the state of the USB port, the accessibility services, the devices nearby, the windows and what they show |

The microphone's are withheld in the foreground too: none of these asks whether
the app is in the foreground. `DUMP` stays withheld while any of its items is
on, also from a diagnostics app that dumps the system with it, and so do the
logs'. The service then decides as for any app without the permission, by the
app's other permissions and their app ops; the daemon holds those of the item
to ignored. Where it throws when nothing gives access, as the phone does for
its identifiers to an app that targets Android 10 or later, it throws in the
app. Telephony asks `LegacyPermissionManagerService` whether an app may read
the identifiers or the phone number, and it answers yes for more than
`READ_PRIVILEGED_PHONE_STATE`: the identifiers to an app allowed the app op
`READ_DEVICE_IDENTIFIERS` or to a device or profile owner, the number to an app
granted `READ_SMS` or allowed the app op `WRITE_SMS`. The hook refuses both to
an app with `READ_PRIVILEGED_PHONE_STATE` withheld, the number as an app op not
allowed, which telephony gives as no number rather than an exception.
`SubscriptionManager.getPhoneNumber` asks only whether the app holds
`READ_PHONE_NUMBERS`: the hook answers the phone that asks it for such an app
that it does not, and the call throws in the app, while the app's own checks
are answered as before. `LegacyPermissionManagerService` is hooked and reported
as a part of its own (`legacy_access_hook`), so a signature change there
affects only `device_ids` without disabling the permission checks for other
items. Without either part, device identifiers are not in effect for any app.
What a service gives for reasons other than these stays: the phone state to an
app the SIM card grants carrier privileges, and the accounts whose
authenticator is signed as the app is or made them visible to it.

logd hands every app's log to a process in the `log` group, which `READ_LOGS`
gives when the process starts. The hook leaves out of a starting process the
groups granted by permissions withheld from its app
(`ProcessList.computeGidsForProcess`), keeping any group also granted by
another permission the app holds. The status reports it as a part of its own
(`groups=1`, `groups_health=working`); without it, `bbd sandbox list` names
`groups_hook` as the part the items lack for an app granted `READ_LOGS` or
`READ_NETWORK_USAGE_HISTORY`. Turning one of its items on restarts the app. A
process that started before the hook had this boot's list keeps its groups: as
it takes the apps up again, the daemon waits for the hook to acknowledge the
list and, if the hook leaves the groups out, ends the app's processes in `log`
or `net_bw_stats` (`READ_NETWORK_USAGE_HISTORY`'s). A process keeps the groups
it started with also once the items are off: the app has the logs again when it
starts again.

audioserver keeps the answers it was given about some of the microphone's
permissions: until it restarts, in libbinder's `PermissionCache`, or, where it
is given the uids that hold each permission (Android 16, and 15 QPR2 with
`audioserver_permissions`), until AudioService gives it them again, shortly
after the answers change. Before the hook acknowledges a list whose `# audio`
digest changed (microphone permissions on Android 16+, or microphone
permissions and `DUMP` on earlier releases that purge libbinder's cache), it
has audioserver take the new answers, on a thread of its own: it has it purge
its cache (`purge_permission-cache`, again 100 ms later for a check answered
just before), or has AudioService build the uids from the answers of now and
give them to it. It waits for audioserver half a second, and tries again what
failed after 1, 5 and 30 seconds, then every 5 minutes; until audioserver has
taken them, the status says so (`audio_answers=0`), and `bbd sandbox list`
names `audio_answers` as the part the microphone lacks for an app granted one
of its permissions. The app reads the list again every 30 seconds while an
app's page shows that.

Native services ask the permission controller whether an app holds a
permission (`IPermissionController.checkPermission`), and most keep the
answer until they restart (libbinder's `PermissionCache`): SurfaceFlinger
asks once whether an app holds `READ_FRAME_BUFFER` or `DUMP`, and keeps
the answer until the device restarts; so do audioserver, where
AudioService gives it the uids, and sensorservice for `DUMP`. The hook
notes each answer that grants an app one of the two, with the process
that asked, and forgets it when that process ends, or, for audioserver,
when the hook has it forget its answers. The status reports it as a part
of its own (`kept_answers=1`, `kept_answers_health=working`) and lists
those it saw (`kept=<uid> <permission> <pid> <start>`). While the process
that was told still runs, `bbd sandbox list` names `answer_kept` for each
item on that withholds the permission: the item takes effect once the
process restarts, which for SurfaceFlinger is when the device restarts.
Without the hook seeing them, it names `kept_answers_hook` for an app
granted one. An answer refusing
the permission is kept as well: an app that leaves Jail may have it
again only after a restart.

An app may also capture the screen without the user being asked when
its app op `android:project_media` is allowed, as after a grant meant to
be kept or `appops set <package> PROJECT_MEDIA allow`. SystemUI asks
`IMediaProjectionManager.hasProjectionPermission` before it shows the
question, and for an app with `screen_content` on, the hook answers no;
the mode itself stays as it is. The daemon names it in the hook's list
among the permissions withheld (`android:project_media`), and the status
reports it as a part of its own (`projection=1`,
`projection_health=working`); without it, `bbd sandbox list` names
`projection_hook` for an app allowed the op.

An app that asks the app ops service about an op of its own held at
"ignored" is told "allowed" while it holds the op's permission. The hook
changes the reply to the app's own call (`IAppOpsService.Stub.onTransact`),
so the services and providers that hand out the data still see the op
ignored. The daemon names the ops in the list (`self_ops <uid>
<op>[,<op>]`), without those that were already off when the app entered
Jail. The status reports it as a part of its own (`self_ops=1`,
`self_ops_health=working`), and no item depends on it. From Android 16
processes keep the modes they were told, and the hook has them forget the
modes when the list changes.

Without the hook the system gives these permissions, and with `device_ids`
the advertising ID's, to the apps it granted them, and an item is then not
in effect for such an app. As it checks an app's app ops, the app ops
helper reads which of them the system grants the app from the package info
of its packages, for a shared uid also of those not installed for the
user: the permission manager's grants, which the hook leaves as they are.
It reads the mode of `android:project_media` for the app's packages, the
uid's if it has one, and is told by the app ops service when it changes.
Grants it cannot read make the check fail, as an op it cannot read does.
While the hook is not working, `bbd sandbox list` names it as the part an
item lacks for an app granted one of the item's permissions; until the
grants are read back, the item is pending with the app ops. Most apps are
granted none of them and need no hook for them.

The other services that give advertising and device identifiers are not
there for an app with `device_ids` on either: binding one fails
(`ActiveServices.bindServiceLocked` returns as for a service not found,
and `bindService` returns false), as on a device without it, rather than
throwing in the app. These are Android's own advertising ID
(AdServices, `AdIdManager`), which looks only at whether the app asks for
its permission, and the vendors' identifiers (OAID) that are bound: those
of Huawei, OPPO, Samsung, Lenovo, ASUS, Coolpad, 360, Freeme and the MSA
service. The OAID providers of vivo, Meizu, nubia and Xiaomi are not
found either (`ContentProviderHelper.getContentProvider`). Xiaomi's OAID,
VAID and AAID are read in the app's own process by a class of the system
(`com.android.id.impl.IdProviderImpl`), which queries Security Center's
provider (`com.miui.idprovider`); finding none, it gives no identifier.
The vendors' services and providers are named as the identifier SDKs
reach them.

A file the app was let pick through the system (a document, a folder, a
photo) is opened by the provider that holds it, outside the sandbox, once
system_server says the app holds a grant to it (`UriPermission.getStrength`).
An app that keeps such a grant (persists it) keeps it across restarts, and
one it kept from before it entered the sandbox would reach the real file.
For an app with `storage` on, the hook counts only the grants of the
moment: the one made as the user picks a file for it, which lasts while
that use does, and those that last until the device restarts. Such a grant
made just before the app entered the sandbox still counts until then. The
app cannot pass a grant on to another app to be persisted there. Persisted
grants count again once `storage` is off or the app leaves the sandbox; none
is removed. Going by when a grant was persisted would not do: the app can
persist one again at any time.

The daemon lists the uids with hook items or withheld permissions in
`/data/system/big_brother_sandbox`. The `items` line names active
`device_ids`, `installed_apps`, `storage`, `debug_state`,
`accessibility_state` and `clipboard` (only for `ask`), or `none` for an empty
list. If the line is missing, the hook assumes `device_ids` and
`installed_apps` are active.

A `visible <uid> <package>[+<package>]` line lists the exceptions for a
uid with `installed_apps` enabled. The hook looks up a package name only
when the caller has exceptions and Jail would otherwise hide the package.
If the lookup fails, the default filter stays active. The
`visible_apps_hook` status reports this failure separately.

A `withhold` line names the permissions its items withhold: those of the table
above, and with `device_ids` the advertising ID's,
`com.google.android.gms.permission.AD_ID`; `none` if there are none. The daemon
is the one place these permissions are named. A uid without a `withhold` line
was listed by a daemon from before it, which the hook of an updated app can
read until the app updates the module; the hook then withholds the advertising
ID's permission with `device_ids`, as before. The hook reads the list again
when it changes, so no restart is needed. The hook checks and pins installation
directories on a worker, then publishes the validated list as one snapshot.
Framework calls keep using the last verified snapshot while the worker rechecks
ownership. An event during a reload schedules another pass. If the watch stops,
the hook keeps serving that snapshot and reports degraded health while it
retries registration with backoff. The hook acknowledges the loaded revision
and reports the health of each part in
`/data/system/big_brother_sandbox.status`.

Jail reports when the hook has not loaded. Enable Big Brother's `system`
scope in LSPosed or Vector and restart the device in that case. A loaded hook reports
unsupported framework signatures and runtime failures separately.

After an update that changed the hook, the app asks the framework to replace it
in the running processes. The old hook ends its threads and closes an open
clipboard question. It hands over system_server's class loader and the record of
the permission answers that native services keep, which both hooks write to. Its
hooks go on answering from the last list until the new hook is installed and has
read the list, so a process that starts meanwhile gets no group of a withheld
permission. Once they are removed, the other processes are told to forget the
answers they keep. If the new hook cannot read the list, the old hooks stay with
the last one they read, and the status file is removed, so the daemon reports
that no hook has loaded. A process that refuses the replacement, or in which it
fails, needs a restart of the device, and the app says so.

A fault in system_server restarts the device, so every hook falls back to
the original method when its own work fails, and the hook does not install
itself when system_server has started more than three times in five
minutes.

## Starting and stopping

- When the daemon starts, at boot or after a restart, it takes up the sandboxed
  apps again. If the gate is ready for an app's requested mounts, the daemon
  restarts processes that started without them. The supervisor restarts a
  daemon that died at once. Until then such a process runs with the real
  storage, and what it read in that time it keeps. Early in boot that is
  little: shared storage cannot be read before the user first unlocks the
  device.
- The packet filter's rules stay when the daemon stops or dies, with the
  uids listed then, and are written again by the one that starts next. They
  do not outlast a restart of the device: until the daemon has started, an
  app has the network. Required resolver covers stay in place when the
  daemon stops. The next daemon reconciles the covers of running apps.
- Isolated processes of a sandboxed app (a service declared
  `isolatedProcess`, a WebView renderer) run under uids of their own and
  are not given the mounts. Android gives them no shared storage, no
  ANDROID_ID, no settings and no personal data; `/proc/cpuinfo`, the system
  properties and `/dev/socket` in them are the device's.
- An app started before the user first unlocks the device, when its sandbox
  directory cannot be reached yet, gets empty, read-only storage in its
  place. When the kernel makes credential-encrypted storage accessible,
  the daemon verifies the sandbox directory and restarts only processes
  still using the stand-in. Kernels without the unlock probe can replace
  it on the next normal app start or daemon restart.
- An entry whose uid Android has since given to another app is taken out.
- On a device where a hook target has an unsupported signature,
  `bbd sandbox status --json` reports that part as incompatible. A part that
  fails at runtime passes calls through and reports degraded until the hook is
  replaced or the device restarts.
