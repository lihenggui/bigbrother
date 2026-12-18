#!/usr/bin/env bash
#
# Copyright (C) 2026 Mercury Li
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License version 3 as
# published by the Free Software Foundation.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program. If not, see <https://www.gnu.org/licenses/>.

set -euo pipefail

fast=false
if [[ $# -eq 1 && $1 == --fast ]]; then
    fast=true
elif [[ $# -ne 0 ]]; then
    printf 'Usage: %s [--fast]\n' "$0" >&2
    exit 2
fi

cd "$(dirname "$0")/.."

# Gradle stages the same two Robolectric SDKs as CI and uses them offline.
export CI=true

toolchain_value() {
    sed -n "/^\[workspace\.metadata\.toolchain\]/,/^\[/s/^$1 = \"\(.*\)\"$/\1/p" Cargo.toml
}

rust_toolchain="$(toolchain_value rust)"
ebpf_nightly="$(toolchain_value ebpf-nightly)"
if [[ -z "${RUSTUP_TOOLCHAIN:-}" && -n "$rust_toolchain" ]] && command -v rustup >/dev/null; then
    export RUSTUP_TOOLCHAIN="$rust_toolchain"
fi

step_name=
trap 'status=$?; if (( status != 0 )); then printf "Failed: %s (exit %d)\n" "$step_name" "$status" >&2; fi' EXIT

step() {
    step_name=$1
    shift
    printf '\n==> %s\n' "$step_name"
    "$@"
}

check_ebpf() {
    local arch features
    for arch in x86_64 aarch64; do
        for features in "" task-storage; do
            printf 'Checking eBPF for %s (%s)\n' "$arch" "${features:-legacy}"
            RUSTFLAGS="--cfg bpf_target_arch=\"$arch\"" \
                cargo +"$ebpf_nightly" clippy -Z build-std=core --target bpfel-unknown-none \
                    -p bb-ebpf --features "$features" -- -D warnings -D clippy::too_many_lines
        done
    done
}

check_shell_syntax() {
    local script
    for script in module/*.sh; do
        sh -n "$script"
    done
    for script in scripts/*.sh .githooks/pre-push; do
        bash -n "$script"
    done
    if command -v shellcheck >/dev/null; then
        shellcheck -s sh module/*.sh
        shellcheck scripts/*.sh .githooks/pre-push
    fi
}

check_license_headers() {
    local missing status
    if missing=$(git grep -LF 'GNU General Public License' -- '*.rs' '*.sh' '*.py' .githooks/pre-push); then
        printf 'Missing license header:\n%s\n' "$missing" >&2
        return 1
    else
        status=$?
        # git grep returns 1 if every file has a header.
        if (( status != 1 )); then
            return "$status"
        fi
    fi
}

check_fastlane() {
    python3 - <<'PY'
import pathlib, re, struct, sys

errors = []
root = pathlib.Path("fastlane/metadata/android")

def png_size(path):
    data = path.read_bytes()
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
        return None
    return struct.unpack(">II", data[16:24])

version_code = None
for line in pathlib.Path("module/module.prop").read_text(encoding="utf-8").splitlines():
    if line.startswith("versionCode="):
        version_code = line.split("=", 1)[1].strip()
        break
if not version_code or not version_code.isdigit():
    errors.append("module/module.prop: missing numeric versionCode")

icon = root / "en-US/images/icon.png"
asset_icon = pathlib.Path("assets/icon.png")
if not icon.is_file():
    errors.append(f"missing {icon}")
else:
    if png_size(icon) != (512, 512):
        errors.append(f"{icon}: expected 512x512 PNG, got {png_size(icon)}")
    if asset_icon.is_file() and icon.read_bytes() != asset_icon.read_bytes():
        errors.append(f"{icon} differs from {asset_icon}")

banner = root / "en-US/images/featureGraphic.png"
if not banner.is_file():
    errors.append(f"missing {banner}")
elif png_size(banner) != (1024, 500):
    errors.append(f"{banner}: expected 1024x500 PNG, got {png_size(banner)}")

for locale_dir in sorted(p for p in root.iterdir() if p.is_dir()):
    for name, limit in (("title.txt", 30), ("short_description.txt", 80), ("full_description.txt", 4000)):
        path = locale_dir / name
        if not path.is_file():
            errors.append(f"missing {path}")
            continue
        text = path.read_text(encoding="utf-8").strip()
        if not text:
            errors.append(f"empty {path}")
        elif len(text) > limit:
            errors.append(f"{path}: {len(text)} chars exceeds {limit}")

    changelogs = locale_dir / "changelogs"
    if changelogs.is_dir():
        for path in sorted(changelogs.iterdir()):
            if not re.fullmatch(r"([0-9]+|default)\.txt", path.name):
                errors.append(f"{path}: unexpected changelog filename")
                continue
            text = path.read_text(encoding="utf-8").strip()
            if not text:
                errors.append(f"empty {path}")
            elif len(text) > 500:
                errors.append(f"{path}: {len(text)} chars exceeds 500")

if version_code:
    for locale in ("en-US", "zh-CN"):
        path = root / locale / "changelogs" / f"{version_code}.txt"
        if not path.is_file():
            errors.append(f"missing changelog for versionCode {version_code}: {path}")

if errors:
    for err in errors:
        print(f"error: {err}", file=sys.stderr)
    sys.exit(1)
PY
}

gradle() (
    cd android && ./gradlew "$@"
)

step 'Test CI gates' python3 .github/tests/test_ci_gates.py
step 'Check shell syntax and lint' check_shell_syntax
step 'Test the module scripts' ./scripts/check-module-recovery.sh
step 'Test survival log parsing' ./scripts/check-survival-log.sh
step 'Check license headers' check_license_headers
step 'Check Fastlane metadata' check_fastlane
if command -v cargo-deny >/dev/null; then
    step 'Check Rust dependency licenses' cargo deny --locked check licenses
fi
step 'Check formatting' cargo fmt --all --check
step 'Lint' cargo clippy --locked --all-targets -- -D warnings
if ! "$fast"; then
    step 'Lint eBPF' check_ebpf
fi
step 'Test the daemon' cargo test --locked
step "Check the app's formatting and license headers" gradle spotlessCheck :build-logic:convention:spotlessCheck

if ! "$fast"; then
    # The app tests and release checks need the daemons packaged from out/.
    step 'Build the APK' ./scripts/build.sh
    step 'Test the app' gradle test
    step "Check the app's dependencies, permissions and licenses" \
        gradle :app:dependencyGuard :app:checkReleaseBadging :app:licenseeAndroidRelease :helper:licenseeAndroidRelease
    step 'Lint the app and its helper' gradle :app:lintRelease :helper:lintRelease
fi

step 'Check Kotlin source structure and test names' gradle lintStructure -PlintStructureOnly
