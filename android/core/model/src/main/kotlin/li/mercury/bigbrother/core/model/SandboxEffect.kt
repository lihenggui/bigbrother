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

/** Whether an item that is on is in effect, and if not, what puts it in effect. */
enum class SandboxEffect {
    FULL,

    /** In effect, except for a part it does not depend on ([SandboxItem.failing]). */
    PARTLY,
    PARTLY_UNTIL_DEVICE_RESTART,
    AFTER_APP_RESTART,
    AFTER_DEVICE_RESTART,

    /** No restart brings it back. */
    NONE,
}

/** What a restart of the device finishes. */
enum class RestartReason { SETUP, UPDATE }

/** Why a hook in system_server is not in place, in the order the pages show them. */
enum class HookProblem { DEGRADED, INCOMPATIBLE, UNKNOWN, NOT_SELECTED, AWAITS_RESTART }

/** The hooks in system_server, but for the one for visible apps: without it more is hidden, not less. */
val SYSTEM_HOOKS: Set<SandboxPart> = setOf(
    SandboxPart.ANDROID_ID_HOOK,
    SandboxPart.APP_LIST_HOOK,
    SandboxPart.URI_GRANTS_HOOK,
    SandboxPart.AD_ID_HOOK,
    SandboxPart.PERMISSIONS_HOOK,
    SandboxPart.LEGACY_ACCESS_HOOK,
    SandboxPart.PROJECTION_HOOK,
    SandboxPart.GROUPS_HOOK,
    SandboxPart.KEPT_ANSWERS_HOOK,
    SandboxPart.USB_STATE_HOOK,
    SandboxPart.ACCESSIBILITY_HOOK,
    SandboxPart.APP_NAMES_HOOK,
    SandboxPart.CLIPBOARD_HOOK,
)

/** The state of the hooks in system_server: what each reports, and whether the framework loads them there. */
data class SystemHooks(
    val health: Map<SandboxPart, SandboxHookState> = emptyMap(),
    val scope: HookScope = HookScope.UNKNOWN,
    private val knownRestart: RestartReason? = null,
) {
    private val anyLoaded: Boolean get() = health.any { (part, state) -> part in SYSTEM_HOOKS && state != SandboxHookState.NOT_LOADED }

    /** As the framework tells it. If it does not, a hook that is loaded points to an older module. */
    val restartReason: RestartReason get() = knownRestart ?: if (anyLoaded) RestartReason.UPDATE else RestartReason.SETUP

    /** Why [part], a hook that is not in place, is not. */
    fun problemOf(part: SandboxPart): HookProblem = when (health[part]) {
        SandboxHookState.NOT_LOADED -> when (scope) {
            HookScope.EXCLUDED -> HookProblem.NOT_SELECTED

            HookScope.SELECTED -> HookProblem.AWAITS_RESTART

            // The current module is loaded, but this hook did not start.
            HookScope.LOADED -> HookProblem.DEGRADED

            // Some frameworks do not report the scope. If other hooks are loaded, an older module is running.
            HookScope.UNKNOWN -> if (anyLoaded) HookProblem.AWAITS_RESTART else HookProblem.NOT_SELECTED
        }

        SandboxHookState.INCOMPATIBLE -> HookProblem.INCOMPATIBLE

        SandboxHookState.DEGRADED -> HookProblem.DEGRADED

        SandboxHookState.WORKING, null -> HookProblem.UNKNOWN
    }

    /** Whether [part] is in place once the device restarts. */
    fun awaitsRestart(part: SandboxPart): Boolean = part == SandboxPart.ANSWER_KEPT || problemOf(part) == HookProblem.AWAITS_RESTART
}

/** Whether this item, if it is on, is in effect without its parts in [unmet]. */
fun SandboxItem.effect(unmet: Set<SandboxPart>, hooks: SystemHooks): SandboxEffect {
    val failing = failing(unmet)
    return when {
        unmet.isEmpty() -> SandboxEffect.FULL
        failing.isEmpty() -> if (unmet.all(hooks::awaitsRestart)) SandboxEffect.PARTLY_UNTIL_DEVICE_RESTART else SandboxEffect.PARTLY
        failing == setOf(SandboxPart.DEVICE_STATE) -> SandboxEffect.AFTER_APP_RESTART
        failing.all { it == SandboxPart.DEVICE_STATE || hooks.awaitsRestart(it) } -> SandboxEffect.AFTER_DEVICE_RESTART
        else -> SandboxEffect.NONE
    }
}

/** The restart these wait for, or null. Restarting the device also restarts the apps. */
fun Collection<SandboxEffect>.restart(): SandboxEffect? = listOf(SandboxEffect.AFTER_DEVICE_RESTART, SandboxEffect.AFTER_APP_RESTART).firstOrNull { it in this }

/** What is wrong with one isolated app. */
sealed interface AppReport {
    data class NotInEffect(val items: Set<SandboxItem>) : AppReport

    /** Its Android restrictions are still being read back. */
    data object Checking : AppReport

    /** [effect] tells which restart it waits for. */
    data class Restart(val effect: SandboxEffect) : AppReport
}

/** The most serious thing wrong with this app, or null. [covered] holds the parts of items that the page already reports for all apps. */
fun SandboxedApp.report(hooks: SystemHooks, covered: Map<SandboxItem, Set<SandboxPart>> = emptyMap()): AppReport? {
    val failed = mutableSetOf<SandboxItem>()
    val waiting = mutableSetOf<SandboxEffect>()
    for ((item, unmet) in lacking) {
        val own = item.failing(unmet) - covered[item].orEmpty()
        // Judged with the covered parts: a restart does not help an item that lacks one for good.
        val effect = item.effect(unmet, hooks)
        if (effect == SandboxEffect.NONE && own.any { it != SandboxPart.DEVICE_STATE && !hooks.awaitsRestart(it) }) failed += item
        if (effect != SandboxEffect.NONE && own.isNotEmpty()) waiting += effect
    }
    val checking = appOpsChecking && items.any { (item, mode) -> mode.isOn && SandboxPart.APP_OPS in unmet[item].orEmpty() - covered[item].orEmpty() }
    return when {
        failed.isNotEmpty() -> AppReport.NotInEffect(failed)
        checking -> AppReport.Checking
        else -> waiting.restart()?.let(AppReport::Restart)
    }
}
