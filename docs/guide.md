# User guide

English | [简体中文](guide.zh-CN.md)

- [Reading the records](#reading-the-records)
- [Jail](#jail)
- [Network](#network)
- [What LSPosed or Vector adds](#what-lsposed-or-vector-adds)
- [Installing as a root module](#installing-as-a-root-module)

## Reading the records

**Overview** shows how many apps obtained personal data in a period, and which
ones obtained each kind. **Apps** lists the apps that obtained personal data,
such as files, messages or the location, with system apps and isolated apps in
sections of their own. Below them are the apps that obtained only data that can
track or profile you, or that describes the device. **Timeline** shows when each
app obtained personal data, or was kept from it by isolation. Choose **All
data** there for everything else, including what Android refused.

Tap an app to see what it obtained, what isolation withheld from it and what
Android refused. **All records**, at the end of that page, has every access by
hour.

### What the words mean

| In the app | What happened |
| --- | --- |
| Read | The app opened the file, and Android allowed it. |
| Listed, Probed, Watched | The app listed a folder, checked whether a file exists, or asked to be told when it changes. The contents were not read. |
| Denied | Android refused the access, so the app got no data. |
| Read via provider, Queried | A part of Android, such as the media library, opened a file or ran a query for the app. |
| Used | The app used a permission, such as the camera. |
| Withheld | The app was isolated when it asked, and got empty or made-up data. Records made by v0.7.7 and earlier do not say so. |

### When to look closer

Many records come from an app doing its job. A gallery reads your pictures, a
messenger reads the photo you send, a map app uses the location while it is
open, and many apps read a few facts about the device when they start.

Open a record when it does not fit what the app is for or what you were doing:

- files in folders the app has no reason to open
- the location, microphone or clipboard at a time you were not using the app
- the list of installed apps, or device identifiers, in an app that works
  without them
- connections to the local network from an app that controls nothing there

To find out whether an app needs the data, [isolate it](#jail) and use it for a
while.

### What is recorded

| Kind | Records |
| --- | --- |
| Files | Every file an app opens on shared storage, with times and counts. Folder listings, existence checks and refusals are kept apart from reads. |
| Device identifiers | Hardware addresses, serial numbers, Android ID, phone and SIM identifiers, and the DRM device ID |
| Device state | Processor, kernel, battery, network state, other processes, whether debugging is on, and checks for root or an emulator |
| Requests to Android | Installed and running apps, the clipboard, location, Wi-Fi networks, accounts and usage statistics. A request is recorded when the app sends it. |
| Permissions | Use and refusal of the camera, microphone, location and other sensitive permissions. Android tells only when each was last used and last refused. Big Brother checks from time to time, and several uses between two checks count as one. |
| Sensors | Which sensor was on, for how long and at what rate. 200 Hz and above is marked as high. |
| Screen | Screen recordings, screenshots, virtual displays, and the times an accessibility service received screen content or key presses |
| Commands and connections | Commands that inspect the device, connection attempts to the device's own ports and the local network, and attempts to read another app's memory. On mobile data, the carrier's private addresses count as local. |
| Personal data | Queries for contacts, call log, messages and calendar: which collection, and how many rows. Needs [LSPosed or Vector](#what-lsposed-or-vector-adds). |

Records are kept for up to 30 days. On `x86_64` devices they cover 64-bit apps.

## Jail

Tap **Add apps** to isolate apps, or **Isolate** on an app's page. Isolated apps
follow **Global settings**. A choice on the app's own page replaces the global
one and is marked **Custom**; **Reset all to global settings** undoes it.

Under **Default preset** in **Global settings**:

- **Balanced** allows the camera, microphone and location while an app is in
  use, shares the photos you select (Android 14 or later) and isolates
  everything else.
- **Strict** isolates every item. This is the initial setting.

Both leave the network and the chosen processor as they are. Isolated apps can use
the network until you block it.

### What an isolated app gets

| Item | The app gets | Other choices |
| --- | --- | --- |
| Files and media | Its own storage, empty at first. A file you pick for it in Android's file picker can be opened, and so can the [folders you share](#shared-folders). | Selected photos and videos, Allow photos and videos |
| Contacts | An empty list | Selected contacts only |
| Messages and call log, Calendar, Accounts | Nothing | |
| Clipboard | An empty clipboard, and the text you paste | Ask each time |
| Location | No location | Approximate location, Only while in use |
| Camera, Microphone | No picture, silence | Only while in use |
| Body sensors and activity | No heart rate, steps or activity | |
| Nearby devices | No Bluetooth, Wi-Fi or local network devices | |
| Notification content | No access to other apps' notifications | |
| Screen content | Its accessibility services are off, and screen capture needs your consent | |
| Device identifiers | An Android ID made for it, an advertising ID of zeros, no phone number | |
| Installed apps | Itself and system apps | Choose visible apps |
| Processor information | A Snapdragon 835 in place of the real processor | Another processor |

With **Real data**, or with the switch off, the app gets the real data that
Android's permissions allow. Turning an item on restarts the app.

Some items need [LSPosed or Vector](#what-lsposed-or-vector-adds). If they are
**not in effect**, a card at the top of the page says what to do. Some updates take
effect only after the device, or the app, restarts.

### Advanced options

Some apps refuse to run on a phone that is rooted or has debugging on. The items
under **Advanced options** hide this from an isolated app. All are on by default.
With an item off (**Real status**), the app sees the phone as it is.

| Item | The app finds |
| --- | --- |
| Debugging status | USB debugging, wireless debugging and developer options off |
| Root status | No root manager files, modules or `su` command |
| Bootloader status | A locked bootloader in the system properties. Hardware key attestation still reports the real state. |
| Accessibility status | No accessibility service of another app on |

Debugging, root and accessibility services keep working. What modules change in
the system, such as fonts, has no effect in an app with **Root status** on.

### Photos

**Selected photos and videos** (Android 14 or later) lets the app read the
pictures you choose when Android asks about photo access. After switching to it
from isolated storage, choose the photos again.

**Allow photos and videos** (Android 13 or later) lets the app read your whole
library, without the places where the pictures were taken. Other files stay
hidden, and what the app saves goes to its own storage.

Android 12 has neither. Turn **Files and media** off to give the app the real
files.

### Shared folders

To let an isolated app work with files you already have, open its Jail page and
tap **Share a folder**. The app finds the folder where it always was, and can
read, change and delete the files in it. Other apps see the changes. Everything
outside the folder stays hidden. Adding or removing a folder restarts the app.
Files the app saved at that place before stay in its
[isolated storage](#files-an-isolated-app-saves), where you can export them.

Android's folder picker does not offer the whole storage or `Download`; choose a
folder inside `Download` instead. `Android` cannot be shared, as apps keep their
own files there.

The app gets photos and videos in the folder without the places where they were
taken. A photo it edits and saves over the original has no place any more. One
you choose for it in Android's file picker comes with the place.

### Files an isolated app saves

Open **Isolated storage** on the app's Jail page to look at its files, export
them or delete them. Exports go to a `BigBrother` folder in `Pictures`, `DCIM`,
`Movies`, `Music` or `Download`. **Add files** gives the app copies of documents
you choose.

The files stay after you end isolation. You find them under **Jail › Global
settings › Released apps' storage**.

### Contacts

1. In **Settings › LSPosed or Vector module**, add **Contacts Storage** and
   restart the device.
2. Open **Contacts** in **Global settings** or on an app's page and choose
   **Selected contacts only**.
3. Expand a contact, select the name, numbers or addresses to share, and tap
   **Save**.
4. Allow the app to read contacts in Android's settings.

The app can read the entries you selected. If an entry changes, select it
again. Apps in a work profile or of another Android user, and apps that share a
UID (the number Android identifies an app by) with others of their developer,
get the empty list instead.

### Clipboard

To paste text into an isolated app, tap **Paste** in the text field as usual, then
the **Paste into** button that appears at the bottom of the screen. The app gets
that text once you tap the button. Text the app copied itself pastes right away,
and so does text you insert from your keyboard's clipboard.

With **Ask each time**, a dialog appears when the app wants to read, write or
clear the clipboard. The app waits up to 15 seconds; no answer counts as **Deny**.
Your answer applies once, for up to an hour or always. Remembered answers are on
the app's Jail page, where you can clear them.

Both need the **System Framework** scope in LSPosed or Vector. In apps for which
[contacts cannot be selected](#contacts), paste from your keyboard's clipboard.

### Installed apps

If an isolated app needs another app, for example to share or pay through it,
open **Installed apps**, tap **Choose visible apps**, select it and tap **Save**.

### New apps

**Isolate newly installed apps** in **Global settings** puts every app you
install from then on in Jail before it first starts. A reinstalled app counts as
new. The apps of the last 24 hours are listed under **Newly isolated**.

## Network

These switches are on the app's Jail page:

- **Block network** refuses every connection of the app. Connections within the
  device keep working.
- **Record connections** keeps the domains, addresses and ports the app connects
  to for 30 days. **Network activity** shows them.

To block single destinations, open **Network activity**, tap one and tap
**Block**, or enter it under **More options › Block a domain or address**. A
domain includes its subdomains. Domains that share its addresses are blocked with
it, and the page names them. If the app looks up names itself, block the
addresses listed under **IP addresses**.

The rules cover connections the app makes itself. A download it hands to Android's
download manager, or a page it opens in the browser, follows the rules of those
apps.

## What LSPosed or Vector adds

| Scope | Records | Jail |
| --- | --- | --- |
| System Framework | | Device identifiers, Debugging status, Accessibility status, Installed apps, pasting and asking for the clipboard. Files you pick for an app open for that one use. Privileged permissions of preinstalled apps are withheld. Apps stop asking for permissions they already have. |
| Contacts Storage | Queries for contacts and the call log | Selected contacts only |
| Media Storage | Files opened through the media library | |
| External Storage | Files opened through the file picker | |
| Download Manager | Files opened through the download manager | |
| Phone and Messaging Storage | Queries for messages | |
| Calendar Storage | Queries for the calendar | |

Everything else works with root alone. After changing the scope, restart the
device. **Settings › LSPosed or Vector module** shows what is selected and adds
missing scopes.

An update of Big Brother takes effect when you open the app. If your version of
LSPosed or Vector cannot replace a module while the device runs, the app asks
you to restart.

## Installing as a root module

Flash `big_brother-<version>.apk.zip` in KernelSU, Magisk or APatch. This
installs the module and the app, and you can then turn Big Brother on, off or
remove it in the root manager. The file is the APK under another name. KernelSU
starts it at once, and Magisk and APatch after a restart. If you set up
recording in the app before, the module takes over with the same records and
settings.

```sh
ksud module install big_brother-<version>.apk.zip       # KernelSU
magisk --install-module big_brother-<version>.apk.zip   # Magisk
apd module install big_brother-<version>.apk.zip        # APatch
```

With another root solution, use the APK, and open Big Brother after each restart
to start recording. Tap **Settings › Remove recording** before you uninstall the
app.
