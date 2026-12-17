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
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackageUidCacheTest {
    @Test
    fun givenCachedPackageUid_whenLookedUpWithinTtl_thenResolvesOnceAndExpiresAfterTtl() {
        var now = 1_000L
        var calls = 0
        val cache = PackageUidCache(
            resolveUid = { _, _ ->
                calls++
                10_200 + calls
            },
            clock = { now },
            ttlMs = 2_000L,
        )

        assertEquals(10_201, cache.lookup("rev1", "com.example.app", 0))
        now = 2_999L
        assertEquals(10_201, cache.lookup("rev1", "com.example.app", 0))
        assertEquals(1, calls)

        now = 3_000L
        assertEquals(10_202, cache.lookup("rev1", "com.example.app", 0))
        assertEquals(2, calls)
    }

    @Test
    fun givenRevisionChange_whenLookedUp_thenPreviousEntriesAreInvalidated() {
        var calls = 0
        val cache = PackageUidCache(
            resolveUid = { _, _ ->
                calls++
                10_300 + calls
            },
            clock = { 1_000L },
        )

        assertEquals(10_301, cache.lookup("rev1", "com.example.app", 0))
        assertEquals(10_302, cache.lookup("rev2", "com.example.app", 0))
        assertEquals(2, calls)
    }

    @Test
    fun givenMissingPackageOrFullCache_whenLookedUp_thenNegativeUidsAreNeverCachedAndSizeIsBounded() {
        var calls = 0
        val cache = PackageUidCache(
            resolveUid = { pkg, _ ->
                calls++
                if (pkg == "com.example.missing") -1 else 10_400
            },
            clock = { 1_000L },
            maxEntries = 1,
        )

        assertEquals(-1, cache.lookup("rev1", "com.example.missing", 0))
        assertEquals(-1, cache.lookup("rev1", "com.example.missing", 0))
        assertEquals(2, calls)

        assertEquals(10_400, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(10_400, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(3, calls)

        // Second distinct key is not stored once maxEntries is reached.
        assertEquals(10_400, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(10_400, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(5, calls)
    }

    @Test
    fun givenFullCacheWithExpiredEntries_whenLookedUpAfterTtl_thenReclaimsExpiredSlots() {
        var now = 1_000L
        var calls = 0
        val cache = PackageUidCache(
            resolveUid = { _, _ ->
                calls++
                10_500 + calls
            },
            clock = { now },
            ttlMs = 2_000L,
            maxEntries = 1,
        )

        assertEquals(10_501, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(10_501, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(1, calls)

        // Expire the first entry and insert a different package into the reclaimed slot.
        now = 3_000L
        assertEquals(10_502, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(10_502, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(2, calls)

        // Expire the second entry and refresh the same key in place.
        now = 5_000L
        assertEquals(10_503, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(10_503, cache.lookup("rev1", "com.example.second", 0))
        assertEquals(3, calls)
    }

    @Test
    fun givenConcurrentInsertWithEarlierExpiryDuringSweep_whenSubsequentLookupsRun_thenReclaimsExpiredSlotAndCaches() {
        val now = AtomicLong(1_000L)
        val slowLookupStarted = CountDownLatch(1)
        val allowSlowFinish = CountDownLatch(1)
        val slowFinished = CountDownLatch(1)
        val sweepSteps = AtomicInteger(0)
        val callsForFourth = AtomicInteger(0)

        val cache = PackageUidCache(
            resolveUid = { pkg, _ ->
                when (pkg) {
                    "com.example.slow" -> {
                        slowLookupStarted.countDown()
                        assertTrue(allowSlowFinish.await(5, TimeUnit.SECONDS))
                        10_603
                    }

                    "com.example.fourth" -> {
                        callsForFourth.incrementAndGet()
                        10_604
                    }

                    else -> 10_601
                }
            },
            clock = now::get,
            ttlMs = 2_000L,
            maxEntries = 3,
            onSweepStep = {
                // By the 3rd visited entry, at least one of the two expired entries
                // has been removed regardless of hash order, leaving room for `slow`.
                if (sweepSteps.incrementAndGet() == 3) {
                    allowSlowFinish.countDown()
                    assertTrue(slowFinished.await(5, TimeUnit.SECONDS))
                }
            },
        )

        // Fill the 3-entry cache: first and second expire at 3000, live expires at 6000.
        assertEquals(10_601, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(10_601, cache.lookup("rev1", "com.example.second", 0))
        now.set(4_000L)
        assertEquals(10_601, cache.lookup("rev1", "com.example.live", 0))

        // Start a lookup at t=1500 (expiresAt=3500) that finishes mid-sweep.
        now.set(1_500L)
        val slowTask = FutureTask {
            try {
                assertEquals(10_603, cache.lookup("rev1", "com.example.slow", 0))
            } finally {
                slowFinished.countDown()
            }
        }
        Thread(slowTask).start()
        assertTrue(slowLookupStarted.await(5, TimeUnit.SECONDS))

        // At t=3600 first/second (3000) and slow (3500) are expired while live (6000) is valid.
        // After trigger (5600) inserts, the 3 slots hold {live, trigger, slow}.
        now.set(3_600L)
        cache.lookup("rev1", "com.example.trigger", 0)
        slowTask.get(5, TimeUnit.SECONDS)
        assertTrue(sweepSteps.get() >= 3)

        // Repeated lookups of `fourth` must reclaim `slow`'s expired slot and cache `fourth` once.
        repeat(20) {
            assertEquals(10_604, cache.lookup("rev1", "com.example.fourth", 0))
        }
        assertEquals(1, callsForFourth.get())
    }

    @Test
    fun givenConcurrentRefreshOfExpiredKeyDuringSweep_whenSweepRemoves_thenRefreshedEntrySurvives() {
        val now = AtomicLong(1_000L)
        val refreshedDuringSweep = AtomicBoolean(false)
        val firstCalls = AtomicInteger(0)

        lateinit var cache: PackageUidCache
        cache = PackageUidCache(
            resolveUid = { pkg, _ ->
                if (pkg == "com.example.first") {
                    10_700 + firstCalls.incrementAndGet()
                } else {
                    10_799
                }
            },
            clock = now::get,
            ttlMs = 2_000L,
            maxEntries = 1,
            onSweepStep = {
                if (refreshedDuringSweep.compareAndSet(false, true)) {
                    // Refresh the expired key on another thread after the sweep iterator observed the stale entry.
                    val refresher = FutureTask {
                        assertEquals(10_702, cache.lookup("rev1", "com.example.first", 0))
                    }
                    Thread(refresher).start()
                    refresher.get(5, TimeUnit.SECONDS)
                }
            },
        )

        assertEquals(10_701, cache.lookup("rev1", "com.example.first", 0))
        now.set(3_500L)
        assertEquals(10_799, cache.lookup("rev1", "com.example.second", 0))
        assertTrue(refreshedDuringSweep.get())

        // The concurrently refreshed entry for `first` (valid until 5500) must still be cached.
        now.set(3_600L)
        assertEquals(10_702, cache.lookup("rev1", "com.example.first", 0))
        assertEquals(2, firstCalls.get())
    }
}
