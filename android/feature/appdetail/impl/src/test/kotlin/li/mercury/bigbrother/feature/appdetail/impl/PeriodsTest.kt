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

package li.mercury.bigbrother.feature.appdetail.impl

import li.mercury.bigbrother.core.model.ScreenSession
import li.mercury.bigbrother.core.model.ScreenSessionKind
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PeriodsTest {
    @Test
    fun givenDurations_whenSplit_thenInTheUnitsTheyReadBestIn() {
        assertEquals(DurationParts(seconds = 45), durationParts(45))
        assertEquals(DurationParts(minutes = 15), durationParts(15 * 60))
        assertEquals(DurationParts(minutes = 14), durationParts(14 * 60 + 59))
        assertEquals(DurationParts(hours = 1, minutes = 12), durationParts(72 * 60))
        assertEquals(DurationParts(hours = 2), durationParts(2 * 3600))
        assertEquals(DurationParts(days = 1, hours = 3), durationParts(27 * 3600 + 10 * 60))
        assertEquals(DurationParts(seconds = 0), durationParts(-5))
    }

    @Test
    fun givenTimesShownToTheMinute_whenDurationTaken_thenTheMinutesBetweenThem() {
        // 14:02:40 to 14:17:10 reads "2:02 PM – 2:17 PM": 15 minutes.
        assertEquals(15 * 60L, shownDuration(start = at(14, 2, 40), end = at(14, 17, 10)))
        assertEquals(15 * 60L, shownDuration(start = at(14, 2, 0), end = at(14, 17, 59)))
        // Under a minute, as it was.
        assertEquals(20L, shownDuration(start = at(14, 2, 50), end = at(14, 3, 10)))
        assertEquals(0L, shownDuration(start = at(14, 3, 0), end = at(14, 2, 0)))
    }

    @Test
    fun givenPeriodsOfAnyKind_whenTotalled_thenEachCountsAsShownAndOpenOnesUpToNow() {
        val periods = listOf(
            ScreenSession(ScreenSessionKind.CAPTURE, start = at(14, 2, 40), end = at(14, 17, 10)),
            ScreenSession(ScreenSessionKind.CAPTURE, start = at(14, 20, 0), end = at(14, 20, 30)),
            ScreenSession(ScreenSessionKind.CAPTURE, start = at(14, 30, 0), end = null),
        )
        assertEquals(15 * 60L + 30L + 5 * 60L, totalSeconds(periods, now = at(14, 35, 0)))
    }

    @Test
    fun givenOverlappingAndNestedPeriods_whenTotalled_thenTimeCoveredCountsOnce() {
        val periods = listOf(
            // 14:00–14:20 and 14:10–14:30 overlap: 14:00–14:30.
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 0, 0), end = at(14, 20, 0)),
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 10, 0), end = at(14, 30, 0)),
            // Within 14:00–14:30.
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 5, 0), end = at(14, 6, 0)),
            // Touches the end and stays apart: 14:30–14:40.
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 30, 0), end = at(14, 40, 0)),
            // Still going from 14:50, around a period inside it: 14:50–15:00.
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 50, 0), end = null),
            ScreenSession(ScreenSessionKind.DISPLAY, start = at(14, 52, 0), end = at(14, 55, 0)),
        )
        assertEquals((30 + 10 + 10) * 60L, totalSeconds(periods, now = at(15, 0, 0)))
    }

    @Test
    fun givenTimesInOneMinute_whenCompared_thenSameMinute() {
        assertTrue(sameMinute(at(14, 2, 0), at(14, 2, 59)))
        assertFalse(sameMinute(at(14, 2, 59), at(14, 3, 0)))
    }

    @Test
    fun givenTimesAnHourApartThatReadTheSameWhenClocksFallBack_whenCompared_thenNotSameMinute() {
        // 2026-11-01 01:30 in New York, before and after the clocks went back.
        val zone = ZoneId.of("America/New_York")
        val before = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, zone).withEarlierOffsetAtOverlap().toEpochSecond()
        val after = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, zone).withLaterOffsetAtOverlap().toEpochSecond()

        assertEquals(3600L, after - before)
        assertFalse(sameMinute(before, after))
    }

    private fun at(hour: Int, minute: Int, second: Int): Long = hour * 3600L + minute * 60L + second
}
