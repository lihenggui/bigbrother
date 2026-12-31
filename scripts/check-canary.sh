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

# End-to-end check on a device: installs the canary app, lets it do one of
# everything Big Brother is meant to notice, and compares the daemon's
# records with what was done.
#
#   scripts/check-canary.sh                  the check
#   scripts/check-canary.sh --require-hook   the records of the hook have to
#                                            be there too
#
# Requires adb, a connected device with the module installed and running,
# and the canary built: (cd android && ./gradlew :canary:assembleDebug)
#
# Exits non-zero if a required record is missing or one that is meant to
# be skipped is there.
set -euo pipefail

cd "$(dirname "$0")/.."

PACKAGE=li.mercury.bigbrother.canary
APK=android/canary/build/outputs/apk/debug/canary-debug.apk
# The module in the root manager, or else the one installed with root alone
# (module/direct.sh). Worked out by the device's shell in each command.
# shellcheck disable=SC2016
BBD='$([ -e /data/adb/modules/big_brother/bin/bbd ] && echo /data/adb/modules/big_brother || echo /data/adb/big_brother_direct)/bin/bbd'

# Calls whose counts in a run are checked as well.
LISTEN_CALL="binder:com.android.internal.telephony.ITelephonyRegistry/listenWithEventList"
NETWORK_USE_CALL="binder:android.net.INetworkStatsSession/getSummaryForAllUid"

# What the canary does (android/canary/.../MainActivity.kt), as a piece of
# the record each probe should leave; a trailing quote matches the end of
# the record. Keep the two in step.
REQUIRED=(
    "/proc/cpuinfo"
    # Recorded under the device's real sysfs path if the read is allowed.
    "net/wlan0/address"
    "/storage/emulated/0/Download"
    '"path":"/storage/emulated/0/DCIM","mode":8,'
    "exec:getprop ro.serialno"
    "exec:su"
    "net://127.0.0.1:5555"
    "net://239.255.255.250:1900"
    "netlink:route/"
    "binder:android.content.pm.IPackageManager/getInstalledPackages"
    "binder:android.content.pm.IPackageManager/getPackageInfo#com.android.settings\""
    # Marked as a question about an app that is not installed.
    "binder:android.content.pm.IPackageManager/getPackageInfo#!com.example.absent\""
    "binder:android.content.IClipboard/addPrimaryClipChangedListener"
    "binder:android.content.IClipboard/setPrimaryClip\""
    "binder:android.content.IClipboard/getPrimaryClip"
    "setting:secure/android_id"
    "binder:android.location.ILocationManager/"
    "binder:android.net.wifi.IWifiManager/getConnectionInfo"
    "binder:android.accounts.IAccountManager/"
    "binder:android.app.IActivityManager/getRunningAppProcesses"
    "$LISTEN_CALL"
    "$NETWORK_USE_CALL"
    "binder:android.gui.SensorServer/createSensorEventConnection"
    "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer\""
    "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.gyroscope:fast\""
    "exec:screencap"
    "binder:android.hardware.display.IDisplayManager/createVirtualDisplay"
    "binder:android.media.projection.IMediaProjection/start"
    # By ScreenProbe, the accessibility service the check gives the screen.
    "binder:android.accessibilityservice.IAccessibilityServiceConnection/takeScreenshot"
    # The system's own record of that service's reads, read with the app ops.
    "appop:android:access_accessibility"
)
# The sensors the canary turns on, whether at a high rate, and how long it
# keeps them on (SENSORS_ON_MS): each should leave a session that long.
SENSOR_SESSIONS=(
    "android.sensor.accelerometer false"
    "android.sensor.gyroscope true"
)
SENSORS_ON_S=10
# What the canary does with the screen in this run, as periods: a display of
# its own (OWN_DISPLAY_MS in ScreenProbes.kt), a screen capture and the
# display it captures into (CAPTURE_MS), the screen read by its
# accessibility service, and the capture it may start without being asked,
# still allowed when the records are read.
SCREEN_PERIODS=(
    "display 2"
    "display 5"
    "capture 5"
    "reading any"
    "grant open"
)
# How many times the records are read before one counts as missing: enough
# to take in a reading of the app ops, every 30 s.
QUERY_ATTEMPTS=8
# What the canary also does but must not leave a record of: looking at the
# root of shared storage (mode 8; its isolated process lists it, which is
# recorded) and a blocked name. A name lookup on the device's own network
# and a peer on another network are added once the canary has said which
# addresses it used.
UNRECORDED=(
    '"path":"/storage/emulated/0","mode":8,'
    "net://127.0.0.1:443"
    "net://0.0.0.0:443"
)
OPTIONAL=(
    # The system's own records, read every 30 s.
    "appop:android:read_clipboard"
    "appop:android:write_clipboard"
)
# Recorded only with the LSPosed hook enabled for these providers, and only
# if the system let the query through (it has to be granted the permission).
FROM_THE_HOOK=(
    "content://com.android.contacts/"
    "content://com.android.calendar/"
    "content://sms"
    "content://media/external/images/media"
)
require_hook=no
case "${1:-}" in
"") ;;
--require-hook) require_hook=yes ;;
*)
    echo "error: unknown option $1" >&2
    exit 2
    ;;
