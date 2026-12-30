# How Big Brother works

```
kernel   kprobe on selinux_file_open             the file actually opened
         kprobes on file-related syscalls        return values, stat/access/inotify
         kprobes on execve, connect, sendto      programs run, local destinations
         kprobes on ptrace, process_vm_*         access to other processes
         kprobe on selinux_netlink_send          network configuration requests
         tracepoint binder_ioctl                 requests to system services
           | ring buffer
daemon   bbd: classify, aggregate, store in SQLite
           ^ spool file
hook     LSPosed or Vector, inside providers     who queried or opened what
           |
app      reads the daemon's JSON output as root
```

- Opens are observed at the `file_open` security hook, after path
  resolution. The recorded path is rebuilt from the dentry chain, so `..`,
  symlinks and `/proc/self/root` do not hide a file. Shared storage is
  identified by filesystem type (FUSE), not by path prefix. An app's own
  `Android/data`, `obb` and `media` folders are not recorded, nor is
  looking at a folder every volume has (its root, `Android` and the
  folders above the app-specific ones).
- A syscall's reports carry the boot timestamp of its first report. The
  recorder matches returns by app, process, thread and this timestamp. A
  missing return (including an exec that changes thread ID) counts as
  unresolved and contributes neither a success nor a denial.
- The kernel skips the return of a call when too many calls of the function
  are in progress, counted over every process. The limit of a probe attached
  through the perf interface is 10, or twice the number of CPUs if that is
  more, and an open that waits for a disk or a pipe counts for as long as it
  waits. The return probes are therefore kprobe events in tracefs (group
  `bbd`), which can ask for more: 4096 for opens and 1024 for each of the
  others. The daemon removes them when it stops, and at its next start if it
  was killed.
- Opens are probed at `do_filp_open`, which the open syscalls share. The
  `lkm4ctr` module hooks their entry functions and recognizes its own calls by
  the return address, so a return probe there makes it recurse until the stack
  overflows. `do_sys_openat2`, between the two, is inlined on arm64 6.18
  kernels. An exec also opens its program through `do_filp_open`; the probes
  skip those opens. Opens refused earlier, such as when the app has no file
  descriptor left, are not recorded.
- The path and arguments of an exec are read at its entry if they are in
  memory. A string the app has not used before, such as a constant of its
  program, may not be, and a probe cannot load it. The kernel loads it during
  the call, so the exec is then reported from the `bprm_creds_for_exec`
  security hook, which runs before the app's memory is replaced, or from the
  return of a call that fails before the hook.
- `faccessat` is probed at the return of its path lookup. A probe slows its
  function down, and some apps detect this by timing `faccessat` with invalid
  arguments. Those calls fail before the lookup and run at normal speed.
  Other calls share the lookup, so the program checks the system call number
  in the registers saved on the kernel stack. It records the result of the
  lookup: a file that exists counts as found, even if access is denied.
- On GKI kernels the lookup is `user_path_at` from 6.12, `user_path_at_empty`
  from 5.15 to 6.6 and `filename_lookup` on 5.10. The earlier ones are shared
  by fewer other calls, but any of them can be inlined. At startup the daemon
  attaches to each in turn, calls `faccessat` 32 times and keeps the first one
  whose hit count in `kprobe_profile` rises by at least 32.
- The probes on security hooks attach to SELinux's hook functions, which
  the kernel calls through its table of security modules. The
  `security_*` functions that call them can be inlined into their callers,
  as they are on android13-5.15 kernels, and a probe on an inlined function
  attaches but never fires.
- At startup, the daemon reads kernel struct offsets from BTF and passes them
  to the eBPF programs, so one binary works across kernel versions. `bbd run`
  and `bbd selftest` share the loader in `bbd/src/probes.rs`.
- Android's `android12-5.10` kernels have no BTF. Their struct layouts are
  frozen, so the daemon has the offsets for arm64 built in
  (`bbd/src/layout.rs`). A custom kernel can differ, so probes loaded only
  for this check first read what a child process does: a file it opens, a
  netlink request, its start time and its TCP connections to the daemon. The
  daemon compares the events with what the system calls return. Features with
  a mismatch are left off and reported as not covered. If opened files do not
  match, the kernel is refused, also by the installer
  (`bbd module-check-kernel`).
