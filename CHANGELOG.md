# Changelog

## [Unreleased]

### Changed

- Updates take effect when you open the app, without restarting the device, if your
  version of LSPosed or Vector can replace a module while it runs. The update to
  this version still needs a restart.
- When an update needs a restart of the device, say so once at the top of Jail, and
  for what, instead of listing the items under every app. Items that only await a
  restart are no longer shown as errors.
- When the System Framework hook fails, name the data apps may have access to in
  one card. An app in the list shows only problems of its own.

### Fixed

- Paste text into isolated apps: tap **Paste** in the text field, then the
  **Paste into** button. Isolated apps can also paste what they copied themselves.
- Withhold contacts, messages, calendar, camera and microphone within milliseconds
  when you grant their permission to an isolated app. The app could use them for
  about a second after the grant.
- Show camera, microphone and location set to **Only while in use** as in effect
  while the app's permission is denied, and stop setting them again every second.

## [v0.8.2] - 2026-12-30

### Added

- Show isolated apps a phone in its normal state. Four items under **Advanced
  options** in Jail are on by default, also for apps already isolated:
  - **Debugging status**: USB debugging, wireless debugging and developer options
    read as off, and the ports of debugging refuse connections.
  - **Root status**: root manager files, modules and the `su` command cannot be
    found.
  - **Bootloader status**: the system properties of an unlocked bootloader read as
    locked.
  - **Accessibility status**: the accessibility services of other apps are not
    listed.
- Choose the processor isolated apps are shown, for every app or for one: tap
  **Processor information** in Jail. There are twelve, from Snapdragon, Dimensity,
  Exynos and Tensor. Those with instructions the device lacks are marked **May
  crash**.
- Record which apps read the debugging settings.
- Support `arm64` devices whose 5.10 kernel has no BTF, such as those on Android's
  `android12-5.10` kernels.

### Changed

- Group the items on an isolated app's page like those of the global settings.
- Fold **Advanced options** in Jail into one row. It says when one of them is not
  in effect.
- When the kernel is not supported, say to go back to the one the device came
  with.

### Fixed

- Keep apps from crashing with **Processor information** isolated. They find a
  Snapdragon 835 in place of the device's processor instead of none.
- Replace the ID and the highest frequency of the cores in `/sys` and the system
  properties that name the chip as well while **Processor information** is
  isolated.
- Keep the names of hidden apps out of the other places Android gives them to
  isolated apps, such as the settings that list accessibility services and
  notification listeners.
- Show an app its real device name again as soon as **Device identifiers** is
  turned off for it.
- Keep an app with **Files and media** isolated from the files picked for it
  before. On some systems, such as Android 13, it could still read them.
- Record the programs an app starts when their name or arguments are not in
  memory yet at the call. Some searches for `su` were missed this way.
- Record requests to system services, sensor use and the arguments of started
  programs on arm64 devices with a recent kernel, 6.1 or newer.

## [v0.8.0] - 2026-12-28

### Added

- Add missing module scopes from **Settings › LSPosed or Vector module**. The
  framework asks for approval in a notification.

### Changed

- Sum up on an app's page what it obtained, what isolation withheld and what
  Android refused. Every access is on a page of its own, **All records**.
- Show on the overview how many apps obtained personal data, and which ones
  obtained each kind.
- List the apps by the personal data they obtained, with system apps and
  isolated apps in sections of their own.
- Show in the timeline by default the personal data that apps obtained or that
  isolation withheld, and join the consecutive accesses of an app.
- List in Jail which isolated apps asked for personal data in the last 7 days.
  The other apps show only how their settings differ from the global ones.
- Ask for a device restart after an update only if the update changed the hook.
- Write about half as much to storage while recording.
- Open the file list and the activity chart of apps with many records faster.
- When the records near their size limit, remove files that apps only looked
  for first, and the exact times of sensitive accesses last.
- Record a `faccessat` check as successful if the file exists, even if access
  is denied.

### Fixed

- Fix some apps closing at startup while Big Brother is recording. They time
  `faccessat` to detect a probe, which is now at the path lookup inside it.
- Record failed file opens on arm64 devices with kernel 6.18.
- Fix apps in Jail asking again and again for a permission they already have.
  This needs LSPosed or Vector with the System Framework scope.
- Show the accesses of isolated processes that exit early under their app.

## [v0.7.7] - 2026-12-25

### Fixed

- Fix a kernel crash at startup when the `lkm4ctr` module is loaded.

