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

import kotlin.test.Test
import kotlin.test.assertEquals

class SandboxEffectTest {
    /** An older module runs in system_server: it has not heard of the hooks this version adds. */
    private val updated = SystemHooks(
        mapOf(
            SandboxPart.ANDROID_ID_HOOK to SandboxHookState.WORKING,
            SandboxPart.USB_STATE_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.APP_NAMES_HOOK to SandboxHookState.NOT_LOADED,
        ),
    )

    @Test
    fun givenAnOlderHookRunning_whenItemsNeedANewerOne_thenTheyAwaitADeviceRestart() {
        assertEquals(SandboxEffect.FULL, SandboxItem.DEBUG_STATE.effect(emptySet(), updated))
        assertEquals(SandboxEffect.AFTER_DEVICE_RESTART, SandboxItem.DEBUG_STATE.effect(setOf(SandboxPart.USB_STATE_HOOK), updated))
        assertEquals(SandboxEffect.FULL, SandboxItem.INSTALLED_APPS.effect(setOf(SandboxPart.APP_NAMES_HOOK), updated))
        assertEquals(RestartReason.UPDATE, updated.restartReason)
    }

    @Test
    fun givenAProcessThatStillSeesTheDevice_whenNothingElseIsMissing_thenAnAppRestartIsEnough() {
        val process = setOf(SandboxPart.DEVICE_STATE)
        assertEquals(SandboxEffect.AFTER_APP_RESTART, SandboxItem.DEBUG_STATE.effect(process, updated))
        assertEquals(SandboxEffect.AFTER_DEVICE_RESTART, SandboxItem.DEBUG_STATE.effect(process + SandboxPart.USB_STATE_HOOK, updated))
        assertEquals(SandboxEffect.NONE, SandboxItem.DEBUG_STATE.effect(process + SandboxPart.MOUNTS, updated))
    }

    @Test
    fun givenAnAnswerAServiceKeeps_whenNothingElseIsMissing_thenItAwaitsADeviceRestart() {
        val kept = setOf(SandboxPart.ANSWER_KEPT)
        assertEquals(SandboxEffect.AFTER_DEVICE_RESTART, SandboxItem.SCREEN_CONTENT.effect(kept, SystemHooks()))
        assertEquals(SandboxEffect.NONE, SandboxItem.SCREEN_CONTENT.effect(kept + SandboxPart.APP_OPS, SystemHooks()))
    }

    @Test
    fun givenASecondaryPartMissing_whenCoreEnforcementWorks_thenItemStaysInEffect() {
        assertEquals(SandboxEffect.FULL, SandboxItem.DEBUG_STATE.effect(setOf(SandboxPart.DEBUG_PORTS), updated))
        assertEquals(SandboxEffect.FULL, SandboxItem.NETWORK.effect(setOf(SandboxPart.MOUNTS), updated))
        val stopped = SystemHooks(mapOf(SandboxPart.URI_GRANTS_HOOK to SandboxHookState.DEGRADED))
        assertEquals(SandboxEffect.FULL, SandboxItem.STORAGE.effect(setOf(SandboxPart.URI_GRANTS_HOOK), stopped))
        assertEquals(SandboxEffect.NONE, SandboxItem.STORAGE.effect(setOf(SandboxPart.MOUNTS, SandboxPart.URI_GRANTS_HOOK), stopped))
    }

    @Test
    fun givenNoHookLoaded_whenTheScopeIsKnownOrNot_thenOnlyASelectedOneAwaitsARestart() {
        val part = SandboxPart.ANDROID_ID_HOOK
        val none = SystemHooks(SYSTEM_HOOKS.associateWith { SandboxHookState.NOT_LOADED })
        assertEquals(HookProblem.NOT_SELECTED, none.problemOf(part))
        assertEquals(HookProblem.NOT_SELECTED, none.copy(scope = HookScope.EXCLUDED).problemOf(part))
        assertEquals(HookProblem.AWAITS_RESTART, none.copy(scope = HookScope.SELECTED).problemOf(part))
        assertEquals(RestartReason.SETUP, none.restartReason)
    }