- Network destinations are classified in the kernel; only loopback, private,
  link-local and multicast addresses leave it, without name lookups (port
  53) and the device's own ports 80 and 443, which an app reaches when a
  blocker answers a name with `0.0.0.0`. A connection to a port the app
  itself listens on is not recorded, nor is a private address on none of
  the networks the device's interfaces are on, or were on in the last two
  minutes: a peer elsewhere, such as a VPN's or a call's. Destinations on the
  internet are reported only for sandboxed apps with `network_record` on, and
  are kept apart from the other records ([sandbox.md](sandbox.md#destinations)).
- The kernel side timestamps each event and keeps it in a buffer. The daemon
  takes the events in and writes them to the database every 30 seconds, or
  before an app query. At 3 MiB of the 4 MiB recording buffer, the daemon
  also writes the hourly and per-second access rows early if they occupy at
  least 1 MiB. It leaves other samples in place. If the database is busy
  or needs space reclaimed, the normal flush handles the batch.
- The `events_dropped` total in `bbd stats` covers losses since startup.
  `events_dropped_kernel` counts kernel buffer losses, `events_dropped_buffer`
  counts samples the daemon could not fit, and `events_dropped_storage` counts
  buffered records discarded during a storage pause. `returns_missed` counts
  the calls of apps whose return the kernel skipped, as noticed at the next
  call of the same thread. Network samples in a discarded batch count once
  per destination and second. The next successful full flush publishes the
  counters.
- Only the file probes are required. The others are attached if the kernel
  allows it. A probe can attach and still never run, when the function it
  is on has been inlined into its callers, so after attaching, the daemon
  checks that each one fires and reports what was done: a child process that
  takes uid 70000, which the probes trace and no app has, opens
  `/proc/sys/kernel/ostype`, reads the metadata of `/proc/version`, execs `/`,
  connects a UDP socket to the loopback address, calls `process_vm_readv` on
  the daemon, asks netlink about sockets, opens `/proc/version` as a
  directory, which fails, and checks access to `/proc/cpuinfo`.
  Its events are counted, not recorded. `bbd stats` reports as active
  (`coverage_*`) what is attached and fired, and the app says which kinds
  of activity are not recorded on the device. `bbd selftest` runs the same
  check on its own. It also checks the start time the sandbox's gate reports,
  the bytes counted for TCP connections, that an open's result arrives while
  256 others wait, and that an exec is reported when its strings are not in
  memory. It exits non-zero if any of this fails.
- Requests to system services are read from the binder transaction the app
  hands to the kernel: the interface name and the method's number, both part
  of binder's userspace format. Which number is which method differs between
  Android versions and manufacturers, so the daemon asks the device at
  startup. The resident `FrameworkHelper` reads them from the framework's
  classes without waiting for Android's system services. The same runtime
  handles permission usage and Jail readbacks. The daemon passes
  `-Xms4m -Xmx32m` to `app_process`. Android can apply device-specific
  heap defaults after those options.
- Sensors are turned on and off on a connection to the sensor service, a
  C++ interface whose method numbers are fixed. The calls name a sensor by a
  handle that differs between devices; the daemon reads which handle is
  which type from `dumpsys sensorservice` the first time a sensor is turned
  on, and again, at most once a minute, for a handle it does not know. Each
  period a sensor was on is stored (`bbd sensors`), ended by the call that
  turns it off, the connection closing, or the app's process ending. Calls
  that turn a sensor on wake the daemon at once, and while a sensor is on,
  its process is checked every 5 seconds, so a session whose app is killed
  ends at most 5 seconds early. Only the rate asked for is known;
  Android 12 and later deliver at most 200 Hz to apps without the
  `HIGH_SAMPLING_RATE_SENSORS` permission.
- Permission use comes from the system's app-ops records. `FrameworkHelper`
  reads them when app ops comes up, before a query and at shutdown. On a
  scheduled flush, it reads after an app-ops notification or when there
  has been user-app activity and at least 30 seconds have passed since the
  last read. The activity fallback works when callback registration fails.
  Android reports the last use and the last refusal for each app and op.
- What apps do with the screen is kept as periods (`bbd screen`). Screen
  captures, virtual displays and the permission to capture without the user
  being asked (`android:project_media` allowed) come from the resident
  `FrameworkHelper`, which timestamps the projection and display callbacks
  and checks the effective mode on grant changes. It reads current state at
  startup and after losing callbacks, and keeps what ended until the daemon
  next reads permission use. Capture, display creation and accessibility
  screenshot calls are recorded like other service requests. An app that draws
  its own windows into an image inside its process, as session-replay libraries
  do, makes no system call for it and leaves no record. Accessibility
  periods mark when a service received screen
  information or key presses. Android notes `android:access_accessibility`
  for events sent to the service, window reads, screenshots and key events.
  The daemon samples the op with other permission uses to avoid a callback
  for each use. Uses close together make one period.
- Records of an isolated process (a web page's renderer, for one) go to the app
  it belongs to, found by its parent or its name. The uids of the processes
  forked from an app's own zygote are set aside for that app while the zygote
  runs, so those that exit before they are looked up are its too.
- For personal data, a record keeps the collection asked for
  (`content://sms/inbox`).
- PackageManager identifies preinstalled provider UIDs. The daemon opens
  spools relative to verified directory descriptors and accepts regular,
  single-link files owned by the provider. The hook drops personal item
  identifiers before queueing a record.
- Telemetry has a 4 MiB in-memory buffer budget and a 256 MiB database budget.
  Records are kept for 30 days when they fit within the budget. When the
  database approaches 256 MiB, the daemon checkpoints the WAL and evicts older
  telemetry in bounded batches down to 208 MiB so recording keeps running. The
  files apps only looked for go first, starting with the app that has the most
  records, and the exact times of sensitive accesses go last. Recording
  pauses only when device free space drops below 64 MiB or the budget cannot be
  reclaimed (such as a pinned WAL), and sandbox recovery writes always keep a
  separate allowance.
- The LSPosed or Vector hook intercepts `ContentProvider.Transport` in the
  provider processes and takes the caller's uid from Binder. The observed apps
  are not hooked.
- After an update that changed the hook, the app has the framework replace it in
  the running processes (hot reload, libxposed API 102). It does so only once
  the module is up to date, because the hook reads files the daemon writes.
- The module has no `system/` overlay, no SELinux rules and no
  `post-fs-data` script. If a boot does not complete while the daemon is
  running, the module disables itself on the next boot; if a hooked provider
  process keeps restarting, the hook stops installing itself.

## The sandbox

Besides recording, the daemon can give an app isolated storage, empty personal
data, virtual device identifiers, and network restrictions. The mechanics are
described in [sandbox.md](sandbox.md), and the device safeguards and security
boundaries are summarized in [SECURITY.md](../SECURITY.md).

## Components

| Path | Contents |
| --- | --- |
| `bb-ebpf/` | eBPF programs ([aya](https://aya-rs.dev)) |
| `bb-common/` | Types shared between the eBPF programs and the daemon |
| `bbd/` | Daemon and query CLI |
| `module/` | Module scripts, packaged into the APK |
| `android/` | App, root helpers (`helper/`), LSPosed or Vector hook (`hook/`), and the canary test app |
| `scripts/` | Build and test scripts |

The daemon runs as `bbd run` under `module/supervise.sh`, which restarts it
with increasing delays if it exits. Its telemetry database is
`/data/adb/big_brother/bb.db`, its Jail control-plane and recovery database is
`/data/adb/big_brother/sandbox.db`, and its log is
`/data/adb/big_brother/bbd.log`.
The app runs the same binary for its queries (`bbd apps`, `bbd files`,
`bbd timeline`, `bbd sensors`, `bbd stats` and others), which print JSON.
`bbd sandbox` sends commands to the running daemon instead.

`bbd/src/record.rs` defines the category and access mode stored with each
record. The app, file and timeline queries in `bbd/src/report.rs` read SQLite
through the store and use `rules::topic_of` to attach the topic IDs defined
in `bbd/src/topic.rs`. The network queries and sandbox rules share
destination parsing in `bbd/src/sandbox/target.rs`.

The module is installed in one of two ways, which run the same files. Flashed
in a root manager, it is in `/data/adb/modules/big_brother` and the manager
starts it at boot. Installed from the app, which needs root alone, it is in
`/data/adb/big_brother_direct` (`module/direct.sh`), and a script in
`/data/adb/service.d`, which KernelSU, Magisk and APatch run at boot, starts
it; with root from another source, the app starts it when opened. The app
removes a module it installed, and one whose app has been uninstalled
removes itself at the next boot.

When the app is updated, it compares the installed module with the one it
carries, by version code and, for the same version, by the daemon's SHA-256,
and replaces an older or different module in place (`module/sync.sh`).

## Time ranges in reports

A report uses hourly totals for accesses wholly within the selected range.
For a total that crosses the start of the range it counts only the retained
seconds in the range. These seconds carry no provider result sizes, so the
report omits that hour's maximum for a split total. If all the seconds have
been evicted, the last timestamp still proves one access. The report counts
that access if every attempt had the same outcome and omits the split total
if the outcome is ambiguous. Whole hours remain available until their own
eviction.