## [v0.7.6] - 2026-12-24

### Fixed

- Let Android change its firewall rules while Jail blocks an app's network or
  a destination. The hotspot closed about a second after it was turned on, and
  data limits could not be set.
- List the `selected_photos`, `photos` and `ask` modes in the help of
  `bbd sandbox set`.

## [v0.7.5] - 2026-12-23

### Added

- Count the system calls whose result the kernel did not report, as
  `returns_missed` in `bbd stats`.

### Changed

- Read only the records a page needs, keep unchanged timeline rows, and build
  SQLite for speed, so that the app's pages open faster.
- Report path and service-call events at the size they use, which wakes the
  daemon less often.

### Fixed

- Record file opens, path checks and program starts while many other calls
  are waiting. The kernel skipped the results of calls past a small limit
  shared by the whole device, and those accesses were missing from the
  records.
- Keep contacts and the clipboard empty for apps that share a UID or belong to
  another Android user when Jail's global settings allow selected contacts or
  ask before each clipboard read. These apps could read the real data.
- Show "Files and media" as partly in effect with root alone, where the app's
  storage is isolated but files chosen for it before are still accessible.
- Find the own files of an app allowed photos and videos without waiting up to
  500 ms for the media list.
- Keep the permission checks of jailed apps going when an app leaves Jail, or
  its UID goes by another package, just after the user granted a permission
  again.

## [v0.7.4] - 2026-12-21

### Fixed

- Project authorized photos and videos read-only (with location metadata
  redacted) at their original shared-storage paths in Jail's `storage=photos`
  mode on Android 13+, fixing apps that query `MediaStore` and then read
  `_data` paths directly while keeping other device files hidden and app
  writes isolated in the sandbox.

## [v0.7.3] - 2026-12-19

### Added

- Add a photos mode (`storage=photos`) to Jail's storage isolation on
  Android 13+ so isolated apps can read photos and videos through MediaStore
  under Android's permissions while shared storage mounts, audio, media
  location and broad file ops remain isolated. On Android 12, keep the option
  hidden unless already selected and report it as unavailable while keeping
  storage isolated.

### Fixed

- Reconcile stale persisted runtime-permission app op modes on Android 15+
  (where permission-backed `AppOpService` is active, including Android 16 and
  17) so stale `ignore` entries no longer break Jail disable, apply and undo
  readback, corrupt captured permission baselines, or skip enforcement; also
  restore denied/restricted runtime-permission baselines accurately and clear
  coarse-location compat state consistently.

## [v0.7.2] - 2026-12-18

### Changed

- Pin Rust, eBPF nightly, `bpf-linker` and Android NDK toolchain versions in
  `Cargo.toml`, strip host build paths from eBPF and daemon binaries, disable
  release `dependenciesInfo`/`vcsInfo` blocks, and add Fastlane store assets
  and changelog checks for reproducible F-Droid builds.
- Refresh pending recovery workers and batch helper APKs under the recovery
  lock during module upgrades and offline recovery, and resolve surviving
  shared-UID siblings without resetting same-token AppOps retry budgets.

### Fixed

- Fix "Remove recording" failing on KernelSU and Android 16 when commands run
  inside the app's mount namespace by entering PID 1's mount namespace and
  reading app directories through `/proc/1/root/data/user_de`.
- Keep `coverage_net_names` intact on clean daemon shutdown so Settings does
  not report `net_names` as unsupported after stopping the daemon, clear
  sandbox coverage consistently when sandbox startup fails, and add localized
  Settings labels for Jail isolation, domain name lookups and network traffic.

## [v0.7.1] - 2026-12-17

### Added

- Record MediaDrm `deviceUniqueId` binder queries under `drm_id` alongside
  other device identifiers.
- Mask user-set `device_name` and `bluetooth_name` values with `Build.MODEL`
  and hide vendor identifier and app-list Settings keys in Jail, including
  redirected `Settings.System` `android_id` queries.

### Changed

- State the app's requested action directly across clipboard read, write and
  clear prompts.
- Simplify the visible-apps picker and trim redundant descriptions across Jail
  and Settings screens, aligning the Isolation section header with its reset
  button.
- Respect `AppsFilterBase` implicit interaction grants in Jail's installed-app
  visibility filter so user-initiated shares and callbacks continue working
  while keeping Big Brother hidden, and cache package UID lookups on
  `system_server` hot paths.
