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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.ContactField
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestContactRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactPickerViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private fun field(id: Long, value: String, kind: ContactField.Kind = ContactField.Kind.PHONE) = ContactField(1, kind, value, ContactGrant.forRow(id, 1, 1, 0, kind.name, value))

    private val phone = field(1, "5550101")
    private val name = field(2, "Robin", ContactField.Kind.NAME)
    private val repo = TestContactRepository(listOf(phone, name))

    private fun TestScope.picker(user: Int = 0, repository: TestContactRepository = repo): ContactPickerViewModel {
        val vm = ContactPickerViewModel(repository, main.testDispatcher, user)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        return vm
    }

    @Test
    fun givenPhoneOnly_whenFilteringAndPreviewing_thenNameIsNotShared() = runTest {
        val vm = picker()
        runCurrent()
        assertEquals(0, repo.reads)
        vm.open(SandboxMode.ON, false, false)
        vm.search("rOb")
        vm.toggle(phone.grant)
        vm.showSelected(true)
        vm.showPreview(true)
        runCurrent()
        assertEquals("Robin", vm.uiState.value.contacts!!.single().title)
        assertEquals(listOf(phone), vm.uiState.value.preview.single().fields)
        vm.search("unmatched")
        runCurrent()
        assertTrue(vm.uiState.value.contacts!!.isEmpty())
        assertEquals("5550101", vm.uiState.value.preview.single().title)
        assertEquals(1, repo.reads)
    }

    @Test
    fun givenChangedNumber_whenOpened_thenRequiresExplicitReplacement() = runTest {
        val old = field(1, "5550199").grant
        val vm = picker()
        vm.open(SandboxMode.SelectedContacts(setOf(old)), false, true)
        runCurrent()
        assertEquals(setOf(old), vm.uiState.value.unavailable)
        assertTrue(vm.uiState.value.preview.isEmpty())
        vm.toggle(phone.grant)
        runCurrent()
        assertTrue(vm.uiState.value.unavailable.isEmpty())
        assertEquals(setOf(phone.grant), vm.uiState.value.selected)
    }

    @Test
    fun givenInheritedList_whenSavedTwiceDuringWrite_thenOneWriteAndRetryKeepsDraft() = runTest {
        val original = SandboxMode.SelectedContacts(setOf(phone.grant))
        val vm = picker()
        vm.open(original, true, false)
        runCurrent()
        assertTrue(vm.uiState.value.canSave)
        val calls = mutableListOf<SandboxMode>()
        lateinit var result: (LoadFailure?) -> Unit
        repeat(2) {
            vm.save { mode, done ->
                calls.add(mode)
                result = done
            }
        }
        vm.requestClose()
        vm.toggle(name.grant)
        result(LoadFailure.NoRoot)
        runCurrent()
        assertEquals(listOf<SandboxMode>(original), calls)
        assertEquals(LoadFailure.NoRoot, vm.uiState.value.saveError)
        assertEquals(setOf(phone.grant), vm.uiState.value.selected)
        vm.save { mode, done ->
            calls.add(mode)
            done(null)
        }
        runCurrent()
        assertEquals(2, calls.size)
        assertFalse(vm.uiState.value.open)
        assertNull(vm.uiState.value.contacts)
    }

    @Test
    fun givenSavedList_whenClearing_thenConfirmBeforeReturningToEmptyList() = runTest {
        val vm = picker()
        vm.open(SandboxMode.SelectedContacts(setOf(phone.grant)), false, false)
        runCurrent()
        vm.clear()
        runCurrent()
        assertEquals(setOf(phone.grant), vm.uiState.value.selected)
        vm.confirm()
        vm.requestClose()
        runCurrent()
        assertEquals(ContactConfirmation.DISCARD, vm.uiState.value.confirmation)
        vm.dismissConfirmation()
        var saved: SandboxMode? = null
        vm.save { mode, done ->
            saved = mode
            done(null)
        }
        assertEquals(SandboxMode.ON, saved)
    }

    @Test
    fun givenFullList_whenAddingAnotherField_thenOriginalGrantsAreKept() = runTest {
        val rows = (1L..49L).map { field(it, it.toString()) }
        val vm = picker(repository = TestContactRepository(rows))
        val full = rows.take(48).map { it.grant }.toSet()
        vm.open(SandboxMode.SelectedContacts(full), false, false)
        vm.toggle(rows.last().grant)
        runCurrent()
        assertEquals(full, vm.uiState.value.selected)
        assertFalse(vm.uiState.value.canSave)
    }

    @Test
    fun givenSecondaryUser_whenOpening_thenNeverReadsPrimaryContacts() = runTest {
        val vm = picker(user = 10)
        vm.open(SandboxMode.ON, false, false)
        runCurrent()
        assertEquals(0, repo.reads)
        assertFalse(vm.uiState.value.open)
    }

    @Test
    fun givenSaveInProgress_whenScreenReturns_thenQueryAndFailureSurviveWithoutAnotherRead() = runTest {
        val vm = ContactPickerViewModel(repo, main.testDispatcher, 0)
        fun observe() = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val first = observe()
        vm.open(SandboxMode.ON, false, false)
        vm.search("Robin")
        vm.toggle(name.grant)
        runCurrent()
        lateinit var finish: (LoadFailure?) -> Unit
        vm.save { _, done -> finish = done }
        first.cancel()
        advanceTimeBy(6_000)
        repo.failure = RecordsException.NoRoot()
        observe()
        runCurrent()
        assertTrue(vm.uiState.value.saving)
        assertEquals("Robin", vm.uiState.value.query)
        assertEquals(1, repo.reads)
        finish(LoadFailure.NoRoot)
        runCurrent()
        assertEquals(LoadFailure.NoRoot, vm.uiState.value.saveError)
        assertEquals(setOf(name.grant), vm.uiState.value.selected)
    }

    @Test
    fun givenFailedPreview_whenClosing_thenOnePressClosesThePicker() = runTest {
        val vm = picker()
        repo.failure = RecordsException.NoRoot()
        vm.open(SandboxMode.SelectedContacts(setOf(phone.grant)), false, true)
        runCurrent()
        vm.requestClose()
        runCurrent()
        assertFalse(vm.uiState.value.open)
    }

    @Test
    fun givenReadFailure_whenRetrying_thenLoadOnceMore() = runTest {
        val vm = picker()
        repo.failure = RecordsException.NoRoot()
        vm.open(SandboxMode.ON, false, false)
        runCurrent()
        assertEquals(LoadFailure.NoRoot, vm.uiState.value.failure)
        repo.failure = null
        vm.retry()
        runCurrent()
        assertEquals(2, repo.reads)
        assertEquals(1, vm.uiState.value.contacts!!.size)
    }
}
