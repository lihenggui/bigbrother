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

# Boot Android's kernels in QEMU and run `bbd selftest` on each: the eBPF
# programs must load, attach and fire on every kernel line the module
# supports, and only a real kernel can say whether they do.
#
# The kernels are those of the emulator images (kernel-ranchu), the GKI
# kernels of each Android release built for the emulator. Each boots with no
# Android userspace: an initramfs with a static busybox and a static bbd
# mounts the kernel filesystems the daemon uses, runs the self-test and
# prints a result line on the serial console.
#
#   scripts/check-kernels.sh                      every kernel in KERNELS
#   scripts/check-kernels.sh --arch arm64         those of one architecture
#   scripts/check-kernels.sh --api 33 --api 34    those of some releases
#   scripts/check-kernels.sh --kernel PATH        a kernel image of your own
#
# Options:
#   --bbd PATH       the daemon to run, a static build for the architecture
#                    chosen with --arch; built when not given (build_bbd)
#   --timeout SECS   how long one boot may take (default 180)
#
# Requires python3, a static busybox ($BUSYBOX, else busybox in PATH), the
# build environment of scripts/build.sh and, for the kernels of
#   x86_64   qemu-system-x86_64, the Rust target x86_64-unknown-linux-musl
#            and musl-gcc ($MUSL_CC). Uses KVM when /dev/kvm is usable.
#   arm64    qemu-system-aarch64, a static busybox for arm64
#            ($BUSYBOX_ARM64) and the Android NDK ($ANDROID_NDK_HOME)
# Kernels are downloaded once into $BB_KERNEL_CACHE (default
# ~/.cache/big_brother/kernels).
#
# Exits non-zero if any kernel does not pass.
set -euo pipefail

cd "$(dirname "$0")/.."

# API level, system image (in https://dl.google.com/android/repository/
# sys-img/google_apis/, listed in sys-img2-3.xml there) and the SHA-256 of
# its kernel-ranchu. The arm64 kernel of API 31 (android12-5.10) has no BTF;
# the daemon has its struct offsets built in for arm64 alone.
KERNELS=(
    "31 arm64-v8a-31_r11.zip 63115488836f49c96dbb142145d007188fb5875cf653ad9725bb762f2b53cd65"
    "36 arm64-v8a-36_r07.zip 9b300ef4ee5ea5ee21c0a1924991e92a740d93127b19edead1a9365e83df95ca"
    "33 x86_64-33_r17.zip 2daeafcade4f0bd35bcbd4b7502a1bd3d576297833bffd32339b2a2df95fc2d9"
    "34 x86_64-34_r14.zip b1e5cd842220175a4c07be9a2bcf5beb7b336794b00cf9b7b53abf35557b24df"
    "35 x86_64-35_r09.zip 987818a35792fb62f6ea6aa604d5fa476e1e85c84fc1cbac3979e1ae26965f46"
    "36 x86_64-36_r07.zip 3f2c91f26b27e7c3a6f4a158383d7fb9a4cc87a2c321fc3ad77dc833b9e61a86"
    "36.1 x86_64-36.1_r04.zip 8e673c5d9b9f5e44f056346eda93adf8b96d3c9f300ce7b4fcc209d6ada906a5"
    "37 x86_64-37.0_r08.zip b044f78db74915d62f87d70824538e6061c923883c808af88b905af41cee12be"
)
IMAGES=https://dl.google.com/android/repository/sys-img/google_apis

CACHE="${BB_KERNEL_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/big_brother/kernels}"
TIMEOUT=180
BBD=
ARCHS=()
APIS=()
OWN_KERNELS=()

die() {
    echo "error: $*" >&2
    exit 1
}

require_arg() {
    [[ $# -ge 2 ]] || die "$1 requires a value"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
    --api) require_arg "$@"; APIS+=("$2"); shift 2 ;;
    --kernel) require_arg "$@"; OWN_KERNELS+=("$2"); shift 2 ;;
    --bbd) require_arg "$@"; BBD="$2"; shift 2 ;;
    --arch) require_arg "$@"; ARCHS+=("$2"); shift 2 ;;
    --timeout) require_arg "$@"; TIMEOUT="$2"; shift 2 ;;
    -h | --help) sed -n '17,46p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1" ;;
    esac