- Harden `system_server` hooks, eBPF network/path filters, daemon `/proc`
  parsing and control socket handling, `bbd` filesystem/base64 helpers
  (`rustix`, `base64`), and module lifecycle scripts.
- Update dependencies (`tokio` 1.54.2, `socket2` 0.6.7, Roborazzi 1.82.0).

### Fixed

- Fix a crash when selecting an empty period in the App detail Timeline
  activity chart by rendering `InlineMessage` inside the scrolling list.
- Fix storage refresh lifecycle races, `PackageManager` binder error handling
  across ViewModels, `FrameworkAppOps` deadline and op resolution, and API 33+
  broadcast receiver flags.

## [v0.7.0] - 2026-12-16

### Added

- Add a chronological Timeline view to App detail (`bbd app-timeline`) with an
  activity distribution chart, inline previews for executed commands, probed
  apps and system properties, grouped file-access bursts, and direct file
  opening from storage items. Tapping an app from the home Timeline opens its
  Timeline tab directly.
- Add clipboard **Ask each time** mode for isolated apps and global Jail
  settings across Android 12–16, prompting in a Material 3 bottom sheet before
  an app reads plain text, writes to the clipboard, or clears it. Read and
  write choices are remembered separately with once, timed (1–60 min), or
  always durations and can be viewed or cleared in Jail.
- Share selected documents into an isolated app's private storage from Jail
  (`bbd sandbox storage import`).
- Let isolated apps read selected contacts instead of blocking the entire
  contacts provider.
- Allow per-app exceptions to Jail's installed-app visibility filter.
- Show which LSPosed/Vector module scopes Big Brother requires, and publish
  signed releases to the LSPosed module catalog.

### Changed

- Compact the telemetry database (schema 18) by packing per-second histories
  into hourly `detail` blobs, folding single-second records inline on
  `access`, storing categories as integer codes, and replacing coarse trimming
  with fair tiered eviction across apps. Existing records, Jail settings,
  saved grants and isolated files migrate automatically from supported
  releases.
- Replace `org.json` with `kotlinx-serialization-json` in the `bbd` data layer.
- Mention Vector alongside LSPosed in documentation and UI, and display the
  app icon cleanly in KernelSU Modules.
- Regenerate baseline and startup profiles, and update Gradle (9.9.4), Coil
  (3.7.0), `rusqlite` (0.44.0) and `socket2` (0.6.6).

## [v0.6.3] - 2026-12-12

### Added

- Group accesses no more than five minutes apart into runs on the record and
  file details sheets. A run shows its time span, summed counts per action
  and an approximate rate; tapping it lists its 60 most recent times.
- Name the system properties an app read (model, build fingerprint, security
  patch level and others). A command that reads one property through
  `getprop`, a shell or toybox is shown as that property.
- Show on how many days or in how many hours of the chosen range an app did
  something ("on 4 of 7 days"). `bbd files` rows add `ok_days`, `fail_days`,
  `ok_hours` and `fail_hours`.
- Add a Sensitivity order that ranks apps by how many kinds of data they
  obtained at each level (personal data, tracking and profiling, environment
  detection, other device information) and groups them by the highest level.
  `bbd apps` rows add `obtained` and `files_found`.
- Show on the app page whether the app is isolated and what is in effect,
  with a link to its Jail page or an Isolate button.
- Play an animated guard on the splash screen. The module ships the launcher
  icon as `icon.png`, which KernelSU uses for the module action shortcut.

### Changed

- List system apps by default. A value saved in **Show system apps** is kept.
- Rename the Jail network row to **Block network**: on blocks the network,
  like the other isolation items. An item's options list only the ways
  it can be on; an item with its own setting is tagged Custom and offers
  **Reset to global setting**.
- Use one time range chip on Overview, Apps, App detail and Network activity.
  App detail keeps its own range.
- Stop recording `stat` and `access` calls on a volume's root, `Android`,
  `Android/data`, `Android/obb` and `Android/media`. Leave out name lookups to
  addresses that are not on the internet and connections to the device's own
  ports 80 and 443. Count a private address as a local device only when it is
  link-local or on one of the device's networks.
- Keep an incremental all-time app summary in a separate database of at most
  64 MiB, which speeds up the app list and global search.
- Speed up global search, recorder status and timeline paging, write access
  bursts before the recording buffer fills, and store repeated per-second
  accesses in less memory.
- Shorten list summaries to fit one line, lead file search results with the
  file name, name media collections in search, and complete wording across
  languages.

