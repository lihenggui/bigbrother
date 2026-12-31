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

# End-to-end check of the privileged permissions the sandbox withholds. For
# each, an app that came with the system and holds it enters the sandbox
# with only the item that withholds it on. The permission manager must
# answer, by package, by uid and through the activity manager, that the app
# does not hold it, and that it does again once the item is off and after
# the app leaves the sandbox.
#
#   scripts/check-privileged.sh
#
# Run it on a test device. An app the user put in the sandbox is not taken,
# nor a part of the system that always runs; one that left the sandbox gets
# its own settings back. But an app that was never in it enters with the
# global settings for a moment before it has the check's, and every package
# of a shared uid enters with the app.
#
# Requires adb, a connected device with the module running and the LSPosed
# hook in place (Big Brother's `system` scope). A permission that no app
# with an app's uid holds is skipped.
#
# Exits non-zero if a check fails or none could run.
set -euo pipefail

cd "$(dirname "$0")/.."

# The module in the root manager, or else the one installed with root alone
# (module/direct.sh). Worked out by the device's shell in each command.
# shellcheck disable=SC2016
MODULE='$([ -e /data/adb/modules/big_brother/bin/bbd ] && echo /data/adb/modules/big_brother || echo /data/adb/big_brother_direct)'
BBD="$MODULE/bin/bbd"
LIST=/data/system/big_brother_sandbox
STATUS=/data/system/big_brother_sandbox.status
# Each permission and the item that withholds it (Item::withheld in
# bbd/src/sandbox/items.rs).
PERMISSIONS=(
    "android.permission.READ_PRIVILEGED_PHONE_STATE device_ids"
    "android.permission.LOCAL_MAC_ADDRESS device_ids"
    "android.permission.READ_NETWORK_USAGE_HISTORY installed_apps"
    "android.permission.GET_ACCOUNTS_PRIVILEGED accounts"
    "android.permission.CAPTURE_AUDIO_OUTPUT microphone"
    "android.permission.CAPTURE_MEDIA_OUTPUT microphone"
    "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT microphone"
    "android.permission.CALL_AUDIO_INTERCEPTION microphone"
    "android.permission.CAPTURE_AUDIO_HOTWORD microphone"
    "android.permission.CAPTURE_VIDEO_OUTPUT screen_content"
    "android.permission.CAPTURE_SECURE_VIDEO_OUTPUT screen_content"
    "android.permission.MANAGE_MEDIA_PROJECTION screen_content"
    "android.permission.ADD_MIRROR_DISPLAY screen_content"
    "android.permission.READ_FRAME_BUFFER screen_content"
    "android.permission.DUMP installed_apps"
    "android.permission.DUMP location"
    "android.permission.DUMP notification_content"
    "android.permission.DUMP clipboard"
    "android.permission.DUMP accounts"
    "android.permission.DUMP device_ids"
    "android.permission.DUMP debug_state"
    "android.permission.DUMP accessibility_state"
    "android.permission.DUMP nearby_devices"
    "android.permission.DUMP screen_content"
    "android.permission.READ_LOGS installed_apps"
    "android.permission.READ_LOGS location"
    "android.permission.READ_LOGS notification_content"
    "android.permission.READ_DROPBOX_DATA installed_apps"
    "android.permission.READ_DROPBOX_DATA location"
    "android.permission.READ_DROPBOX_DATA notification_content"
)
as_root() {
    if [[ "$(adb shell -n id -u | tr -d '\r')" == 0 ]]; then
        adb shell -n "$*"
    else
        adb shell -n su -c "'$*'"
    fi
}

passed=0
failed=0
skipped=0
pass() {
    echo "  ok      $*"
    passed=$((passed + 1))
}
fail() {
    echo "  FAILED  $*"
    failed=$((failed + 1))
}
skip() {
    echo "  skipped $*"
    skipped=$((skipped + 1))
}

status="$(as_root "$BBD sandbox status --json" | tr -d '\r')" || {
    echo "error: the daemon does not answer; is the module running?" >&2
    exit 2
}
[[ "$status" == *'"permissions":true'* ]] || {
    echo "error: the permission hook is not in place; enable Big Brother's system scope in LSPosed or Vector and restart" >&2
    exit 2
}

# Every item of the sandbox, as the daemon names them: an item left on would
# go on withholding what it shares with the one being checked.
ITEMS="$(as_root "$BBD sandbox global" | tr -d '\r' | awk 'NF == 2 { print $1 }')"
[[ " ${ITEMS//$'\n'/ } " == *" installed_apps "* ]] || {
    echo "error: the daemon did not name the items of the sandbox" >&2
    exit 2
}
ALL_GLOBAL=""
for item in $ITEMS; do ALL_GLOBAL+=" $item=global"; done

