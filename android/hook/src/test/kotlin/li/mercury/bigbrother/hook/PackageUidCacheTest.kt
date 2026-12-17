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

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
