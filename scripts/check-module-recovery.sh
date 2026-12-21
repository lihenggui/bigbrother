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

# Exercise the root scripts with fake Android commands on a Linux host.
set -euo pipefail
cd "$(dirname "$0")/.."
source_module=${BB_TEST_MODULE:-module}
scratch=$(mktemp -d "$PWD/.module-recovery.XXXXXX")
trap 'rm -rf "$scratch"' EXIT

await() {
    for ((i = 0; i < 400; i++)); do
        if "$@"; then return; fi
        sleep 0.025
    done
    echo "Timed out waiting for $check" >&2
    return 1
}

# $2 is where the module is: in the root manager's directory, unless given.
fixture() {
    export state=$scratch/$1
    module=$state/data/adb/modules/big_brother
    direct=$state/data/adb/big_brother_direct
    launcher=$state/data/adb/service.d/big_brother.sh
    packages=$state/data/system/packages.list
    mod=${2:-$module}
    data=$state/data/adb/big_brother
    hook=$state/data/adb/service.d/big_brother_restore_disabled.sh
    batch=$state/data/adb/big_brother_recovery/disabled
    mkdir -p "$mod/bin" "$data" "$state/bin" "$state/system/bin" "${packages%/*}"
    printf 'com.android.shell 2000 0\nli.mercury.bigbrother 10200 0\n' >"$packages"
    for file in service.sh supervise.sh stop.sh uninstall.sh direct.sh; do
        sed -e "s|/data/|$state/data/|g" \
            -e "s|/system/bin/app_process|$state/system/bin/app_process|g" \
            -e "s|/sys/fs/bpf/|$state/sys/fs/bpf/|g" \
            "$source_module/$file" >"$mod/$file"
    done
    export PATH="$state/bin:$PATH"
    printf '0\n' >"$state/boot"
    printf 'fixture database\n' >"$data/bb.db"
    touch "$mod/helper.apk"
    cat >"$state/bin/getprop" <<'SH'
#!/bin/sh
touch "$state/read-boot"
cat "$state/boot"
SH
    cat >"$state/bin/resetprop" <<'SH'
#!/bin/sh
touch "$state/waiting"
while [ "$(cat "$state/boot")" != 1 ]; do sleep 0.025; done
SH
    cat >"$state/bin/sync" <<'SH'
#!/bin/sh
exit 0
SH
    cat >"$mod/bin/bbd" <<'SH'
#!/bin/sh
case "$1" in
module-stop) echo "$2" >>"$state/stopped" ;;
module-sync)
    shift
    if [ -e "$state/sync-fails" ]; then
        echo "Error: could not sync $1" >&2
        exit 1
    fi
    {
        printf sync
        for path; do printf ':%s' "${path##*/}"; done
        [ ! -e "$state/data/adb/big_brother/boot_pending" ] || printf +marker
        echo
    } >>"$state/events"
    ;;
sandbox-remove-network)
    [ -f "$state/stopped" ] && { [ -f "$state/data/adb/big_brother/sandbox.db" ] || [ -f "$state/data/adb/big_brother/bb.db" ]; } || exit 2
    touch "$state/network-removed"
    ;;
sandbox-teardown-mediafs)
    [ -f "$state/stopped" ] || exit 2
    if [ -e "$state/mediafs-teardown-fails" ]; then
        exit 1
    fi
    rm -rf "$state/data/adb/big_brother/mediafs"
    touch "$state/mediafs-torn-down"
    ;;
sandbox-restore-lines)
    if [ -f "$state/restore-lines" ]; then
        cat "$state/restore-lines"
    else
        echo 'bound com.example.owner aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa restore 10100 android:camera=4'
        echo 'bound com.example.profile bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb restore 1010101 android:camera=4'
    fi
    ;;
sandbox)
    if [ "$2" = disable ] && [ -f "$state/online-release-ok" ]; then
        echo '{"ok":true,"failed":[]}'
        exit 0
    fi
    exit 1
    ;;
run)
    echo run >>"$state/events"
    touch "$state/running"
    ;;
