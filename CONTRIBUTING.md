# Contributing

Bug reports and pull requests are welcome. For a bug, include the output of
**Settings → Export logs** in the app; the issue template lists the other
details that help.

## Building

Prerequisites:

- The Rust toolchains and Android NDK pinned in `Cargo.toml`
  (`[workspace.metadata.toolchain]`): stable with `llvm-tools` (or
  `llvm-objcopy` available in PATH) and targets `aarch64-linux-android`
  and `x86_64-linux-android`, plus the pinned nightly with `rust-src`
- [bpf-linker](https://github.com/aya-rs/bpf-linker) (pinned version in
  `Cargo.toml`)
- Android SDK (platform 37) and pinned NDK
- JDK 21

```sh
./scripts/build.sh
```

This builds the eBPF programs, the daemon for each architecture and the app,
and writes `out/big_brother-<version>.apk` and
`out/big_brother-<version>.apk.zip` (identical signed bytes) together with the
R8 mapping. The file is both the app's APK and the flashable module. It is
signed with the debug key unless `android/keystore.properties` exists, with the
keys `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. For
reproducible unsigned builds (such as F-Droid), run
`./scripts/build.sh --daemons-only` and then
`(cd android && ./gradlew :app:assembleRelease)` without
`android/keystore.properties`, which produces
`android/app/build/outputs/apk/release/app-release-unsigned.apk`.

## Testing

```sh
cargo test
(cd android && ./gradlew test)
```

`scripts/check-kernels.sh` boots kernels of the Android emulator in QEMU: the
x86_64 one of each release from 13 on, and the arm64 ones of Android 12 and
16. An initramfs runs `bbd selftest`, and the script fails if a probe does not
load, attach or fire on one of them. It builds static daemons unless given one
(`--bbd`); what it needs for each architecture is in its header.

```sh
./scripts/check-kernels.sh                  # --arch arm64, --api 33, or --kernel PATH
```

On a device with the module running, `scripts/check-canary.sh` installs a
test app (`android/canary`) that does one of everything Big Brother is meant
to notice, and checks that each left a record:

```sh
(cd android && ./gradlew :canary:assembleDebug)
./scripts/check-canary.sh               # --require-hook adds the hook's records
```

`scripts/check-sandbox.sh` runs the same app outside the sandbox, inside it
and outside again, and checks what it sees each time
([docs/sandbox.md](docs/sandbox.md)). It needs the LSPosed or Vector hook, with the
`system` scope, for the identity checks. Without it they are skipped, or fail with
`--require-hook`:

```sh
./scripts/check-sandbox.sh              # --stress 200 adds cold starts
```

`scripts/check-privileged.sh` puts, for each privileged permission the
sandbox withholds, an app that came with the system and holds it in the
sandbox, and checks that the permission manager answers it does not hold
the permission with the item on, and that it does with the item off and
after the app leaves. It skips apps the user has isolated. It needs the LSPosed
or Vector hook. Run it on a test device: an app that was never in the sandbox
enters with the global settings for a moment, with every package of its uid:

```sh
./scripts/check-privileged.sh
```

`scripts/check-permissions.sh` plays the permission matrix,
`testdata/permissions/matrix.tsv`: for each case, a fresh install of the
canary enters the sandbox with a permission in one state, has it or the
sandbox's items changed while it is in, and leaves; the permission, its app
op and what the canary reads must end as the case says. The unit tests play
the same matrix on a model of Android (`PermissionMatrixTest`). A change to
how the sandbox holds or gives back permissions comes with the cases it
changes, in the matrix:

```sh
./scripts/check-permissions.sh          # or the names of some cases
```

`scripts/check-survival.sh` installs both canaries for Android user 0 on a
rooted, unlocked device with auto-isolation off, turns on Files and media and
Installed apps, and checks ten cold starts of each app. Each start must draw a
first frame and keep its process through the helper's one-second settle and five
quiet seconds. The canary that declares `MANAGE_EXTERNAL_STORAGE` and
`GET_USAGE_STATS` must have each moved to ignored once; the one that does not
must keep its modes:

```sh
(cd android && ./gradlew :canary:assembleDebug :canary:assembleNoDeclarations)
./scripts/check-survival.sh
```

`scripts/check-module-recovery.sh` runs on a Linux host with fake Android
commands. It covers the boot guard, the hook of a disabled module, enabling the
module again and the module installed without a root manager.

For the arm64 release check, install the candidate module on an unlocked
arm64 test device and select it with `ANDROID_SERIAL`. Run the canary and
the restart cases to check that probes fire and that taking the canary out
of the sandbox restores the saved mode and permission after a daemon restart.

```sh
(cd android && ./gradlew :canary:assembleDebug)
./scripts/check-canary.sh
./scripts/check-permissions.sh camera_ignored_by_the_user_through_a_daemon_restart location_coarse_through_a_daemon_restart
```

These checks run on an emulator as well. On a `google_apis` image, which allows
`adb root`, `scripts/install-on-emulator.sh` installs the module and the app
from `out/` with `module/direct.sh`, as the app does with root alone, and
starts the daemon:

```sh
./scripts/install-on-emulator.sh
```

For the hook, start the emulator with a ramdisk that has Magisk in it.
`--with-hook` then installs the module through Magisk, and Vector with the hook
enabled for its scope. The releases of both are pinned in `scripts/hook-tools.sh`:

```sh
image="$ANDROID_HOME/system-images/android-36/google_apis/x86_64"
./scripts/patch-ramdisk.sh "$image"
emulator -avd <name> -no-snapshot -ramdisk "$image/ramdisk-magisk.img"
./scripts/install-on-emulator.sh --with-hook
```

The Device workflow (`.github/workflows/device.yml`) runs these checks on
emulators of API 33 to 36: the `checks` emulators have no hook, the `hook`
emulators have it and also run `check-privileged.sh`, and two more of each share
the permission matrix (`--shard 1/2` and `--shard 2/2`).

Screenshot tests ([Roborazzi](https://github.com/takahirom/roborazzi)) render
the screens with sample records and compare them with checked-in images:
the README and store screenshots in `fastlane/metadata/android/<locale>/images/`,
and the rest in each module's `src/test/screenshots/`. Local `./gradlew test`
skips `*ScreenshotTests`; CI verifies them with `verifyRoborazziDebug`, and the
`Update screenshots` workflow records and pushes changed baselines on same-repo
pull requests.

## Baseline and startup profiles

Build the daemons with `./scripts/build.sh`. Gradle provisions a Pixel 6
emulator with the API 36 x86_64 AOSP system image. On Linux, the emulator
needs access to `/dev/kvm`.

```sh
cd android
./gradlew :app:generateReleaseBaselineProfile \
  -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect
