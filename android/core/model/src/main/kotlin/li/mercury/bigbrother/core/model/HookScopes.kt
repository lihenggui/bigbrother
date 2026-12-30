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

package li.mercury.bigbrother.core.model

/** A framework can report a loaded module even when an individual hook failed. */
enum class HookScope { UNKNOWN, EXCLUDED, SELECTED, LOADED }

enum class HookTarget { SYSTEM, CONTACTS, MEDIA, STORAGE, DOWNLOADS, MESSAGES, CALENDAR }

enum class HookManager(val label: String, val packageName: String) {
    VECTOR("Vector", "org.matrix.vector.manager"),
    LSPOSED("LSPosed", "org.lsposed.manager"),
}

/** [canRequest] is true if the framework can ask the user to add this missing scope. */
data class ScopeEntry(
    val target: HookTarget,
    val packageName: String,
    val scope: HookScope,
    /** What a restart of the device finishes for this target; null if it needs none. */
    val restart: RestartReason? = null,
    val canRequest: Boolean = false,
) {
    val needsRestart: Boolean get() = restart != null
}

data class HookScopes(
    val entries: List<ScopeEntry> = emptyList(),
    val manager: HookManager? = null,
    val connected: Boolean = false,
    val discoveryComplete: Boolean = true,
) {
    val system: HookScope get() = scopeOf(HookTarget.SYSTEM)
    val contacts: HookScope get() = scopeOf(HookTarget.CONTACTS)
    val missing: Int get() = entries.count { it.scope == HookScope.EXCLUDED }
    val pending: Int get() = entries.count { it.needsRestart }

    /** What restarting the device finishes, an update before anything else; null if nothing waits for it. */
    val restart: RestartReason? get() = entries.mapNotNull { it.restart }.maxOrNull()
    val unknown: Boolean get() = !discoveryComplete || entries.isEmpty() || entries.any { it.scope == HookScope.UNKNOWN }

    /** The hooks in system_server, which report [health]. */
    fun systemHooks(health: Map<SandboxPart, SandboxHookState>): SystemHooks = SystemHooks(health, system, entryOf(HookTarget.SYSTEM)?.restart)

    private fun entryOf(target: HookTarget) = entries.firstOrNull { it.target == target }
    private fun scopeOf(target: HookTarget) = entryOf(target)?.scope ?: HookScope.UNKNOWN
}
