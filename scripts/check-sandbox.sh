#!/usr/bin/env bash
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

# End-to-end check of the sandbox on a device: runs the canary app outside
# the sandbox, inside it and outside again, and compares what it reports
# seeing each time with what the sandbox promises.
#
#   scripts/check-sandbox.sh              the check
#   scripts/check-sandbox.sh --stress N   also N cold starts in the sandbox,
#                                         none of which may fail or stay held.
#                                         On a phone, the 95th percentile of
#                                         the time a start is held must be
#                                         under 20 ms; an emulator's is printed
#   scripts/check-sandbox.sh --require-hook
#                                         fails for what cannot be checked
#                                         without the hook, which is skipped
#                                         otherwise
#
# Requires adb, a connected and unlocked device with the module installed
# and running, and the canary built:
#   (cd android && ./gradlew :canary:assembleDebug)
#
# Exits non-zero if a check fails.
set -euo pipefail

cd "$(dirname "$0")/.."

PACKAGE=li.mercury.bigbrother.canary
APK=android/canary/build/outputs/apk/debug/canary-debug.apk
# The module in the root manager, or else the one installed with root alone
# (module/direct.sh). Worked out by the device's shell in each command.
# shellcheck disable=SC2016
BBD='$([ -e /data/adb/modules/big_brother/bin/bbd ] && echo /data/adb/modules/big_brother || echo /data/adb/big_brother_direct)/bin/bbd'
# Put in the real shared storage; a sandboxed app must not find it.
# MARKER in the canary's MainActivity.kt.
MARKER=/data/media/0/Download/bb_sandbox_marker.txt
# A folder of the real shared storage, shared with the app and not, and a
# file beside it. Written through the system's own file system, which would
# not notice what is written beneath it.
FOLDER=Documents/bb_shared
REAL=/mnt/user/0/emulated/0
LIST=/data/system/big_brother_sandbox
# What a new sandbox has in it, and the app's own directories.
SANDBOX_ENTRIES="Alarms Android Audiobooks DCIM Documents Download Movies Music Notifications Pictures Podcasts Recordings Ringtones"
# The 95th percentile a start may be held for on a phone, in microseconds.
MAX_HOLD_US=20000
# Every item of the sandbox (`bbd/src/sandbox/items.rs`), each set to on,
# back to the global settings, or off but for device_ids.
ITEMS="storage cpu_info contacts messages calendar accounts clipboard location camera microphone
body_sensors device_ids installed_apps nearby_devices notification_content screen_content
debug_state root_state bootloader_state accessibility_state"
ALL_ON="" ALL_GLOBAL="" ONLY_IDS=""
for item in $ITEMS; do
    ALL_ON+=" $item=on"
    ALL_GLOBAL+=" $item=global"
    [[ "$item" == device_ids ]] && ONLY_IDS+=" $item=on" || ONLY_IDS+=" $item=off"
done
# The network is left to the app but where it is checked: an app keeps it
# when it is put in the sandbox.
ALL_GLOBAL+=" network=global network_record=global"
ALL_ON+=" network=off network_record=off"
ONLY_IDS+=" network=off network_record=off"
# An address on the internet nothing answers at, and a name nothing has: a
# connection to the one is tried, and the other looked up, whether the
# device has a network or not.
NET_PUBLIC=203.0.113.5
NET_NAME=canary.sandbox-check.example
# Where the canary tries the network: the adb server of the machine this
# runs on, which an emulator reaches at this address. A device that cannot
# connect to it outside the sandbox has the check of the network skipped.
NET_TARGET=10.0.2.2:5037
NO_NETWORK="the device does not reach $NET_TARGET"
NO_FREQUENCY="the kernel does not tell the highest frequency"
# The advertising ID Google Play services gives an app that may not have
# one, or to every app once the user deleted it.
NO_AD_ID=00000000-0000-0000-0000-000000000000

# The app ops each item holds (`Item::ops` in bbd/src/sandbox/items.rs).
declare -A ITEM_OPS=(
    [storage]="android:read_external_storage android:write_external_storage android:manage_external_storage android:access_media_location android:read_media_images android:read_media_video android:read_media_audio android:read_media_visual_user_selected"
    [contacts]="android:read_contacts android:write_contacts"
    [messages]="android:read_sms android:receive_sms android:read_call_log"
    [calendar]="android:read_calendar android:write_calendar"
    [accounts]="android:get_accounts"
    [clipboard]="android:read_clipboard"
    [location]="android:coarse_location android:fine_location android:wifi_scan"
    [camera]="android:camera"
    [microphone]="android:record_audio"
    [body_sensors]="android:body_sensors android:activity_recognition android:read_heart_rate android:read_skin_temperature android:read_oxygen_saturation"
    [device_ids]="android:read_phone_state android:read_phone_numbers"
    [installed_apps]="android:get_usage_stats"
    [nearby_devices]="android:bluetooth_scan android:bluetooth_connect android:nearby_wifi_devices"
)
# The canary is told which ops to report the mode of.
ALL_OPS="$(echo "${ITEM_OPS[*]}" | tr -s ' ' ',')"
# Granted to the canary, so that what it gets is up to the sandbox.
PERMISSIONS="READ_CONTACTS READ_CALENDAR READ_SMS READ_CALL_LOG READ_MEDIA_IMAGES
READ_MEDIA_VIDEO READ_MEDIA_VISUAL_USER_SELECTED ACCESS_FINE_LOCATION
ACCESS_COARSE_LOCATION CAMERA RECORD_AUDIO BODY_SENSORS ACTIVITY_RECOGNITION READ_PHONE_STATE READ_PHONE_NUMBERS
BLUETOOTH_SCAN BLUETOOTH_CONNECT NEARBY_WIFI_DEVICES"
# What the check puts on the device for the canary to find outside the
# sandbox, and takes away again: a contact, a text message, a call and a
# calendar event, all under these names.
TEST_ACCOUNT=bb.check
TEST_NUMBER=5550199
SEED=/data/local/tmp/bb_check_seed.sh

stress=0
require_hook=no
while (($# > 0)); do
    case "$1" in
    --stress)
        stress="${2:?--stress needs a number of starts}"
        shift
        ;;
    --require-hook) require_hook=yes ;;
    *)
        echo "error: unknown option $1" >&2
        exit 2
        ;;
    esac
    shift
done

root_shell=
is_root_shell() {
    if [[ -z "$root_shell" ]]; then
        if [[ "$(adb shell -n id -u | tr -d '\r')" == 0 ]]; then
            root_shell=yes
        else
            root_shell=no
        fi
    fi
    [[ "$root_shell" == yes ]]
}
shell_quote() {
    printf "'%s'" "${1//\'/\'\\\'\'}"
}
as_root() {
    local cmd="$*"
    if is_root_shell; then
        adb shell -n "$cmd"
    else
        adb shell -n "su -c $(shell_quote "$cmd")"
    fi
}
# Variant of as_root that forwards stdin without consuming it on the uid probe.
as_root_stdin() {
    local cmd="$*"
    if is_root_shell; then
        adb shell -T "$cmd"
    else
        adb shell -T "su -c $(shell_quote "$cmd")"
    fi
}
# Run `op` (`cat` or `rm -f`) on a `/data/media/0/<rel>` path passed over stdin
# so paths returned by `bbd` are never interpolated into shell source.
as_root_media_file() {
    local op="$1"
    local rel="$2"
    printf '%s\n' "$rel" | as_root_stdin "IFS= read -r rel && $op -- \"/data/media/0/\$rel\""
}
# Run a command as the shell user, whose test location provider the shell
# may set: Android 13 and 14 refuse it to root (adb root on an emulator).
as_shell() {
    if [[ "$(adb shell id -u | tr -d '\r')" == 0 ]]; then
        adb shell "su 2000 $*"
    else
        adb shell "$*"
    fi
}

[[ -f "$APK" ]] || {
    echo "error: $APK not found; build it with: (cd android && ./gradlew :canary:assembleDebug)" >&2
    exit 2
}

source scripts/canary-runner.sh

failed=0
skipped=0
pass() { echo "  ok      $*"; }
fail() {
    echo "  FAILED  $*"
    failed=$((failed + 1))
}
skip() {
    echo "  skipped $*"
    skipped=$((skipped + 1))
}
# What cannot be checked because the hook, or what it is checked with, is
# not there.
skip_hook() {
    if [[ "$require_hook" == yes ]]; then fail "$*"; else skip "$*"; fi
}
# check <what> <condition...>: the condition is a command.
check() {
    local what="$1"
    shift
    if "$@"; then pass "$what"; else fail "$what"; fi
}

