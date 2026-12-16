#!/system/bin/sh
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

# Starts the daemon under its supervisor. Runs at late_start, and again after
# a hot install, in which case a previous instance is stopped first.
MODDIR=${0%/*}
[ "$MODDIR" != "$0" ] || MODDIR=.
MODDIR=$(CDPATH='' cd -- "$MODDIR" && pwd -P) || exit 1
DATA=/data/adb/big_brother
LOG=$DATA/bbd.log

# Root managers and adb shells can supply different inherited umasks.
umask 077
mkdir -p "$DATA" && chmod 700 "$DATA" || exit 1
# Serialize concurrent start/restart calls so two supervisors cannot race.
exec 9>/data/adb/.big_brother_service.lock
flock -x 0 <&9 || exit 1
# Flashed in a root manager over the one the app had installed: this one
# takes over. The other's daemon is stopped first, by the pid files the two
# share, which stop.sh would discard as not this module's.
DIRECT=/data/adb/big_brother_direct
if [ "$MODDIR" != "$DIRECT" ] && [ -d "$DIRECT" ]; then
    "$MODDIR/bin/bbd" module-stop "$DIRECT" || exit 1
    rm -rf "$DIRECT" /data/adb/service.d/big_brother.sh
fi
# shellcheck source=module/stop.sh disable=SC1091
. "$MODDIR/stop.sh"

# Boot guard. A marker storing the kernel boot_id is written while the system
# boots and removed once boot finishes. Finding a marker from an earlier boot
# (or any marker when boot_id cannot be read) disables the module rather than
# risk another failed boot. A matching boot_id marks a second start during the
# same boot, and starts after boot (hot installs) skip the guard.
BOOT_MARKER=$DATA/boot_pending
[ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ] || exit 0
if [ "$(getprop sys.boot_completed)" != 1 ]; then
    boot_id=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null) || boot_id=
    if [ -f "$BOOT_MARKER" ]; then
        marker_boot=$(cat "$BOOT_MARKER" 2>/dev/null) || marker_boot=
        # Disable on a marker from an earlier boot, or conservatively if boot_id is unreadable.
        if [ -z "$boot_id" ] || [ "$marker_boot" != "$boot_id" ]; then
            if [ -z "$boot_id" ]; then
                echo "--- $(date '+%F %T') cannot verify boot marker; module disabled" >>"$LOG"
            else
                echo "--- $(date '+%F %T') previous boot did not complete; module disabled" >>"$LOG"
            fi
            touch "$MODDIR/disable" || exit 1
            sh "$MODDIR/uninstall.sh" --restore-disabled 9>&-
            exit 0
        fi
    else
        printf '%s\n' "$boot_id" >"$BOOT_MARKER"
        # On the disk before the daemon starts, or a crash that ends this boot
        # can take the marker with it.
        "$MODDIR/bin/bbd" module-sync "$BOOT_MARKER" "$DATA" 2>>"$LOG"
        # Waited for here rather than in a boot-completed.sh, which Magisk does
        # not run. A boot that hangs takes this process down with it, and the
        # marker stays.
        (
            while [ "$(getprop sys.boot_completed)" != 1 ]; do
                sleep 2
            done
            rm -f "$BOOT_MARKER"
            # A marker that came back after a power loss would disable the
            # module at the next boot.
            "$MODDIR/bin/bbd" module-sync "$DATA" 2>>"$LOG"
        ) 9>&- </dev/null >/dev/null 2>&1 &
    fi
fi

# Finish saved restores from an earlier removal before enabling fresh guards.
# Run after boot, when app_process can reach the package and app-op services.
set -- /data/adb/big_brother_recovery/pending.*
if [ -d "$1" ]; then
    (if sh "$MODDIR/uninstall.sh" --recover-after-boot; then
         sh "$MODDIR/service.sh"
     else
         echo "sandbox recovery still pending" >>"$LOG"
     fi) 9>&- </dev/null >/dev/null 2>&1 &
    exit 0
fi

sh "$MODDIR/supervise.sh" 9>&- </dev/null >/dev/null 2>&1 &
# Written here rather than by the supervisor, so that a stop request arriving
# right away already finds it.
echo $! >"$DATA/supervisor.pid"