### Fixed

- Count only accesses inside the selected time range in app summaries, files
  and the timeline.
- Match syscall results to the calls that made them, so a lost return no
  longer carries earlier events into the next call.
- Keep recording connections after a network history clear.
- Keep the histories of an app and its isolated processes separate on record
  details.
- Stop Overview and Apps from showing a time range whose load was cancelled.

## [v0.6.2] - 2026-12-10

### Added

- Record what apps do with the screen: MediaProjection captures
  and how long each ran, accessibility screenshot requests,
  `screencap` and `screenrecord`, virtual displays and how long each existed,
  and whether an app can capture without Android asking (`bbd screen`).
  Accessibility periods mark when a service received screen information or
  key presses. Android notes `android:access_accessibility` for events sent to
  the service, window reads, screenshots and key events.
  The telemetry database moves to schema 17, which adds the
  `screen_session` table and keeps existing records.
- Record SIM details, cell tower listening, and cross-app network usage
  queries through telephony and network-stats binder calls.
- Withhold privileged permissions that bypass Jail's app ops in the system
  hook: privileged reads, MAC addresses, system service dumps, system logs
  and DropBox data, privileged audio/screen capture permissions, legacy
  telephony identifier grants, and `PROJECT_MEDIA` so new screen-recording
  grants require user confirmation.
- Strip supplementary groups (`log`, `net_bw_stats`) for withheld permissions
  at process start, report items whose earlier answers remain cached in native
  services until restart, and track audioserver answer synchronization.
- Include module runtime state in **Settings → Export logs**.

### Changed

- Report independent health states for each Jail system hook (`legacy_access`,
  `projection`, `groups`, `kept_answers`), surface `audio_answers` pending
  state explicitly, and ask for a restart rather than re-enabling the LSPosed
  scope when newer hooks are not yet loaded after an update.
- Regenerate baseline and startup profiles, run Roborazzi screenshot tests in
  CI, and update Kotlin (2.5.0), KSP (2.3.15), Hilt (2.61), Compose BOM
  (2026.12.00), Roborazzi (1.81.0), and Rust dependencies.

### Fixed

- Bound binder argument parsing to captured parcel length and retry screen
  watcher registration after early-boot failures.
- Read device users reliably on Android 17 and harden module process recovery
  when PID files are empty or unreadable and boot markers need disk sync.
- Distinguish SELinux denials from missing `/proc/<pid>/stat` in
  `KeptAnswers`, avoid blocking the hook list worker on audioserver backend
  checks, and intersect withheld process groups before checking overlapping
  OEM `SystemConfig` permissions.

## [v0.6.1] - 2026-12-01

### Fixed

- Prevent recording from permanently stalling once `bb.db` reaches the 256 MiB
  telemetry cap by evicting the oldest telemetry in bounded FIFO batches
  (per-second events older than an hour first, then strict cross-table
  timestamp FIFO), truncating the WAL, and enabling incremental auto-vacuum.
- Normalize `access` records to reference deduplicated `path_id` rows and drop
  the redundant `event_path` index and foreign key, cutting existing telemetry
  database size roughly in half during an in-place v0.3.0+ upgrade.
- Split Jail configuration, saved grants, AppOps undo journals, retired
  installs, and network rules into a dedicated `sandbox.db` (`synchronous = FULL`,
  no telemetry cap or eviction) with crash-safe atomic migration and durable
  network-clear tombstones so Jail writes and offline recovery stay isolated
  from telemetry growth, compaction, or WAL pinning.
- Inspect on-disk `sandbox-restore-lines` after stopping the daemon during
  uninstall and sync the published recovery worker before removing data, so
  pending AppOps undo journals from interrupted enables are preserved.

### Added

- Surface recording pause reasons (`low_storage` and `storage_busy`) in
  `bbd stats` (`recording_pause`) and show localized pause banners on the
  Overview screen across all 13 shipped languages.

## [v0.6.0] - 2026-11-30

### Added

- Eleven new languages — Traditional Chinese, Russian, Spanish, Brazilian
  Portuguese, Indonesian, Vietnamese, Turkish, Japanese, Korean, German and
  French — bringing the app and store listings to 13 shipped languages, with
  locale-aware time and size formatting, left-to-right isolation for technical
  values, and automated translation completeness checks.
