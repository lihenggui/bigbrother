# Security

Big Brother runs with root privileges, loads eBPF programs into the kernel, and
can optionally hook Android content providers and `system_server` through
LSPosed or Vector.

## Supported versions

Security support starts with v0.3.0. Security fixes land on the latest
release.

## Reporting a vulnerability

Report vulnerabilities privately through [GitHub Security
Advisories](https://github.com/lihenggui/bigbrother/security/advisories/new).
Do not open a public issue for a vulnerability.

Include the affected Big Brother version, Android version, kernel version, and
root manager. Describe how to reproduce the issue and its impact. Share only
the logs needed to explain the problem and remove personal data before
attaching them.

The maintainer will acknowledge the report in the advisory and coordinate the
fix and disclosure with the reporter. Keep details private until the agreed
disclosure date.

## What using Big Brother changes

The module is systemless: it starts from `service.sh`, leaves `/system` as it
is and uses the device's existing SELinux policy. Jail changes only the apps
placed in it.

### Recording

- The root daemon (`bbd`) loads eBPF kprobes and a `binder_ioctl` tracepoint
  using kernel struct offsets read from `/sys/kernel/btf/vmlinux`, or built-in
  ones on arm64 5.10 kernels without that file. Its return
  probes are kprobe events in tracefs (group `bbd`), which it removes when it
  stops. Events pass through a kernel ring buffer to `bbd` and are stored in
  `/data/adb/big_brother/bb.db`. Jail policy and recovery records are in
  `/data/adb/big_brother/sandbox.db`.
- With LSPosed or Vector, a hook in the preinstalled provider processes (media,
  external storage, download, contacts, telephony and calendar) intercepts
  `ContentProvider.Transport` and attributes calls by Binder's calling UID. In
  the contacts provider it also answers isolated apps that have **Selected
  contacts only** from the selected entries. The observed apps are not hooked.

### Jail

- For isolated apps with `storage` or `cpu_info` on, an eBPF gate on `setresuid`
  pauses a starting zygote child for a few milliseconds. A dedicated daemon
  thread enters its mount namespace, replaces shared storage with a directory
  under `/data/media/<user>` and masks chip identifiers in `/proc/cpuinfo`. The
  app's own `Android/data`, `obb` and `media` directories stay.
- A resident `FrameworkHelper` process sets the app ops of enabled items to
  `ignored`, or to `foreground` for the modes that allow use in the foreground.
  It revokes `ACCESS_FINE_LOCATION` when location is coarse, and disables the
  notification listeners or accessibility services of apps with those items on.
- When an isolated app has its network or an IP address blocked, `bbd` adds an
  IPv4 and an IPv6 chain, jumped to from `OUTPUT`, that ask a pinned eBPF program
  (`/sys/fs/bpf/bb_network`). The chains are removed with the last such rule.
- Blocking the network mounts `/dev/null` over `/dev/socket/dnsproxyd` in the
  app's mount namespace. Blocking domains or recording connections mounts the
  daemon's DNS relay socket there.
- With the **System Framework** scope in LSPosed or Vector, a hook in
  `system_server` answers isolated apps' `ANDROID_ID` lookups, installed-app
  visibility checks, advertising ID and vendor OAID checks, privileged permission
  checks and checks of persisted file-picker grants. It draws the **Paste into**
  button and sends the app the paste key when you tap it. With **Ask each time** it
  also handles clipboard reads and writes and draws the dialog.

See [docs/how-it-works.md](docs/how-it-works.md) and
[docs/sandbox.md](docs/sandbox.md) for implementation details.

## What protects the device

### Privacy and resource limits

- The `INTERNET` permission is stripped from the app's manifest, and CI fails if
  a release build requests a new permission (`android/app/release-badging.txt`).
- Records are in `/data/adb/big_brother`, readable only by root, and expire after
  30 days. A personal data query is recorded as the collection and the row count;
  the hook drops item identifiers before it queues the event.
- **Settings › Export logs** collects app and daemon logs, the state of the
  module's files, why the device last restarted, and device and version details.
  Recorded file paths, package names and search text are left out.
- Recording has a budget of 4 MiB in memory and 256 MiB in the database, and
  evicts the oldest records first (per-second history before hourly aggregates).
  It pauses when free space drops below 64 MiB or the budget cannot be reclaimed.
  Recovery writes of the sandbox have an allowance of their own.

### Boot, crash and mount safeguards

- If Android does not finish booting while the daemon is running, the module
  disables itself on the next boot.
- Every hook in `system_server` falls back to the original method if its own code
  fails. The hooks are not installed after more than three `system_server`
  restarts in five minutes, or in a provider process that keeps restarting.
- Before the kernel holds a starting app at `setresuid`, it journals the PID and
  start time. An independent watchdog ends a held start after 3 seconds or when
  the mount worker exits. An app starts only with its required storage and
  `cpu_info` mounts in place. DNS covers used only for recording are optional and
  are detached if the daemon exits.
- `bbd` verifies the UIDs of preinstalled providers through PackageManager, opens
  their spool files relative to verified directory descriptors, and accepts only
  regular, single-link files owned by the provider. The DNS relay socket serves
  only the apps configured to use it.

### Saving and restoring permissions

- Before Jail changes an app's app ops, precise location permission, notification
  listener access or accessibility services, `bbd` saves the current state in its
  database.
- The saved state is restored and read back when an app leaves Jail, when a change
  fails partway, and when the module is disabled in the root manager or
  uninstalled. If the daemon is not running then, a root-only hook in
  `/data/adb/service.d` and journaled requests in
  `/data/adb/big_brother_recovery` complete the recovery on the next normal boot.
- Changes that can stop processes or unbind services (revoking a runtime
  permission, changing all-files access, taking notification or accessibility
  access) are tried at most 3 times per UID in any 10 minutes. If Android or
  another manager keeps reverting them, Jail reports the item as not in effect.
- Jail writes a random installation identifier to a root-only extended attribute
  on the package's device-encrypted data directory. Settings, isolated files and
  the virtual `ANDROID_ID` belong to that installation; a reinstalled app or a
  reused UID starts with its own.

## Known security boundaries

- Big Brother assumes the device is already rooted. Privilege escalation by a
  malicious app outside Big Brother's attack surface is out of scope.
- File operations or network requests that an app delegates to root, Shizuku,
  another app, or a system service (such as the download manager or an external
  browser) are not attributed to the calling app or blocked by its Jail network
  rules.
- Content provider queries are recorded with LSPosed or Vector. Successful
  opens are resolved from kernel dentries. Existence checks, inotify watches,
  and opens that fail during path lookup match on the path string supplied by
  the app, which unusual path spelling can evade. Files opened before recording
  started, `SensorDirectChannel` reads, and Binder calls made during the brief
  early-boot window before method numbers resolve are not recorded.
- In Jail:
  - `ANDROID_ID`, advertising IDs, installed app visibility, privileged
    permissions, and restricting persisted system file-picker grants require
    the LSPosed or Vector **System Framework** scope.
  - Isolated apps are denied the privileged permissions listed in
    [docs/sandbox.md](docs/sandbox.md) with the Jail item each bypasses.
    Access a system service grants without a permission remains: carrier
    privileges, device or profile ownership, and accounts whose authenticator
    shares the app's signing certificate or made them visible to the app.
  - Isolated processes (`isolatedProcess`, WebView renderers) run under their
    own UIDs and do not receive sandbox mounts; Android denies them shared
    storage and personal data, while `/proc/cpuinfo` remains the device's.
  - Domain blocking applies to lookups routed through Android's resolver relay.
    Apps that resolve names independently (such as built-in DoH) bypass domain
    rules, though their IP connections remain subject to IP rules and full
    network blocking.
  - Packet-filter rules do not persist across a reboot: an isolated app has
    network access during the short window at boot before `bbd` starts.
  - Before the user first unlocks the device after boot, an isolated app whose
    sandbox directory is still encrypted receives empty, read-only stand-in
    storage until credential-encrypted storage becomes available.

## Scope

Security reports cover these components:

- eBPF programs (`bb-ebpf/`)
- Root daemon (`bbd/`)
- Root module scripts (`module/`)
- Android root helpers (`android/helper/`)
- LSPosed or Vector `system_server` and content provider hooks (`android/hook/`)
- Android app (`android/app/` and feature/core modules under `android/`)

In-scope issues include privilege escalation, arbitrary code execution, command
or path injection, symlink attacks, time-of-check/time-of-use (TOCTOU) bugs,
`system_server` crashes, broken permission recovery, and privacy leaks of
recorded user data.
