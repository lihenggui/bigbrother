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

package li.mercury.bigbrother.feature.jail.impl

import li.mercury.bigbrother.core.model.HookProblem
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.RestartReason
import li.mercury.bigbrother.core.model.SYSTEM_HOOKS
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.ScopeEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HookNoticesTest {
    @Test
    fun givenAnOlderHookRunning_whenListed_thenOneNoticeNamesWhatAwaitsTheRestart() {
        val state = JailUiState(status = status(NEW_HOOKS to SandboxHookState.NOT_LOADED))
        assertEquals(listOf(HookNotice(HookProblem.AWAITS_RESTART, listOf(SandboxItem.DEBUG_STATE, SandboxItem.ACCESSIBILITY_STATE))), state.hookNotices)
    }

    @Test
    fun givenAnItemOffEverywhere_whenListed_thenTheNoticeDoesNotNameIt() {
        val global = mapOf(SandboxItem.DEBUG_STATE to SandboxMode.OFF)
        val state = JailUiState(global = global, status = status(NEW_HOOKS to SandboxHookState.NOT_LOADED))
        assertEquals(listOf(SandboxItem.ACCESSIBILITY_STATE), state.hookNotices.single().items)

        val withApp = state.copy(apps = listOf(app(SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK), status = state.status)))
        assertEquals(listOf(SandboxItem.DEBUG_STATE), withApp.hookNotices.single().items)
    }

    @Test
    fun givenAHookThatStopped_whenOthersAwaitARestart_thenOneNoticeAsksForIt() {
        val state = JailUiState(status = status(setOf(SandboxPart.ANDROID_ID_HOOK) to SandboxHookState.DEGRADED, NEW_HOOKS to SandboxHookState.NOT_LOADED))
        val items = listOf(SandboxItem.DEVICE_IDS, SandboxItem.DEBUG_STATE, SandboxItem.ACCESSIBILITY_STATE)
        assertEquals(listOf(HookNotice(HookProblem.DEGRADED, items)), state.hookNotices)
    }

    @Test
    fun givenAHookAndroidDoesNotSupport_whenOthersAwaitARestart_thenEachIsToldWithItsItems() {
        val state = JailUiState(status = status(setOf(SandboxPart.ANDROID_ID_HOOK) to SandboxHookState.INCOMPATIBLE, NEW_HOOKS to SandboxHookState.NOT_LOADED))
        val expected = listOf(
            HookNotice(HookProblem.INCOMPATIBLE, listOf(SandboxItem.DEVICE_IDS)),
            HookNotice(HookProblem.AWAITS_RESTART, listOf(SandboxItem.DEBUG_STATE, SandboxItem.ACCESSIBILITY_STATE)),
        )
        assertEquals(expected, state.hookNotices)
    }

    @Test
    fun givenHooksThatFailForDifferentReasons_whenListed_thenEachReasonIsToldWithItsItems() {
        val stopped = setOf(SandboxPart.ANDROID_ID_HOOK) to SandboxHookState.DEGRADED
        val unsupported = setOf(SandboxPart.USB_STATE_HOOK) to SandboxHookState.INCOMPATIBLE
        val expected = listOf(
            HookNotice(HookProblem.DEGRADED, listOf(SandboxItem.DEVICE_IDS)),
            HookNotice(HookProblem.INCOMPATIBLE, listOf(SandboxItem.DEBUG_STATE)),
        )
        assertEquals(expected, JailUiState(status = status(stopped, unsupported)).hookNotices)

        val notSelected = JailUiState(status = status(stopped, NEW_HOOKS to SandboxHookState.NOT_LOADED), scopes = scopes(HookScope.EXCLUDED))
        assertEquals(listOf(HookProblem.DEGRADED, HookProblem.NOT_SELECTED), notSelected.hookNotices.map { it.problem })
    }

    @Test
    fun givenAHookThatOnlyAnAppNeeds_whenListed_thenTheNoticeNamesItsItem() {
        val unsupported = status(setOf(SandboxPart.PROJECTION_HOOK) to SandboxHookState.INCOMPATIBLE)
        assertEquals(emptyList(), JailUiState(status = unsupported).hookNotices)

        val state = JailUiState(apps = listOf(app(SandboxItem.SCREEN_CONTENT to setOf(SandboxPart.PROJECTION_HOOK), status = unsupported)))
        assertEquals(listOf(HookNotice(HookProblem.INCOMPATIBLE, listOf(SandboxItem.SCREEN_CONTENT))), state.hookNotices)
    }

    @Test
    fun givenAnItemLackingTwoHooks_whenOnlyOneAwaitsARestart_thenTheRestartIsNotSaidToBringItBack() {
        val status = status(setOf(SandboxPart.ANDROID_ID_HOOK) to SandboxHookState.INCOMPATIBLE, setOf(SandboxPart.PERMISSIONS_HOOK) to SandboxHookState.NOT_LOADED)
        val broken = app(SandboxItem.DEVICE_IDS to setOf(SandboxPart.ANDROID_ID_HOOK, SandboxPart.PERMISSIONS_HOOK), status = status)
        val expected = listOf(HookNotice(HookProblem.INCOMPATIBLE, listOf(SandboxItem.DEVICE_IDS)), HookNotice(HookProblem.AWAITS_RESTART, emptyList()))
        assertEquals(expected, JailUiState(apps = listOf(broken)).hookNotices)
    }

    @Test
    fun givenAnAppWithAProblemOfItsOwn_whenOthersAwaitARestart_thenTheNoticeStillNamesTheItem() {
        val status = status(NEW_HOOKS to SandboxHookState.NOT_LOADED)
        val waiting = app(SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK), status = status)
        val broken = app(SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.MOUNT_START_FAILED), status = status)
        val state = JailUiState(apps = listOf(broken, waiting), status = status)
        assertEquals(listOf(HookNotice(HookProblem.AWAITS_RESTART, listOf(SandboxItem.DEBUG_STATE))), state.hookNotices)
    }

    @Test
    fun givenAClipboardThatAsks_whenItsHookStops_thenTheNoticeNamesIt() {
        val status = status(setOf(SandboxPart.CLIPBOARD_HOOK) to SandboxHookState.DEGRADED)
        assertEquals(emptyList(), JailUiState(status = status).hookNotices)
        val asking = JailUiState(global = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK), status = status)
        assertEquals(listOf(HookNotice(HookProblem.DEGRADED, listOf(SandboxItem.CLIPBOARD))), asking.hookNotices)
    }

    @Test
    fun givenChosenVisibleApps_whenTheirHookStops_thenNoNoticeSaysMoreIsExposed() {
        val status = status(setOf(SandboxPart.VISIBLE_APPS_HOOK) to SandboxHookState.DEGRADED)
        val chosen = JailUiState(global = mapOf(SandboxItem.INSTALLED_APPS to SandboxMode.Allow(setOf("com.example.shopping"))), status = status)
        assertEquals(emptyList(), chosen.hookNotices)

        val others = status(setOf(SandboxPart.VISIBLE_APPS_HOOK) to SandboxHookState.NOT_LOADED, setOf(SandboxPart.ANDROID_ID_HOOK) to SandboxHookState.DEGRADED)
        assertEquals(listOf(HookNotice(HookProblem.DEGRADED, listOf(SandboxItem.DEVICE_IDS))), chosen.copy(status = others).hookNotices)
    }

    @Test
    fun givenChosenVisibleApps_whenTheirHookIsNotInPlace_thenTheGlobalSettingsKnowWhy() {
        val hook = setOf(SandboxPart.VISIBLE_APPS_HOOK)
        val state = JailSettingsUiState(
            global = mapOf(SandboxItem.INSTALLED_APPS to SandboxMode.Allow(setOf("com.example.shopping"))),
            status = status(hook to SandboxHookState.DEGRADED),
        )
        assertEquals(setOf(HookProblem.DEGRADED), state.hookProblems)
        assertEquals(emptySet(), state.copy(global = emptyMap()).hookProblems)

        val updated = state.copy(status = status(hook to SandboxHookState.NOT_LOADED), scopes = HookScopes(listOf(ScopeEntry(HookTarget.SYSTEM, "system", HookScope.SELECTED))))
        assertEquals(setOf(HookProblem.AWAITS_RESTART), updated.hookProblems)
    }

    @Test
    fun givenAStatusReadBeforeTheApps_whenTheHooksWorkByNow_thenTheAppsAreBelieved() {
        val state = JailUiState(apps = listOf(app(status = status())), status = status(NEW_HOOKS to SandboxHookState.NOT_LOADED))
        assertEquals(emptyList(), state.hookNotices)
    }

    @Test
    fun givenAFailureNoRestartEnds_whenAnAppStillRunsFromBefore_thenItsRowAsksToRestartIt() {
        val state = JailUiState(status = status(setOf(SandboxPart.USB_STATE_HOOK) to SandboxHookState.INCOMPATIBLE).copy(gate = false, appOps = false))
        val covered = state.covered.getValue(SandboxItem.DEBUG_STATE)
        assertEquals(SYSTEM_HOOKS + setOf(SandboxPart.MOUNTS, SandboxPart.APP_OPS), covered)
    }

    @Test
    fun givenNoMounts_whenTheNetworkIsBlocked_thenTheRowsStillTellThatNamesAreLookedUp() {
        val state = JailUiState(status = status().copy(gate = false))
        assertTrue(SandboxPart.MOUNTS in state.covered.getValue(SandboxItem.STORAGE))
        assertFalse(SandboxPart.MOUNTS in state.covered.getValue(SandboxItem.NETWORK))
    }

    @Test
    fun givenAReplacementThatFailed_whenNoHookIsLoaded_thenTheNoticeSpeaksOfTheUpdate() {
        val none = JailUiState(status = status(SYSTEM_HOOKS to SandboxHookState.NOT_LOADED))
        assertEquals(RestartReason.SETUP, none.copy(scopes = scopes(HookScope.SELECTED)).hooks.restartReason)
        assertEquals(RestartReason.UPDATE, none.copy(scopes = scopes(HookScope.SELECTED, RestartReason.UPDATE)).hooks.restartReason)
    }

    @Test
    fun givenNoHookLoaded_whenListed_thenTheScopeDecidesBetweenSelectingItAndRestarting() {
        val state = JailUiState(status = status(SYSTEM_HOOKS to SandboxHookState.NOT_LOADED))
        assertEquals(listOf(HookProblem.NOT_SELECTED), state.hookNotices.map { it.problem })
        assertEquals(listOf(HookProblem.AWAITS_RESTART), state.copy(scopes = scopes(HookScope.SELECTED)).hookNotices.map { it.problem })
    }

    @Test
    fun givenACardAsksForADeviceRestart_whenAnAppStillRunsFromBefore_thenItsRowDoesNotAskAgain() {
        val awaiting = JailUiState(status = status(NEW_HOOKS to SandboxHookState.NOT_LOADED))
        val running = setOf(SandboxPart.DEVICE_STATE, SandboxPart.ANSWER_KEPT)
        assertEquals(SYSTEM_HOOKS + running, awaiting.covered.getValue(SandboxItem.DEBUG_STATE))

        val working = JailUiState(status = status())
        assertEquals(SYSTEM_HOOKS, working.covered.getValue(SandboxItem.DEBUG_STATE))
        assertEquals(emptyList(), working.hookNotices)
    }

    /** An app whose items in [unmet] are on and lack those parts, as listed under [status]. */
    private fun app(vararg unmet: Pair<SandboxItem, Set<SandboxPart>>, status: SandboxStatus?) = IsolatedApp(
        SandboxedApp(
            uid = 10156,
            packageName = "com.example.notes",
            enabled = true,
            created = 0,
            settings = emptyMap(),
            items = unmet.associate { (item, _) -> item to SandboxMode.ON },
            unmet = unmet.toMap(),
            hookHealth = status?.hookHealth.orEmpty(),
        ),
        info = null,
    )

    private fun scopes(system: HookScope, restart: RestartReason? = null) = HookScopes(listOf(ScopeEntry(HookTarget.SYSTEM, "system", system, restart)))

    private fun status(vararg states: Pair<Set<SandboxPart>, SandboxHookState>): SandboxStatus {
        val health = SYSTEM_HOOKS.associateWith { SandboxHookState.WORKING } + states.flatMap { (parts, state) -> parts.map { it to state } }
        fun works(part: SandboxPart) = health[part] == SandboxHookState.WORKING
        return SandboxStatus(
            gate = true,
            appOps = true,
            androidIdHook = works(SandboxPart.ANDROID_ID_HOOK),
            appListHook = works(SandboxPart.APP_LIST_HOOK),
            uriGrantsHook = works(SandboxPart.URI_GRANTS_HOOK),
            adIdHook = works(SandboxPart.AD_ID_HOOK),
            permissionsHook = works(SandboxPart.PERMISSIONS_HOOK),
            projectionHook = works(SandboxPart.PROJECTION_HOOK),
            hookHealth = health,
        )
    }

    private companion object {
        val NEW_HOOKS = setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.ACCESSIBILITY_HOOK, SandboxPart.APP_NAMES_HOOK)
    }
}
