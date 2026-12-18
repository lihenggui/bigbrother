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

# Cross-compile bbd (with the eBPF object embedded) for every architecture
# the module supports, then build the APK, which is both the app and the
# flashable root module.
#
# Usage: scripts/build.sh [--daemons-only] [cargo-build-args...]
#
# Requires: the Rust toolchains and Android NDK pinned in Cargo.toml
# [workspace.metadata.toolchain], targets aarch64-linux-android and
# x86_64-linux-android, bpf-linker in PATH, a JDK and the Android SDK.
set -euo pipefail

cd "$(dirname "$0")/.."

daemons_only=false
cargo_args=()
for arg in "$@"; do
    case "$arg" in
    --daemons-only) daemons_only=true ;;
    *) cargo_args+=("$arg") ;;
    esac
done

# The architectures the module supports, and the one place they are listed:
# Gradle packages every out/bbd-<arch>, and the installer accepts a device
# whose $ARCH has a daemon in the archive. arm64 is what devices run; x86_64
# is what the Android emulator and Chromebooks run. GKI 2.0 kernels are
# 64-bit only, so there is no 32-bit build.
TARGETS=(aarch64-linux-android x86_64-linux-android)

# Rust target -> the architecture name module installers set in $ARCH.
arch_of() {
    case "$1" in
    aarch64-*) echo arm64 ;;
    x86_64-*) echo x64 ;;
    *) die "no module architecture name for $1" ;;
    esac
}
API=30 # Android 11; GKI 2.0 devices ship Android 12+, so this is safely low.

die() {
    echo "error: $*" >&2
    exit 1
}

toolchain_value() {
    sed -n "/^\[workspace\.metadata\.toolchain\]/,/^\[/s/^$1 = \"\(.*\)\"$/\1/p" Cargo.toml
}

rust_toolchain="$(toolchain_value rust)"
if [[ -z "${RUSTUP_TOOLCHAIN:-}" && -n "$rust_toolchain" ]] && command -v rustup >/dev/null; then
    export RUSTUP_TOOLCHAIN="$rust_toolchain"
fi

# The Android SDK, for Gradle and as the default place to look for the NDK.
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
[[ -d "$ANDROID_HOME" ]] || die "Android SDK not found at $ANDROID_HOME; set ANDROID_HOME"

# The NDK: $ANDROID_NDK_HOME if set, else the pinned version if installed, else the newest.
ndk_version="$(toolchain_value android-ndk)"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -n "$ndk_version" && -d "$ANDROID_HOME/ndk/$ndk_version" ]]; then
        ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$ndk_version"
    else
        ANDROID_NDK_HOME="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1)"
    fi
fi
[[ -d "${ANDROID_NDK_HOME:-}" ]] || die "Android NDK not found; set ANDROID_NDK_HOME"

host_tag="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host_tag/bin"
command -v bpf-linker >/dev/null || die "bpf-linker not found; install it with: cargo install bpf-linker"

# Remap host paths in Rust panic locations and bundled C sources (sqlite3) so
# daemons built on different machines or directories are byte-identical.
workspace="$(pwd -P)"
cargo_home="${CARGO_HOME:-$HOME/.cargo}"
sysroot="$(rustc --print sysroot)"
sep=$'\x1f'
if [[ -n "${CARGO_ENCODED_RUSTFLAGS:-}" ]]; then
    encoded_rustflags="$CARGO_ENCODED_RUSTFLAGS"
elif [[ -n "${RUSTFLAGS:-}" ]]; then
    encoded_rustflags="${RUSTFLAGS// /$sep}"
else
    encoded_rustflags=""
fi
for flag in \
    "--remap-path-prefix=$workspace=/src" \
    "--remap-path-prefix=$cargo_home=/cargo" \
    "--remap-path-prefix=$sysroot=/rustc"; do
    encoded_rustflags="${encoded_rustflags:+$encoded_rustflags$sep}$flag"
done
export CARGO_ENCODED_RUSTFLAGS="$encoded_rustflags"
export CARGO_INCREMENTAL=0

cflags_remap="-ffile-prefix-map=$workspace=/src -ffile-prefix-map=$cargo_home=/cargo"

target_args=()
for target in "${TARGETS[@]}"; do
    clang="$bin/${target}${API}-clang"
    [[ -x "$clang" ]] || die "no NDK toolchain for $target at $bin"
    # cargo and the cc crate take the linker and compilers from variables
    # named after the target. (tr rather than ${var^^}: macOS ships bash 3.)
    target_env="${target//-/_}"
    export "CARGO_TARGET_$(echo "$target_env" | tr '[:lower:]' '[:upper:]')_LINKER=$clang"
    export "CC_${target_env}=$clang"
    export "AR_${target_env}=$bin/llvm-ar"
    cflags_var="CFLAGS_${target_env}"
    export "${cflags_var}=${!cflags_var:+${!cflags_var} }$cflags_remap"
    target_args+=(--target "$target")
done

# One cargo run builds every target, sharing the host-side work.
cargo build --locked --release --package bbd "${target_args[@]}" "${cargo_args[@]}"

mkdir -p out
# Gradle packages every out/bbd-*, so clear stale architecture builds first.
rm -f out/bbd-*
for target in "${TARGETS[@]}"; do
    daemon="out/bbd-$(arch_of "$target")"
    cp "target/$target/release/bbd" "$daemon"
    echo "built: $daemon ($(du -h "$daemon" | cut -f1))"
done

if [[ "$daemons_only" == true ]]; then
    exit 0
fi

# ---- build the app, which carries the module --------------------------------
# The APK is also the flashable root module: Gradle packages module/ and
# the daemons in out/ into the root of the archive.
gradle_args=(--quiet :app:assembleRelease)
if [[ ! -f android/keystore.properties ]]; then
    gradle_args+=(-PdebugSignRelease)
fi
(cd android && ./gradlew "${gradle_args[@]}")
version="$(sed -n 's/^version=//p' module/module.prop)"
# The same signed bytes under both names: .apk for direct installation and
# app stores, and .apk.zip for root managers that filter on .zip.
apk="out/big_brother-$version.apk"
zip="out/big_brother-$version.apk.zip"
cp android/app/build/outputs/apk/release/app-release.apk "$apk"
cp "$apk" "$zip"
echo "built: $apk ($(du -h "$apk" | cut -f1))"
echo "built: $zip ($(du -h "$zip" | cut -f1))"

# R8's mapping for this build: what turns a stack trace from the app's log
# back into class and method names.
mapping="out/big_brother-$version-mapping.txt"
cp android/app/build/outputs/mapping/release/mapping.txt "$mapping"
echo "built: $mapping"