*) exit 1 ;;
esac
SH
    cat >"$state/system/bin/app_process" <<'SH'
#!/bin/sh
[ "$(cat "$state/boot")" = 1 ] || exit 2
read -r bound package token op uid values
[ "$bound" = bound ] && { [ "$op" = restore ] || [ "$op" = undo ]; } &&
    [ "${#token}" -eq 32 ] && [ "$3" = --recover ] && [ -f "$CLASSPATH" ] || exit 2
if [ ! -f "$4" ]; then
    printf '%s\n' "$values" >"$4"
    echo "$uid" >>"$state/writes"
    if [ "$uid" = 1010101 ] && [ -e "$state/defer-profile" ]; then
        touch "$state/deferred"
        exit 1
    fi
fi
echo "restored $uid"
SH
    chmod +x "$mod/bin/bbd" "$state/bin/"* "$state/system/bin/app_process"
}

wait_for_worker_exit() {
    exec {worker_fd}>"$state/data/adb/.big_brother_disabled_worker.lock"
    flock -x -w 10 "$worker_fd"
    exec {worker_fd}>&-
}

restored() {
    [[ -f "$batch/done.10100" && -f "$batch/done.1010101" ]] &&
        [[ ! -e "$batch/uid.10100" && ! -e "$batch/uid.1010101" ]]
}

boot_guard_restores_after_boot() (
    fixture guard
    touch "$data/boot_pending"
    sh "$mod/service.sh"
    [[ -e "$mod/disable" ]]
    check="boot guard recovery to wait for Android"
    await test -f "$state/waiting"
    [[ ! -e "$state/writes" && ! -e "$state/running" ]]
    printf '1\n' >"$state/boot"
    check="boot guard recovery to restore both installations"
    await restored
    wait_for_worker_exit
    [[ ! -e "$data/boot_pending" && ! -e "$state/running" ]]
    [[ $(cat "$data/bb.db") = 'fixture database' ]]
)

events_are() {
    [[ $(tr '\n' ' ' <"$state/events") = "$1" ]]
}

boot_marker_reaches_the_disk() (
    fixture marker
    sh "$mod/service.sh"
    check="daemon to start while Android boots"
    await test -f "$state/running"
    # The marker and its directory are synced before the daemon starts, so
    # that a crash keeps the marker.
    events_are 'sync:boot_pending:big_brother+marker run '
    printf '1\n' >"$state/boot"
    check="boot marker removal to be synced"
    await events_are 'sync:boot_pending:big_brother+marker run sync:big_brother '
    [[ ! -e "$data/boot_pending" ]]
    await grep -q "daemon exited normally" "$data/bbd.log"
)

# A function, so that await counts again at each try.
sync_errors_are() {
    [[ $(grep -c "Error: could not sync" "$data/bbd.log") = "$1" ]]
}

boot_marker_sync_failure_still_starts_the_daemon() (
    fixture sync-failure
    touch "$state/sync-fails"
    sh "$mod/service.sh"
    check="daemon to start although the marker could not be synced"
    await test -f "$state/running"
    sync_errors_are 1
    printf '1\n' >"$state/boot"
    check="boot marker removal although it could not be synced"
    await test ! -e "$data/boot_pending"
    await sync_errors_are 2
    await grep -q "daemon exited normally" "$data/bbd.log"
)

