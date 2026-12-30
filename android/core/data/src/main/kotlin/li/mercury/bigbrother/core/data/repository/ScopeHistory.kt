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

package li.mercury.bigbrother.core.data.repository

import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.RestartReason
import li.mercury.bigbrother.core.model.ScopeEntry

internal data class Provider(val packageName: String, val uid: Int, val process: String)
internal data class RunningModule(val uid: Int, val process: String, val state: ModuleState)
internal enum class ModuleState { CURRENT, OUTDATED, UNKNOWN }
internal data class FrameworkScope(
    val manager: HookManager?,
    val packages: Set<String>?,
    val running: List<RunningModule> = emptyList(),
    val canRequestSystem: Boolean = true,
)

/** Only the provider serving this user is relevant, even if both variants are installed. */
internal fun scopeTargets(resolve: (String) -> Provider?): Map<HookTarget, Provider> = buildMap {
    put(HookTarget.SYSTEM, Provider("system", 1000, "system"))
    fun add(target: HookTarget, authority: String, vararg supported: String) {
        val provider = resolve(authority) ?: return
        if (provider.packageName in supported) put(target, provider)
    }
    add(HookTarget.CONTACTS, "com.android.contacts", "com.android.providers.contacts", "com.samsung.android.providers.contacts")
    add(HookTarget.MEDIA, "media", "com.android.providers.media.module", "com.google.android.providers.media.module")
    add(HookTarget.STORAGE, "com.android.externalstorage.documents", "com.android.externalstorage")
    add(HookTarget.DOWNLOADS, "downloads", "com.android.providers.downloads")
    add(HookTarget.MESSAGES, "sms", "com.android.providers.telephony")
    add(HookTarget.CALENDAR, "com.android.calendar", "com.android.providers.calendar")
}

/** A process missing from runningTargets may simply be asleep. Recommend a restart
 * only for outdated code or a selection change observed since this app started. */
internal class ScopeHistory {
    private val awaitingLoad = mutableSetOf<String>()

    fun snapshot(targets: Map<HookTarget, Provider>, frameworks: List<FrameworkScope>, complete: Boolean = true): HookScopes {
        val entries = targets.map { (target, provider) ->
            val name = provider.packageName
            val selected = frameworks.filter { it.packages?.contains(name) == true }
            val processes = selected.flatMap { it.running }.filter { it.uid == provider.uid && it.process == provider.process }
            val scope = when {
                processes.any { it.state == ModuleState.CURRENT } -> HookScope.LOADED
                selected.isNotEmpty() -> HookScope.SELECTED
                frameworks.isEmpty() || frameworks.any { it.packages == null } -> HookScope.UNKNOWN
                else -> HookScope.EXCLUDED
            }
            when (scope) {
                HookScope.EXCLUDED -> awaitingLoad.add(name)
                HookScope.LOADED -> awaitingLoad.remove(name)
                else -> Unit
            }
            val restart = when {
                scope != HookScope.SELECTED -> null
                processes.any { it.state == ModuleState.OUTDATED } -> RestartReason.UPDATE
                name in awaitingLoad -> RestartReason.SETUP
                else -> null
            }
            // With two frameworks connected, there is no telling which one to ask.
            val framework = frameworks.singleOrNull()
            val canRequest = scope == HookScope.EXCLUDED && framework != null && (target != HookTarget.SYSTEM || framework.canRequestSystem)
            ScopeEntry(target, name, scope, restart, canRequest)
        }
        return HookScopes(entries, frameworks.singleOrNull()?.manager, frameworks.isNotEmpty(), complete)
    }
}
