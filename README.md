# Big Brother

[![CI](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml/badge.svg)](https://github.com/lihenggui/bigbrother/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/lihenggui/bigbrother)](https://github.com/lihenggui/bigbrother/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

English | [简体中文](README.zh-CN.md)

Big Brother shows what the apps on a rooted Android phone do with your data:
which files they open, when they use the camera, microphone or location, and
which of them collect device identifiers or the list of your installed apps.
Its **Jail** tab lets an app keep running while it gets empty or made-up data
in place of yours.

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1_overview.png" width="24%" alt="Overview: how many apps obtained personal data, and which apps obtained each kind">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2_app_detail.png" width="24%" alt="App detail: the personal data the app obtained, and what it did not get">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3_timeline.png" width="24%" alt="Timeline: when each app obtained personal data">
  <img src="android/feature/jail/impl/src/test/screenshots/JailAppRecentActivity_phone.png" width="24%" alt="Jail: per-app isolation settings and recent access activity">
</p>
<p>
  <img src="fastlane/metadata/android/en-US/images/tenInchScreenshots/1_list_detail.png" width="98%" alt="On a tablet: the app list beside the page of the selected app">
</p>

The apps and records in the screenshots are sample data.

## What it does

Recording covers files on shared storage, device identifiers, the clipboard,
sensors, screen capture, sensitive permissions, and checks for root or an
emulator. You can browse the records by app, by time or by kind of data, and
search them. They are kept for up to 30 days on the device.

An app in Jail sees its own empty storage, an empty contact list and calendar,
and an Android ID made for it, while Android still shows its permissions as
granted. Each item can be changed for all isolated apps or for one, and you can
block an app's network, record where it connects, or block single domains.

The [user guide](docs/guide.md) explains the records and every Jail item.

## Requirements

- Android 12 or later on a 64-bit phone, tablet or emulator (`arm64` or
  `x86_64`)
- Kernel 5.10 or newer, with BTF unless it is an `arm64` 5.10 kernel. Most
  devices that shipped with Android 12 or later qualify. If you are not sure,
  install the app: it checks when you tap **Set up recording**
- Root through [KernelSU](https://kernelsu.org),
  [Magisk](https://github.com/topjohnwu/Magisk) or
  [APatch](https://apatch.dev)
- Optional: [LSPosed](https://github.com/LSPosed/LSPosed) or
  [Vector](https://github.com/JingMatrix/Vector) (Xposed API 101 or newer),
  which adds the [features listed in the
  guide](docs/guide.md#what-lsposed-or-vector-adds)

## Installation

1. Download `big_brother-<version>.apk` from the
   [latest release](https://github.com/lihenggui/bigbrother/releases/latest)
   and install it.
2. Open Big Brother, grant root access and tap **Set up recording**. Recording
   starts right away, and **Settings** shows **Recording**.
3. If you use LSPosed or Vector, enable Big Brother there, keep the suggested
   scope and restart the device. **Settings › LSPosed or Vector module** shows
   what is selected and adds missing scopes.

You can also [flash it as a root module](docs/guide.md#installing-as-a-root-module)
to manage it in your root manager.

## Isolate your first app

1. Open **Jail**, tap **Add apps**, select an app and tap **Isolate**. If the
   app is running, it closes and restarts.
2. Open the app and use it as usual.
3. Go back to its page in **Jail**. An item marked **Requested** is one the app
   asked for in the last hour.
4. If you need a feature that relies on one of these items, tap the item and
   choose what the app gets, such as **Only while in use** for the camera or
   **Selected photos and videos** for files. Turning the item off gives the app
   the real data.

For apps you take photos, talk or navigate with, choose **Balanced** in **Jail ›
Global settings** first. It keeps the camera, microphone and location available
while an app is in use. To take an app out, tap **End isolation** on its page.

## Updating

Install the new APK over the old one, or flash the new `.apk.zip`, then open Big
Brother to finish the update. Records, Jail settings and isolated files are
kept.

From a version older than v0.3.0, take all apps out of Jail, remove the module
and the app, and install the latest release.

## Uninstalling

1. Export the files you want to keep from [isolated
   storage](docs/guide.md#files-an-isolated-app-saves).
2. Tap **Settings › Remove recording**. This ends all isolation, gives the apps
   their permissions and real data back and deletes the records. If you flashed the
   module, remove it in your root manager and restart instead.
3. Uninstall the app.

## FAQ

### Does it work without LSPosed or Vector?

Yes. Recording and most Jail items work with root alone. LSPosed or Vector adds
[content provider records and hiding device identifiers and installed
apps](docs/guide.md#what-lsposed-or-vector-adds).

### How do I send photos from an isolated app?

On Android 14 or later, open **Files and media** on the app's Jail page and
choose **Selected photos and videos**. When the app asks for photo access,
Android lets you choose the pictures it can read. **Allow photos and videos**
(Android 13 or later) shares the whole library, read-only. On Android 12, turn
**Files and media** off to give the app the real files.

### How do I let an isolated app use my files?

On its Jail page, tap **Share a folder** and choose one. The app can then read,
change and delete the [files in it](docs/guide.md#shared-folders); the rest of
your storage stays hidden.

### Where are the files an isolated app saved?

On its Jail page, under **Isolated storage**. You can
[export them](docs/guide.md#files-an-isolated-app-saves), also after ending
isolation.

### How do I turn on an item marked "not in effect"?

The app's Jail page names the component to enable; until then, Android's
permissions apply. Device identifiers, installed apps, debugging status and
accessibility status need the **System Framework** scope in LSPosed or Vector and
a restart of the device.

## Privacy

Everything runs on the device, and the app has no `INTERNET` permission. Records
are readable only by root. Exported logs leave out recorded paths, package names
and search text.

## Documentation

- [User guide](docs/guide.md): reading the records, Jail items and network rules
- [Command line](docs/commands.md): `bbd` in a root shell
- [How it works](docs/how-it-works.md) and [Jail internals](docs/sandbox.md)
- [Security](SECURITY.md): what changes on the device, and reporting a
  vulnerability

## Contributing

Bug reports and pull requests are welcome. Attach the file from **Settings ›
Export logs** to an [issue](https://github.com/lihenggui/bigbrother/issues), and
read [CONTRIBUTING.md](CONTRIBUTING.md) for building and testing. The app is
translated into 13 languages; [docs/translations.md](docs/translations.md)
explains how to improve one. Please follow the
[Code of Conduct](CODE_OF_CONDUCT.md).

## License

Copyright (C) 2026 Mercury Li

This program is free software: you can redistribute it and/or modify it under
the terms of the GNU General Public License version 3 as published by the Free
Software Foundation. See [LICENSE](LICENSE).

The eBPF programs (`bb-ebpf/`) and the types they share with the daemon
(`bb-common/`) are loaded into the kernel and are licensed under the GNU
General Public License version 2 or, at your option, any later version. See
[LICENSE-GPL-2.0](LICENSE-GPL-2.0).

The app's module structure follows
[Now in Android](https://github.com/android/nowinandroid), as used by
[Blocker](https://github.com/lihenggui/blocker). The Cargo build scripts are
based on [aya-template](https://github.com/aya-rs/aya-template).