esac

# Run a command as root on the device: directly where adb itself is root
# (an emulator after `adb root`), through su otherwise.
as_root() {
    if [[ "$(adb shell id -u | tr -d '\r')" == 0 ]]; then
        adb shell "$*"
    else
        adb shell su -c "'$*'"
    fi
}

source scripts/canary-runner.sh

# The SIM cards are read from a service that only devices with telephony
# have; without it the canary sends no call to record.
SIM_CALL="binder:com.android.internal.telephony.ISub/getActiveSubscriptionInfoList"
if [[ "$(adb shell service check isub | tr -d '\r')" == *": found" ]]; then
    REQUIRED+=("$SIM_CALL")
else
    OPTIONAL+=("$SIM_CALL")
fi

[[ -f "$APK" ]] || {
    echo "error: $APK not found; build it with: (cd android && ./gradlew :canary:assembleDebug)" >&2
    exit 2
}

# Installed afresh, so that its permissions are those granted below and
# nothing a previous run left.
adb uninstall "$PACKAGE" >/dev/null 2>&1 || true
adb install "$APK" >/dev/null
for permission in READ_CONTACTS READ_CALENDAR READ_SMS; do
    adb shell pm grant "$PACKAGE" "android.permission.$permission" 2>/dev/null || true
done
# The periods of this run start from here, on the device's clock.
run_start="$(adb shell date +%s | tr -d '\r')"
# A screen capture Android starts without asking, as nobody is there to
# answer, and the screen given to one of the canary's accessibility
# services; both given back when the check ends.
SCREEN_SERVICE="$PACKAGE/$PACKAGE.ScreenProbe"
accessibility="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
take_screen() {
    if [[ -z "$accessibility" || "$accessibility" == null ]]; then
        adb shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
    else
        adb shell settings put secure enabled_accessibility_services "$accessibility" >/dev/null 2>&1 || true
    fi
}
give_screen_back() {
    adb shell appops set "$PACKAGE" PROJECT_MEDIA default >/dev/null 2>&1 || true
    take_screen
}
trap give_screen_back EXIT
adb shell appops set "$PACKAGE" PROJECT_MEDIA allow
uid="$(adb shell cmd package list packages -U "$PACKAGE" | tr -d '\r' | sed -n 's/.*uid:\([0-9]*\).*/\1/p')"
[[ -n "$uid" ]] || {
    echo "error: could not find the canary's uid" >&2
    exit 2
}

# The daemon watches most service calls only once it has the device's
# transaction codes, which it looks up after it starts (coverage_binder -1
# until then, retried every 30 s): a canary run before would miss them.
for ((i = 0; i < 120; i++)); do
    [[ "$(as_root "$BBD stats")" == *'"coverage_binder":-1'* ]] || break
    sleep 1
done
((i < 120)) || echo "warning: the daemon has not looked up the service calls yet" >&2

echo "coverage reported by the daemon:"
as_root "$BBD stats" | tr ',' '\n' | grep -o '"coverage_[a-z]*":[01]' | sed 's/^/  /' || true

adb shell am force-stop "$PACKAGE"
# Given after the force stop, which takes the accessibility services of the
# package away, and once the service calls are watched: the service takes
# its screenshot when it is given the screen. Android takes them away a
# moment after the force stop returns, and on a busy emulator a service it
# leaves in the setting may still not be bound: the screen is given again,
# and taken and given every 6 seconds to have the service bound anew, until
# the service reports its screenshot.
give_screen() {
    if [[ -z "$accessibility" || "$accessibility" == null ]]; then
        adb shell settings put secure enabled_accessibility_services "$SCREEN_SERVICE"
    else
        adb shell settings put secure enabled_accessibility_services "$accessibility:$SCREEN_SERVICE"
    fi
}
adb logcat -c
for ((i = 0; i < 10; i++)); do
    if [[ "$(adb shell settings get secure enabled_accessibility_services)" != *"$SCREEN_SERVICE"* ]]; then
        give_screen
    elif ((i % 3 == 2)); then
        take_screen
        give_screen
    fi
    sleep 2
    adb logcat -d -s BigBrotherCanary:I | grep -q "screen probe screenshot" && break
