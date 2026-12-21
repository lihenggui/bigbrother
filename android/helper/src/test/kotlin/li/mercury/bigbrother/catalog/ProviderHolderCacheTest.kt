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

package li.mercury.bigbrother.catalog

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ProviderHolderCacheTest {
    private class FakeHolder(val id: Int, @Volatile var alive: Boolean = true)

    @Test
    fun givenCachedDeadHolder_whenRequestedAgain_thenReleasesOldTokenOnceAndReacquires() {
        val nextId = AtomicInteger(0)
        val released = mutableListOf<Pair<Int, String>>()
        val cache = ProviderHolderCache(
            acquire = { _ ->
                val id = nextId.incrementAndGet()
                "tok-$id" to FakeHolder(id)
            },
            isAlive = { it.alive },
            release = { userId, token -> released += userId to token },
        )

        val first = cache.get(0)
        assertSame(first, cache.get(0))
        first.alive = false

        val second = cache.get(0)
        assertEquals(2, second.id)
        assertEquals(listOf(0 to "tok-1"), released)

        cache.releaseAll()
        assertEquals(listOf(0 to "tok-1", 0 to "tok-2"), released)
    }

    @Test
    fun givenConcurrentAcquisitions_whenSecondDisplaced_thenEveryTokenReleasedExactlyOnce() {
        val enteredAcquire = CountDownLatch(2)
        val allowFinish = CountDownLatch(1)
        val nextId = AtomicInteger(0)
        val released = java.util.Collections.synchronizedList(mutableListOf<String>())
        val cache = ProviderHolderCache(
            acquire = { _ ->
                val id = nextId.incrementAndGet()
                enteredAcquire.countDown()
                allowFinish.await()
                "tok-$id" to FakeHolder(id)
            },
            isAlive = { it.alive },
            release = { _, token -> released += token },
        )

        var first: FakeHolder? = null
        var second: FakeHolder? = null
        val t1 = thread { first = cache.get(0) }
        val t2 = thread { second = cache.get(0) }
        enteredAcquire.await()
        allowFinish.countDown()
        t1.join()
        t2.join()

        assertSame(first, second)
        assertEquals(1, released.size)
        cache.releaseAll()
        assertEquals(setOf("tok-1", "tok-2"), released.toSet())
        assertEquals(2, released.size)
    }

    @Test
    fun givenClosedCache_whenAcquireCompletesOrCalled_thenReleasesLateTokenAndThrows() {
        val enteredAcquire = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val released = java.util.Collections.synchronizedList(mutableListOf<String>())
        val cache = ProviderHolderCache(
            acquire = { _ ->
                enteredAcquire.countDown()
                allowFinish.await()
                "late-tok" to FakeHolder(1)
            },
            isAlive = { it.alive },
            release = { _, token -> released += token },
        )

        var failed = false
        val t = thread {
            try {
                cache.get(0)
            } catch (_: IllegalStateException) {
                failed = true
            }
        }
        enteredAcquire.await()
        cache.releaseAll()
        allowFinish.countDown()
        t.join()

        assertEquals(true, failed)
        assertEquals(listOf("late-tok"), released)
        assertFailsWith<IllegalStateException> { cache.get(0) }
    }
}