# Start the canary and wait for its report. Sets `view`: the lines
# `<key>=<value>` it reported about what it sees.
run_canary() {
    adb shell am force-stop "$PACKAGE"
    adb logcat -c
    # Each start finds a fresh location from the test provider.
    if [[ "$location" == yes ]]; then
        as_shell cmd location providers set-test-provider-location gps --location 52.52,13.405 --accuracy 5
    fi
    launch_and_wait_for_canary 90 --es ops "$ALL_OPS" --es net "${net:-$NET_TARGET}" --es folder "$FOLDER" || { echo "error: $canary_error" >&2; exit 2; }
    view="$canary_view"
}

# Have the canary ask for a file and pick the marker for it in the system's
# file picker; it keeps the grant (persists it) and reads the file at once.
# Sets `picked`: what it read, or nothing if the marker was not to be found
# in the picker.
pick_marker() {
    local dump bounds i left top right bottom
    adb shell am force-stop "$PACKAGE"
    adb logcat -c
    start_canary --ez pick true || { echo "error: $canary_error" >&2; exit 2; }
    picked=""
    for ((i = 0; i < 10; i++)); do
        sleep 1
        dump="$(adb exec-out uiautomator dump /dev/tty 2>/dev/null || true)"
        bounds="$(grep -o "text=\"${MARKER##*/}\"[^>]*bounds=\"[^\"]*\"" <<<"$dump" |
            grep -o '\[[0-9]*,[0-9]*\]\[[0-9]*,[0-9]*\]' | head -n 1 | tr '[],' '   ')" || true
        [[ -n "$bounds" ]] && break
    done
    [[ -n "$bounds" ]] || return 0
    read -r left top right bottom <<<"$bounds"
    adb shell input tap $(((left + right) / 2)) $(((top + bottom) / 2))
    wait_for_canary_result 10 || { echo "error: $canary_error" >&2; exit 2; }
    picked="$(seen "$canary_view" picked_file)"
}

# The canary's services that have the notifications, and those that have
# the screen, as the system's settings list them.
listening() { as_root "settings get secure enabled_notification_listeners" | tr -d '\r' | tr ':' '\n' | grep "^$PACKAGE/" | sort | tr '\n' ' '; }
seeing() { as_root "settings get secure enabled_accessibility_services" | tr -d '\r' | tr ':' '\n' | grep "^$PACKAGE/" | sort | tr '\n' ' '; }
LISTENER="$PACKAGE/$PACKAGE.NotificationProbe "
SCREEN="$PACKAGE/$PACKAGE.ScreenProbe "

# Whether every process of the canary has its sandbox directory mounted as
# shared storage (the entry of /proc/<pid>/mountinfo for it). One that ended
# since it was listed, as the last start's does, is not looked at. The pid
# that lacks it is left in $unmounted_pid.
has_sandbox() {
    local pid mounts looked=0
    unmounted_pid=
    for pid in $(adb shell pidof "$PACKAGE" | tr -d '\r'); do
        mounts="$(as_root "cat /proc/$pid/mountinfo 2>/dev/null")"
        [[ -n "$mounts" ]] || continue
        looked=$((looked + 1))
        grep -qE " /[^ ]+/$uid-[0-9a-f]{32} /storage/emulated/0 " <<<"$mounts" || {
            unmounted_pid=$pid
            return 1
        }
    done
    ((looked > 0))
}

# has_sandbox, once more after a second when it fails: another process of the
# canary (one of its services) can be listed while it is still being started,
# before the gate has mounted its sandbox. A start the gate missed stays
# without it.
has_sandbox_settled() {
    has_sandbox && return 0
    sleep 1
    has_sandbox && return 0
    echo "  note    pid $unmounted_pid has no sandbox mount"
    return 1
}

# Whether every process of the canary has the file system that shows it photos
# or shared folders mounted as shared storage, or else its sandbox directory.
# Not the latter with `required`.
has_view_mount() {
    local either="(/[^ ]+/$uid-[0-9a-f]{32} /storage/emulated/0 |/ /storage/emulated/0 .* - fuse fuse )"
    [[ "${1:-}" == required ]] && either="/ /storage/emulated/0 .* - fuse fuse "
    local pid mounts looked=0
    unmounted_pid=
    for pid in $(adb shell pidof "$PACKAGE" | tr -d '\r'); do
        mounts="$(as_root "cat /proc/$pid/mountinfo 2>/dev/null")"
        [[ -n "$mounts" ]] || continue
        looked=$((looked + 1))
        grep -qE " $either" <<<"$mounts" || {
            unmounted_pid=$pid
            return 1
        }
    done
    ((looked > 0))
}

has_view_mount_settled() {
    has_view_mount "$@" && return 0
    sleep 1
    has_view_mount "$@" && return 0
    echo "  note    pid $unmounted_pid has no mount for photos or shared folders"
    return 1
}

# Whether the mounts of the canary's processes leave the project unnamed: an
# app can read its own mounts. (The canary's package name has "bigbrother"
# in it, and its own directories are mounted under that name.)
names_nothing() {
    local pid mounts looked=0
    for pid in $(adb shell pidof "$PACKAGE" | tr -d '\r'); do
        mounts="$(as_root "cat /proc/$pid/mountinfo 2>/dev/null")"
        [[ -n "$mounts" ]] || continue
        looked=$((looked + 1))
        grep -qE 'bb_sandbox|big_brother' <<<"$mounts" && return 1
    done
    ((looked > 0))
}

# Whether the first and the last core of a view have the parts given. The
# cores of x86 have none.
has_cores() {
    local parts expected="$2*,$3"
    parts="$(seen "$1" cpu_parts)"
    [[ -n "$(seen "$outside" cpu_parts)" ]] || expected=""
    # shellcheck disable=SC2053 # A pattern.
    [[ "$parts" == $expected ]]
}
# How many of the processes given have the resolver's socket covered
# (something mounted over it), and how many processes that are not the
# canary's do.
covered() {
    local pid n=0
    local -a process_ids
    read -ra process_ids <<<"$1"
    for pid in "${process_ids[@]}"; do
        as_root "grep -q /dev/socket/dnsproxyd /proc/$pid/mountinfo" 2>/dev/null && n=$((n + 1))
    done
    echo "$n"
}
# Whether netd can change its own rules, for IPv4 and for IPv6. They are in
# the table the sandbox's are in, and the kernel takes no change of it from a
# process that may not run a program one of its rules names. The quota is for
# an interface the device does not have. ndc says whether it worked in what it
# prints.
netd_changes_rules() {
    local added removed
    added="$(as_root "ndc bandwidth setiquota bbcheck0 1000000" | tr -d '\r')"
    removed="$(as_root "ndc bandwidth removeiquota bbcheck0" | tr -d '\r')"
    [[ "$added" == "200 "* && "$removed" == "200 "* ]]
}
others_covered() {
    local file pid n=0 own
    own=" $(adb shell pidof "$PACKAGE" | tr -d '\r') "
    for file in $(as_root "grep -l /dev/socket/dnsproxyd /proc/[0-9]*/mountinfo 2>/dev/null" | tr -d '\r'); do
        pid="${file#/proc/}"
        [[ "$own" == *" ${pid%%/*} "* ]] || n=$((n + 1))
    done
    echo "$n"
}

# The value the canary reported for a key, in a report.
# (sed stops at the first; a reader that stops early in a pipeline would
# end the writer with SIGPIPE, which pipefail makes a failure.)
seen() { sed -n "/^$2=/{s///p;q}" <<<"$1"; }
# The mode (0 allowed, 1 ignored, ...) the canary found app op $2 in, in
# report $1; "none" for an op this Android version does not have.
op_mode() { seen "$1" ops | tr ',' '\n' | sed -n "s/^$2=//p"; }
# The ops given that the system does not hold ignored, asked from outside:
# the hook answers the app's own checks as its permissions say.
not_ignored() {
    adb shell "for op in $*; do echo \"\$op \$(appops get --uid $PACKAGE \$op 2>&1 | tr '\\n' ' ')\"; done" </dev/null | tr -d '\r' |
        awk '!/(Uid|Default) mode: ([A-Z_]*: )?ignore/ && !/Unknown operation/ { sub(/^android:/, "", $1); printf " %s", $1 }
            END { if (!NR) printf " unread" }'
}
held() { [[ -z "$(not_ignored "$1")" ]]; }
# As not_ignored, for the ops of the items given.
ops_not_held() {
    local item
    local -a ops=()
    for item in "$@"; do
        # wifi_scan has no mode of its own: it follows coarse_location.
        for op in ${ITEM_OPS[$item]}; do [[ "$op" == android:wifi_scan ]] || ops+=("$op"); done
    done
    not_ignored "${ops[@]}"
}
# The ops of the items given after two reports whose modes differ between them.
ops_changed() {
    local report="$1" base="$2" item op out=""
    shift 2
    for item in "$@"; do
        for op in ${ITEM_OPS[$item]}; do
            [[ "$(op_mode "$report" "$op")" == "$(op_mode "$base" "$op")" ]] || out+=" ${op#android:}"
        done
    done
    echo "$out"
}

