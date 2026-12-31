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

# Magisk and Vector, which put the hook on an emulator: fixed releases,
# kept in out/hook-tools and checked against their digests at every use.
# Sourced by patch-ramdisk.sh and install-on-emulator.sh.

# shellcheck disable=SC2034 # Read by the scripts that source this file.
MAGISK_APK=out/hook-tools/magisk.apk
MAGISK_URL=https://github.com/topjohnwu/Magisk/releases/download/v31.1/Magisk-v31.1.apk
MAGISK_SHA256=89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7
# shellcheck disable=SC2034
VECTOR_ZIP=out/hook-tools/vector.zip
VECTOR_URL=https://github.com/JingMatrix/Vector/releases/download/v2.2/Vector-v2.2-3080-Release.zip
VECTOR_SHA256=9ee8323575d615f7b3f1076ff60b2a63a49390ef11881b52632311a37f6f79cc

fetch_tool() {
    local file="$1" url="$2" sha256="$3"
    mkdir -p "${file%/*}"
    sha256sum --check --status <<<"$sha256  $file" 2>/dev/null && return 0
    curl --fail --silent --show-error --location --retry 3 --connect-timeout 20 --max-time 180 \
        --output "$file" "$url"
    sha256sum --check --status <<<"$sha256  $file" || {
        rm -f "$file"
        echo "error: $url is not the release this check was written for" >&2
        return 1
    }
}
fetch_magisk() { fetch_tool "$MAGISK_APK" "$MAGISK_URL" "$MAGISK_SHA256"; }
fetch_vector() { fetch_tool "$VECTOR_ZIP" "$VECTOR_URL" "$VECTOR_SHA256"; }