done

BUSYBOX="${BUSYBOX:-$(command -v busybox || true)}"
[[ -x "$BUSYBOX" ]] || die "busybox not found; set BUSYBOX to a static busybox"
command -v python3 >/dev/null || die "python3 not found"

# Copy one file out of a remote zip, reading only its central directory
# and the file itself: an image is 1.5 to 2 GB, its kernel about 20 MB.
fetch_member() {
    local url="$1" member="$2" out="$3" part
    part="$(mktemp "${out}.part.XXXXXX")"
    if ! python3 -I - "$url" "$member" "$part" <<'EOF'
import shutil, sys, time, urllib.error, urllib.request, zipfile

TIMEOUT = 60  # seconds per request
ATTEMPTS = 4  # with 2, 4 and 8 seconds between them

def request(req, check):
    """Make a request, trying again after a network error or a server
    error; returns what `check` makes of the response."""
    for attempt in range(ATTEMPTS):
        try:
            with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
                return check(r)
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            client_error = isinstance(e, urllib.error.HTTPError) and e.code < 500
            if client_error or attempt == ATTEMPTS - 1:
                sys.exit(f"{req.full_url}: {e}")
            time.sleep(2 << attempt)

class Remote:
    """A seekable file over HTTP range requests."""
    def __init__(self, url):
        self.url, self.pos = url, 0
        head = urllib.request.Request(url, method="HEAD")
        self.size = request(head, lambda r: int(r.headers["Content-Length"]))
    def seekable(self): return True
    def tell(self): return self.pos
    def seek(self, offset, whence=0):
        self.pos = [offset, self.pos + offset, self.size + offset][whence]
        return self.pos
    def read(self, n=-1):
        end = self.size if n < 0 else min(self.size, self.pos + n)
        if end <= self.pos:
            return b""
        req = urllib.request.Request(self.url, headers={"Range": f"bytes={self.pos}-{end - 1}"})

        def part(r):
            # Anything but the range asked for, such as the whole file
            # (200), is not what reading on would assume.
            if r.status != 206:
                sys.exit(f"{self.url}: HTTP {r.status} to a range request; need 206")
            data = r.read()
            if len(data) != end - self.pos:
                raise ConnectionError(f"{len(data)} of {end - self.pos} bytes")
            return data

        data = request(req, part)
        self.pos += len(data)
        return data

url, member, part = sys.argv[1:]
with zipfile.ZipFile(Remote(url)) as z:
    # The zip CRC of the member is checked as it is read.
    with z.open(member) as src, open(part, "wb") as dst:
        shutil.copyfileobj(src, dst, 1 << 22)
EOF
    then
        rm -f "$part"
        return 1
    fi
    mv -f "$part" "$out"
}

# The kernel of one image, downloaded once and checked against its hash.
kernel_of() {
    local zip="$1" sha="$2" abi="${1%-*}" out="$CACHE/${1%.zip}-kernel-ranchu"
    mkdir -p "$CACHE"
    if [[ ! -f "$out" ]]; then
        echo "downloading the kernel of $zip" >&2
        fetch_member "$IMAGES/$zip" "$abi/kernel-ranchu" "$out"
    fi
    local got
    got="$(sha256sum "$out" | cut -d' ' -f1)"
    if [[ "$got" != "$sha" ]]; then
        rm -f "$out"
        die "kernel of $zip: SHA-256 $got, expected $sha"
    fi
    echo "$out"
}

