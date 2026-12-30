/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.hook

import java.io.File

/** What the sandbox hook shares with the daemon and keeps for itself. */
internal class SandboxFiles(
    val list: File = File("/data/system/big_brother_sandbox"),
    val status: File = File("/data/system/big_brother_sandbox.status"),
    /** Start records for [StartGuard]; system_server has no app data directory. */
    val guard: File = File("/data/system/big_brother_hook"),
    /** A different value at every boot. */
    val bootId: File = File("/proc/sys/kernel/random/boot_id"),
)
