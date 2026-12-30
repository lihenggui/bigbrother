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

/** The hooks installed in one process, which an update of the app can replace while the process runs. */
internal interface ProcessHook {
    /**
     * Ends every thread and callback of these hooks and returns what the next ones need.
     *
     * The next hooks have a class loader of their own, so the state holds only classes of the platform. That rules
     * out Kotlin's own collections, such as `emptyList()` and those of `buildMap`.
     */
    fun retire(): HashMap<String, Any>

    /** The hooks these replaced are out. */
    fun onOldHooksRemoved() = Unit
}