manager_toggle_retries_and_reenables() (
    fixture toggle
    printf '1\n' >"$state/boot"
    sh "$mod/service.sh"
    check="enabled module to register its hook and start"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    [[ -x "$hook" ]]
    rm "$state/running"
    touch "$mod/disable" "$state/defer-profile"
    sh "$hook"
    check="first recovery pass to defer the second installation"
    await test -f "$state/deferred"
    [[ -f "$batch/uid.1010101" && -f "$batch/done.1010101" ]]
    check="retry to finish from its journal"
    await restored
    wait_for_worker_exit
    [[ $(wc -l <"$state/writes") -eq 2 && ! -e "$state/running" ]]

    rm "$state/read-boot"
    sh "$hook"
    check="disabled boot hook to run again"
    await test -f "$state/read-boot"
    wait_for_worker_exit
    [[ $(wc -l <"$state/writes") -eq 2 ]]

    rm "$mod/disable" "$state/defer-profile" "$data/bbd.log"
    sh "$mod/service.sh"
    check="re-enabled module to start from its database"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    [[ ! -e "$batch" && $(cat "$data/bb.db") = 'fixture database' ]]

    touch "$mod/disable"
    sh "$hook"
    check="next disable to restore again"
    await restored
    wait_for_worker_exit
    [[ $(wc -l <"$state/writes") -eq 4 ]]
    sh "$mod/uninstall.sh"
    [[ -f "$state/network-removed" && ! -e "$hook" && ! -e "$data" ]]
    check="uninstall recovery worker to finish"
    await test ! -e "${hook%/*}/big_brother_recover.sh"
)

direct_install_starts_at_boot_until_the_app_is_gone() (
    fixture direct "$scratch/direct/data/adb/big_brother_direct"
    printf '1\n' >"$state/boot"
    mkdir -p "${launcher%/*}"
    touch "$launcher"
    sh "$mod/direct.sh" boot
    check="direct installation to start at boot"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"

    # An update puts the boot script back where it has been deleted.
    rm "$launcher"
    sh "$mod/direct.sh" register
    [[ -x "$launcher" ]] && grep -q "$mod/direct.sh boot" "$launcher"

    # A list without what every device has says nothing about the app.
    rm "$state/running" "$data/bbd.log"
    printf 'com.example 10100 0\n' >"$packages"
    sh "$mod/direct.sh" boot
    check="direct installation to start whatever an implausible package list says"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"

    rm "$state/running"
    printf 'com.android.shell 2000 0\n' >"$packages"
    sh "$mod/direct.sh" boot
    [[ -f "$state/network-removed" && ! -e "$state/running" ]]
    [[ ! -e "$mod" && ! -e "$launcher" && ! -e "$hook" && ! -e "$data" ]]
    check="uninstall recovery worker to finish"
    await test ! -e "${hook%/*}/big_brother_recover.sh"
)

direct_install_restores_when_disabled() (
    fixture direct-disabled "$scratch/direct-disabled/data/adb/big_brother_direct"
    printf '1\n' >"$state/boot"
    sh "$mod/direct.sh" boot
    check="direct installation to register its hook and start"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    [[ -x "$hook" ]]
    rm "$state/running"
    touch "$mod/disable"
    # The hook finds the installation the app made where there is no module.
    sh "$hook"
    check="disabled direct installation to restore"
    await restored
    wait_for_worker_exit
    sh "$mod/direct.sh" boot
    [[ ! -e "$state/running" ]]
)

module_takes_over_from_a_direct_install() (
    fixture takeover
    printf '1\n' >"$state/boot"
    mkdir -p "$direct" "${launcher%/*}"
    touch "$launcher" "$direct/direct.sh"
    sh "$mod/service.sh"
    check="flashed module to start"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    [[ ! -e "$direct" && ! -e "$launcher" ]]
    # The other's daemon first: the two share their pid files.
    [[ $(head -n 1 "$state/stopped") = "$direct" ]]
)

direct_install_yields_to_a_module_at_boot() (
    fixture yield "$scratch/yield/data/adb/big_brother_direct"
    printf '1\n' >"$state/boot"
    mkdir -p "$module/bin"
    touch "$module/bin/bbd"
    sh "$mod/direct.sh" boot
    [[ ! -e "$state/read-boot" && ! -e "$state/stopped" && -d "$mod" ]]
)

sandbox_only_and_journal_only_uninstall_stages_recovery() (
    fixture journal-only
    printf '1\n' >"$state/boot"
    # Remove telemetry bb.db so only sandbox.db remains, simulate online
    # `disable --all` reporting `"failed":[]`, and leave a pending AppOps undo
    # journal from an interrupted enable.
    rm -f "$data/bb.db"
    printf 'sandbox fixture\n' >"$data/sandbox.db"
    touch "$state/online-release-ok"
    printf 'bound com.example.interrupted cccccccccccccccccccccccccccccccc undo 10300 android:camera=4\n' >"$state/restore-lines"
    sh "$mod/uninstall.sh"
    [[ -f "$state/network-removed" && ! -e "$data" ]]
    check="journal-only uninstall recovery to restore uid 10300"
    await test -f "$state/writes"
    await grep -qx '10300' "$state/writes"
    check="uninstall recovery worker to clean up"
    await test ! -e "${hook%/*}/big_brother_recover.sh"
)

