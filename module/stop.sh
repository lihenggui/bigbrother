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

# Stops the supervisor and the daemon, giving the daemon time to flush its
# buffered records. Sourced by service.sh and uninstall.sh.
STOP_DIR=${MODDIR:-${0%/*}}
[ "$STOP_DIR" != "$0" ] || STOP_DIR=.
STOP_DIR=$(CDPATH='' cd -- "$STOP_DIR" && pwd -P) || exit 1
"$STOP_DIR/bin/bbd" module-stop "$STOP_DIR" || exit 1