- Browse, export, move and clear files inside apps' isolated storage from
  Jail and via `bbd sandbox storage list|export|clear`, with crash-safe
  `fsync`-before-remove moves, MediaStore indexing on exported roots, and
  recovery for retired or uninstalled apps.
- Show recent access activity per Jail item (`bbd sandbox recent`), and watch
  nearby-device ops (`bluetooth_scan`, `bluetooth_connect`,
  `nearby_wifi_devices`) and Android 16 body-sensor ops (`read_heart_rate`,
  `read_skin_temperature`, `read_oxygen_saturation`).
- Add a **Selected photos and videos** (`selected_photos`) mode for Jail
  storage on Android 14+ (API 34+), allowing access to photos and videos
  chosen in the system picker while keeping storage mounts, persisted URI
  grant withholding and broad media restrictions active, with live switching.
- Add **Balanced** and **Strict** global Jail presets and highlight apps
  auto-isolated within the last 24 hours at the top of Jail.
- Publish both `big_brother-<version>.apk` and
  `big_brother-<version>.apk.zip` (identical signed bytes) in GitHub
  Releases, both covered by SHA-256 checksums and build provenance
  attestations.

### Changed

- Reorganize user and internal documentation around current recording and
  Jail features.
- Skip permission-matrix emulator shards for Android app-only pull requests
  in CI.
- Update dependencies (`clap` 4.6.10, Gradle 9.9.3, Android Gradle plugin
  9.5.3, Android Lint 32.5.3) and group `com.android.test` and
  `com.android.tools.lint*` under `agp` in Dependabot.

## [v0.5.0] - 2026-11-26

### Added

- Set up and remove recording from the app with root access alone. Setup
  starts recording without a reboot.
- Theme setting under **Settings → Display → Theme** (Follow system, Light,
  Dark) with matching status and navigation bar contrast.
- Security policy, code of conduct, feature request form, pull request
  checklist, and store listing text in English and Simplified Chinese.
- SHA-256 release checksums, GitHub build provenance attestation, Rust
  dependency license checking, and shell script linting in CI.

### Changed

- Unify the daemon's three root helper runtimes (`BinderCatalog`,
  `AppOpsDump` and `AppOpsGuard`) into a single resident `FrameworkHelper`
  process. Permission usage now reads on demand and on app-ops callbacks
  instead of polling every 30 seconds, and the guard idles with no timer
  when no app is in Jail.
- Read and write accessibility service settings over Binder, falling back
  to `cmd settings` if a device rejects Binder access.
- Ship `:helper` as a standalone R8-minified `helper.apk` (~53 KB instead
  of copying the full app APK), strip non-BTF debug sections from embedded
  eBPF objects, build `bbd` for size, and filter release APK ABIs and
  locales (reducing daemon size by ~39% and APK size by ~20%).
- Eliminate idle 30-second daemon wakeups, add SQLite indexes in schema
  v15 with tested migrations from v12–v14, enable foreign keys and
  `IMMEDIATE` transactions, and rotate daemon logs in `supervise.sh`.
- Reduce redundant root shell forks and Compose recompositions, bound
  release logs, cache app icons and package metadata with negative caching,
  and add 2.0x large-text accessibility screenshot coverage.
- For app-managed installations without boot integration, start recording
  when the app opens.
- Retry the Android permission service sooner after boot so Jail can
  check Files and media status.

### Fixed

- Bound daemon scan, search, isolated-owner and network buffers, shorten
  SQLite and snapshot locks around network rules, and replace eager DNS
  threads with a lazy self-shrinking lookup pool.
- Retry Jail app-ops staging cleanly when Android's permission policy
  syncs between preimage capture and apply, and expedite helper restarts
  for explicit Jail commands during backoff.
- Harden root helpers and LSPosed hooks with cached reflection, sanitized
  diagnostics, Binder death links, per-app locking, bounded queues, safe
  cursor reads and atomic start-guard writes.
- Wait for recording to start after setup before loading the Overview, and
  restore the boot script when updating a module installed from the app.

### Removed

- Drop Boot ID records and stop counting the system's SELinux context
  reads at process startup as app activity.

## [v0.4.2] - 2026-11-23

### Fixed

- Support the service binding overload on OxygenOS 16 so Jail can apply
  its advertising ID controls.
- Retry access to the Android permission and package services after boot
  so Files and media status can recover without restarting the helper.

## [v0.4.1] - 2026-11-22

### Changed

- Bump the app and module version and point the clean-install instructions
  for builds older than v0.3.0 at this release.