legacy_timeout_and_relative_worker_path_still_recover() (
    fixture legacy-timeout
    printf '1\n' >"$state/boot"
    # Simulate an older BusyBox timeout that rejects -k.
    cat >"$state/bin/timeout" <<'SH'
#!/bin/sh
if [ "$1" = -k ]; then
    exit 125
fi
shift
exec "$@"
SH
    chmod +x "$state/bin/timeout"
    sh "$mod/service.sh"
    check="module to register hook before disable"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    touch "$mod/disable"
    # Run the service.d worker via a relative path (./name).
    (cd "${hook%/*}" && sh "./${hook##*/}")
    check="recovery to complete without timeout -k and with relative argv0"
    await restored
    wait_for_worker_exit
)

relative_service_start_keeps_direct_install_intact() (
    fixture relative-direct "$scratch/relative-direct/data/adb/big_brother_direct"
    printf '1\n' >"$state/boot"
    mkdir -p "${launcher%/*}"
    touch "$launcher"
    (cd "$mod" && sh service.sh)
    check="direct installation started via relative path to stay intact and run"
    await test -f "$state/running"
    await grep -q "daemon exited normally" "$data/bbd.log"
    [[ -d "$mod" && -f "$launcher" ]]
)

watchdog_kills_hung_recovery_helper_ignoring_sigterm() (
    fixture hung-helper
    printf '1\n' >"$state/boot"
    cat >"$state/bin/timeout" <<'SH'
#!/bin/sh
exit 125
SH
    cat >"$state/system/bin/app_process" <<'SH'
#!/bin/sh
trap '' TERM
sleep 15
SH
    chmod +x "$state/bin/timeout" "$state/system/bin/app_process"
    pending="$state/data/adb/big_brother_recovery/pending.hung"
    mkdir -p "$pending"
    touch "$pending/helper.apk"
    printf 'bound com.example.hung aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa restore 10100 android:camera=4\n' >"$pending/uid.10100"
    started=$SECONDS
    if BB_RECOVERY_TIMEOUT=1 BB_RECOVERY_KILL=1 sh "$mod/uninstall.sh" --recover; then
        return 1
    fi
    elapsed=$((SECONDS - started))
    [[ "$elapsed" -lt 8 ]]
    [[ -f "$pending/uid.10100" ]]
    exec {lock_fd}>"$state/data/adb/.big_brother_recover.lock"
    flock -nx "$lock_fd"
    exec {lock_fd}>&-
)

same_boot_double_start_does_not_disable_module() (
    fixture same-boot
    sh "$mod/service.sh"
    check="first start during boot to run"
    await test -f "$state/running"
    rm -f "$state/running"
    sh "$mod/service.sh"
    [[ ! -e "$mod/disable" ]]
    check="second start during the same boot to run"
    await test -f "$state/running"
    printf '1\n' >"$state/boot"
    check="boot marker to clear after boot completes"
    await test ! -e "$data/boot_pending"
    await grep -q "daemon exited normally" "$data/bbd.log"
)

