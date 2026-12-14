# Security

Big Brother runs with root privileges, loads eBPF programs into the kernel, and
can optionally hook Android content providers and `system_server` through
LSPosed or Vector. The app itself has no network permission, and apps outside
Jail are not modified.

## Supported versions

Security support starts with v0.3.0. Security fixes land on the latest
release.

## Reporting a vulnerability

Report vulnerabilities privately through
[GitHub Security Advisories](https://github.com/lihenggui/bigbrother/security/advisories/new).
Do not open a public issue for a vulnerability.

Include the affected Big Brother version, Android version, kernel version, and
root manager. Describe how to reproduce the issue and its impact. Share only
the logs needed to explain the problem and remove personal data before
attaching them.

The maintainer will acknowledge the report in the advisory and coordinate the
fix and disclosure with the reporter. Keep details private until the agreed
disclosure date.

## What using Big Brother changes

Big Brother makes no modifications to `/system`, includes no `post-fs-data`
script, and adds no SELinux policy rules. Apps that are not placed in Jail are
not modified.

### Recording

- **Kernel observation**: The root daemon (`bbd`) loads eBPF kprobes and a
  `binder_ioctl` tracepoint using kernel struct offsets read from
  `/sys/kernel/btf/vmlinux`. Events pass through a kernel ring buffer to `bbd`
  and are stored in `/data/adb/big_brother/bb.db` (separate from Jail policy
  and recovery records in `/data/adb/big_brother/sandbox.db`).
- **Content provider hook (optional)**: When enabled in LSPosed or Vector, the
  hook intercepts `ContentProvider.Transport` inside preinstalled provider
  processes (media, external storage, download, contacts, telephony, and
  calendar) and attributes calls using Binder's calling UID. Observed apps
  themselves are not hooked.

### Jail (app isolation)

- **Mount namespaces**: For isolated apps with `storage` or `cpu_info` enabled,
  an eBPF gate on `setresuid` pauses a starting zygote child for a few
  milliseconds while a dedicated daemon thread enters its mount namespace,
  replaces shared storage with an isolated directory under `/data/media/<user>`
  (leaving the app's own `Android/data`, `obb`, and `media` directories
  intact), and masks chip identifiers in `/proc/cpuinfo`.
- **App ops, permissions, and special access**: A resident `FrameworkHelper`
  process sets app ops for enabled items to `ignored` (or `foreground` for
  foreground-only modes), revokes `ACCESS_FINE_LOCATION` when location is set
  to coarse, and disables notification listeners or accessibility services for
  apps with those restrictions enabled.
- **Packet filter and DNS resolver**: When at least one isolated app has
  network blocking or per-destination IP rules, `bbd` adds an IPv4 and IPv6
  chain jumped to from `OUTPUT` using a pinned eBPF program
  (`/sys/fs/bpf/bb_network`). When no app has network rules, those chains are
  removed. Full network blocking mounts `/dev/null` over
  `/dev/socket/dnsproxyd` inside the app's mount namespace; domain blocking or
  connection recording mounts the daemon's DNS relay socket there instead.
- **System Framework hook (optional)**: When the **System Framework** scope is
  enabled in LSPosed or Vector, the hook intercepts `ANDROID_ID` lookups,
  installed-app visibility checks, advertising ID and vendor OAID checks,
  privileged
  permission checks for isolated apps, and persisted system file-picker URI
  grants inside `system_server`.

See [docs/how-it-works.md](docs/how-it-works.md) and
[docs/sandbox.md](docs/sandbox.md) for implementation details.

## What protects the device

### Privacy and resource limits

- **No network access in the app**: The `INTERNET` permission is stripped from
  the Android app manifest, and CI fails if a release build requests any new
  permission (`android/app/release-badging.txt`).
- **Root-only storage and retention**: Records live in `/data/adb/big_brother`,
  readable only by root, and expire after 30 days. Personal data queries record
  only the queried collection and row count; the hook drops item identifiers
  before queueing events.
- **Sanitized diagnostics**: Logs exported from **Settings › Export logs**
  contain operational app and daemon logs, the state of the module's files
  and why the device last restarted, plus device and version metadata, never
  recorded file paths, package names, or search text.
- **Bounded telemetry**: Telemetry uses a 4 MiB in-memory buffer budget and a
  256 MiB database budget, evicting the oldest telemetry (per-second history
  before hourly aggregates) to stay within budget. Recording pauses only when
  free space drops below 64 MiB or budget cannot be reclaimed, and sandbox
  recovery writes keep a separate allowance.

### Boot, crash, and mount safeguards

- **Boot-failure self-disable**: If Android does not finish booting while the
  daemon is running, the module disables itself on the next boot.
- **Hook crash circuit breakers**: Every hook in `system_server` falls back to
  the original method if its own code fails, and the hook refuses to install
  itself if `system_server` restarts more than three times in five minutes.
  Content provider hooks similarly stop installing if a hooked provider keeps
  restarting.
- **Fail-closed mount gate with deadlines**: Before holding a starting app at
  `setresuid`, the kernel journals its PID and start time. An independent
  watchdog ends a held start after 3 seconds or if the mount worker exits, so a
  daemon fault cannot hang app launches indefinitely. If a required storage or
  `cpu_info` mount fails, the gate refuses the launch so the app cannot run
  with real storage. Optional recording-only DNS covers do not block launches
  and are detached if the daemon exits.
- **Spool and socket checks**: `bbd` verifies preinstalled provider UIDs
  through PackageManager, opens provider spool files relative to verified
  directory descriptors, and accepts only regular, single-link files owned by
  the provider. The DNS relay socket serves only apps configured to use it.

### Durable permission backup and recovery

- **Save before changing**: Before Jail modifies an app's app ops, precise
  location permission, notification listener access, or accessibility services,
  `bbd` records the current state durably in its database.
- **Restore on exit, disable, or uninstall**: Original state is restored and
  read back when an app leaves Jail, when a Jail change fails partway, when the
  module is disabled in your root manager, or when the module is uninstalled.
  A root-only recovery hook in `/data/adb/service.d` and journaled requests in
  `/data/adb/big_brother_recovery` complete recovery on the next normal boot if
  the daemon is not running when the module is disabled or removed.
- **Retry budgets for disruptive changes**: Changes that can stop processes or
  unbind services (runtime permission revocations, all-files access changes,
  and notification or accessibility revocation) are retried at most 3 times per
  UID in any 10-minute window. If Android or another manager keeps reverting
  them, Jail stops retrying and reports the item as not in effect.
- **Pinned installations**: Enabling Jail writes a random installation
  identifier to a root-only extended attribute on the package's
  device-encrypted data directory. Reinstalling an app or reusing its UID after
  uninstall does not silently attach an older installation's settings, isolated
  files, or virtual `ANDROID_ID`.

## Known security boundaries

- **Existing root boundary**: Big Brother assumes the device is already rooted.
  Privilege escalation by a malicious app outside Big Brother's attack surface
  is out of scope.
- **Privileged delegation**: File operations or network requests that an app
  delegates to root, Shizuku, another app, or a system service (such as the
  download manager or an external browser) are not attributed to the calling
  app or blocked by its Jail network rules.
- **Recording gaps**: Content provider queries require LSPosed or Vector.
  Existence checks, inotify watches, and opens that fail during path lookup
  match on the
  path string supplied by the app and can be evaded with unusual path spelling
  (successful opens resolve kernel dentries and cannot). Files opened before
  recording started, `SensorDirectChannel` reads, and Binder calls made during
  the brief early-boot window before method numbers resolve are not recorded.
- **Jail boundaries**:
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