## [v0.4.0] - 2026-11-22

### Added

- Package baseline and startup profiles for the app.
- Add `./scripts/check.sh` to run host checks.

### Changed

- Redesign the first-launch guide.
- Apply the app theme's motion to list and content changes.
- Move root helpers into `android/helper/` and consolidate how the app
  reads the daemon.

### Fixed

- Recover held app starts when the Jail worker stops and refuse starts
  that cannot get required mounts.
- Check the active firewall rules before reporting Jail network coverage
  and clean up network restrictions on uninstall.
- Restore DNS access if the relay used for recording stops.
- Restore saved grants when the module is disabled.
- Wait for file history before opening the file details sheet so its
  height stays steady.

## [v0.3.0] - 2026-11-20

### Added

- Jail with global settings, per-app overrides and automatic isolation
  of newly installed apps.
- Jail network blocking, connection recording and rules for individual
  destinations.
- Clipboard read, write and watch events, and sensor sessions with their
  requested sampling rates.
- A first-launch guide and predictive back support.
- A probe self-test and a permission matrix checked on the JVM and on
  Android devices.

### Changed

- Start upgrade support at v0.3.0. Take apps out of Jail if applicable and
  remove the old module and app before installing from an older build.
- Run Jail commands on a separate thread so the daemon can keep reading
  events while a command waits for Android.

### Fixed

- Attach file-open probes to SELinux hook functions so they fire on
  Android kernels that inline the security wrappers.
- Keep global search in the list pane on layouts that show an app's
  details alongside the list.

## [v0.2.0] - 2026-11-17

### Added

- Record app access to shared files, device identifiers and system
  services, with an app for browsing and searching the records.
- Optional LSPosed hooks for recording content provider access, including
  queries for contacts, call logs, messages and calendars.
- A Material 3 Expressive interface with app details and an hourly
  timeline.
- Builds for arm64 and x86_64, with KernelSU, Magisk and APatch support.
- Log export from Settings and bilingual user documentation.

### Changed

- Ship one ZIP that can be flashed as a module or renamed and installed
  as an APK.
- Update the installed module from the app without rebooting.

[Unreleased]: https://github.com/lihenggui/bigbrother/compare/v0.8.2...main
[v0.8.2]: https://github.com/lihenggui/bigbrother/compare/v0.8.0...v0.8.2
[v0.8.0]: https://github.com/lihenggui/bigbrother/compare/v0.7.7...v0.8.0
[v0.7.7]: https://github.com/lihenggui/bigbrother/compare/v0.7.6...v0.7.7
[v0.7.6]: https://github.com/lihenggui/bigbrother/compare/v0.7.5...v0.7.6
[v0.7.5]: https://github.com/lihenggui/bigbrother/compare/v0.7.4...v0.7.5
[v0.7.4]: https://github.com/lihenggui/bigbrother/compare/v0.7.3...v0.7.4
[v0.7.3]: https://github.com/lihenggui/bigbrother/compare/v0.7.2...v0.7.3
[v0.7.2]: https://github.com/lihenggui/bigbrother/compare/v0.7.1...v0.7.2
[v0.7.1]: https://github.com/lihenggui/bigbrother/compare/v0.7.0...v0.7.1
[v0.7.0]: https://github.com/lihenggui/bigbrother/compare/v0.6.3...v0.7.0
[v0.6.3]: https://github.com/lihenggui/bigbrother/compare/v0.6.2...v0.6.3
[v0.6.2]: https://github.com/lihenggui/bigbrother/compare/v0.6.1...v0.6.2
[v0.6.1]: https://github.com/lihenggui/bigbrother/compare/v0.6.0...v0.6.1
[v0.6.0]: https://github.com/lihenggui/bigbrother/compare/v0.5.0...v0.6.0
[v0.5.0]: https://github.com/lihenggui/bigbrother/compare/v0.4.2...v0.5.0
[v0.4.2]: https://github.com/lihenggui/bigbrother/compare/v0.4.1...v0.4.2
[v0.4.1]: https://github.com/lihenggui/bigbrother/compare/v0.4.0...v0.4.1
[v0.4.0]: https://github.com/lihenggui/bigbrother/compare/v0.3.0...v0.4.0
[v0.3.0]: https://github.com/lihenggui/bigbrother/compare/v0.2.0...v0.3.0
[v0.2.0]: https://github.com/lihenggui/bigbrother/releases/tag/v0.2.0
