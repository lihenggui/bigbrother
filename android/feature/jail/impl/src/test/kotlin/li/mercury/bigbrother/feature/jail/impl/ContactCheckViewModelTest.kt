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
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import li.mercury.bigbrother.core.ui.R as UiR

@OptIn(ExperimentalCoroutinesApi::class)
class ContactCheckViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()
    private val repo = TestHookStatusRepository()
    private val list = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32) + "+2." + "b".repeat(32)))

    private fun TestScope.viewModel(): ContactCheckViewModel {
        val vm = ContactCheckViewModel(repo)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.refresh()
        runCurrent()
        return vm
    }

    @Test
    fun givenAMissingProvider_whenThePageIsLeftAndOpenedAgain_thenCheckedOnlyWhileNeeded() = runTest {
        repo.ready = false
        val vm = viewModel()
        assertEquals(0, repo.checks)
        vm.inspect(true)
        runCurrent()
        assertEquals(ContactCheck.MISSING, vm.uiState.value)
        vm.pause()
        runCurrent()
        assertEquals(ContactCheck.MISSING, vm.uiState.value)
        assertEquals(1, repo.checks)
        vm.refresh()
        runCurrent()
        assertEquals(2, repo.checks)
        vm.inspect(false)
        runCurrent()
        repo.ready = true
        vm.inspect(true)
        runCurrent()
        assertEquals(ContactCheck.READY, vm.uiState.value)
        assertEquals(3, repo.checks)
    }

    @Test
    fun givenAMissingProvider_whenTheScopesChange_thenCheckedAgainUnlessPaused() = runTest {
        repo.ready = false
        val vm = viewModel()
        vm.inspect(true)
        runCurrent()
        repo.ready = true
        vm.onScopesChanged()
        runCurrent()
        assertEquals(ContactCheck.READY, vm.uiState.value)
        vm.pause()
        runCurrent()
        vm.onScopesChanged()
        runCurrent()
        assertEquals(2, repo.checks)
    }

    @Test
    fun givenTheCheckFails_whenShown_thenFilteringStaysUnknown() = runTest {
        val vm = viewModel()
        vm.inspect(true)
        runCurrent()
        val status = ContactStatus(vm.uiState.value, HookScope.LOADED)
        assertEquals(R.string.jail_contacts_unknown, status.hint)
        assertEquals(setOf(SandboxPart.CONTACTS_UNKNOWN), ContactControls(status = status).globalUnmet(list))
    }

    @Test
    fun givenAMissingProvider_whenTheScopeIsKnownOrNot_thenItDecidesTheGuidance() {
        val hints = mapOf(
            HookScope.EXCLUDED to R.string.jail_contacts_enable,
            HookScope.SELECTED to R.string.jail_contacts_restart,
            HookScope.LOADED to R.string.jail_contacts_inactive,
            HookScope.UNKNOWN to R.string.jail_contacts_check_scope,
        )
        assertEquals(hints, HookScope.entries.associateWith { ContactStatus(ContactCheck.MISSING, it).hint })
    }

    @Test
    fun givenLiveProvider_whenScopeIsUnavailableOrChanged_thenShowNoSetupHint() {
        for (scope in HookScope.entries) {
            val active = ContactStatus(ContactCheck.READY, scope)
            assertNull(active.hint)
            assertEquals(emptySet(), ContactControls(status = active).globalUnmet(list))
        }
    }

    @Test
    fun givenTheClipboardHookMissing_whenAskIsNotOffered_thenTheHintFollowsTheScope() {
        val health = mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.NOT_LOADED)
        assertEquals(R.string.jail_hook_missing, askHint(SystemHooks(health, HookScope.EXCLUDED)))
        assertEquals(UiR.string.jail_not_in_effect_until_restart, askHint(SystemHooks(health, HookScope.SELECTED)))
    }

    @Test
    fun givenProbePendingOrSecondaryUser_whenShowingGlobalState_thenDoNotReportAProviderFailure() {
        val pending = ContactControls(status = ContactStatus())
        assertEquals(emptySet(), pending.globalUnmet(list))
        assertEquals(R.string.jail_status_checking, pending.globalHint(list))
        val unavailable = ContactControls(available = false, status = ContactStatus())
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
