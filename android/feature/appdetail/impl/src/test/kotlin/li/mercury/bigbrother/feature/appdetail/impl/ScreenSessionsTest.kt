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
import li.mercury.bigbrother.core.model.ScreenSessionKind.CAPTURE
import li.mercury.bigbrother.core.model.ScreenSessionKind.DISPLAY
import li.mercury.bigbrother.core.model.ScreenSessionKind.GRANT
import li.mercury.bigbrother.core.model.ScreenSessionKind.READING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenSessionsTest {
    private val sessions = listOf(
        ScreenSession(DISPLAY, start = 300, end = null),
        ScreenSession(CAPTURE, start = 100, end = 200),
        ScreenSession(DISPLAY, start = 250, end = 280),
        ScreenSession(CAPTURE, start = 400, end = null),
        ScreenSession(READING, start = 50, end = 60),
    )

    @Test
    fun givenScreenTopics_whenKindTaken_thenEachHasItsOwnAndOthersNone() {
        assertEquals(CAPTURE, screenSessionKind("screen_capture"))
        assertEquals(READING, screenSessionKind("screen_reading"))
        assertEquals(DISPLAY, screenSessionKind("virtual_display"))
        assertNull(screenSessionKind("sensors"))
    }

    @Test
    fun givenSessionsOfSeveralKinds_whenShownForOne_thenOnlyItsPeriodsMostRecentFirst() {
        val displays = screenPeriods(DISPLAY, sessions)

        assertEquals(listOf(300L, 250L), displays.periods.map { it.start })
        assertTrue(displays.periods.all { it.kind == DISPLAY })
        assertFalse(displays.capturesWithoutAsking)
    }

    @Test
    fun givenOpenGrant_whenShownForCaptures_thenSaysItCapturesWithoutAsking() {
        val withGrant = sessions + ScreenSession(GRANT, start = 10, end = null)

        assertTrue(screenPeriods(CAPTURE, withGrant).capturesWithoutAsking)
        assertEquals(listOf(400L, 100L), screenPeriods(CAPTURE, withGrant).periods.map { it.start })
        // The grant is told on the record of captures alone.
        assertFalse(screenPeriods(DISPLAY, withGrant).capturesWithoutAsking)
    }

    @Test
    fun givenEndedGrant_whenShownForCaptures_thenSaysNothingOfIt() {
        val withEndedGrant = listOf(ScreenSession(GRANT, start = 10, end = 20))

        val captures = screenPeriods(CAPTURE, withEndedGrant)

        assertFalse(captures.capturesWithoutAsking)
        assertTrue(captures.isEmpty)
    }

    @Test
    fun givenOnlyAnOpenGrant_whenShownForCaptures_thenNotEmpty() {
        val captures = screenPeriods(CAPTURE, listOf(ScreenSession(GRANT, start = 10, end = null)))

        assertTrue(captures.periods.isEmpty())
        assertFalse(captures.isEmpty)
    }
}
