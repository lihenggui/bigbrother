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

package li.mercury.bigbrother.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

class OccasionsTest {
    @Test
    fun givenTwoRecordsOnTheSameDay_whenCombined_thenTheDayCountsOnce() {
        val today = Occasions(days = 0b1, hours = 0b1)
        val todayAndTwoDaysAgo = Occasions(days = 0b101, hours = 0b10)

        val both = today + todayAndTwoDaysAgo

        assertEquals(2, both.daysIn(7))
        assertEquals(2, both.hoursIn(24))
    }

    @Test
    fun givenOlderOccasions_whenCountedInARange_thenOnlyTheRangeCounts() {
        val occasions = Occasions(days = 1L or (1L shl 6) or (1L shl 9) or Long.MIN_VALUE, hours = 0)

        assertEquals(2, occasions.daysIn(7))
        assertEquals(4, occasions.daysIn(Long.SIZE_BITS))
    }
}