# The codes of the three checks on this device, from the helper's catalog
# of its framework (BinderCatalog.kt), as the daemon reads them.
catalog="$(as_root "(echo \"catalog 1 android.content.pm.IPackageManager android.app.IActivityManager\"; sleep 5) |
    CLASSPATH=$MODULE/helper.apk app_process /system/bin li.mercury.bigbrother.catalog.FrameworkHelper 2>/dev/null" | tr -d '\r')"
code() { awk -F'\t' -v i="$1" -v m="$2" '$1 == "catalog 1 row " i && $3 == m { print $2 }' <<<"$catalog"; }
BY_PACKAGE="$(code android.content.pm.IPackageManager checkPermission)"
BY_UID="$(code android.content.pm.IPackageManager checkUidPermission)"
BY_ACTIVITY="$(code android.app.IActivityManager checkPermission)"
[[ -n "$BY_PACKAGE" && -n "$BY_UID" && -n "$BY_ACTIVITY" ]] || {
    echo "error: the helper did not give the codes of the permission checks" >&2
    exit 2
}

# The int a call returned, after its status: 0 granted, -1 denied.
returned() { tr -d '\r' | sed -n 's/.*Parcel([[:space:]]*00000000 \([0-9a-f]\{8\}\).*/\1/p' | awk 'NR == 1'; }
# The three answers for <permission> <package> <uid>, as "<package> <uid> <activity>".
answers() {
    local by_package by_uid by_activity
    by_package="$(adb shell service call package "$BY_PACKAGE" s16 "$1" s16 "$2" i32 0 | returned)"
    by_uid="$(adb shell service call package "$BY_UID" s16 "$1" i32 "$3" | returned)"
    by_activity="$(adb shell service call activity "$BY_ACTIVITY" s16 "$1" i32 -1 i32 "$3" | returned)"
    echo "$by_package $by_uid $by_activity"
}
GRANTED="00000000 00000000 00000000"
DENIED="ffffffff ffffffff ffffffff"
# expect <answers> <what>: the answers for the app being checked.
expect() {
    local answer
    answer="$(answers "$permission" "$pkg" "$uid")"
    if [[ "$answer" == "$1" ]]; then pass "$2"; else fail "$2 (package, uid, activity: $answer)"; fi
}

# The packages of the system with an app's uid that hold <permission>, as
# "<package> <uid>", the permission manager asked on the device; then
# "end <packages looked at> <answers neither granted nor denied>", so that
# a list or a check that failed is not taken for an app without it.
holders() {
    adb shell "pm list packages -s -U --user 0 | { n=0; bad=0; while read -r line; do
        n=\$((n + 1)); pkg=\${line#package:}; pkg=\${pkg%% *}; uid=\${line##*uid:}; uid=\${uid%%,*}
        [ \"\$uid\" -ge 10000 ] 2>/dev/null || continue
        case \$(service call package $BY_PACKAGE s16 $1 s16 \$pkg i32 0) in
            *'00000000 00000000'*) echo \"\$pkg \$uid\" ;;
            *'00000000 ffffffff'*) ;;
            *) bad=\$((bad + 1)) ;;
        esac
    done; echo \"end \$n \$bad\"; }" | tr -d '\r'
}

# Whether a package of <uid> is a part of the system that always runs, such
# as its user interface, which would restart; or the packages of the uid or
# their flags cannot be read. Read whole: a pipe closed early fails the
# pipeline.
always_runs() {
    local package flags read=0
    while read -r package; do
        [[ -n "$package" ]] || continue
        flags="$(adb shell -n dumpsys package "$package" | tr -d '\r' | awk '/^ *flags=\[/ && !found++')"
        [[ -n "$flags" && "$flags" != *PERSISTENT* ]] || return 0
        read=$((read + 1))
    done <<<"$(sed -n "s/^package:\([^ ]*\) uid:$1\$/\1/p" <<<"$packages")"
    ((read == 0))
}

# Whether the hook has taken up the list as it is now.
taken_up() {
    local written acknowledged
    written="$(as_root "head -1 $LIST 2>/dev/null" | tr -d '\r' | sed -n 's/^# //p')"
    acknowledged="$(as_root "cat $STATUS" | tr -d '\r' | sed -n 's/^revision=//p')"
    [[ "$acknowledged" == "${written:-none}" ]]
}
wait_for_hook() {
    for _ in $(seq 1 20); do
        taken_up && return 0
        sleep 0.5
    done
    return 1
}
# Only <item> on, every other item off.
only() {
    local settings=""
    for item in $ITEMS; do [[ "$item" == "$1" ]] && settings+=" $item=on" || settings+=" $item=off"; done
    echo "$settings"
}

