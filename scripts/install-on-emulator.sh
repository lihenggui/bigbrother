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

# Installs the module and the app on an emulator and starts the daemon, so
# that check-canary.sh and check-sandbox.sh can run there.
#
#   scripts/install-on-emulator.sh [--with-hook] [out/big_brother-<version>.apk.zip]
#
# Needs an image on which `adb root` works (google_apis, not
# google_apis_playstore). The module's own module/direct.sh does the
# installing, as it does when the app installs the module with root alone.
#
# With --with-hook, Magisk installs the module, and Vector loads the hook
# into the system and the providers of its scope. The emulator has to run
# with a ramdisk of patch-ramdisk.sh, and restarts twice.
#
# Nothing is changed in the system image, and the module is gone again with
# the emulator's data.
set -euo pipefail

cd "$(dirname "$0")/.."

with_hook=no
if [[ "${1:-}" == --with-hook ]]; then
    with_hook=yes
    shift
fi
BBD=/data/adb/big_brother_direct/bin/bbd
version="$(sed -n 's/^version=//p' module/module.prop)"
zip="${1:-out/big_brother-$version.apk.zip}"
[[ -f "$zip" ]] || {
    echo "error: $zip not found; build it with ./scripts/build.sh" >&2
    exit 2
}

# adbd restarts to become root, and a request made while it does so is
# refused: asked again a few times.
adb_as_root() {
    local i
    for ((i = 0; i < 5; i++)); do
        adb wait-for-device
        [[ "$(adb shell id -u | tr -d '\r')" == 0 ]] && break
        adb root >/dev/null 2>&1 || true
        sleep 2
    done
    adb wait-for-device
    [[ "$(adb shell id -u | tr -d '\r')" == 0 ]] || {
        echo "error: adb cannot run as root here; use a google_apis emulator image" >&2
        exit 2
    }
}
# The package manager is needed before installing.
wait_for_boot() {
    local i
    for ((i = 0; i < 120; i++)); do
        [[ "$(timeout 10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && return 0
        sleep 1
    done
    echo "error: the emulator did not finish booting" >&2
    exit 2
}

install_with_root_alone() {
    stage=$(adb shell 'umask 077; mkdir -p /data/adb && mktemp -d /data/adb/.bb-emulator.XXXXXX' | tr -d '\r')
    [[ $stage =~ ^/data/adb/\.bb-emulator\.[[:alnum:]]+$ ]] || exit 2
    trap 'adb shell "rm -rf $stage" >/dev/null' EXIT
    local device_zip=$stage/module.zip device_script=$stage/direct.sh
    adb push "$zip" "$device_zip" >/dev/null
    adb shell "unzip -p $device_zip direct.sh >$device_script && sh $device_script install $device_zip" || {
        echo "error: the module installer failed" >&2
        exit 1
    }
}

restart() {
    adb reboot
    { timeout 60 adb wait-for-disconnect && timeout 120 adb wait-for-device; } || {
        echo "error: the emulator did not restart" >&2
        exit 2
    }
    wait_for_boot
    adb_as_root
}

MAGISK=/debug_ramdisk/magisk
VECTOR=/data/adb/lspd/cli
HOOK=li.mercury.bigbrother

# What the Magisk app does when it is opened for the first time, with the
# files of its APK, and root for the shell without a question.
set_up_magisk() {
    adb shell "[ -x $MAGISK ]" || {
        echo "error: Magisk does not run here; start the emulator with a ramdisk of patch-ramdisk.sh" >&2
        exit 2
    }
    fetch_magisk
    local work
    work="$(mktemp -d)"
    # shellcheck disable=SC2064 # The directory of now.
    trap "rm -rf '$work'" EXIT
    unzip -q "$MAGISK_APK" 'lib/x86_64/*' 'assets/*' -d "$work"
    mkdir "$work/magisk"
    local library
    for library in "$work"/lib/x86_64/lib*.so; do
        library="${library##*/lib}"
        mv "$work/lib/x86_64/lib$library" "$work/magisk/${library%.so}"
    done
    mv "$work"/assets/*.sh "$work/magisk"
    adb push "$work/magisk" /data/local/tmp/ >/dev/null
    adb shell "rm -rf /data/adb/magisk && mv /data/local/tmp/magisk /data/adb/magisk &&
        chown -R 0:0 /data/adb/magisk && chmod -R 755 /data/adb/magisk &&
        $MAGISK --sqlite \"REPLACE INTO settings (key,value) VALUES('zygisk',1)\" &&
        $MAGISK --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES(2000,2,0,0,0)\""
}

install_through_magisk() {
    local log
    adb push "$1" /data/local/tmp/module.zip >/dev/null
    log="$(adb shell "$MAGISK --install-module /data/local/tmp/module.zip; echo \"exit \$?\"; rm -f /data/local/tmp/module.zip" | tr -d '\r')"
    echo "$log"
    [[ "$log" == *$'\n'"exit 0" && "$log" != *"Unable to find preinit dir"* &&
        "$log" != *"Could not install the app"* ]] || {
        echo "error: Magisk did not install $1 completely" >&2
        exit 1
    }
}

# The scopes the hook asks for, as far as this system has them.
enable_hook() {
    local i package packages
    local -a scopes=(system/0)
    for ((i = 0; i < 60; i++)); do
        timeout 10 adb shell "$VECTOR status" >/dev/null 2>&1 && break
        sleep 1
    done
    ((i < 60)) || {
        echo "error: Vector does not answer" >&2
        exit 1
    }
    packages="$(adb shell pm list packages | tr -d '\r')"
    while read -r package; do
        grep -qxF "package:$package" <<<"$packages" && scopes+=("$package/0")
    done <android/hook/src/main/resources/META-INF/xposed/scope.list
    adb shell "$VECTOR modules enable $HOOK && $VECTOR scope set $HOOK ${scopes[*]} && $VECTOR scope ls $HOOK"
}

adb_as_root
wait_for_boot
if [[ "$with_hook" == yes ]]; then
    source scripts/hook-tools.sh
    fetch_vector
    set_up_magisk
    install_through_magisk "$VECTOR_ZIP"
    install_through_magisk "$zip"
    BBD=/data/adb/modules/big_brother/bin/bbd
    echo "restarting, for Magisk to load the modules"
    restart
    enable_hook
    echo "restarting, for Vector to load the hook"
    restart
else
    install_with_root_alone
fi

# The daemon counts as running once its probes are attached.
for ((i = 0; i < 60; i++)); do
    stats="$(adb shell "$BBD stats" 2>/dev/null | tr -d '\r' || true)"
    grep -q '"daemon_running":true' <<<"$stats" && break
    sleep 1
done
((i < 60)) || {
    echo "error: the daemon is not running; its log:" >&2
    adb shell "tail -n 50 /data/adb/big_brother/bbd.log" >&2 || true
    exit 1
}
echo "daemon running: $stats"

if [[ "$with_hook" == yes ]]; then
    for ((i = 0; i < 60; i++)); do
        status="$(adb shell "$BBD sandbox status --json" 2>/dev/null | tr -d '\r' || true)"
        grep -q '"self_ops_hook":"working"' <<<"$status" && break
        sleep 1
    done
    ((i < 60)) || {
        echo "error: the hook is not in place: $status" >&2
        exit 1
    }
    echo "hook in place: $status"
    # The checks then run as on a phone, through Magisk's su.
    adb unroot >/dev/null
    adb wait-for-device
fi
