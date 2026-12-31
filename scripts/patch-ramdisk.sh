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

# Puts Magisk into the ramdisk of an x86_64 emulator image, for an emulator
# that has the hook:
#
#   scripts/patch-ramdisk.sh <system image>
#   emulator -avd <name> -ramdisk <system image>/ramdisk-magisk.img ...
#   scripts/install-on-emulator.sh --with-hook
#
# The image's own ramdisk stays as it is. The patched one goes next to it:
# the emulator looks there for the files of its modem, without which the
# phone process hangs and is restarted while the checks run.
#
# The steps are those of Magisk's scripts/avd_patch.sh, run here instead of
# on the emulator, which would have to be started once more for them.
set -euo pipefail

if (($# != 1)) || [[ ! -f "$1/ramdisk.img" ]]; then
    echo "usage: $0 <directory of the system image>" >&2
    exit 2
fi
source="$(realpath "$1")/ramdisk.img"
output="$(realpath "$1")/ramdisk-magisk.img"
cd "$(dirname "$0")/.."
source scripts/hook-tools.sh

fetch_magisk
work="$(mktemp -d)"
finish() {
    local status=$?
    ((status == 0)) || cat "$work/log" >&2
    rm -rf "$work"
}
trap finish EXIT
unzip -q -j "$MAGISK_APK" 'lib/x86_64/*' -d "$work" >"$work/log"
cd "$work"
mv libmagiskboot.so magiskboot
chmod +x magiskboot
patch() {
    ./magiskboot decompress "$source" ramdisk.cpio
    # 0: an image without Magisk in it.
    ./magiskboot cpio ramdisk.cpio test || {
        echo "error: $source is patched already"
        return 1
    }
    cp ramdisk.cpio ramdisk.cpio.orig
    # Magisk looks for the rules of its modules on this partition before the
    # system starts. The emulators of Android 12 and later have one of this
    # name; install-on-emulator.sh notices if it is not found.
    printf '%s\n' KEEPVERITY=true KEEPFORCEENCRYPT=true PREINITDEVICE=metadata >config
    ./magiskboot compress=xz libmagisk.so magisk.xz
    ./magiskboot compress=xz libinit-ld.so init-ld.xz
    KEEPVERITY=true KEEPFORCEENCRYPT=true ./magiskboot cpio ramdisk.cpio \
        "add 0750 init libmagiskinit.so" \
        "mkdir 0750 overlay.d" \
        "mkdir 0750 overlay.d/sbin" \
        "add 0644 overlay.d/sbin/magisk.xz magisk.xz" \
        "add 0644 overlay.d/sbin/init-ld.xz init-ld.xz" \
        "patch" \
        "backup ramdisk.cpio.orig" \
        "mkdir 000 .backup" \
        "add 000 .backup/.magisk config"
    ./magiskboot compress=gzip ramdisk.cpio "$output"
}
patch >log 2>&1
echo "patched: $output"