done
((i < 10)) || echo "warning: the canary's screen service took no screenshot" >&2
# The records of the calls whose counts are checked, first as they were
# before the canary ran.
counted_history() {
    as_root "$BBD history --uid $uid --path $LISTEN_CALL --path $NETWORK_USE_CALL"
}
history_before="$(counted_history)" || {
    echo "error: could not read the records before the canary ran" >&2
    exit 2
}
adb logcat -c
# The probes start once the canary's window has focus.
launch_and_wait_for_canary 60 || { echo "error: $canary_error" >&2; exit 2; }
# The addresses the canary chose for a device nearby and a peer elsewhere.
canary_address() {
    local address
    address="$(sed -n "/^$1=/{s///p;q}" <<<"$canary_view")"
    if [[ ! "$address" =~ ^[0-9.]+$ ]]; then
        echo "error: the canary found no $2: ${address:-not reported}" >&2
        exit 2
    fi
    printf '%s' "$address"
}
nearby="$(canary_address nearby_address 'private network the device is on')" || exit 2
far="$(canary_address far_address 'private address off the device'"'"'s networks')" || exit 2
REQUIRED+=("net://$nearby:9\"")
UNRECORDED+=("net://$nearby:53\"" "net://$far:9\"")
missing=0
report=""
say() { report+="$*"$'\n'; }

# Whether a record with <text> was last added to since <time>.
recorded_since() {
    local last
    while read -r last; do
        ((last < $2)) || return 0
    done < <(grep -o '{[^{}]*}' <<<"$records" | grep -F -- "$1" | sed -n 's/.*"last_ts":\([0-9]*\).*/\1/p')
    return 1
}

# check <text> <required: yes, no> [<time>]: with a time, a record from
# before it, which another app with the uid may have left, does not count.
check() {
    local want="$1" required="$2" since="${3:-}"
    if grep -qF -- "$want" <<<"$records" && { [[ -z "$since" ]] || recorded_since "$want" "$since"; }; then
        say "  recorded  ${want%[,\"]}"
    elif [[ "$required" == yes ]]; then
        say "  MISSING   ${want%\"}"
        missing=$((missing + 1))
    else
        say "  absent    ${want%\"} (optional)"
        absent=$((absent + 1))
    fi
}

check_unrecorded() {
    local unwanted="$1"
    if grep -qF -- "$unwanted" <<<"$records"; then
        say "  UNWANTED  ${unwanted%[,\"]}"
        missing=$((missing + 1))
    else
        say "  skipped   ${unwanted%[,\"]}"
    fi
}

# How many times a call was recorded since this run started, in history
# $1 (most recent first, so a long history loses only older rows).
recorded_total() {
    local history="$1" call="$2" row ts ok total=0
    while IFS= read -r row; do
        [[ "$row" == *"\"path\":\"$call\""* ]] || continue
        ts="$(sed -n 's/.*"ts":\([0-9]*\).*/\1/p' <<<"$row")"
        ok="$(sed -n 's/.*"ok":\([0-9]*\).*/\1/p' <<<"$row")"
        if [[ -n "$ts" && -n "$ok" ]] && ((ts >= run_start)); then
            total=$((total + ok))
        fi
    done <<<"${history//'},{'/$'}\n{'}"
    echo "$total"
}

# The canary runs once. Besides the cell tower callback it listens for the
# signal, and takes both callbacks back: none of those calls ask for the
# cell towers, so the callback is recorded once, as is its query of network
# use.
check_counted_calls() {
    local call new signal
    signal="$(sed -n '/^signal_listened=/{s///p;q}' <<<"$canary_view")"
    if [[ "$signal" != true ]]; then
        say "  WRONG     the canary could not listen to the signal: ${signal:-not reported}"
        missing=$((missing + 1))
    fi
    for call in "$LISTEN_CALL" "$NETWORK_USE_CALL"; do
        new=$(($(recorded_total "$history" "$call") - $(recorded_total "$history_before" "$call")))
        if ((new == 1)); then
            say "  counted   ${call#binder:} once in this run"
        else
            say "  WRONG     ${call#binder:}: recorded $new time(s) in this run, not once"
            missing=$((missing + 1))
        fi
    done
}

# The latest session of a sensor: ended, at the rate expected, and about as
# long as the canary kept it on (times are to the second).
check_session() {
    local sensor="$1" high="$2" session start end
    # One session per line; the most recent comes first.
    session="$(grep -F "\"sensor\":\"$sensor\"" <<<"${sessions//'},{'/$'}\n{'}" | head -n 1 || true)"
    start="$(sed -n 's/.*"start_ts":\([0-9]*\).*/\1/p' <<<"$session")"
    end="$(sed -n 's/.*"end_ts":\([0-9]*\).*/\1/p' <<<"$session")"
    if [[ -z "$session" ]]; then
        say "  MISSING   session of $sensor"
    elif [[ -z "$end" ]]; then
        say "  OPEN      session of $sensor: not seen turned off"
    elif ! grep -qF "\"high_rate\":$high" <<<"$session"; then
        say "  WRONG     session of $sensor: high rate should be $high"
    elif ((end - start < SENSORS_ON_S - 1 || end - start > SENSORS_ON_S + 2)); then
        say "  WRONG     session of $sensor: on for $((end - start)) s, not $SENSORS_ON_S"
    else
        say "  recorded  session of $sensor, $((end - start)) s, high rate $high"
        return
    fi
    missing=$((missing + 1))
}

