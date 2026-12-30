# AGENTS.md: daemon and query CLI

`bbd run` is the recording daemon, started by `module/supervise.sh`. The other
subcommands (`apps`, `files`, `history`, `timeline`, `stats` and so on) are the
app's interface to the records: the app runs them as root and parses their
JSON.

## Output is an interface

- The app parses this output. Change it together with the app, in the same
  commit (see the root `AGENTS.md`).
- Queries ask the running daemon to write what it holds before reading
  records (`control::request_flush`, over `bbd.sock`), waiting at most one
  second. Exempt commands that do not need the records in `main`, like the
  installer check that only reads the schema version.
- `bbd.sock` keeps its one-byte flush answer. Commands that change what the
  daemon does (`bbd sandbox ...`) go over `bbd.ctl`, one JSON line each way
  (`control::Request`); they need the running daemon and never write the
  database themselves.

## Module layering

The leaf modules (`record`, `topic`, `proc`, `dir`, `clock`, `sync`, `log`,
`backoff`, `sandbox_item`, and `sandbox/target`) depend on nothing above them.
Of the daemon modules, `store` depends only on `record` and `clock`.
Classifiers such as `rules` and `paths` sit above the shared types and
helpers. `report` reads the store and classifies records for queries. The
engines and the daemon loop build on the lower layers, with the CLI at the
top.

## Shared helpers and errors

- Reuse `proc` for `/proc` parsing, `clock` for clocks and `sync` for
  poisoned-lock recovery. Use `backoff::Backoff` for restart backoff.
- Use `bb-common`'s `PER_USER_RANGE` and `FIRST_APPLICATION_UID` with
  `packages::app_id_of` and `packages::user_of` for Android uids.
- Use `anyhow` for errors and `io::Result` in low-level modules. Use
  `Result<_, String>` only for CLI and protocol parsing.
- Give a one-line comment when `let _ =`, `.ok()` or `if let Ok` drops an error.
  Log repeating failures through `log::Limited`.
- Use `unwrap` and `expect` only where infallibility is obvious or documented
  in a comment.

## Sandbox

`src/sandbox/` gives an app the user put in it another view of the device
(docs/sandbox.md). What it does to an app is a list of effects
(`sandbox::Effect`), carried out in order and undone in reverse on failure.

- Each effect follows the app's items (`sandbox/items.rs`): it does nothing
  for an item that is off, and `update` carries out a change of items on an
  app already in the sandbox. An app with every item off has nothing done to
  it, and an app not in the sandbox is never touched.
- A new item names the app ops, runtime permissions, mounts or hook answers
  it covers in `items.rs`; its app ops must also be in
  `AppOpsGuardProtocol.GUARDED_OPS`. The daemon journals the verified
  AppOps preimage before a transaction mutates it. A runtime permission or
  service access regranted while held is saved before the helper takes it again.

- Some modes work only for an app alone in its uid on the primary user
  (`Mode::needs_sole_app`). For any other app `Settings::over` resolves them to
  on, by the `limited` mark in the app's own settings. Change the mark only in
  the transaction that changes what the app is held to (`Sandbox::settle_modes`).
- A registered required mount policy refuses starts the gate cannot hold
  or mount. Retry the mount on a later launch after a recovery event.
  Auto-isolation has a separate, bounded hold and releases new starts
  when the gate is unavailable.
- A starting app waits for the mount worker (`sandbox/gate/admission.rs`).
  The independent watchdog owns process completion. Neither waits for
  the database or a helper, and only held starts arm a deadline.
- A sandbox directory belongs to the sandboxed app. As root, use the layout
  in `src/sandbox/dirs.rs` and reach into it only through the directory
  descriptors in `src/dir.rs`, one name at a time without following symbolic
  links.
- The errors and log lines of the mounts name the step, not the path: the
  paths have package names in them.
- The sandbox thread handles commands in `sandbox/engine/commands.rs`.
  Recording runs on a separate loop. Keep waits for effects bounded
  (`appops::ANSWER_WAIT`) so other sandbox requests can proceed.
- `helper/` supervises one resident `FrameworkHelper` for the Binder catalog,
  permission-usage reads and the app-ops guard. The guard uses the bridge
  for enforcement and library queries. Offline recovery runs
  `AppOpsGuard --recover` from `module/uninstall.sh`.