    @Test
    fun givenTheCurrentModuleLoaded_whenAHookIsNotThere_thenItHasStoppedWorking() {
        val hooks = SystemHooks(mapOf(SandboxPart.USB_STATE_HOOK to SandboxHookState.NOT_LOADED), HookScope.LOADED)
        assertEquals(HookProblem.DEGRADED, hooks.problemOf(SandboxPart.USB_STATE_HOOK))
        assertEquals(SandboxEffect.NONE, SandboxItem.DEBUG_STATE.effect(setOf(SandboxPart.USB_STATE_HOOK), hooks))
    }

    @Test
    fun givenItemsThatAwaitDifferentRestarts_whenAskedForOne_thenItIsThatOfTheDevice() {
        assertEquals(SandboxEffect.AFTER_DEVICE_RESTART, listOf(SandboxEffect.AFTER_APP_RESTART, SandboxEffect.AFTER_DEVICE_RESTART).restart())
        assertEquals(SandboxEffect.AFTER_APP_RESTART, listOf(SandboxEffect.NONE, SandboxEffect.AFTER_APP_RESTART).restart())
        assertEquals(null, listOf(SandboxEffect.FULL).restart())
    }

    @Test
    fun givenAHookThatReportsAFault_whenAskedWhy_thenARestartIsNotSaidToBringIt() {
        val part = SandboxPart.ANDROID_ID_HOOK
        val problems = mapOf(
            SandboxHookState.DEGRADED to HookProblem.DEGRADED,
            SandboxHookState.INCOMPATIBLE to HookProblem.INCOMPATIBLE,
        )
        for ((state, problem) in problems) {
            val hooks = SystemHooks(mapOf(part to state), HookScope.LOADED)
            assertEquals(problem, hooks.problemOf(part))
            assertEquals(SandboxEffect.NONE, SandboxItem.DEVICE_IDS.effect(setOf(part), hooks))
        }
        assertEquals(HookProblem.UNKNOWN, SystemHooks().problemOf(part))
    }

    @Test
    fun givenAnItemThatLacksAPartForGood_whenAnotherAwaitsARestart_thenTheAppIsNotSaidToNeedOne() {
        val app = app(SandboxItem.DEBUG_STATE to setOf(SandboxPart.MOUNTS, SandboxPart.DEVICE_STATE))
        assertEquals(AppReport.NotInEffect(setOf(SandboxItem.DEBUG_STATE)), app.report(updated))
        assertEquals(null, app.report(updated, covered = mapOf(SandboxItem.DEBUG_STATE to setOf(SandboxPart.MOUNTS))))
    }

    @Test
    fun givenPartsToldElsewhere_whenAnItemLacksOneOfItsOwn_thenOnlyThatItemIsReported() {
        val covered = SandboxItem.entries.associateWith { SYSTEM_HOOKS }
        val waiting = SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK)
        assertEquals(null, app(waiting).report(updated, covered))
        assertEquals(AppReport.NotInEffect(setOf(SandboxItem.NETWORK)), app(waiting, SandboxItem.NETWORK to setOf(SandboxPart.PACKET_FILTER)).report(updated, covered))
        assertEquals(AppReport.Restart(SandboxEffect.AFTER_APP_RESTART), app(waiting, SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE)).report(updated, covered))
    }

    @Test
    fun givenAnItemThatIsOff_whenItLacksParts_thenNothingIsReported() {
        val off = app(SandboxItem.DEBUG_STATE to setOf(SandboxPart.MOUNTS)).copy(items = mapOf(SandboxItem.DEBUG_STATE to SandboxMode.OFF))
        assertEquals(null, off.report(updated))
    }

    private fun app(vararg unmet: Pair<SandboxItem, Set<SandboxPart>>) = SandboxedApp(
        uid = 10156,
        packageName = "com.example.notes",
        enabled = true,
        created = 0,
        settings = emptyMap(),
        items = unmet.associate { (item, _) -> item to SandboxMode.ON },
        unmet = unmet.toMap(),
    )
}
