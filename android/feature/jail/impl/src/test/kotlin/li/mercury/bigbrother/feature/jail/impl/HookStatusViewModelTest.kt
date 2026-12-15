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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.data.sampleScopes
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HookStatusViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()
    private val repo = TestHookStatusRepository()
    private val list = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32) + "+2." + "b".repeat(32)))

    private fun TestScope.monitor(): HookStatusViewModel {
        val vm = HookStatusViewModel(repo)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.refresh()
        runCurrent()
        return vm
    }

    @Test
    fun givenNewScope_whenReturningFromManager_thenReadAgainAndCheckOnlyWhileNeeded() = runTest {
        repo.framework.value = sampleScopes(contacts = HookScope.EXCLUDED)
        repo.ready = false
        val vm = monitor()
        assertEquals(1, repo.reads)
        assertEquals(0, repo.checks)
        vm.inspectContacts(true)
        runCurrent()
        assertEquals(R.string.jail_contacts_enable, vm.uiState.value.contactHint)
        vm.pause()
        runCurrent()
        repo.framework.value = sampleScopes(contacts = HookScope.SELECTED)
        runCurrent()
        assertEquals(R.string.jail_contacts_enable, vm.uiState.value.contactHint)
        vm.refresh()
        runCurrent()
        assertEquals(2, repo.reads)
        assertEquals(2, repo.checks)
        assertEquals(R.string.jail_contacts_restart, vm.uiState.value.contactHint)
        vm.inspectContacts(false)
        runCurrent()
        repo.ready = true
        vm.inspectContacts(true)
        runCurrent()
        assertNull(vm.uiState.value.contactHint)
        assertEquals(3, repo.checks)
    }

    @Test
    fun givenFailedRead_whenFrameworkReportsLoaded_thenKeepFilteringUnknown() = runTest {
        repo.framework.value = sampleScopes(contacts = HookScope.LOADED)
        val vm = monitor()
        vm.inspectContacts(true)
        runCurrent()
        assertEquals(R.string.jail_contacts_unknown, vm.uiState.value.contactHint)
        assertEquals(setOf(SandboxPart.CONTACTS_UNKNOWN), ContactControls(status = vm.uiState.value).globalUnmet(list))
    }

    @Test
    fun givenLateConnectionAndDeath_whenProviderMissing_thenOnlyChangeTheGuidance() = runTest {
        repo.ready = false
        val vm = monitor()
        vm.inspectContacts(true)
        runCurrent()
        assertEquals(R.string.jail_contacts_check_scope, vm.uiState.value.contactHint)
        repo.framework.value = sampleScopes(contacts = HookScope.LOADED)
        runCurrent()
        assertEquals(R.string.jail_contacts_inactive, vm.uiState.value.contactHint)
        repo.framework.value = HookScopes()
        runCurrent()
        assertEquals(R.string.jail_contacts_check_scope, vm.uiState.value.contactHint)
        assertEquals(1, repo.checks)
    }

    @Test
    fun givenLiveProvider_whenScopeIsUnavailableOrChanged_thenShowNoSetupHint() {
        for (scope in HookScope.entries) {
            val active = HookStatusUiState(sampleScopes(contacts = scope), ContactCheck.READY)
            assertNull(active.contactHint)
            assertEquals(emptySet(), ContactControls(status = active).globalUnmet(list))
        }
    }

    @Test
    fun givenSelectedSystemScope_whenHooksAreMissing_thenRecommendRestartUnlessIncompatible() {
        val parts = mapOf(
            SandboxPart.APP_LIST_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.ANDROID_ID_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.CLIPBOARD_HOOK to SandboxHookState.NOT_LOADED,
        )
        for (item in listOf(SandboxItem.INSTALLED_APPS, SandboxItem.DEVICE_IDS)) {
            val missing = item.parts.intersect(parts.keys)
            assertEquals(R.string.jail_not_in_effect_until_restart, notInEffect(item, missing, parts, HookScope.SELECTED))
            assertEquals(R.string.jail_not_in_effect_hook, notInEffect(item, missing, parts, HookScope.EXCLUDED))
            val incompatible = parts.mapValues { SandboxHookState.INCOMPATIBLE }
            assertEquals(R.string.jail_hook_incompatible, notInEffect(item, missing, incompatible, HookScope.SELECTED))
        }
        assertEquals(R.string.jail_hook_missing, askHint(HookScope.EXCLUDED, parts))
        assertEquals(R.string.jail_not_in_effect_until_restart, askHint(HookScope.SELECTED, parts))
    }

    @Test
    fun givenProbePendingOrSecondaryUser_whenShowingGlobalState_thenDoNotReportAProviderFailure() {
        val pending = ContactControls(status = HookStatusUiState())
        assertEquals(emptySet(), pending.globalUnmet(list))
        assertEquals(R.string.jail_status_checking, pending.globalHint(list))
        val unavailable = ContactControls(available = false, status = HookStatusUiState())
        assertEquals(emptySet(), unavailable.globalUnmet(list))
        assertNull(unavailable.globalHint(list))
        assertNull(pending.globalHint(SandboxMode.ON))
    }

    @Test
    fun givenUnavailableProvider_whenChangingList_thenOnlyNewGrantsNeedAWorkingHook() {
        val first = setOf(list.rows.values.first())
        assertFalse(addsContacts(list, first))
        assertFalse(addsContacts(list, emptySet()))
        assertTrue(addsContacts(SandboxMode.ON, first))
        assertTrue(addsContacts(SandboxMode.OFF, first))
        assertTrue(addsContacts(SandboxMode.SelectedContacts(first), list.rows.values.toSet()))
    }
}