sync_version_code_rejects_malformed_duplicates_and_overflow() (
    work="$scratch/version-code"
    mkdir -p "$work"
    fn="$(sed -n '/^read_version_code()/,/^}/p' "$source_module/sync.sh")"
    run_reader() {
        printf '%s' "$1" >"$work/module.prop"
        sh -c "$fn; read_version_code \"\$1\"" _ "$work/module.prop"
    }
    [[ "$(run_reader 'versionCode=39
')" = "39" ]]
    [[ "$(run_reader 'versionCode=2147483647')" = "2147483647" ]]
    if run_reader 'versionCode=39
versionCode=9
' >/dev/null; then return 1; fi
    if run_reader 'versionCode=39
versionCode=
' >/dev/null; then return 1; fi
    if run_reader 'versionCode=2147483648
' >/dev/null; then return 1; fi
    if run_reader 'versionCode=123456789012345678901
' >/dev/null; then return 1; fi
)

upgrade_refreshes_pending_recovery_worker_and_helper() (
    fixture upgrade-recovery
    worker="${hook%/*}/big_brother_recover.sh"
    pending="$state/data/adb/big_brother_recovery/pending.old"
    mkdir -p "${worker%/*}" "$pending" "$batch"
    cat >"$worker" <<'SH'
#!/bin/sh
echo old-worker >>"$state/events"
SH
    chmod 700 "$worker"
    printf 'old-helper\n' >"$pending/helper.apk"
    printf 'old-helper\n' >"$batch/helper.apk"
    printf 'bound com.example.pending aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa restore 10100 android:camera=4\n' >"$pending/uid.10100"
    printf 'android:read_contacts\n' >"$pending/done.10100"
    printf 'bound com.example.disabled bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb restore 10101 android:camera=4\n' >"$batch/uid.10101"
    printf 'new-helper\n' >"$mod/helper.apk"
    cat >"$state/system/bin/app_process" <<'SH'
#!/bin/sh
[ "$(cat "$state/boot")" = 1 ] || exit 2
read -r _ _ _ _ uid _
# Pause on the first request until the caller removes MODDIR to prove
# recovery reads the durable batch APK rather than $MODDIR/helper.apk.
if [ -f "$state/wait-for-mod-removal" ]; then
    touch "$state/helper-started"
    while [ -e "$state/wait-for-mod-removal" ]; do sleep 0.025; done
fi
cat "$CLASSPATH" >"$state/used-helper.$uid"
printf 'restored %s\n' "$uid"
SH
    chmod +x "$state/system/bin/app_process"

    # Installing the updated module refreshes the existing worker and batch APKs.
    sh "$mod/uninstall.sh" --register-disable-hook
    cmp -s "$mod/uninstall.sh" "$worker"
    cmp -s "$mod/helper.apk" "$pending/helper.apk"
    cmp -s "$mod/helper.apk" "$batch/helper.apk"
    [[ "$(cat "$pending/done.10100")" = "android:read_contacts" ]]

    # Promoting a disabled batch with an older APK refreshes it before uninstall,
    # and deleting MODDIR mid-recovery does not break CLASSPATH loading.
    printf 'stale-helper\n' >"$batch/helper.apk"
    printf '1\n' >"$state/boot"
    touch "$state/wait-for-mod-removal"
    sh "$mod/uninstall.sh"
    check="recovery helper to start before module removal"
    await test -f "$state/helper-started"
    rm -rf "$mod" "$state/wait-for-mod-removal"
    check="upgraded worker to recover both batches with the new helper after module removal"
    await test ! -e "$worker"
    [[ "$(cat "$state/used-helper.10100")" = "new-helper" ]]
    [[ "$(cat "$state/used-helper.10101")" = "new-helper" ]]
)

recover_after_boot_refreshes_old_pending_helper_without_prior_hook_registration() (
    fixture recover-after-boot-refresh
    pending="$state/data/adb/big_brother_recovery/pending.old"
    mkdir -p "$pending"
    printf 'old-helper\n' >"$pending/helper.apk"
    printf 'bound com.example.pending aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa restore 10100 android:camera=4\n' >"$pending/uid.10100"
    printf 'new-helper\n' >"$mod/helper.apk"
    printf '1\n' >"$state/boot"
    cat >"$state/system/bin/app_process" <<'SH'
#!/bin/sh
[ "$(cat "$state/boot")" = 1 ] || exit 2
read -r _ _ _ _ uid _
cat "$CLASSPATH" >"$state/used-helper.$uid"
printf 'restored %s\n' "$uid"
SH
    chmod +x "$state/system/bin/app_process"

    # Simulate sync.sh -> service.sh -> uninstall.sh --recover-after-boot directly.
    sh "$mod/uninstall.sh" --recover-after-boot
    [[ ! -d "$pending" ]]
    [[ "$(cat "$state/used-helper.10100")" = "new-helper" ]]
)

worker_preserves_request_when_helper_refresh_fails() (
    fixture worker-refresh-fail
    worker="${hook%/*}/big_brother_recover.sh"
    pending="$state/data/adb/big_brother_recovery/pending.stale"
    mkdir -p "${worker%/*}" "$pending"
    cp "$mod/uninstall.sh" "$worker"
    chmod 700 "$worker"
    printf 'old-helper\n' >"$pending/helper.apk"
    printf 'bound com.example.pending aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa restore 10100 android:camera=4\n' >"$pending/uid.10100"
    printf 'new-helper\n' >"$mod/helper.apk"
    printf '1\n' >"$state/boot"
    cat >"$state/system/bin/app_process" <<'SH'
#!/bin/sh
read -r _ _ _ _ uid _
cat "$CLASSPATH" >"$state/used-helper.$uid"
printf 'restored %s\n' "$uid"
SH
    chmod +x "$state/system/bin/app_process"
    # Make helper.apk unreadable so refresh_batch_helper fails while MODDIR exists.
    chmod 000 "$mod/helper.apk"
    if sh "$mod/uninstall.sh" --recover; then
        chmod 644 "$mod/helper.apk"
        return 1
    fi
    chmod 644 "$mod/helper.apk"
    [[ -f "$pending/uid.10100" ]]
    [[ ! -e "$state/used-helper.10100" ]]

    # Once readable, the standalone worker refreshes the stale batch APK and runs it.
    sh "$worker"
    check="standalone worker to refresh stale batch APK and complete recovery"
    await test ! -e "$worker"
    [[ "$(cat "$state/used-helper.10100")" = "new-helper" ]]
)

uninstall_preserves_data_when_mediafs_teardown_fails() (
    fixture mediafs-teardown-fail
    : >"$data/sandbox.db"
    mkdir -p "$data/mediafs/10100-inst"
    printf 'precious\n' >"$data/mediafs/10100-inst/keep.txt"
    touch "$state/mediafs-teardown-fails"
    if sh "$mod/uninstall.sh"; then
        return 1
    fi
    # Data directory and surviving mount contents must remain untouched on teardown failure.
    [[ -f "$data/mediafs/10100-inst/keep.txt" ]]
    [[ -f "$data/sandbox.db" ]]
)

case "${1:-all}" in
guard)
    boot_guard_restores_after_boot
    boot_marker_reaches_the_disk
    boot_marker_sync_failure_still_starts_the_daemon
    same_boot_double_start_does_not_disable_module
    ;;
toggle) manager_toggle_retries_and_reenables ;;
direct)
    direct_install_starts_at_boot_until_the_app_is_gone
    direct_install_restores_when_disabled
    module_takes_over_from_a_direct_install
    direct_install_yields_to_a_module_at_boot
    ;;
all)
    boot_guard_restores_after_boot
    boot_marker_reaches_the_disk
    boot_marker_sync_failure_still_starts_the_daemon
    same_boot_double_start_does_not_disable_module
    manager_toggle_retries_and_reenables
    direct_install_starts_at_boot_until_the_app_is_gone
    direct_install_restores_when_disabled
    module_takes_over_from_a_direct_install
    direct_install_yields_to_a_module_at_boot
    sandbox_only_and_journal_only_uninstall_stages_recovery
    legacy_timeout_and_relative_worker_path_still_recover
    relative_service_start_keeps_direct_install_intact
    watchdog_kills_hung_recovery_helper_ignoring_sigterm
    sync_version_code_rejects_malformed_duplicates_and_overflow
    upgrade_refreshes_pending_recovery_worker_and_helper
    recover_after_boot_refreshes_old_pending_helper_without_prior_hook_registration
    worker_preserves_request_when_helper_refresh_fails
    uninstall_preserves_data_when_mediafs_teardown_fails
    ;;
*) exit 2 ;;
esac
echo "Module script checks passed"