# The first value of a field in the status (awk reads to the end; see seen).
status_field() { grep -o "\"$1\":[a-z0-9]*" <<<"$status" | awk -F: 'NR == 1 { print $2 }'; }
# With --require-hook, <what>: every hook in the status works.
check_hooks() {
    local hooks idle
    [[ "$require_hook" == yes ]] || return 0
    hooks="$(grep -o '"[a-z_]*_hook":"[a-z_]*"' <<<"$status" | tr -d '"' || true)"
    idle="$(grep -v ':working$' <<<"${hooks:-none reported}" | tr '\n' ' ' || true)"
    check "$1${idle:+ (not: $idle)}" [ -z "$idle" ]
}

# check_if <yes|no> <why not> <what> <condition...>: a check that needs what
# the device may not allow, such as a provider that keeps a test record;
# skipped, saying why, where it does not.
check_if() {
    local able="$1" why="$2"
    shift 2
    if [[ "$able" == yes ]]; then check "$@"; else skip "$1: $why"; fi
}
NOT_KEPT="the provider did not keep the test record"

# Leave the device as it was, whatever happens: in place before anything
# on it changes.
mock_location="$(adb shell appops get com.android.shell android:mock_location | tr -d '\r' | sed -n 's/.*: \([a-z]*\).*/\1/p')"
accessibility="$(as_root "settings get secure enabled_accessibility_services" | tr -d '\r')"
cleanup() {
    as_root "$BBD sandbox set $PACKAGE$ALL_GLOBAL" >/dev/null 2>&1 || true
    as_root "$BBD sandbox disable $PACKAGE" >/dev/null 2>&1 || true
    as_root "rm -rf $MARKER $REAL/$FOLDER $REAL/Documents/bb_beside.txt /data/local/tmp/bb_located.jpg" || true
    # Or the media library would go on listing the photos.
    as_root "content call --uri content://media/ --method scan_file --arg /storage/emulated/0/$FOLDER" >/dev/null || true
    if [[ -n "${canary_exported_rel:-}" ]]; then
        as_root_media_file "rm -f" "$canary_exported_rel" || true
        as_root "rmdir '/data/media/0/Download/BigBrother/$PACKAGE/Download' '/data/media/0/Download/BigBrother/$PACKAGE' '/data/media/0/Download/BigBrother'" 2>/dev/null || true
    fi
    adb shell "cat > $SEED" <<EOF || true
content delete --uri "content://com.android.contacts/raw_contacts?caller_is_syncadapter=true" --where "account_type='$TEST_ACCOUNT'"
content delete --uri content://sms --where "address='$TEST_NUMBER'"
content delete --uri content://call_log/calls --where "number='$TEST_NUMBER'"
content delete --uri "content://com.android.calendar/calendars?caller_is_syncadapter=true&account_name=$TEST_ACCOUNT&account_type=LOCAL" --where "account_name='$TEST_ACCOUNT'"
EOF
    as_root "sh $SEED; rm -f $SEED" >/dev/null 2>&1 || true
    adb shell cmd notification disallow_listener "$PACKAGE/$PACKAGE.NotificationProbe" >/dev/null 2>&1 || true
    if [[ "$accessibility" == null ]]; then
        as_root "settings delete secure enabled_accessibility_services" >/dev/null 2>&1 || true
    else
        as_root "settings put secure enabled_accessibility_services $(shell_quote "$accessibility")" >/dev/null 2>&1 || true
    fi
    as_shell cmd location providers remove-test-provider gps >/dev/null 2>&1 || true
    adb shell appops set com.android.shell android:mock_location "${mock_location:-default}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# Installed afresh, so that its permissions are those granted below and
# nothing a previous run left.
adb uninstall "$PACKAGE" >/dev/null 2>&1 || true
adb install "$APK" >/dev/null
for permission in $PERMISSIONS; do
    adb shell pm grant "$PACKAGE" "android.permission.$permission" 2>/dev/null || true
done
# All files access, so that outside the sandbox the marker can be read: the
# check is that the sandbox takes it away, not that the system refuses it.
adb shell appops set "$PACKAGE" MANAGE_EXTERNAL_STORAGE allow
as_root "echo real > $MARKER && chown media_rw:media_rw $MARKER"
# A location to be had, from a test provider the shell may set.
adb shell appops set com.android.shell android:mock_location allow
as_shell cmd location providers add-test-provider gps >/dev/null 2>&1 || true
location=no
# The answer is kept as the reason the location checks are skipped.
if no_location="$(as_shell cmd location providers set-test-provider-enabled gps true 2>&1)"; then
    location=yes
fi
no_location="$(tr -d '\r' <<<"$no_location" | sed -n '1{p;q}')"
NO_LOCATION="no test location provider${no_location:+ ($no_location)}"
# The test records, written as root through the providers (the script is
# pushed rather than quoted through su).
adb shell "cat > $SEED" <<EOF
content insert --uri content://com.android.contacts/raw_contacts --bind account_type:s:$TEST_ACCOUNT --bind account_name:s:$TEST_ACCOUNT
raw=\$(content query --uri content://com.android.contacts/raw_contacts --projection _id --where "account_type='$TEST_ACCOUNT'" | grep -o '_id=[0-9]*' | tail -n 1 | cut -d= -f2)
content insert --uri content://com.android.contacts/data --bind raw_contact_id:i:\$raw --bind mimetype:s:vnd.android.cursor.item/name --bind data1:s:Canary
content insert --uri content://sms/inbox --bind address:s:$TEST_NUMBER --bind body:s:canary --bind read:i:1
# Android 17 marks messages written this way restricted, hidden from apps
# other than the default SMS app; earlier versions have no such column, and
# there the update fails without changing anything.
content update --uri content://sms --bind restricted:i:0 --where "address='$TEST_NUMBER'" 2>/dev/null
content insert --uri content://call_log/calls --bind number:s:$TEST_NUMBER --bind type:i:1 --bind duration:i:1 --bind date:l:\$(date +%s)000
cal="content://com.android.calendar/calendars?caller_is_syncadapter=true&account_name=$TEST_ACCOUNT&account_type=LOCAL"
content insert --uri "\$cal" --bind account_name:s:$TEST_ACCOUNT --bind account_type:s:LOCAL --bind name:s:$TEST_ACCOUNT --bind calendar_displayName:s:$TEST_ACCOUNT --bind calendar_access_level:i:700 --bind ownerAccount:s:$TEST_ACCOUNT --bind visible:i:1 --bind sync_events:i:1
id=\$(content query --uri content://com.android.calendar/calendars --projection _id --where "account_name='$TEST_ACCOUNT'" | grep -o '_id=[0-9]*' | tail -n 1 | cut -d= -f2)
content insert --uri content://com.android.calendar/events --bind calendar_id:i:\$id --bind title:s:canary --bind dtstart:l:\$(date +%s)000 --bind dtend:l:\$(date +%s)000 --bind eventTimezone:s:UTC
echo "kept contacts \$(content query --uri content://com.android.contacts/raw_contacts --projection _id --where "account_type='$TEST_ACCOUNT'" | grep -c '_id=')"
echo "kept sms \$(content query --uri content://sms --projection _id --where "address='$TEST_NUMBER'" | grep -c '_id=')"
echo "kept call_log \$(content query --uri content://call_log/calls --projection _id --where "number='$TEST_NUMBER'" | grep -c '_id=')"
echo "kept calendar \$(content query --uri content://com.android.calendar/events --projection _id --where "calendar_id=\$id" | grep -c '_id=')"
EOF
# Some providers drop an insert without an error (the SMS provider of some
# images, whoever asks): what each kept is read back, keyed by what the
# canary reports the count of.
# A seed that did not run, or did not report on every kind, is an error.
kept="$(as_root "sh $SEED" | tr -d '\r' | sed -n 's/^kept \([a-z_]*\) \([0-9]*\)$/\1 \2/p')" || {
    echo "error: the test records could not be written" >&2
    exit 2
}
declare -A seeded=([contacts]=no [sms]=no [call_log]=no [calendar]=no)
reported=0
while read -r kind count; do
    [[ -n "$kind" && -n "${seeded[$kind]+set}" ]] || continue
    reported=$((reported + 1))
    if ((count > 0)); then seeded[$kind]=yes; fi
done <<<"$kept"
((reported == ${#seeded[@]})) || {
    echo "error: the seed reported on $reported of ${#seeded[@]} kinds of test record" >&2
    exit 2
}

# The access to the notifications, given to the canary's listener as the
# user gives it in the system's settings. (The screen is checked at the
# end: the system takes it from an app's services whenever the app is
# force-stopped, as each start of the canary here does.)
adb shell cmd notification allow_listener "$PACKAGE/$PACKAGE.NotificationProbe"
# An accessibility service of another app: the system's menu, if it has one.
available="$(adb shell cmd package query-services --components -a android.accessibilityservice.AccessibilityService | tr -d '\r')"
menu="$(grep -xF com.android.systemui.accessibility.accessibilitymenu/.AccessibilityMenuService <<<"$available" || true)"
if [[ -n "$menu" ]]; then
    [[ "$accessibility" == null || -z "$accessibility" ]] && services="$menu" || services="$accessibility:$menu"
    as_root "settings put secure enabled_accessibility_services $(shell_quote "$services")"
fi

as_root "$BBD sandbox disable $PACKAGE" >/dev/null

echo "outside the sandbox:"
run_canary
outside="$view"
for kind in contacts sms call_log calendar; do
    check_if "${seeded[$kind]}" "$NOT_KEPT" "the test record of $kind is seen ($(seen "$outside" "$kind"))" \
        [ "$(seen "$outside" "$kind")" -gt 0 ]
done
check_if "$location" "$NO_LOCATION" "a location is had ($(seen "$outside" location))" grep -q '^accuracy:' <<<"$(seen "$outside" location)"
check "the real storage is visible" [ "$(seen "$outside" marker)" = real ]
check "the chip is named in /proc/cpuinfo" [ "$(seen "$outside" cpu_named)" = true ]
frequency=yes; [[ "$(seen "$outside" cpu_top_frequency)" =~ ^[0-9]+$ ]] || frequency=no
check "the notifications are given to the listener ($(listening))" [ "$(listening)" = "$LISTENER" ]
check "USB debugging can be told ($(seen "$outside" debugging))" grep -q 'init.svc.adbd' <<<"$(seen "$outside" debugging)"
tr ',' '\n' <<<"$(seen "$outside" debugging)" | grep -qx port || skip "the port of adbd: it listens on none"
if [[ -n "$menu" ]]; then
    check "an accessibility service is seen ($(seen "$outside" accessibility))" grep -qF "${menu%%/*}/" <<<"$(seen "$outside" accessibility)"
fi
rooted=no unlocked=no
[[ -n "$(seen "$outside" root_mounts)" ]] && rooted=yes
[[ -n "$(seen "$outside" unlocked)" ]] && unlocked=yes
pick_marker
if [[ -n "$picked" ]]; then
    run_canary
    outside="$view"
    check "a file picked through the system can be read again ($(seen "$outside" granted_file))" \
        [ "$(seen "$outside" granted_file)" = real ]
else
    skip_hook "picked files: the marker was not found in the file picker"
fi
# Without Google Play services, or with the ID deleted, there is none to
# withhold. Read from the run the app in the sandbox is compared with.
ad_id=no
[[ "$(seen "$outside" ad_id)" =~ ^[0-9a-f-]{36}$ && "$(seen "$outside" ad_id)" != "$NO_AD_ID" ]] && ad_id=yes
NO_REAL_AD_ID="Google Play services gives no advertising ID ($(seen "$outside" ad_id))"
ad_services=no
[[ "$(seen "$outside" ad_services)" == bound ]] && ad_services=yes
NO_AD_SERVICES="Android's advertising ID service cannot be bound ($(seen "$outside" ad_services))"
if [[ "$require_hook" == yes ]]; then
    check "there is an advertising ID to withhold ($(seen "$outside" ad_id))" [ "$ad_id" = yes ]
    check "Android's advertising ID service can be bound ($(seen "$outside" ad_services))" [ "$ad_services" = yes ]
fi

echo "enabling the sandbox:"
enabled="$(as_root "$BBD sandbox enable $PACKAGE --json")"
uid="$(grep -o '"uid":[0-9]*' <<<"$enabled" | cut -d: -f2)"
check "the daemon took the app in (uid ${uid:-?})" [ -n "$uid" ]
# Every item on, whatever the global settings of this device say.
as_root "$BBD sandbox set $PACKAGE$ALL_ON" >/dev/null
status="$(as_root "$BBD sandbox status --json")"
echo "  status  $status"
check "the gate is in place" [ "$(status_field gate)" = true ]
check "app ops are kept" [ "$(status_field appops)" = true ]
unfit="$(grep -o '"[a-z_]*_hook":"incompatible"' <<<"$status" | cut -d'"' -f2 | tr '\n' ' ' || true)"
check "no hook is incompatible with this system (${unfit:-none})" [ -z "$unfit" ]
check_hooks "every hook works"

echo "in the sandbox:"
run_canary
inside="$view"
check "the process has the sandbox mounted over shared storage" has_sandbox_settled
check "no mount names the project" names_nothing

# Layers 1 and 2: storage and kernel information.
unexpected=""
for entry in $(seen "$inside" storage | tr ',' ' '); do
    [[ " $SANDBOX_ENTRIES " == *" $entry "* ]] || unexpected+=" $entry"
done
check "shared storage holds only what a new sandbox has${unexpected:+ (also:$unexpected)}" [ -z "$unexpected" ]
check "the real storage is out of reach ($(seen "$inside" marker))" \
    grep -q '^refused' <<<"$(seen "$inside" marker)"
check "nor is it reachable another way ($(seen "$inside" other_ways))" [ -z "$(seen "$inside" other_ways)" ]
check "the app can write to shared storage" [ "$(seen "$inside" write)" = written ]
check "the app can write to its own external directory" [ "$(seen "$inside" own_dir)" = written ]
storage_list="$(as_root "$BBD sandbox storage list $PACKAGE --json" | tr -d '\r')"
check "isolated storage lists the file the app wrote" \
    grep -q '"path":"Download/bb_canary.txt"' <<<"$storage_list"
check "isolated storage excludes Android private files" \
    [ "${storage_list#*Android/}" = "$storage_list" ]
storage_summary="$(as_root "$BBD sandbox storage summary --user 0 --json" | tr -d '\r')"
check "isolated storage summary includes the app" \
    grep -q "\"package\":\"$PACKAGE\"" <<<"$storage_summary"
storage_export="$(as_root "$BBD sandbox storage export $PACKAGE --path Download/bb_canary.txt --move --json" | tr -d '\r')"
exported_rel="$(sed -n 's/.*"exported_paths":\["\/storage\/emulated\/0\/\([^"]*\)".*/\1/p' <<<"$storage_export")"
if [[ "$exported_rel" =~ ^Download/BigBrother/${PACKAGE//./\\.}/Download/bb_canary(\ \([0-9]+\))?\.txt$ ]]; then
    canary_exported_rel="$exported_rel"
else
    canary_exported_rel=""
fi
check "isolated storage exports the file to shared storage" \
    [ -n "$canary_exported_rel" -a "$(as_root_media_file "cat" "$canary_exported_rel" 2>/dev/null | tr -d '\r')" = written ]
check "export --move reports one exported and removed file" \
    grep -q '"exported":1,"removed":1' <<<"$storage_export"
storage_after="$(as_root "$BBD sandbox storage list $PACKAGE --json" | tr -d '\r')"
check "export --move removes the file from isolated storage" \
    grep -q '"files":\[\]' <<<"$storage_after"
# Apps may not list /storage itself on most devices; where they may, other
# volumes (an SD card) are not to be among what is listed.
volumes="$(seen "$inside" volumes)"
check "no other storage volume is listed ($volumes)" \
    [ "$volumes" = null -o "$volumes" = "emulated,self" ]
check "the chip is not named in /proc/cpuinfo" [ "$(seen "$inside" cpu_named)" = false ]
check "its first core is a slow one of the Snapdragon 835 ($(seen "$inside" cpu_parts))" has_cores "$inside" 0x801 0x800
check "the ID registers say the same ($(seen "$inside" cpu_registers))" \
    [ "$(seen "$inside" cpu_registers | sed 's/0x0000000051af//g')" = "$(seen "$inside" cpu_parts | sed 's/0x801/8014/g; s/0x800/8001/g')" ]
check "and so do the system properties ($(seen "$inside" soc))" [ "$(seen "$inside" soc)" = "QTI MSM8998" ]
check_if "$frequency" "$NO_FREQUENCY" "the highest frequency is that of the chip ($(seen "$inside" cpu_top_frequency))" \
    [ "$(seen "$inside" cpu_top_frequency)" = 2457600 ]
# The processes of the app under uids of their own, which the gate does not
# hold: the system gives them no storage.
check "an isolated process finds no storage ($(seen "$inside" isolated_storage))" \
    [ "$(seen "$inside" isolated_storage)" = null ]
check "nor the real files ($(seen "$inside" isolated_marker))" \
    grep -q '^refused' <<<"$(seen "$inside" isolated_marker)"
check "nor the Android ID ($(seen "$inside" isolated_android_id))" \
    grep -q '^refused' <<<"$(seen "$inside" isolated_android_id)"
check "the processors are all there ($(seen "$inside" cpu_count))" \
    [ "$(seen "$inside" cpu_count)" = "$(seen "$outside" cpu_count)" ]
check "the memory is reported as it is ($(seen "$inside" mem_total_kb) kB)" \
    [ "$(seen "$inside" mem_total_kb)" = "$(seen "$outside" mem_total_kb)" ]

# Layer 3: personal data.
check_if "${seeded[contacts]}" "$NOT_KEPT" "no contacts ($(seen "$outside" contacts) outside)" [ "$(seen "$inside" contacts)" = 0 ]
if grep -q '"clipboard_hook":"working"' <<<"$status"; then
    # The canary copies the clip itself.
    check "the app reads the clip it copied" [ "$(seen "$inside" clipboard)" = 1 ]
else
    check "no clipboard ($(seen "$outside" clipboard) outside)" [ "$(seen "$inside" clipboard)" = 0 ]
fi
check "no images ($(seen "$outside" images) outside)" [ "$(seen "$inside" images)" = 0 ]
check_if "${seeded[sms]}" "$NOT_KEPT" "no messages ($(seen "$outside" sms) outside)" [ "$(seen "$inside" sms)" = 0 ]
check_if "${seeded[call_log]}" "$NOT_KEPT" "no call log ($(seen "$outside" call_log) outside)" [ "$(seen "$inside" call_log)" = 0 ]
check_if "${seeded[calendar]}" "$NOT_KEPT" "no calendar ($(seen "$outside" calendar) outside)" [ "$(seen "$inside" calendar)" = 0 ]
check "no accounts ($(seen "$outside" accounts) outside)" [ "$(seen "$inside" accounts)" = 0 ]
check_if "$location" "$NO_LOCATION" "no location ($(seen "$inside" location))" [ "$(seen "$inside" location)" = none ]
check "no service of the app has the notifications ($(listening))" [ -z "$(listening)" ]
not_held="$(ops_not_held "${!ITEM_OPS[@]}")"
check "every item's app ops are ignored${not_held:+ (not:$not_held)}" [ -z "$not_held" ]
if grep -q '"self_ops_hook":"not_loaded"' <<<"$status"; then
    skip_hook "the app's own op checks: the hook is not loaded"
else
    check "the app finds the ops of its permissions allowed" \
        [ "$(op_mode "$inside" android:read_contacts)$(op_mode "$inside" android:camera)$(op_mode "$inside" android:coarse_location)" = 000 ]
fi

# Files picked through the system, which needs the LSPosed hook.
if [[ -z "$picked" ]]; then
    skip_hook "picked files: none was picked"
elif [[ "$(status_field uri_grants)" == true ]]; then
    check "a file picked before is out of reach ($(seen "$inside" granted_file))" \
        grep -q '^refused' <<<"$(seen "$inside" granted_file)"
    pick_marker
    check "a file picked now is open to the app ($picked)" [ "$picked" = real ]
else
    skip_hook "picked files: the hook is not in place"
fi

# Layer 4: identity, which needs the LSPosed hook.
if [[ "$(status_field android_id)" == true ]]; then
    want="$(as_root "cat $LIST" | tr -d '\r' | sed -n "s/^$uid //p")"
    check "the Android ID is the sandbox's ($want)" [ "$(seen "$inside" android_id)" = "$want" ]
    check "and so it is when queried" [ "$(seen "$inside" android_id_query)" = "$want" ]
    check "it is not the real one" [ "$want" != "$(seen "$outside" android_id)" ]
else
    skip_hook "the Android ID: the hook is not in place"
fi
# Play services asks the permission manager whether an app that targets
# Android 13 or later, as the canary does, holds the advertising ID's
# permission.
if [[ "$(status_field permissions)" == true ]]; then
    check_if "$ad_id" "$NO_REAL_AD_ID" "the advertising ID is withheld ($(seen "$inside" ad_id))" \
        [ "$(seen "$inside" ad_id)" = "$NO_AD_ID" ]
else
    skip_hook "the advertising ID: the hook is not in place"
fi
if [[ "$(status_field ad_id)" == true ]]; then
    check_if "$ad_services" "$NO_AD_SERVICES" "Android's advertising ID service is not found ($(seen "$inside" ad_services))" \
        [ "$(seen "$inside" ad_services)" = not_bound ]
else
    skip_hook "Android's advertising ID service: the hook is not in place"
fi
if [[ "$(status_field app_list)" == true ]]; then
    check "no other installed app is visible ($(seen "$inside" apps))" \
        [ "$(seen "$inside" apps)" = "$PACKAGE" ]
    check "the system's packages are all visible ($(seen "$inside" system_apps))" \
        [ "$(seen "$inside" system_apps)" = "$(seen "$outside" system_apps)" ]
else
    skip_hook "the app list: the hook is not in place"
fi

# USB debugging is on, as this check runs over it. The hook hides it in the
# settings and the broadcast, and the mounts everywhere else.
debugging="$(seen "$inside" debugging)"
if grep -q '"usb_state_hook":"working"' <<<"$status"; then
    check "USB debugging cannot be told${debugging:+ ($debugging)}" [ -z "$debugging" ]
else
    debugging="$(tr ',' '\n' <<<"$debugging" | grep -E 'init[.]|sys[.]usb|service[.]|^socket|^port' | tr '\n' ' ' || true)"
    check "USB debugging cannot be told from properties, sockets and ports${debugging:+ ($debugging)}" [ -z "$debugging" ]
    skip_hook "the settings and broadcast of USB debugging: the hook is not in place"
fi
check_if "$rooted" "no root manager has mounts for apps" "no mount of a root manager is seen ($(seen "$inside" root_mounts))" \
    [ -z "$(seen "$inside" root_mounts)" ]
check_if "$unlocked" "the bootloader is not unlocked" "the bootloader is shown as locked ($(seen "$inside" unlocked))" \
    [ -z "$(seen "$inside" unlocked)" ]
hidden="debug_state root_state bootloader_state"
# Without the hook the settings still tell of USB debugging, as skipped above.
known_missing=usb_state_hook
if grep -q '"usb_state_hook":"working"' <<<"$status"; then known_missing=; fi
if [[ -z "$menu" ]]; then
    skip "accessibility services: the system has no menu to turn on"
elif grep -q '"accessibility_hook":"working"' <<<"$status"; then
    check "no accessibility service is seen ($(seen "$inside" accessibility))" [ -z "$(seen "$inside" accessibility)" ]
    hidden+=" accessibility_state"
else
    skip_hook "accessibility services: the hook is not in place"
fi
listed="$(as_root "$BBD sandbox list --json")"
# The line of the test app, after putting each app on a line of its own.
listed="${listed//'{"appops_checking"'/$'\n{"appops_checking"'}"
listed="$(grep '"enabled":true' <<<"$listed" | grep "\"package\":\"$PACKAGE\"" || true)"
check "the test app is listed" [ -n "$listed" ]
for item in $hidden; do
    # The first name is that of the item.
    not_in_effect="$(grep -o "\"$item\":\[[^]]*\]" <<<"$listed" | grep -o '"[a-z_]*"' | tail -n +2 |
        grep -vxF "\"$known_missing\"" | tr '\n' ' ' || true)"
    check "$item is reported as in effect${not_in_effect:+ ($not_in_effect)}" [ -z "$not_in_effect" ]
done
check "names can still be looked up ($(seen "$inside" resolver))" [ "$(seen "$inside" resolver)" = "$(seen "$outside" resolver)" ]
check "USB debugging stays on for the system" \
    [ "$(adb shell getprop init.svc.adbd | tr -d '\r')$(as_root "settings get global adb_enabled" | tr -d '\r')" = running1 ]

if ((stress > 0)); then
    echo "$stress cold starts in the sandbox:"
    unsandboxed=0
    for ((i = 0; i < stress; i++)); do
        adb shell am force-stop "$PACKAGE"
        adb shell am start -W -n "$PACKAGE/.MainActivity" >/dev/null
        has_sandbox_settled || unsandboxed=$((unsandboxed + 1))
    done
    status="$(as_root "$BBD sandbox status --json")"
    echo "  status  $status"
    check "every start got its sandbox" [ "$unsandboxed" = 0 ]
    check "no start failed" [ "$(status_field failed)" = 0 ]
    hold_us="$(status_field hold_p95_us)"
    # On an emulator this measures how busy the host is.
    if [[ "$(adb shell getprop ro.boot.qemu | tr -d '\r')" == 1 ]]; then
        echo "  starts were held for $hold_us us at the 95th percentile"
    else
        check "starts were held for under $((MAX_HOLD_US / 1000)) ms ($hold_us us)" \
            [ "$hold_us" -lt "$MAX_HOLD_US" ]
    fi
    # State T in /proc/<pid>/stat: stopped and never let go.
    # grep finds none, and says so with its status, when all is well.
    held="$( (as_root "grep -l \"^[0-9]* (.*) T \" /proc/[0-9]*/stat 2>/dev/null" || true) | wc -l)"
    check "no process was left held" [ "$held" = 0 ]
fi

# One item on and the rest off: only the Android ID changes, and nothing is
# mounted, so restarting the daemon leaves the app running.
if [[ "$(status_field android_id)" == true ]]; then
    echo "with only device_ids on:"
    as_root "$BBD sandbox set $PACKAGE$ONLY_IDS" >/dev/null
    run_canary
    only_id="$view"
    check "the real storage is visible" [ "$(seen "$only_id" marker)" = real ]
    check "the chip is named" [ "$(seen "$only_id" cpu_named)" = true ]
    check_if "${seeded[contacts]}" "$NOT_KEPT" "the contacts are as outside ($(seen "$only_id" contacts))" \
        [ "$(seen "$only_id" contacts)" = "$(seen "$outside" contacts)" ]
    check "the installed apps are as outside" [ "$(seen "$only_id" apps)" = "$(seen "$outside" apps)" ]
    check_if "$location" "$NO_LOCATION" "the location is as outside ($(seen "$only_id" location))" \
        [ "$(seen "$only_id" location)" = "$(seen "$outside" location)" ]
    not_held="$(ops_not_held device_ids)"
    others=()
    for item in "${!ITEM_OPS[@]}"; do [[ "$item" == device_ids ]] || others+=("$item"); done
    changed="$(ops_changed "$only_id" "$outside" "${others[@]}")"
    check "only device_ids' app ops are ignored${not_held:+ (not held:$not_held)}${changed:+ (changed:$changed)}" \
        [ -z "$not_held$changed" ]
    check "the Android ID is the sandbox's" [ "$(seen "$only_id" android_id)" = "$want" ]
    if [[ "$(status_field permissions)" == true ]]; then
        check_if "$ad_id" "$NO_REAL_AD_ID" "the advertising ID is withheld" [ "$(seen "$only_id" ad_id)" = "$NO_AD_ID" ]
    fi
    pids="$(adb shell pidof "$PACKAGE" | tr -d '\r')"
    as_root "kill -9 \$(pidof bbd)"
    for _ in $(seq 1 30); do
        as_root "$BBD sandbox status" >/dev/null 2>&1 && break
        sleep 1
    done
    sleep 2
    check "the app keeps running when the daemon restarts" [ "$(adb shell pidof "$PACKAGE" | tr -d '\r')" = "$pids" ]
    as_root "$BBD sandbox set $PACKAGE$ALL_ON" >/dev/null
else
    skip_hook "only device_ids on: the hook is not in place"
fi

# Location made coarse takes the precise permission back (the system then
# gives an approximate location), and foreground-only leaves the camera and
# the microphone to the app while it is in front.
echo "with location coarse, camera and microphone foreground-only, and another processor:"
# The first grant line, read to the end: a reader that stops early would end
# dumpsys with SIGPIPE, which pipefail makes this script's exit.
precise() {
    adb shell dumpsys package "$PACKAGE" | tr -d '\r' |
        awk '/ACCESS_FINE_LOCATION: granted/ && !found++ { sub(/^ +/, ""); print }'
}
uid_mode() { adb shell appops get --uid "$PACKAGE" "$1" | tr -d '\r' | sed -n 's/^Uid mode: [A-Z_]*: \([a-z]*\).*/\1/p'; }
precise_before="$(precise)"
as_root "$BBD sandbox set $PACKAGE location=coarse camera=foreground microphone=foreground cpu_info=chip:gs201" >/dev/null
run_canary
coarse="$view"
accuracy="$(seen "$coarse" location | sed -n 's/^accuracy://p')"
check_if "$location" "$NO_LOCATION" "the location is approximate ($(seen "$coarse" location))" [ "${accuracy:-0}" -ge 1000 ]
check "the precise permission is taken back ($(precise))" grep -q 'granted=false.*USER_FIXED' <<<"$(precise)"
check "the camera and the microphone are foreground-only" \
    [ "$(uid_mode CAMERA)" = foreground -a "$(uid_mode RECORD_AUDIO)" = foreground ]
check "and in front the app has them" \
    [ "$(op_mode "$coarse" android:camera)" = 0 -a "$(op_mode "$coarse" android:record_audio)" = 0 ]
check "the cores are those of the chosen chip ($(seen "$coarse" cpu_parts))" has_cores "$coarse" 0xd05 0xd44
check "and so are the system properties ($(seen "$coarse" soc))" [ "$(seen "$coarse" soc)" = "Google GS201" ]
as_root "$BBD sandbox set $PACKAGE location=on camera=on microphone=on cpu_info=on" >/dev/null
check "the precise permission is back as it was" [ "$(precise)" = "$precise_before" ]

# Selected-photos mode keeps isolated storage and broad media restrictions in
# place while releasing android:read_media_visual_user_selected on Android 14+.
echo "with storage in selected_photos mode:"
# The change of the processor above ended the app.
run_canary
pids="$(adb shell pidof "$PACKAGE" | tr -d '\r')"
as_root "$BBD sandbox set $PACKAGE storage=selected_photos" >/dev/null
check "switching storage to selected_photos keeps the app running" [ "$(adb shell pidof "$PACKAGE" | tr -d '\r')" = "$pids" ]
run_canary
selected_photos="$view"
check "isolated storage mount stays in place" has_sandbox_settled
check "real files stay hidden in selected_photos mode ($(seen "$selected_photos" marker))" \
    grep -q '^refused' <<<"$(seen "$selected_photos" marker)"
check "broad image access stays ignored" held android:read_media_images
check "broad image library stays empty in selected_photos mode ($(seen "$selected_photos" images))" \
    [ "$(seen "$selected_photos" images)" = 0 ]
selected_outside="$(op_mode "$outside" android:read_media_visual_user_selected)"
if [[ "$selected_outside" != none ]]; then
    check "selected-photos op is released ($(op_mode "$selected_photos" android:read_media_visual_user_selected), outside $selected_outside)" \
        [ "$(op_mode "$selected_photos" android:read_media_visual_user_selected)" = "$selected_outside" ]
else
    skip "selected-photos op: Android version does not have read_media_visual_user_selected"
fi
as_root "$BBD sandbox set $PACKAGE storage=on" >/dev/null
if [[ "$selected_outside" != none ]]; then
    check "switching storage back to on re-ignores selected-photos op" \
        held android:read_media_visual_user_selected
fi

# Photos mode projects authorized photos and videos read-only at their original
# paths while keeping other files hidden, writes isolated, and audio/media
# location restrictions in place on Android 13+.
echo "with storage in photos mode:"
as_root "$BBD sandbox set $PACKAGE storage=photos" >/dev/null
as_root "rm -f /data/media/0/Download/bb_canary.txt"
run_canary
photos_view="$view"
check "photos-mode storage mount is in place" has_view_mount_settled
check "photos-mode mounts name nothing" names_nothing
check "real files stay hidden in photos mode ($(seen "$photos_view" marker))" \
    grep -q '^refused' <<<"$(seen "$photos_view" marker)"
check "writes stay isolated in photos mode" \
    as_root "[ ! -e /data/media/0/Download/bb_canary.txt ]"
images_outside="$(op_mode "$outside" android:read_media_images)"
video_outside="$(op_mode "$outside" android:read_media_video)"
if [[ "$images_outside" != none ]]; then
    check "image access op is released ($(op_mode "$photos_view" android:read_media_images), outside $images_outside)" \
        [ "$(op_mode "$photos_view" android:read_media_images)" = "$images_outside" ]
    check "video access op is released ($(op_mode "$photos_view" android:read_media_video), outside $video_outside)" \
        [ "$(op_mode "$photos_view" android:read_media_video)" = "$video_outside" ]
    if [[ "$selected_outside" != none ]]; then
        check "selected-photos op is released in photos mode ($(op_mode "$photos_view" android:read_media_visual_user_selected), outside $selected_outside)" \
            [ "$(op_mode "$photos_view" android:read_media_visual_user_selected)" = "$selected_outside" ]
    fi
    check "audio access op stays ignored" held android:read_media_audio
    check "media location op stays ignored" held android:access_media_location
    photos_images="$(seen "$photos_view" images)"
    if [[ "$photos_images" =~ ^[0-9]+$ ]] && ((photos_images > 0)); then
        check "direct-path image read succeeds in photos mode ($(seen "$photos_view" media_direct))" \
            grep -qE '^[1-9][0-9]*$' <<<"$(seen "$photos_view" media_direct)"
    fi
else
    skip "photos mode ops: Android version does not have read_media_images"
fi
as_root "$BBD sandbox set $PACKAGE storage=on" >/dev/null
run_canary
check "switching storage from photos back to on restores isolated bind mount" has_sandbox_settled
if [[ "$images_outside" != none ]]; then
    check "switching storage from photos back to on re-ignores image access op" \
        held android:read_media_images
    check "switching storage from photos back to on re-ignores video access op" \
        held android:read_media_video
    if [[ "$selected_outside" != none ]]; then
        check "switching storage from photos back to on re-ignores selected-photos op" \
            held android:read_media_visual_user_selected
    fi
fi

# A shared folder is the device's own: the app reads and writes the files in
# it, and what is beside it stays hidden.
echo "with a folder shared:"
real="$REAL/$FOLDER"
adb push testdata/photos/located.jpg /data/local/tmp/bb_located.jpg >/dev/null
as_root "rm -rf $real && mkdir -p $real/Hidden && touch $real/Hidden/.nomedia && echo real >$real/note.txt &&
    echo log >$real/log.txt && echo old >$real/old.txt && echo a long line >$real/long.txt && echo beside >$REAL/Documents/bb_beside.txt &&
    cp /data/local/tmp/bb_located.jpg $real/located.jpg && cp /data/local/tmp/bb_located.jpg $real/Hidden/located.jpg"
adb shell chmod 644 /data/local/tmp/bb_located.jpg
photo="$(as_root "sha256sum <$real/located.jpg")"
run_canary
check "a folder not shared is out of reach ($(seen "$view" folder_read))" grep -q '^refused' <<<"$(seen "$view" folder_read)"
ends_with() { # <pids> <share|unshare>: whether the change ends the running app
    local pid
    as_root "$BBD sandbox $2 $PACKAGE $FOLDER" >/dev/null
    [[ -n "$1" ]] || return 1
    for pid in $1; do as_root "! kill -0 $pid 2>/dev/null" || return 1; done
}
check "sharing one restarts the app" ends_with "$(adb shell pidof "$PACKAGE" | tr -d '\r')" share
run_canary
folder="$view"
check "the folder is among the app's storage" has_view_mount_settled required
check "its mounts name nothing" names_nothing
check "the app lists the folder ($(seen "$folder" folder))" [ "$(seen "$folder" folder)" = Hidden,located.jpg,log.txt,long.txt,note.txt,old.txt ]
check "it reads the files in it ($(seen "$folder" folder_read))" [ "$(seen "$folder" folder_read)" = real ]
check "what is beside the folder stays hidden ($(seen "$folder" folder_beside))" grep -q '^refused' <<<"$(seen "$folder" folder_beside)"
check "so do the other real files ($(seen "$folder" marker))" grep -q '^refused' <<<"$(seen "$folder" marker)"
check "what the app saves is in the real folder ($(seen "$folder" folder_save))" \
    [ "$(as_root "cat $real/saved.txt" | tr -d '\r')" = "saved by the app" ]
check "what it adds to a file is in the real one" [ "$(as_root "tr -d '\n' <$real/log.txt" | tr -d '\r')" = log+app ]
check "a file it writes anew has nothing left of the old one" [ "$(as_root "cat $real/long.txt" | tr -d '\r')" = short ]
check "a file it deletes is gone" as_root "[ ! -e $real/old.txt ]"
check "a folder it makes is there" as_root "[ -d $real/New ]"
# Android writes zeros over a location.
check "the photo was taken somewhere ($(seen "$folder" folder_photo_whole))" [ "$(seen "$folder" folder_photo_whole)" = "802 bytes at 10/1,20/1,30/1" ]
for kind in located hidden; do
    check "a photo has no location ($kind: $(seen "$folder" "folder_photo_$kind"))" \
        grep -qxE '802 bytes at (null|0/[01],0/[01],0/[01])' <<<"$(seen "$folder" "folder_photo_$kind")"
done
check "nor is there one by another name for it ($(seen "$folder" folder_photo_disguised))" \
    grep -q '^refused' <<<"$(seen "$folder" folder_photo_disguised)"
check "the photo itself keeps it" [ "$(as_root "sha256sum <$real/located.jpg")" = "$photo" ]
in_library() { [[ "$(as_root "content query --uri content://media/external/file --projection _data" | tr -d '\r')" == *"/$FOLDER/saved.txt"* ]]; }
for _ in {1..10}; do in_library && break; sleep 1; done
check "other apps find the saved file in the media library" in_library
check "writes elsewhere stay isolated" as_root "[ ! -e /data/media/0/Download/bb_canary.txt ]"
if [[ -n "$picked" && "$(status_field uri_grants)" == true ]]; then
    check "a file picked before is out of reach while its folder is not shared" grep -q '^refused' <<<"$(seen "$folder" granted_file)"
    as_root "$BBD sandbox share $PACKAGE Download" >/dev/null
    run_canary
    check "it can be read once its folder is ($(seen "$view" granted_file))" [ "$(seen "$view" granted_file)" = real ]
    as_root "$BBD sandbox unshare $PACKAGE Download" >/dev/null
else
    skip_hook "a file picked in a shared folder: none was picked, or the hook is not in place"
fi
# Without its file system the app would find the folder empty.
adb shell am force-stop "$PACKAGE"
adb logcat -c
as_root "for pid in \$(pidof bbd); do ! grep -q mediafs/$uid- /proc/\$pid/cmdline || kill -9 \$pid; done"
runs_without_folder() { [[ -n "$(adb shell pidof "$PACKAGE" | tr -d '\r')" ]] && ! has_view_mount_settled required; }
restarted=no
for _ in {1..10}; do
    start_canary --es folder "$FOLDER" 2>/dev/null || true
    sleep 1
    if runs_without_folder; then restarted=without; break; fi
    if [[ -n "$(adb shell pidof "$PACKAGE" | tr -d '\r')" ]]; then restarted=yes; break; fi
done
check "with its file system killed, the app starts again with the folder ($restarted)" [ "$restarted" = yes ]
run_canary
check "and reads the files in it ($(seen "$view" folder_read))" [ "$(seen "$view" folder_read)" = real ]
check "no longer shared, the app restarts" ends_with "$(adb shell pidof "$PACKAGE" | tr -d '\r')" unshare
run_canary
check "no longer shared, the folder is out of reach ($(seen "$view" folder_read))" grep -q '^refused' <<<"$(seen "$view" folder_read)"
check "and the files in it are still there" as_root "[ -e $real/note.txt ]"

echo "with the network kept from the app:"
network=no
[[ "$(seen "$outside" network)" == connected ]] && network=yes
# On an emulator, NET_TARGET (10.0.2.2) sits on eth0's on-link subnet, so
# nearby_devices=on blocks it until nearby_devices is turned off.
as_root "$BBD sandbox set $PACKAGE nearby_devices=off" >/dev/null
run_canary
check_if "$network" "$NO_NETWORK" "with nearby_devices off, the local subnet target is reachable ($(seen "$view" network))" \
    [ "$(seen "$view" network)" = "$(seen "$outside" network)" ]
as_root "$BBD sandbox set $PACKAGE nearby_devices=on" >/dev/null
check "and so is the system's resolver ($(seen "$inside" resolver))" [ "$(seen "$inside" resolver)" = connected ]
check "the daemon looks no name up for an app not given to it ($(seen "$inside" relay))" [ "$(seen "$inside" relay)" != answered ]
# Other apps of the device may be kept from the network too.
others_before="$(others_covered)"
as_root "$BBD sandbox set $PACKAGE network=on" >/dev/null
status="$(as_root "$BBD sandbox status --json")"
check "the packet filter is in place" [ "$(status_field network)" = true ]
check "netd can still change its own rules" netd_changes_rules
run_canary
check_if "$network" "$NO_NETWORK" "connections are refused ($(seen "$view" network))" [ "$(seen "$view" network)" = refused ]
check "the app reaches itself over loopback ($(seen "$view" loopback))" [ "$(seen "$view" loopback)" = connected ]
check "the system's resolver is out of reach ($(seen "$view" resolver))" [ "$(seen "$view" resolver)" = refused:IOException ]
check "nor does the daemon look names up for it ($(seen "$view" relay))" [ "$(seen "$view" relay)" != answered ]
check "no process but the app's lost the resolver" [ "$(others_covered)" = "$others_before" ]
pids="$(adb shell pidof "$PACKAGE" | tr -d '\r')"
as_root "$BBD sandbox set $PACKAGE network=off" >/dev/null
check "the app keeps running when the network is given back" [ "$(adb shell pidof "$PACKAGE" | tr -d '\r')" = "$pids" ]
check "and has the resolver back in the processes it has" [ "$(covered "$pids")" = 0 ]
as_root "$BBD sandbox set $PACKAGE network=on" >/dev/null
check "taking the network again takes the resolver from them" [ "$(covered "$pids")" = "$(wc -w <<<"$pids")" ]
check "the app keeps running" [ "$(adb shell pidof "$PACKAGE" | tr -d '\r')" = "$pids" ]
as_root "$BBD sandbox set $PACKAGE network=off" >/dev/null

echo "with its connections recorded:"
since="$(($(adb shell date +%s | tr -d '\r') - 3600))"
activity() { as_root "$BBD net activity $PACKAGE --since $since"; }
# How often the app was refused the destination that follows `"$1":"$2"` in
# the activity.
refused_of() { grep -o "\"$1\":\"$2\"[^}]*" <<<"$3" | grep -o '"refused":[0-9]*' | head -n 1 | cut -d: -f2; }
check "connections can be recorded" [ "$(status_field net_record)" = true ]
check "none is recorded of an app it is not turned on for" grep -q '"destinations":\[\]' <<<"$(activity)"
as_root "$BBD sandbox set $PACKAGE network_record=on" >/dev/null
net="$NET_PUBLIC:80" run_canary
recorded="$(activity)"
check "a connection to the internet is recorded" grep -q "\"addr\":\"$NET_PUBLIC\"" <<<"$recorded"
check "and not counted as refused" [ "$(refused_of addr "$NET_PUBLIC" "$recorded")" = 0 ]
as_root "$BBD net block $PACKAGE ip:$NET_PUBLIC" >/dev/null
net="$NET_PUBLIC:80" run_canary
check_if "$network" "$NO_NETWORK" "kept from the address, the app is refused it ($(seen "$view" network))" \
    [ "$(seen "$view" network)" = refused ]
check "which is counted" [ "$(refused_of addr "$NET_PUBLIC" "$(activity)")" -gt 0 ]
check "netd can still change its own rules" netd_changes_rules
check "the app is listed with the rule" grep -q '"network_rules":1' <<<"$(as_root "$BBD sandbox list --json")"
as_root "$BBD net unblock $PACKAGE ip:$NET_PUBLIC" >/dev/null
check "and no longer once the rule is gone" grep -q '"network_rules":0' <<<"$(as_root "$BBD sandbox list --json")"
names=no
[[ "$(status_field dns_names)" == true ]] && names=yes
NO_NAMES="the daemon cannot stand in for the resolver here"
check_if "$names" "$NO_NAMES" "the app's lookups go through the daemon" \
    [ "$(covered "$(adb shell pidof "$PACKAGE" | tr -d '\r')")" -gt 0 ]
check_if "$names" "$NO_NAMES" "and reach the resolver ($(seen "$view" resolver))" [ "$(seen "$view" resolver)" = connected ]
check_if "$names" "$NO_NAMES" "which answers them ($(seen "$view" lookup))" [ "$(seen "$view" lookup)" = answered ]
check "the app reaches the daemon's socket only in its place ($(seen "$view" relay))" [ "$(seen "$view" relay)" != answered ]
if [[ "$names" == yes ]]; then
    as_root "$BBD net block $PACKAGE domain:${NET_NAME#*.}" >/dev/null
    net="$NET_NAME:80" run_canary
    check "a name the app is kept from is not looked up" \
        [ "$(refused_of name "$NET_NAME" "$(activity)")" -gt 0 ]
    as_root "$BBD net unblock $PACKAGE domain:${NET_NAME#*.}" >/dev/null
fi
check "no process but the app's has another resolver" [ "$(others_covered)" = "$others_before" ]
check "what was recorded can be deleted" grep -q '"deleted":[1-9]' <<<"$(as_root "$BBD net clear $PACKAGE --json")"
pids="$(adb shell pidof "$PACKAGE" | tr -d '\r')"
as_root "$BBD sandbox set $PACKAGE network_record=off" >/dev/null
check "recording turned off, the app has the resolver itself" [ "$(covered "$pids")" = 0 ]
check "the app keeps running" [ "$(adb shell pidof "$PACKAGE" | tr -d '\r')" = "$pids" ]
as_root "$BBD sandbox set $PACKAGE network=on" >/dev/null

echo "disabling the sandbox:"
as_root "$BBD sandbox disable $PACKAGE" >/dev/null
run_canary
after="$view"
check "the real storage is back" [ "$(seen "$after" marker)" = real ]
check "the notifications are the listener's again ($(listening))" [ "$(listening)" = "$LISTENER" ]
if [[ -n "$picked" ]]; then
    check "and so is the file picked before" [ "$(seen "$after" granted_file)" = real ]
fi
check "the chip is named again" [ "$(seen "$after" cpu_named)" = true ]
check_if "$network" "$NO_NETWORK" "the network is back ($(seen "$after" network))" [ "$(seen "$after" network)" = connected ]
check "the Android ID is the real one" [ "$(seen "$after" android_id)" = "$(seen "$outside" android_id)" ]
check_if "$ad_id" "$NO_REAL_AD_ID" "the advertising ID is the real one" [ "$(seen "$after" ad_id)" = "$(seen "$outside" ad_id)" ]
check_if "$ad_services" "$NO_AD_SERVICES" "Android's advertising ID service is found again" [ "$(seen "$after" ad_services)" = bound ]
check "the installed apps are visible again" [ "$(seen "$after" apps)" = "$(seen "$outside" apps)" ]
check "the clipboard is readable again" [ "$(seen "$after" clipboard)" = "$(seen "$outside" clipboard)" ]
# As the app finds them: `appops get` also lists an op once the app has
# used it, whatever its mode.
changed="$(ops_changed "$after" "$outside" "${!ITEM_OPS[@]}")"
check "the app ops are as they were${changed:+ (changed:$changed)}" [ -z "$changed" ]
check_if "${seeded[sms]}" "$NOT_KEPT" "the messages are back" [ "$(seen "$after" sms)" = "$(seen "$outside" sms)" ]
check_if "$location" "$NO_LOCATION" "the location is back ($(seen "$after" location))" [ "$(seen "$after" location)" = "$(seen "$outside" location)" ]

# A permission granted while in the sandbox is the app's once it is out.
echo "with contacts granted while in the sandbox:"
adb shell pm revoke "$PACKAGE" android.permission.READ_CONTACTS
as_root "$BBD sandbox enable $PACKAGE" >/dev/null
# Well before the check that follows a change, which comes a second later.
withheld="$(adb shell -n "pm grant $PACKAGE android.permission.READ_CONTACTS; sleep 0.3; appops get --uid $PACKAGE READ_CONTACTS" | tr -d '\r' | head -n 1)"
check "the contacts are withheld again at once ($withheld)" grep -q 'READ_CONTACTS: ignore' <<<"$withheld"
as_root "$BBD sandbox disable $PACKAGE" >/dev/null
run_canary
granted="$view"
check "the contacts op is allowed ($(op_mode "$granted" android:read_contacts))" \
    [ "$(op_mode "$granted" android:read_contacts)" = 0 ]
check_if "${seeded[contacts]}" "$NOT_KEPT" "the contacts are back ($(seen "$granted" contacts))" [ "$(seen "$granted" contacts)" = "$(seen "$outside" contacts)" ]

# The screen, given to one of the canary's two accessibility services as
# the user gives it, and nothing started in between.
echo "with the screen given to one accessibility service:"
give_screen() {
    if [[ "$accessibility" == null || -z "$accessibility" ]]; then
        as_root "settings put secure enabled_accessibility_services $(shell_quote "${SCREEN% }")"
    else
        as_root "settings put secure enabled_accessibility_services $(shell_quote "$accessibility:${SCREEN% }")"
    fi
}
give_screen
check "it has the screen ($(seeing))" [ "$(seeing)" = "$SCREEN" ]
as_root "$BBD sandbox enable $PACKAGE" >/dev/null
as_root "$BBD sandbox set $PACKAGE screen_content=on" >/dev/null
check "in the sandbox, no service of the app has it ($(seeing))" [ -z "$(seeing)" ]
# Given again while the app is isolated: taken back by the helper's check
# every minute, and what the user chose is what the app gets once it is
# out.
give_screen
for _ in $(seq 1 75); do
    [[ -z "$(seeing)" ]] && break
    sleep 1
done
check "given again by the user, it is taken back ($(seeing))" [ -z "$(seeing)" ]
as_root "$BBD sandbox disable $PACKAGE" >/dev/null
check "out of the sandbox, the one service has it again, and no other ($(seeing))" [ "$(seeing)" = "$SCREEN" ]

# A hook can give up on what it is asked for only once an app is isolated.
status="$(as_root "$BBD sandbox status --json")"
check_hooks "every hook still works"

echo "$skipped check(s) skipped"

if ((failed > 0)); then
    echo "$failed check(s) failed"
    exit 1
fi
echo "all checks passed"