packages="$(adb shell pm list packages -U --user 0 | tr -d '\r')"
launchable="$(adb shell cmd package query-activities --brief --user 0 \
    -a android.intent.action.MAIN -c android.intent.category.LAUNCHER | tr -d '\r')"
# The app being checked and its own settings, to give back however the
# check ends: out of the sandbox first, then the settings on its row, which
# would apply to it while it is in.
current="" saved=""
leave() {
    [[ -n "$current" ]] || return 0
    if ! as_root "$BBD sandbox disable $current" >/dev/null ||
        ! as_root "$BBD sandbox set $current $ALL_GLOBAL $saved" >/dev/null; then
        echo "error: $current may still be in the sandbox, or without its own settings" >&2
        return 1
    fi
    current=""
}
trap 'leave || exit 1' EXIT

for entry in "${PERMISSIONS[@]}"; do
    read -r permission item <<<"$entry"
    name="${permission##*.}"
    echo "$name ($item):"
    found="$(holders "$permission")" || found=""
    [[ "$(tail -1 <<<"$found")" =~ ^end\ [1-9][0-9]*\ 0$ ]] || {
        echo "error: the system's packages could not be listed or asked about $name ($(tail -1 <<<"$found"))" >&2
        exit 2
    }
    # Read again for each permission: an app checked before has a row now.
    listed="$(as_root "$BBD sandbox list --json" | tr -d '\r')"
    enabled="$(as_root "$BBD sandbox list" | tr -d '\r' | awk '$2 == "enabled" { print $1 }')"
    # The app whose time in the sandbox does the least harm: one the user
    # starts, then one with a uid of its own, then one sharing it, as every
    # package of a uid enters with it.
    candidates=("" "" "")
    while read -r pkg uid; do
        [[ "$pkg" != end ]] || continue
        # An app in the sandbox now is the user's to keep as it is.
        grep -qx "$uid" <<<"$enabled" && continue
        always_runs "$uid" && continue
        if [[ "$(grep -c " uid:$uid\$" <<<"$packages")" != 1 ]]; then
            rank=2
        elif grep -q "^ *$pkg/" <<<"$launchable"; then
            rank=0
        else
            rank=1
        fi
        candidates[rank]="${candidates[rank]:-$pkg $uid}"
    done <<<"$found"
    subject="${candidates[0]:-${candidates[1]:-${candidates[2]}}}"
    if [[ -z "$subject" ]]; then
        skip "$name: no app with an app's uid holds it but parts of the system that always run"
        continue
    fi
    read -r pkg uid <<<"$subject"
    # The settings an app that was in the sandbox before keeps, as ITEM=MODE.
    saved=""
    row=false
    if grep -q "\"uid\":${uid}[,}]" <<<"$listed"; then
        row=true
        settings="$(grep -o "\"settings\":{[^}]*},\"uid\":${uid}[,}]" <<<"$listed")" || {
            fail "the settings $pkg keeps from before could be read"
            continue
        }
        saved="$(sed 's/"settings":{\([^}]*\)}.*/\1/; s/"//g; s/:/=/g; s/,/ /g' <<<"$settings")"
    fi

    current="$pkg"
    # On its row first, where it has one: it then enters with them alone.
    if "$row"; then as_root "$BBD sandbox set $pkg $(only "$item")" >/dev/null; fi
    as_root "$BBD sandbox enable $pkg" >/dev/null
    "$row" || as_root "$BBD sandbox set $pkg $(only "$item")" >/dev/null
    wait_for_hook || fail "the hook took up the list with $item on"
    expect "$DENIED" "withheld from $pkg with $item on"

    as_root "$BBD sandbox set $pkg $(only none)" >/dev/null
    wait_for_hook || fail "the hook took up the list with $item off"
    expect "$GRANTED" "held again with $item off"

    # The exit tries again.
    leave || {
        fail "$pkg left the sandbox with its own settings"
        exit 1
    }
    wait_for_hook || fail "the hook took up the list without $pkg"
    expect "$GRANTED" "held after leaving the sandbox"
done

echo
((skipped == 0)) || echo "$skipped check(s) skipped"
if ((failed > 0)); then
    echo "$failed check(s) failed"
    exit 1
fi
if ((passed == 0)); then
    echo "error: no check could run" >&2
    exit 2
fi
echo "all checks passed"
