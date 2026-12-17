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

package li.mercury.bigbrother.hook

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HookThreadsTest {
    @Test
    fun givenThrowingHookThread_whenStarted_thenUncaughtHandlerCapturesFailure() {
        val caught = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        val thread = HookThreads.thread(
            name = "test-hook-thread",
            daemon = true,
            onUncaught = {
                caught.set(it)
                done.countDown()
            },
        ) {
            throw IllegalStateException("boom")
        }
        assertNotNull(thread.uncaughtExceptionHandler)
        thread.start()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("boom", caught.get()?.message)
    }

    @Test
    fun givenThrowingCallbackInUncaughtHandler_whenInvoked_thenDoesNotPropagate() {
        val handler = HookThreads.handler("test-hook-thread") {
            throw AssertionError("callback failed")
        }
        handler.uncaughtException(Thread.currentThread(), RuntimeException("original"))
    }
}