# A period of a kind that began in this run: as long as expected give or
# take a second (times are to the second), ended at any length, or "open"
# for one still in force.
check_period() {
    local kind="$1" length="$2" period start end found=""
    # One period per line.
    while IFS= read -r period; do
        [[ "$period" == *"\"kind\":\"$kind\""* ]] || continue
        start="$(sed -n 's/.*"start_ts":\([0-9]*\).*/\1/p' <<<"$period")"
        end="$(sed -n 's/.*"end_ts":\([0-9]*\).*/\1/p' <<<"$period")"
        if [[ -z "$start" ]] || ((start < run_start)); then
            continue
        fi
        found=yes
        if [[ "$length" == open ]]; then
            if [[ -z "$end" ]]; then
                say "  recorded  $kind period, in force"
                return
            fi
        elif [[ -n "$end" ]] &&
            { [[ "$length" == any ]] || ((end - start >= length - 1 && end - start <= length + 1)); }; then
            say "  recorded  $kind period, $((end - start)) s"
            return
        fi
    done <<<"${screen//'},{'/$'}\n{'}"
    if [[ -z "$found" ]]; then
        say "  MISSING   $kind period"
    elif [[ "$length" == open ]]; then
        say "  WRONG     $kind period: ended, should be in force"
    else
        say "  WRONG     $kind period: none ended at $length s"
    fi
    missing=$((missing + 1))
}

# The queries have the daemon write what it holds before they read. Right
# after it starts, what waits for the sensor list to be read is written a
# little later, so a query that misses something is repeated a few times.
for ((attempt = 1; ; attempt++)); do
    records="$(as_root "$BBD files --uid $uid --hours 1 --limit 2000")"
    sessions="$(as_root "$BBD sensors --uid $uid --hours 1" || true)"
    screen="$(as_root "$BBD screen --uid $uid --hours 1" || true)"
    # Nothing of a read that failed is counted: the calls then show as not
    # recorded, and the query is repeated.
    history="$(counted_history)" || history=""
    missing=0
    absent=0
    report=""
    say "records for uid $uid:"
    for want in "${REQUIRED[@]}"; do check "$want" yes; done
    for want in "${OPTIONAL[@]}"; do check "$want" no; done
    for want in "${FROM_THE_HOOK[@]}"; do check "$want" "$require_hook" "$run_start"; done
    for unwanted in "${UNRECORDED[@]}"; do check_unrecorded "$unwanted"; done
    check_counted_calls
    say "sensor sessions:"
    for expected in "${SENSOR_SESSIONS[@]}"; do
        read -r sensor high <<<"$expected"
        check_session "$sensor" "$high"
    done
    say "screen periods:"
    for expected in "${SCREEN_PERIODS[@]}"; do
        read -r kind length <<<"$expected"
        check_period "$kind" "$length"
    done
    ((missing == 0 || attempt == QUERY_ATTEMPTS)) && break
    sleep 5
done
printf '%s' "$report"

# What a green run did not cover, in sight.
echo "$absent optional record(s) absent"
if ((missing > 0)); then
    echo "$missing required record(s) missing or skipped one(s) recorded"
    exit 1
fi
echo "all required records present"
