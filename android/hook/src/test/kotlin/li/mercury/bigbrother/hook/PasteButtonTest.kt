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

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en")
class PasteButtonTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private var taps = 0
    private var outside = 0
    private val opened = SystemClock.uptimeMillis()
    private val button = PasteButtonView(activity, "Paste into Reader") { outside++ }.apply {
        setOnClickListener { taps++ }
        // A click runs only in a window.
        activity.setContentView(this)
        ShadowLooper.idleMainLooper()
    }

    private fun touch(at: Long, flags: Int = 0) {
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) send(action, at, flags)
        ShadowLooper.idleMainLooper()
    }

    private fun send(action: Int, at: Long, flags: Int = 0) {
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0 })
        val place = arrayOf(
            MotionEvent.PointerCoords().apply {
                x = 20f
                y = 20f
            },
        )
        val event = MotionEvent.obtain(at, at, action, 1, properties, place, 0, 0, 1f, 1f, 0, 0, 0, flags)
        button.dispatchTouchEvent(event)
        event.recycle()
    }

    @Test
    fun givenATouchMeantForTheApp_whenTheButtonAppearsUnderIt_thenItIsNoTap() {
        touch(opened + PasteButtonView.GRACE_MS - 50)
        assertEquals(0, taps)
        touch(opened + PasteButtonView.GRACE_MS + 50)
        assertEquals(1, taps)
    }

    @Test
    fun givenAWindowOverTheButton_whenTouched_thenItIsNoTap() {
        val later = opened + 2 * PasteButtonView.GRACE_MS
        touch(later, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        touch(later, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
        assertEquals(0, taps)
        touch(later)
        assertEquals(1, taps)
    }

    @Test
    fun givenATouchElsewhere_whenTheButtonIsShown_thenItCountsAsNo() {
        send(MotionEvent.ACTION_OUTSIDE, opened)
        assertEquals(1, outside)
        assertEquals(0, taps)
    }
}