```

The generator skips the first-launch guide if shown, visits the four main
destinations, scrolls the Apps list when records are available, and scrolls
Settings on a fresh install. Review `baseline-prof.txt` and `startup-prof.txt`
under `app/src/release/generated/baselineProfiles/`. The release build packages
the baseline profile and uses the startup profile for DEX layout.

The [Baseline Profiles workflow](.github/workflows/baseline-profiles.yml)
runs weekly and can be started manually on `main`. When the profiles differ
from `main`, it opens or updates a pull request from `ci/baseline-profiles`.
The workflow starts CI and Device on that branch after each push it makes.
Enable **Allow GitHub Actions to create and approve pull requests** in the
repository's Actions settings so the workflow can open the pull request.

To compare cold startup with and without baseline profile compilation,
run the startup benchmark on a physical device from `android/`. The
plugin supplies a debug-signed benchmark variant of the release build.

```sh
./gradlew :benchmarks:connectedBenchmarkReleaseAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=li.mercury.bigbrother.benchmarks.StartupBenchmark
```

## Conventions

- Code, comments, commit messages and documentation are in English. User
  interface text is in English with a Simplified Chinese translation. See the
  [Android translation guide](docs/translations.md) for resource conventions
  and how to add a language.
- The app follows the module structure of
  [Now in Android](https://github.com/android/nowinandroid), as used by
  [Blocker](https://github.com/lihenggui/blocker).
- Kotlin is formatted with ktlint through Spotless, which also adds the
  license header to new files. Rust is formatted with `rustfmt` and linted
  with `clippy -D warnings`. Every source file carries a license header.

  ```sh
  (cd android && ./gradlew spotlessApply :build-logic:convention:spotlessApply)
  cargo fmt --all
  ```

- Kotlin tests are named `givenState_whenAction_thenOutcome`. Rust tests
  are named after the behaviour they check, in snake_case.

## Checks

CI, Device and Kernels report `CI result`, `Device result` and
`Kernels result` on pull requests and merge groups. Require these three
checks and up-to-date branches when configuring the branch ruleset. A result
passes when all jobs succeeded or were skipped. A failed or cancelled job
fails the result.

Each workflow uses the changed files to decide which work to run on pull
requests and merge groups. All three exclude Markdown changes.

| Workflow | Runs for these changes |
| --- | --- |
| CI | Files outside `docs/`. |
| Device | The Rust components and Cargo files, the module, scripts, `testdata/permissions/`, `android/app/`, `android/helper/`, `android/hook/`, `android/canary/`, Gradle build logic and project configuration, `.github/actions/setup/`, `.github/actions/gradle/` or `device.yml`. Changes limited to `android/app/`, the parts that only record (the eBPF recorders, the daemon's decoding, binder, sensor and screen records, reports and the hook's record spool) and the scripts the permission shards do not run, run only the four `checks` and the four `hook` emulators and skip the eight `permissions-1`/`permissions-2` shards. |
| Kernels | The Rust components and Cargo files, `scripts/check-kernels.sh` or `kernels.yml`. |

CI runs the full build on pushes to `main`. Device runs nightly. Kernels
also runs on pushes that match its path filter, with temporary queue branches
handled by the merge group run. All three can be started manually. Run the
workflow regression tests locally with Python, PyYAML and `jq`.

```sh
python3 .github/tests/test_ci_gates.py
```

CI also checks that changes to the following include a baseline update in
the same pull request.

| Check | Baseline | Update with |
| --- | --- | --- |
| Libraries in the release APK | `android/app/dependencies/releaseRuntimeClasspath.txt` | `./gradlew :app:dependencyGuardBaseline` |
| Permissions and other manifest facts | `android/app/release-badging.txt` | `./gradlew :app:updateReleaseBadging` |
| Licenses of dependencies | allow-list in `build-logic/.../Licensee.kt` | edit the list |

Run the same host checks as CI before opening or updating a pull request.

```sh
./scripts/check.sh
```

While working, run `./scripts/check.sh --fast` for the workflow regression
tests, formatting, Clippy, Rust tests, shell syntax, license headers, Spotless
and Kotlin structure lint. The host script also runs ShellCheck and checks
Rust dependency licenses when `shellcheck` and `cargo-deny` are installed.
CI runs both tools and checks the full Rust dependency graph against RustSec.
The pre-push hook is opt-in. Enable it for this clone to run the fast checks
before each push.

```sh
git config core.hooksPath .githooks
```

Use JDK 21 to match CI. Install `rustfmt` and `clippy` for stable Rust and
`clippy` for nightly. Clippy checks Rust functions against an 80-line
threshold. The full check also uses nightly Clippy for both eBPF syscall-state
backends on x86_64 and aarch64.

`cargo test` checks daemon module cycles at the top level and between
siblings by following production source paths. To run that check alone,
use `cargo test -p bbd --test module_cycles`.

The Kotlin structure run checks functions over 80 lines, files with
composable functions over 500 lines and other Kotlin files over
800 lines. It excludes tests and generated code from those limits and
checks test names against `givenState_whenAction_thenOutcome`. It uses
the debug variant for Android app and library modules, which includes
their test sources. JVM modules using the lint convention run the same
structure checks.

## Releasing

Upgrade support starts with v0.3.0. When changing a schema
that a supported release wrote, test the upgrade from that release and
verify that records and Jail state survive, including the saved grants.
Keep the installation and upgrade steps in both READMEs current, and change
`docs/guide.md` and `docs/commands.md` together with their Chinese versions.

Set `version` and increase `versionCode` in `module/module.prop`, and add the
matching Fastlane release notes
(`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` and
`zh-CN/changelogs/<versionCode>.txt`, at most 500 characters each). Update the
app's badging baseline if it changes. After the release commit passes CI, push
a tag that matches `version`. `release.yml` builds and attests the signed
`.apk` and `.apk.zip`, then publishes them with the R8 mapping and a SHA-256
checksum file. It needs the repository secrets `SIGNING_KEYSTORE_BASE64`,
`SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD`.

After publication, the **Sync LSPosed** job copies the APK and release notes to
[the module
repository](https://github.com/Xposed-Modules-Repo/li.mercury.bigbrother). Set
the source repository's `LSPOSED_RELEASE_TOKEN` secret to a dedicated token
with permission to publish releases there. Only the publishing step uses it.
The job verifies the build attestation for the tag, reads the version code from
the APK's `module.prop` and checks the uploaded APK before and after
publication. For example, `v0.6.3` maps to `17-0.6.3`.

If the sync fails, run **Sync LSPosed** from `main` with the original tag.
It can resume a matching draft or verify an existing release without building
or signing again. Investigate a conflicting version or checksum before retrying.
