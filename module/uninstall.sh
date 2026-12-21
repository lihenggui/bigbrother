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

# Recovery inputs, including saved grants, are accessible only to root.
umask 077
DATA=/data/adb/big_brother
RECOVERY=/data/adb/big_brother_recovery
WORKER=/data/adb/service.d/big_brother_recover.sh
DISABLE_WORKER=/data/adb/service.d/big_brother_restore_disabled.sh
DISABLED=$RECOVERY/disabled
SCRIPT_NAME=${0##*/}
WORKER_NAME=${WORKER##*/}
DISABLE_WORKER_NAME=${DISABLE_WORKER##*/}
MODDIR=${0%/*}
[ "$MODDIR" != "$0" ] || MODDIR=.
MODDIR=$(CDPATH='' cd -- "$MODDIR" && pwd -P) || exit 1
if [ "$SCRIPT_NAME" = "$DISABLE_WORKER_NAME" ] || [ "$SCRIPT_NAME" = "$WORKER_NAME" ]; then
    # The module in the root manager, or else the one the app installed.
    MODDIR=/data/adb/modules/big_brother
    [ -e "$MODDIR/bin/bbd" ] || MODDIR=/data/adb/big_brother_direct
fi
BBD=$MODDIR/bin/bbd

with_recovery_lock() (
    exec 8>/data/adb/.big_brother_recover.lock
    flock -x 0 <&8 || exit 1
    "$@"
)

module_disabled() {
    [ -f "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]
}

wait_for_boot() {
    # Newer managers expose a property change wait. Older ones may only
    # provide getprop, including installations without a root manager.
    # When sys.boot_completed is unset, resetprop -w with an empty value
    # may return immediately instead of waiting.
    while boot=$(getprop sys.boot_completed) && [ "$boot" != 1 ]; do
        if [ -n "$boot" ]; then
            resetprop -w sys.boot_completed "$boot" >/dev/null 2>&1 || sleep 5
        else
            sleep 2
        fi
    done
    [ "$boot" = 1 ]
}

publish_worker() (
    mkdir -p "$RECOVERY" "${1%/*}" || exit 1
    copy=$(mktemp "$RECOVERY/worker.XXXXXX") || exit 1
    trap 'rm -f "$copy"' 0
    cp "$0" "$copy" && chmod 700 "$copy" && mv -f "$copy" "$1"
)

refresh_batch_helper() (
    batch=$1
    [ -d "$batch" ] || exit 0
    [ -f "$MODDIR/helper.apk" ] || exit 0
    set -- "$batch"/uid.*
    [ -f "$1" ] || exit 0
    if [ ! -f "$batch/helper.apk" ] || ! cmp -s "$MODDIR/helper.apk" "$batch/helper.apk"; then
        copy=$(mktemp "$batch/helper.XXXXXX") || exit 1
        trap 'rm -f "$copy"' 0
        cp "$MODDIR/helper.apk" "$copy" && chmod 600 "$copy" && mv -f "$copy" "$batch/helper.apk" && sync
    fi
)

refresh_recovery() {
    # Refresh batch APKs before publishing updated workers so an interrupted
    # upgrade never leaves a new worker running an older helper APK.
    for batch in "$DISABLED" "$RECOVERY"/pending.*; do
        [ -d "$batch" ] || continue
        refresh_batch_helper "$batch" || return 1
    done
    if [ -e "$WORKER" ] && { [ ! -x "$WORKER" ] || ! cmp -s "$0" "$WORKER"; }; then
        publish_worker "$WORKER" && sync || return 1
    fi
}

register_disable_worker() {
    # A module-local script is skipped by both managers when disabled.
    # Keep the general hook independent of module directory replacement.
    refresh_recovery || return 1
    if [ ! -x "$DISABLE_WORKER" ] || ! cmp -s "$0" "$DISABLE_WORKER"; then
        publish_worker "$DISABLE_WORKER" && sync
    fi
}

stage_restore() (
    mkdir -p "$RECOVERY" || exit 1
    stage=$(mktemp -d "$RECOVERY/stage.XXXXXX") || exit 1
    trap 'rm -rf "$stage"' 0
    has_work=false
    if [ -f "$DATA/sandbox.db" ] || [ -f "$DATA/bb.db" ]; then
        "$BBD" sandbox-restore-lines > "$stage/commands" || exit 1
        if [ -s "$stage/commands" ]; then
            has_work=true
            cp "$MODDIR/helper.apk" "$stage/helper.apk" || exit 1
            while IFS=' ' read -r bound pkg cookie op uid values; do
                case "$uid" in ''|*[!0-9]*) exit 1 ;; esac
                [ "$bound" = bound ] || exit 1
                case "$op" in restore|undo) ;; *) exit 1 ;; esac
                printf '%s %s %s %s %s %s\n' "$bound" "$pkg" "$cookie" "$op" "$uid" "$values" > "$stage/uid.$uid" || exit 1
            done < "$stage/commands"
        fi
        rm "$stage/commands" || exit 1
    fi
    if [ -z "${1:-}" ] && ! "$has_work"; then
        exit 0
    fi
    sync
    destination=${1:-$RECOVERY/pending.${stage##*.}}
    [ ! -e "$destination" ] && mv "$stage" "$destination" || exit 1
    sync
)

RECOVERY_TIMEOUT=${BB_RECOVERY_TIMEOUT:-30}
RECOVERY_KILL=${BB_RECOVERY_KILL:-5}

run_with_timeout() {
    if [ "$TIMEOUT_MODE" = with_kill ]; then
        timeout -k "$RECOVERY_KILL" "$RECOVERY_TIMEOUT" "$@" 7>&- 8>&- 9>&-
        return $?
    fi
    # Preserve the request on fd 6 because background commands may get /dev/null as stdin.
    exec 6<&0
    "$@" <&6 6<&- 7>&- 8>&- 9>&- &
    child=$!
    (
        trap 'kill "$sp" 2>/dev/null; exit 0' TERM
        sleep "$RECOVERY_TIMEOUT" &
        sp=$!
        wait "$sp" || exit 0
        kill -TERM "$child" 2>/dev/null
        sleep "$RECOVERY_KILL" &
        sp=$!
        wait "$sp" || exit 0
        kill -KILL "$child" 2>/dev/null
    ) 6<&- 7>&- 8>&- 9>&- </dev/null >/dev/null 2>&1 &
    dog=$!
    exec 6<&-
    wait "$child"
    rc=$?
    kill "$dog" 2>/dev/null
    wait "$dog" 2>/dev/null
    return "$rc"
}

recover_batch() (
    batch=$1
    out=$(mktemp "$batch/reply.XXXXXX") || exit 1
    trap 'rm -f "$out"' 0
    # BusyBox and toybox differ on whether timeout accepts -k; probe first.
    if timeout -k "$RECOVERY_KILL" "$RECOVERY_TIMEOUT" true 2>/dev/null; then
        TIMEOUT_MODE=with_kill
    else
        TIMEOUT_MODE=watchdog
    fi
    for request in "$batch"/uid.*; do
        [ -f "$request" ] || continue
        # Let an enable or uninstall proceed after at most the current
        # helper, even if many profiles are still unavailable.
        if [ "$batch" = "$DISABLED" ] && ! module_disabled; then exit 0; fi
        uid=${request##*.}
        # Write the reply to a file so a surviving descendant cannot keep a
        # command-substitution pipe open past the timeout.
        : >"$out"
        CLASSPATH="$batch/helper.apk" run_with_timeout /system/bin/app_process /system/bin \
            li.mercury.bigbrother.catalog.AppOpsGuard --recover "$batch/done.$uid" < "$request" >"$out" 2>/dev/null || continue
        IFS= read -r reply < "$out" || reply=
        case "$reply" in
        "restored $uid"|"retired $uid") rm -f "$request" ;;
        esac
    done
    set -- "$batch"/uid.*
    [ ! -f "$1" ]
)

recover_uninstall() {
    # Refresh pending batch APKs under the lock whenever the installed helper
    # is available (including when invoked as WORKER after an interrupted upgrade).
    if [ "$SCRIPT_NAME" != "$WORKER_NAME" ] && [ "$SCRIPT_NAME" != "$DISABLE_WORKER_NAME" ]; then
        refresh_recovery || return 1
    fi
    for batch in "$RECOVERY"/pending.*; do
        [ -d "$batch" ] || continue
        refresh_batch_helper "$batch" || return 1
        if recover_batch "$batch"; then rm -rf "$batch"; fi
    done
    set -- "$RECOVERY"/pending.*
    [ ! -d "$1" ] || return 1
    rm -f "$WORKER"
    rmdir "$RECOVERY" 2>/dev/null || true
}

recover_disabled() {
    module_disabled || return 0
    rm -f "$DATA/boot_pending"
    if [ -d "$DISABLED" ]; then
        refresh_batch_helper "$DISABLED" || return 1
    fi
    # A completed batch marks this disable period too: do not replay saved
    # grants over choices the user makes on later boots while disabled.
    [ -d "$DISABLED" ] || stage_restore "$DISABLED" || return 1
    recover_batch "$DISABLED"
}

start_disabled_worker() {
    (
        exec 7>/data/adb/.big_brother_disabled_worker.lock
        flock -nx 0 <&7 || exit 0
        if [ "$SCRIPT_NAME" != "$DISABLE_WORKER_NAME" ]; then
            with_recovery_lock register_disable_worker ||
                echo "could not register sandbox recovery" >>"$DATA/bbd.log"
        fi
        wait_for_boot || exit 1
        delay=5
        while ! with_recovery_lock recover_disabled; do
            if [ "$delay" -eq 5 ]; then
                echo "sandbox recovery still pending" >>"$DATA/bbd.log"
            fi
            sleep "$delay"
            delay=$((delay * 2))
            [ "$delay" -le 300 ] || delay=300
        done
    ) </dev/null >/dev/null 2>&1 &
}

prepare_start() {
    [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ] || return 1
    # Starting Jail again supersedes pending disable recovery. No offline
    # helper can run concurrently with this, or before the next disable.
    rm -rf "$DISABLED" || return 1
    register_disable_worker
}

case "${1:-}" in
--recover)
    with_recovery_lock recover_uninstall
    exit $?
    ;;
--recover-after-boot)
    wait_for_boot && with_recovery_lock recover_uninstall
    exit $?
    ;;
--restore-disabled)
    start_disabled_worker
    exit 0
    ;;
--register-disable-hook)
    with_recovery_lock register_disable_worker
    exit $?
    ;;
--prepare-start)
    with_recovery_lock prepare_start
    exit $?
    ;;
esac
if [ "$SCRIPT_NAME" = "$DISABLE_WORKER_NAME" ]; then
    if module_disabled; then start_disabled_worker; fi
    exit 0
fi
if [ "$SCRIPT_NAME" = "$WORKER_NAME" ]; then
    (wait_for_boot && with_recovery_lock recover_uninstall) </dev/null >/dev/null 2>&1 &
    exit 0
fi

stage_uninstall() {
    # Carry over any completed work and journals when uninstalling during or
    # after a disable period, and always inspect on-disk restore and undo
    # journals after stopping the daemon so interrupted enables are never lost.
    refresh_recovery || return 1
    if [ -d "$DISABLED" ]; then
        publish_worker "$WORKER" || return 1
        slot=$(mktemp -d "$RECOVERY/stage.XXXXXX") || return 1
        rmdir "$slot" || return 1
        pending=$RECOVERY/pending.${slot##*.}
        sync
        [ ! -e "$pending" ] && mv "$DISABLED" "$pending" || return 1
        sync
        sh "$WORKER" 8>&-
    elif [ -f "$DATA/sandbox.db" ] || [ -f "$DATA/bb.db" ]; then
        stage_restore || return 1
        set -- "$RECOVERY"/pending.*
        if [ -d "$1" ]; then
            publish_worker "$WORKER" && sync || return 1
            sh "$WORKER" 8>&-
        fi
    fi
    rm -f "$DISABLE_WORKER"
}

# Best-effort online release while the daemon is up; stage_uninstall verifies
# on-disk restore and undo journals after stopping the daemon.
"$BBD" sandbox disable --all --json >/dev/null 2>&1 || true
# shellcheck source=module/stop.sh
. "$MODDIR/stop.sh"
rm -rf /data/system/big_brother_sandbox /data/system/big_brother_sandbox.status \
    /data/system/big_brother_sandbox.new /data/system/big_brother_hook

# An interrupted daemon can leave rules and mounts even after it has stopped.
mediafs_torn_down=false
"$BBD" sandbox-teardown-mediafs && mediafs_torn_down=true
network_removed=false
"$BBD" sandbox-remove-network && network_removed=true
with_recovery_lock stage_uninstall || exit 1
"$network_removed" || exit 1
"$mediafs_torn_down" || exit 1
[ ! -e "$DATA/mediafs" ] || exit 1
rm -rf "$DATA"
# Sandboxed apps keep their files on shared storage.