- The packet filter (`sandbox/network.rs`) has rules only while an app is
  kept from the network or from a port of adbd; with none, the chains and the
  jump to them are removed. A packet costs one rule and one map lookup whatever
  the number of apps: no rule per app. netd writes to the same table and has to
  be allowed to run every program a rule there names: load such a program with
  `probes::pin_filter`, not with Aya.
- Where apps connect on the internet is recorded only of the apps in the
  sandbox with `network_record` on (`sandbox/destinations.rs`), and names
  and addresses are never logged. The bytes of a connection are the
  kernel's counts, read when it ends: nothing is counted per packet.
- The daemon's resolver socket (`sandbox/names.rs`) takes one request per
  connection, serves sandboxed apps only, and passes a request on with
  the app's uid as the effective one. A lookup thread that cannot be root
  again ends the daemon rather than go on as the app.
- A mount made in a running process's namespace (`sandbox/resolver.rs`) is
  made only where it cannot pass to other namespaces
  (`resolver::spreads`): in the first namespace, or one that shares its
  mounts, it would change what every process sees.

- What hides the state of the device (`sandbox/device/`) never keeps an app
  from starting. Report a step that failed as a part not in place
  (`device::Unhidden`).

## Database

- Telemetry SQLite at `/data/adb/big_brother/bb.db` (`synchronous = NORMAL`,
  WAL), records kept 30 days and bounded within the telemetry byte budget by
  tiered eviction (`store/budget/evict.rs`): bulk probes first, the exact times
  of sensitive records last, so recording does not stall when the budget is
  reached.
- `usage_bucket` counts the records per hour, app and eviction tier. Reports
  read an app's records through it (`store::recorded_rows`), so every
  transaction that changes `access` must update it in the same transaction.
- Control-plane SQLite at `/data/adb/big_brother/sandbox.db`
  (`synchronous = FULL`, WAL, no telemetry cap or eviction) holds Jail
  configuration, saved grants, AppOps undo journals, retired installs, and
  network rules so Jail writes and offline recovery stay isolated from
  telemetry growth, WAL pinning and compaction.
- The telemetry schema is in `src/store/schema.rs` (`SCHEMA_VERSION`) and the
  control-plane schema is in `src/store/sandbox_schema.rs`
  (`SANDBOX_SCHEMA_VERSION`). Change the version when a layout changes. The
  daemon creates the current schema in an empty database and atomically splits
  legacy v0.3.0+ control-plane tables into `sandbox.db` before migrating
  `bb.db`. The daemon and query commands reject incompatible versions so the
  databases and saved grants stay on disk. Add a migration when a schema change
  affects a supported release (see CONTRIBUTING.md).

## Power and performance

The daemon runs on every device all the time; its cost is the product's cost.

- No busy loops and no timers shorter than needed. It normally writes every 30 seconds
  when data is pending. An access burst may trigger an early write without
  waking the device or moving the timer. It holds no wakelock.
- Permission usage is read at startup, on a query and at shutdown. Scheduled
  flushes read it after a callback or when user-app activity warrants a
  fallback read. The helper's guard timer is armed only while it holds
  restrictions for at least one UID.
- While a sensor session is open, the processes of open sessions are checked
  every 5 seconds (`SENSOR_PROCESS_CHECK`), so that a killed app's session ends
  close to when it did. With no session open that timer does not exist.
- While newly installed apps are put in the sandbox (`sandbox/auto/watch.rs`),
  `/data/system` is watched with inotify for the package list being
  replaced, and `/data/user_de` and each user's directory in it for new
  directories; while a new app waits to be tried again, a timer runs until
  then. With that off only the package list is watched while an app is
  sandboxed, and no timer is armed for the watch.
- Rate-limit repeated work such as helper restarts and back off on failure.
- Filter as early as possible: in the kernel if the decision can be made there
  (see `bb-ebpf/AGENTS.md`), otherwise before allocating or storing.

## What gets recorded

- The rules live in `src/rules.rs` (`/proc`, `/sys`, `/dev`), `src/paths.rs`
  (shared storage), `src/commands.rs`, `src/binder.rs`, `src/net.rs` and
  `src/personal.rs`. A new kind of record needs a topic ID in `src/topic.rs`
  for the app to show, and tests for what is and is not recorded.
  `src/report.rs` classifies stored records by topic on the read side.
- Paths, command lines and package names come from other apps: treat them as
  untrusted data. Never pass them to a shell or interpret them.
