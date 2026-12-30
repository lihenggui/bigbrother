# AGENTS.md: eBPF programs

`no_std` programs built with aya-ebpf, nightly Rust and bpf-linker; `bbd/build.rs`
builds them with path remapping for reproducible builds, and `./scripts/build.sh`
builds everything.
The programs and `bb-common/` are GPL-2.0-or-later; the `license` section must
stay `GPL`, which the GPL-only helpers require.

## Constraints

- Target GKI kernels from 5.10 on arm64 and x86_64. Use only helpers and
  program types those kernels have. Struct offsets are not compiled in: the
  daemon passes them in at startup, from BTF (`bbd/src/btf.rs`) or, on arm64
  5.10 kernels without it, from its own table (`bbd/src/layout.rs`). A program
  that reads another field needs its offset in both, and a check of what it
  reads in `bbd/src/selftest.rs`.
- Only the `file_open` probe (on the `file_open` security hook) is
  required. Every other probe must be optional: the daemon attaches what
  the kernel allows and reports the rest as unavailable (`coverage_*` in
  `bbd stats`). A probe that attaches but does not report what the daemon's
  self-check does (`bbd/src/selftest.rs`) counts as unavailable too: the
  check runs as uid 70000, which `should_trace` must keep tracing.
- Probe security hooks at SELinux's hook function (`selinux_*`), not at the
  `security_*` wrapper: link-time optimization can inline the wrapper, and
  a probe on it then attaches but never fires (`bbd/src/syscalls.rs`).
- The verifier allows 512 bytes of stack. Assemble large events in a per-CPU
  scratch map (`common::Scratch`), bound every loop, and read kernel and user
  memory only through the probe-read helpers. Read values from an app's memory
  with `common::read_user`: a pointer to the heap has a tag on arm64, which
  the helper itself refuses on kernels from 6.1 on.
- Event layouts are shared with the daemon through `bb-common`: `#[repr(C)]`,
  4-byte fields, no padding. Change both sides together.
- Every byte of a value passed from the stack to a helper (map keys and
  values, `output`) must be written: kernels before 6.6 reject the program
  otherwise. Structs that go on the stack have no padding, filling it with
  an explicit zeroed field where needed, and each is checked with
  `bb_common::assert_no_padding!`.
- Return programs are attached by `ReturnProbe` (`bbd/src/probes/returns.rs`)
  instead of Aya: a return probe attached through perf misses the returns of
  a function with more than about 10 calls in progress on the device.

## Cost on the hot path

These programs run on every file open and many system calls of every process.

- Check the uid first and return for processes that are not apps.
- Decide whether an event is wanted before writing it to the ring buffer;
  copy only kept events in.
- Submit only the bytes an event uses: the daemon is woken by how full the
  buffer is.
- Submit with `wakeup_flags()`, which wakes the daemon only when the buffer is
  filling up. Never submit, output or discard with flag 0: that wakes the
  daemon for every event.
- The one exception: calls to the sensor connection (`BINDER_WAKE` in the
  binder map) wake the daemon at once, so that a sensor turned on is known
  while its app runs. These wakeups are limited to one per second
  (`EARLY_WAKE_INTERVAL_NS`, at most one per CPU when they race); a call
  within that second is still recorded and waits for the next read. Any new
  exception needs a bound like this one.

- `gate_setresuid` is not a recorder: it stops a starting app of the sandbox
  and wakes the daemon's gate thread for each (`BPF_RB_FORCE_WAKEUP` on its
  own ring buffer), which is once per start of a sandboxed app. For every
  other process that changes uid it costs a uid check and a map lookup.
  An app's uid also has the auto-isolation switch read (`AUTO_ISOLATE`), and
  while that is on, its bit in the known app ids; an app installed since
  costs one lookup more (`KNOWN_UIDS`). A new app not known yet is stopped
  and reported while the auto-isolation hold is active. The kernel only
  requests a stop after reserving room to report and journal it. If the
  gate cannot accept a start, a mandatory mount policy ends it. Optional
  recording and auto-isolation let it continue.

- `network_refused` is not a recorder: the packet filter runs it for every
  packet leaving the device while an app is kept from the network, and not
  at all otherwise (`bbd/src/sandbox/network.rs`). It costs a uid check
  and, for an app's packet, two map lookups; only the packets of an app
  kept from single destinations are read, for two more. It must stay that
  small.
- `adb_refused` is not a recorder either: the packet filter runs it for every
  packet that stays on the device while it has rules. It costs one map lookup;
  only the packets of an app USB debugging is hidden from are read.
- `listener_changed` runs for every state change of every socket and returns
  after two comparisons unless the socket begins or ceases to listen. It wakes
  the daemon at once, but only for a socket of root or of the shell: apps cannot
  cause these wakeups.
- `inet_sock_set_state` reports the bytes of a TCP connection that has
  ended, for the apps whose connections are recorded. It runs for every
  state change of every socket and returns after one comparison for all
  but the last.

## Testing

The programs cannot be unit tested. `scripts/check-kernels.sh` loads them
on the kernel of each supported Android release in QEMU and checks that
every probe fires; CI runs it on each change here. Then load them on a
device or emulator: build
with `./scripts/build.sh`, install the package, and open the app, which
replaces the module with its own copy when the daemon differs. Then check that
records arrive (`scripts/check-canary.sh` covers every kind), and that the
gate holds (`scripts/check-sandbox.sh`).