# A static bbd: there is no Android userspace, so no bionic to run the
# module's own build with. It is the same code and the same eBPF programs.
# For x86_64 it has musl as the C library, as the NDK's libc.a for x86_64
# carries a Rust standard library of its own.
build_bbd() {
    local arch="$1" target
    if [[ "$arch" == arm64 ]]; then
        target=aarch64-linux-android
        local bin="${ANDROID_NDK_HOME:?set it to the Android NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin"
        # Its own directory: scripts/build.sh links the same target dynamically.
        CARGO_TARGET_DIR=target/static \
            CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android30-clang" \
            CC_aarch64_linux_android="$bin/aarch64-linux-android30-clang" \
            AR_aarch64_linux_android="$bin/llvm-ar" \
            RUSTFLAGS="-C target-feature=+crt-static" \
            cargo build --locked --release --package bbd --target "$target" >&2 || return 1
        echo "target/static/$target/release/bbd"
    else
        target=x86_64-unknown-linux-musl
        local cc="${MUSL_CC:-$(command -v x86_64-linux-musl-gcc || command -v musl-gcc || true)}"
        [[ -n "$cc" ]] || die "musl-gcc not found (package musl-tools); set MUSL_CC or pass --bbd"
        # For SQLite, which is compiled from source.
        CC_x86_64_unknown_linux_musl="$cc" \
            cargo build --locked --release --package bbd --target "$target" >&2 || return 1
        echo "target/$target/release/bbd"
    fi
}

# What runs as /init: mount what the daemon reads, run the self-test, say
# how it ended and power off.
# shellcheck disable=SC2016 # Embedded guest script expands variables inside QEMU.
INIT='#!/bin/busybox sh
/bin/busybox --install -s /bin
mkdir -p /proc /sys /tmp /data/local/tmp /dev
# bionic reads it while the kernel has not gathered enough randomness.
mknod -m 666 /dev/urandom c 1 9
mount -t proc proc /proc
mount -t sysfs sysfs /sys
mount -t tmpfs tmpfs /tmp
mount -t bpf bpf /sys/fs/bpf
mount -t tracefs tracefs /sys/kernel/tracing
mount -t debugfs debugfs /sys/kernel/debug
# SELinux is built in and runs without a policy; its filesystem is how the
# daemon tells (syscalls::selinux_running), as on a device.
mount -t selinuxfs selinuxfs /sys/fs/selinux
# The self-test connects to itself.
ip link set lo up
pass=1
if ! /bbd module-check-kernel; then
    pass=0
fi
if ! /bbd --db /tmp/bb.db selftest --backend legacy; then
    pass=0
fi
rel="$(uname -r)"
major="${rel%%.*}"
rest="${rel#*.}"
minor="${rest%%.*}"
minor="${minor%%[!0-9]*}"
if [ "${major:-0}" -gt 6 ] || { [ "${major:-0}" -eq 6 ] && [ "${minor:-0}" -ge 4 ]; }; then
    if ! /bbd --db /tmp/bb.db selftest --backend task-storage; then
        pass=0
    fi
fi
if [ "$pass" -eq 1 ]; then
    echo "BBD-SELFTEST PASS"
else
    echo "BBD-SELFTEST FAIL"
fi
poweroff -f
'

# The initramfs, as an uncompressed newc archive, which every kernel reads.
make_initramfs() {
    local bbd="$1" busybox="$2" out="$3" dir
    dir="$(mktemp -d)"
    # As on a device: every uid may look up paths from the root.
    chmod 755 "$dir"
    mkdir -p "$dir/bin"
    cp "$busybox" "$dir/bin/busybox"
    cp "$bbd" "$dir/bbd"
    printf '%s' "$INIT" >"$dir/init"
    chmod 755 "$dir/init" "$dir/bbd" "$dir/bin/busybox"
    (cd "$dir" && find . | "$BUSYBOX" cpio -o -H newc 2>/dev/null) >"$out"
    rm -rf "$dir"
}

