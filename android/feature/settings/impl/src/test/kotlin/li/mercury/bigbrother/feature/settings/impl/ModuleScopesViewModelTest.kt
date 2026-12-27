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

package li.mercury.bigbrother.feature.settings.impl

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.data.sampleScopes
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import org.junit.Rule
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class ModuleScopesViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val hooks = TestHookStatusRepository()
    private val settings = TestUserDataRepository()

    @Test
    fun givenManagerChangesWhilePaused_whenResumed_thenReadScopeAndLauncherAgain() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertEquals(0, hooks.reads)
        hooks.framework.value = sampleScopes()
        hooks.launcher = "com.example.manager.Launcher"
        model.refresh()
        runCurrent()
        assertEquals(3, model.uiState.value.scopes?.missing)
        assertEquals(hooks.launcher, model.uiState.value.launcher)
        model.pause()
        runCurrent()
        hooks.framework.value = HookScopes()
        runCurrent()
        assertEquals(1, hooks.reads)
        model.refresh()
        runCurrent()
        assertEquals(2, hooks.reads)
        assertEquals(false, model.uiState.value.scopes?.connected)
        assertNull(model.uiState.value.launcher)
        assertEquals(0, hooks.checks)
    }

    @Test
    fun givenLongManagerVisit_whenScreenStartsAgain_thenRetainListUntilNewRead() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        hooks.framework.value = sampleScopes()
        val first = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.refresh()
        runCurrent()
        model.pause()
        first.cancel()
        advanceTimeBy(6_000)
        hooks.framework.value = HookScopes()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertEquals(3, model.uiState.value.scopes?.missing)
        model.refresh()
        runCurrent()
        assertEquals(false, model.uiState.value.scopes?.connected)
        assertEquals(2, hooks.reads)
    }

    @Test
    fun givenReminderWriteFails_whenRetried_thenKeepScopeVisibleAndUpdatePreference() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        hooks.framework.value = sampleScopes()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.refresh()
        settings.writeFailure = IOException()
        model.setShowReminder(false)
        runCurrent()
        assertEquals(true, model.uiState.value.showReminder)
        val failure = assertNotNull(model.uiState.value.message)
        settings.writeFailure = null
        model.onMessageShown(failure, retry = true)
        runCurrent()
        assertEquals(false, model.uiState.value.showReminder)
        assertEquals(3, model.uiState.value.scopes?.missing)
        assertNull(model.uiState.value.message)
    }

    @Test
    fun givenMissingScopes_whenRequestIsApproved_thenReadScopesAgain() = runTest {
        val model = shownModel()
        assertEquals(3, model.uiState.value.requestable.size)
        model.addScopes(model.uiState.value.requestable)
        model.addScopes(model.uiState.value.requestable)
        runCurrent()
        assertEquals(ScopeRequest.WAITING, model.uiState.value.request)
        assertEquals(listOf(setOf("com.example.contacts", "com.example.media", "com.example.calendar")), hooks.requests)
        assertEquals(1, hooks.reads)
        hooks.answer.complete(true)
        runCurrent()
        assertEquals(ScopeRequest.NONE, model.uiState.value.request)
        assertEquals(2, hooks.reads)
    }

    @Test
    fun givenMissingScopes_whenRequestFails_thenOfferTheManager() = runTest {
        val model = shownModel()
        model.addScopes(model.uiState.value.requestable)
        hooks.answer.complete(false)
        runCurrent()
        assertEquals(ScopeRequest.FAILED, model.uiState.value.request)
        assertEquals(emptyList(), model.uiState.value.requestable)
        assertEquals(2, hooks.reads)
    }

    @Test
    fun givenPendingRequest_whenCancelled_thenIgnoreTheAnswerAndAllowAnotherRequest() = runTest {
        val model = shownModel()
        model.addScopes(model.uiState.value.requestable)
        runCurrent()
        model.cancelRequest()
        hooks.answer.complete(false)
        runCurrent()
        assertEquals(ScopeRequest.NONE, model.uiState.value.request)
        assertEquals(3, model.uiState.value.requestable.size)
        hooks.answer = CompletableDeferred()
        model.addScopes(model.uiState.value.requestable.take(1))
        runCurrent()
        assertEquals(ScopeRequest.WAITING, model.uiState.value.request)
        assertEquals(setOf("com.example.contacts"), hooks.requests.last())
    }

    @Test
    fun givenFailedRequest_whenCancelArrivesLate_thenKeepTheInstructions() = runTest {
        val model = shownModel()
        model.addScopes(model.uiState.value.requestable)
        hooks.answer.complete(false)
        runCurrent()
        model.cancelRequest()
        runCurrent()
        assertEquals(ScopeRequest.FAILED, model.uiState.value.request)
    }

    private fun TestScope.shownModel(): ModuleScopesViewModel {
        val model = ModuleScopesViewModel(hooks, settings)
        hooks.framework.value = sampleScopes()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.refresh()
        runCurrent()
        return model
    }
}
