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

import io.github.libxposed.service.XposedService
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class ScopeRequestTest {
    private val packages = setOf("system", "com.android.providers.media.module")
    private val disconnected = MutableSharedFlow<Unit>()
    private lateinit var user: XposedService.OnScopeEventListener

    @Test
    fun givenOneAnswerPerPackage_whenEachIsApproved_thenWaitForTheLast() = runTest {
        val result = request()
        user.onScopeRequestApproved(listOf("system"))
        runCurrent()
        assertTrue(result.isActive)
        user.onScopeRequestApproved(listOf("com.android.providers.media.module"))
        assertTrue(result.await())
    }

    @Test
    fun givenOneAnswerForTheList_whenApproved_thenSucceed() = runTest {
        val result = request()
        user.onScopeRequestApproved(packages.toList())
        assertTrue(result.await())
    }

    @Test
    fun givenOnePackageApproved_whenAnotherIsRefused_thenFail() = runTest {
        val result = request()
        user.onScopeRequestApproved(listOf("system"))
        user.onScopeRequestFailed("Request denied by user")
        assertFailedNow(result)
    }

    @Test
    fun givenNoAnswer_whenTwoMinutesPass_thenFail() = runTest {
        val result = request()
        advanceTimeBy(2.minutes)
        assertTrue(result.isActive)
        assertFailedNow(result)
        user.onScopeRequestApproved(packages.toList())
    }

    @Test
    fun givenNoAnswer_whenFrameworkDisconnects_thenFail() = runTest {
        val result = request()
        disconnected.emit(Unit)
        assertFailedNow(result)
    }

    @Test
    fun givenUnusableService_whenRequested_thenFail() = runTest {
        assertFalse(awaitScopes(packages, disconnected) { throw SecurityException() })
    }

    /** Awaiting the result would skip to the timeout, which fails too. */
    private suspend fun TestScope.assertFailedNow(result: Deferred<Boolean>) {
        runCurrent()
        assertTrue(result.isCompleted)
        assertFalse(result.await())
    }

    private fun TestScope.request(): Deferred<Boolean> {
        val result = async(start = CoroutineStart.UNDISPATCHED) { awaitScopes(packages, disconnected) { user = it } }
        runCurrent()
        return result
    }
}