# Sets QEMU and CMDLINE for an architecture and makes its initramfs.
prepare() {
    local arch="$1" out="$2" busybox bbd="$BBD"
    case "$arch" in
    arm64)
        # The algorithm the architecture gives for pointer authentication is
        # slow to emulate, and 5.10 does not boot on a CPU with LPA2.
        QEMU=(qemu-system-aarch64 -M "virt,gic-version=3" -accel "tcg,thread=multi"
            -cpu "max,pauth-impdef=on,lpa2=off")
        CMDLINE="console=ttyAMA0"
        busybox="${BUSYBOX_ARM64:-}"
        ;;
    x86_64)
        QEMU=(qemu-system-x86_64 -accel tcg -cpu max)
        if [[ -r /dev/kvm && -w /dev/kvm ]]; then
            QEMU=(qemu-system-x86_64 -accel kvm -cpu host)
        fi
        # What the emulator passes to these kernels (kernel_cmdline.txt in
        # the images that have one).
        CMDLINE="console=ttyS0 8250.nr_uarts=1 clocksource=pit"
        busybox="$BUSYBOX"
        ;;
    esac
    command -v "${QEMU[0]}" >/dev/null || die "${QEMU[0]} not found"
    [[ -x "$busybox" ]] || die "set BUSYBOX_ARM64 to a static busybox for arm64"
    [[ -n "$bbd" ]] || bbd="$(build_bbd "$arch")"
    [[ -x "$bbd" ]] || die "$bbd: not an executable"
    make_initramfs "$bbd" "$busybox" "$out"
}

# Boot one kernel; prints its console to $log. Passes if the self-test did.
boot() {
    local kernel="$1" initramfs="$2" log="$3"
    timeout --foreground "$TIMEOUT" "${QEMU[@]}" -smp 2 -m 2048 \
        -kernel "$kernel" -initrd "$initramfs" \
        -append "$CMDLINE panic=-1 loglevel=4" \
        -nographic -no-reboot -nic none -monitor none -serial stdio \
        </dev/null >"$log" 2>&1 || true
    # The console ends its lines with a carriage return as well.
    sed -i 's/\r$//' "$log"
    grep -q '^BBD-SELFTEST PASS' "$log"
}

# The architecture of a kernel image: arm64 images have a magic number.
arch_of() {
    if [[ "$(tail -c +57 "$1" | head -c 4 | tr -d '\0')" == "ARMd" ]]; then
        echo arm64
    else
        echo x86_64
    fi
}

is_chosen() {
    local value="$1"
    shift
    [[ $# -eq 0 || " $* " == *" $value "* ]]
}

# "architecture|name|kernel image"
targets=()
for path in "${OWN_KERNELS[@]}"; do
    targets+=("$(arch_of "$path")|$path|$path")
done
if [[ ${#OWN_KERNELS[@]} -eq 0 ]]; then
    for entry in "${KERNELS[@]}"; do
        read -r api zip sha <<<"$entry"
        arch=x86_64
        [[ "$zip" == arm64-* ]] && arch=arm64
        is_chosen "$api" "${APIS[@]}" || continue
        is_chosen "$arch" "${ARCHS[@]}" || continue
        targets+=("$arch|API $api $arch|$(kernel_of "$zip" "$sha")")
    done
fi
[[ ${#targets[@]} -gt 0 ]] || die "no kernel selected"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

failed=0
summary=()
for target in "${targets[@]}"; do
    IFS='|' read -r arch name kernel <<<"$target"
    log="$work/console.log"
    initramfs="$work/$arch.cpio"
    if [[ "$arch" != "${prepared:-}" ]]; then
        prepare "$arch" "$initramfs"
        prepared="$arch"
    fi
    [[ -n "${GITHUB_ACTIONS:-}" ]] && echo "::group::$name"
    started=$SECONDS
    if boot "$kernel" "$initramfs" "$log"; then
        result=PASS
    else
        result=FAIL
        failed=1
    fi
    # The self-test's lines and how the boot ended, not the kernel's.
    grep -E '^(kernel |ok |FAIL |selftest |bbd: |Error|Caused by|    [0-9]+: |BBD-SELFTEST)' "$log" || tail -n 40 "$log"
    [[ -n "${GITHUB_ACTIONS:-}" ]] && echo "::endgroup::"
    release="$(sed -n 's/^kernel //p' "$log" | head -1)"
    summary+=("$result $name ${release:-(did not boot)} in $((SECONDS - started)) s")
done

printf '%s\n' "${summary[@]}"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
    printf -- '- %s\n' "${summary[@]}" >>"$GITHUB_STEP_SUMMARY"
fi
exit "$failed"
