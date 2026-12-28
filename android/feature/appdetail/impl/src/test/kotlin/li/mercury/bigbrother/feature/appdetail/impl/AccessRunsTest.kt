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

import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.testing.data.testAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessRunsTest {
    private val exec = AccessKind.Performed(Action.EXEC, viaProvider = false)
    private val read = AccessKind.Performed(Action.READ, viaProvider = false)

    @Test
    fun givenAccessesExactlyTheGapApart_whenGrouped_thenOneRun() {
        val runs = accessRuns(listOf(period(at(12, 5)), period(at(12, 0))))

        assertEquals(listOf(at(12, 0) to at(12, 5)), runs.map { it.start to it.end })
    }

    @Test
    fun givenAccessesASecondMoreThanTheGapApart_whenGrouped_thenTwoRuns() {
        val runs = accessRuns(listOf(period(at(12, 5) + 1), period(at(12, 0))))

        assertEquals(listOf(at(12, 5) + 1, at(12, 0)), runs.map { it.start })
    }

    @Test
    fun givenOneAccess_whenGrouped_thenARunOfItAloneWithoutRate() {
        val run = accessRuns(listOf(period(at(8, 15)))).single()

        assertEquals(at(8, 15), run.start)
        assertEquals(at(8, 15), run.end)
        assertEquals(listOf(AccessCount(exec, allowed = 1, denied = 0)), run.counts)
        assertNull(run.rate)
    }

    @Test
    fun givenAccessesInAnyOrder_whenGrouped_thenRunsAndTheirTimesMostRecentFirst() {
        val times = listOf(at(8, 15), at(12, 28), at(10, 3), at(12, 20), at(10, 2), at(12, 24))
        val runs = accessRuns(times.map(::period))

        assertEquals(listOf(at(12, 20), at(10, 2), at(8, 15)), runs.map { it.start })
        assertEquals(listOf(at(10, 3), at(10, 2)), runs[1].times.map { it.time })
    }

    @Test
    fun givenAccessesAMinuteApart_whenGrouped_thenAboutOnceAMinute() {
        val times = (0..11).map { at(12, 20 + it) }
        val run = accessRuns(times.map(::period)).single()

        assertEquals(listOf(AccessCount(exec, allowed = 12, denied = 0)), run.counts)
        assertEquals(AccessRate.PerMinute(1), run.rate)
    }

    @Test
    fun givenSeveralAccessesInEachSecond_whenGrouped_thenRateCountsEachAccess() {
        val periods = (0..2).map { period(at(12, 2 - it), Action.READ, allowed = 10) }
        val run = accessRuns(periods).single()

        assertEquals(listOf(AccessCount(read, allowed = 30, denied = 0)), run.counts)
        // 30 accesses in 2 minutes: 29 gaps of about 4.1 seconds.
        assertEquals(AccessRate.PerMinute(14), run.rate)
    }

    @Test
    fun givenManyAccessesInTwoSeconds_whenGrouped_thenNoRate() {
        val run = accessRuns(listOf(period(at(12, 0) + 1, allowed = 10), period(at(12, 0), allowed = 10))).single()

        assertNull(run.rate)
    }

    @Test
    fun givenTwoAccesses_whenGrouped_thenNoRate() {
        val run = accessRuns(listOf(period(at(12, 1)), period(at(12, 0)))).single()

        assertNull(run.rate)
    }

    @Test
    fun givenAccessesOfDifferentFrequencies_whenGrouped_thenRateRoundedToWhatReadsWell() {
        fun rate(gapSeconds: Long) = accessRuns((0L..3L).map { period(at(12, 0) + it * gapSeconds) }).single().rate

        assertEquals(AccessRate.PerMinute(6), rate(10))
        assertEquals(AccessRate.PerMinute(2), rate(30))
        assertEquals(AccessRate.PerMinute(1), rate(45))
        assertEquals(AccessRate.PerMinute(1), rate(89))
        assertEquals(AccessRate.EveryMinutes(2), rate(90))
        assertEquals(AccessRate.EveryMinutes(5), rate(RUN_GAP_SECONDS))
    }

    @Test
    fun givenDifferentActions_whenGrouped_thenEachSummedInTheOrderTheyFirstAppear() {
        val periods = listOf(
            period(at(12, 2), Action.READ),
            period(at(12, 1), Action.EXEC, allowed = 2),
            period(at(12, 0), Action.READ),
        )
        val run = accessRuns(periods).single()

        assertEquals(listOf(AccessCount(read, allowed = 2, denied = 0), AccessCount(exec, allowed = 2, denied = 0)), run.counts)
    }

    @Test
    fun givenAccessesInTheSameSecond_whenGrouped_thenOneTimeWithTheirCounts() {
        val periods = listOf(period(at(12, 0), Action.READ), period(at(12, 0), Action.EXEC), period(at(12, 0), Action.READ))
        val run = accessRuns(periods).single()

        assertEquals(1, run.times.size)
        assertEquals(listOf(AccessCount(read, allowed = 2, denied = 0), AccessCount(exec, allowed = 1, denied = 0)), run.times.single().counts)
    }

    @Test
    fun givenDeniedAccesses_whenGrouped_thenDeniedCountsKept() {
        val partly = accessRuns(listOf(period(at(12, 1), denied = 1), period(at(12, 0), allowed = 0, denied = 2))).single()
        val refused = accessRuns(listOf(period(at(12, 0), allowed = 0, denied = 2))).single()

        assertEquals(listOf(AccessCount(exec, allowed = 1, denied = 3)), partly.counts)
        assertEquals(listOf(AccessCount(exec, allowed = 0, denied = 2)), partly.times.last().counts)
        assertFalse(partly.denied)
        assertTrue(refused.denied)
    }

    @Test
    fun givenAccessesAcrossMidnight_whenGrouped_thenOneRun() {
        val runs = accessRuns(listOf(period(at(24, 2)), period(at(23, 58))))

        assertEquals(listOf(at(23, 58) to at(24, 2)), runs.map { it.start to it.end })
    }

    @Test
    fun givenPermissionAndClipboardRecords_whenGrouped_thenCountedByWhatTheySay() {
        val periods = listOf(
            period(at(12, 1), Action.READ, subject = "appop:android:fine_location"),
            period(at(12, 0), Action.CALL, subject = "binder:location"),
        )
        val clipboard = accessRuns(listOf(period(at(12, 0), Action.CALL, subject = CLIPBOARD_READ))).single()

        assertEquals(
            listOf(
                AccessCount(AccessKind.Permission(), allowed = 1, denied = 0),
                AccessCount(AccessKind.Performed(Action.CALL, viaProvider = false), allowed = 1, denied = 0),
            ),
            accessRuns(periods).single().counts,
        )
        assertEquals(listOf(AccessCount(AccessKind.Clipboard(ClipboardUse.READ), allowed = 1, denied = 0)), clipboard.counts)
    }

    @Test
    fun givenWithheldAccesses_whenGrouped_thenCountedApart() {
        val runs = accessRuns(listOf(period(at(14, 0), denied = 1).copy(withheld = true), period(at(12, 0))))

        assertEquals(
            listOf(AccessCount(exec, allowed = 1, denied = 0, withheld = true), AccessCount(exec, allowed = 0, denied = 1)),
            runs[0].counts,
        )
        assertEquals(listOf(AccessCount(exec, allowed = 1, denied = 0)), runs[1].counts)
    }

    private fun period(time: Long, action: Action = Action.EXEC, allowed: Int = 1, denied: Int = 0, subject: String? = null) = AccessPeriod(action, viaProvider = false, allowed = allowed, denied = denied, time = time, subject = subject)

    private fun at(hour: Int, minute: Int): Long = DAY + hour * 3600L + minute * 60L

    private companion object {
        /** 2026-10-05 00:00 UTC. */
        const val DAY = 1_791_158_400L
        const val CLIPBOARD_READ = "binder:android.content.IClipboard/getPrimaryClip"
    }
}
