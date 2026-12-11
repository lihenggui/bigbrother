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

package li.mercury.bigbrother.ui

import androidx.compose.ui.util.lerp
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.pow

class GuardFramingTest {
    @Test
    fun givenGuideAtRest_whenFramed_thenEveryPointOfTheGuardIsWhereTheGuideHasAlwaysDrawnIt() {
        for (s in listOf(0f, 0.3f, 0.8f, 1f, 2f)) {
            val frame = StageFrame().apply { update(s, hand = 1f, SplashCircle.Default) }
            for ((x, y) in figurePoints) {
                val (expectedX, expectedY) = formerPlacement(frame, s, x, y)
                assertEquals("x of ($x, $y) at s=$s", expectedX, stageX(frame, x), TOLERANCE)
                assertEquals("y of ($x, $y) at s=$s", expectedY, stageY(frame, y), TOLERANCE)
            }
        }
    }

    @Test
    fun givenSplashHandoff_whenTheMedallionHasNotMoved_thenTheGuardIsTheSplashIconsLastFrame() {
        val splash = SplashCircle(150f, 320f, 90f)
        val frame = StageFrame().apply { update(0f, hand = 0f, splash) }
        assertEquals(splash.x, frame.cx, TOLERANCE)
        assertEquals(splash.y, frame.cy, TOLERANCE)
        assertEquals(splash.radius, frame.radius, TOLERANCE)
        assertEquals(SplashGuard.CAMERA_X, frame.cameraX, TOLERANCE)
        assertEquals(SplashGuard.CAMERA_Y, frame.cameraY, TOLERANCE)
        assertEquals(SplashGuard.CAMERA_SCALE, frame.cameraScale, TOLERANCE)
    }

    @Test
    fun givenSplashHandoff_whenHalfway_thenTheCameraIsHalfwayToTheGuidesFraming() {
        val rest = StageFrame().apply { update(0f, hand = 1f, SplashCircle.Default) }
        val half = StageFrame().apply { update(0f, hand = 0.5f, SplashCircle.Default) }
        assertEquals((SplashGuard.CAMERA_SCALE + rest.cameraScale) / 2, half.cameraScale, TOLERANCE)
        assertEquals((SplashGuard.CAMERA_Y + rest.cameraY) / 2, half.cameraY, TOLERANCE)
    }

    /** A point of the figure in stage units: guard.xml spans three radii centred on the medallion. */
    private fun stageX(frame: StageFrame, x: Float) = frame.cx + frame.radius / GuardFraming.UNITS_PER_RADIUS *
        (frame.cameraX - GuardFraming.CENTER + frame.cameraScale * (x - GuardFraming.PIVOT_X))

    private fun stageY(frame: StageFrame, y: Float) = frame.cy + frame.radius / GuardFraming.UNITS_PER_RADIUS *
        (frame.cameraY - GuardFraming.CENTER + frame.cameraScale * (y - GuardFraming.PIVOT_Y))

    /** How the guide placed the guard before guard.xml: a 280-unit drawable holding the figure at 2.38 about (54, 53). */
    private fun formerPlacement(frame: StageFrame, s: Float, x: Float, y: Float): Pair<Float, Float> {
        val dock = ramp(s, 0f, 0.8f)
        val k = frame.radius / (124f * (50f / 124f).pow(dock))
        val left = frame.cx - lerp(138f, 140f, dock) * k
        val top = frame.cy - lerp(114f, 92f, dock) * k
        return (left + k * (2.38f * (x - 54f) + 140f)) to (top + k * (2.38f * (y - 53f) + 134f))
    }

    private companion object {
        const val TOLERANCE = 1e-3f

        // The glasses, a fist and the belt buckle.
        val figurePoints = listOf(54f to 34f, 88f to 30f, 54f to 92f)
    }
}
