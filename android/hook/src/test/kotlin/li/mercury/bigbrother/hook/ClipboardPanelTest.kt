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

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en")
class ClipboardPanelTest {
    private val copy = ClipboardLabels(
        appName = "Reader",
        title = "Reader wants to read the clipboard",
        allow = "Allow",
        deny = "Deny",
        duration = { it.name },
    )
    private val context = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar,
    )

    @Test
    fun givenShortText_whenPanelOpens_thenAnchorAtBottomAndDefaultToOnce() {
        val preview = "First line\n第二行 100%\twith spaces"
        val answers = mutableListOf<Pair<Boolean, Remember>>()
        val panel = ClipboardPanel(context, copy, preview, canRemember = true) { allowed, choice ->
            answers.add(allowed to choice)
        }
        val view = panel.view
        val cardParams = view.getChildAt(0).layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.BOTTOM, cardParams.gravity and Gravity.VERTICAL_GRAVITY_MASK)

        val labels = view.labels()
        assertEquals(View.VISIBLE, labels.single { it.text.toString() == preview }.visibility)
        val options = durationViews(labels)
        assertEquals(Remember.entries.size, options.size)
        assertEquals(copy.duration(Remember.ONCE), options.single { it.isSelected }.text)
        assertTrue(answers.isEmpty())

        labels.single { it.text == copy.allow }.performClick()
        assertEquals(listOf(true to Remember.ONCE), answers)
    }

    @Test
    fun givenAnyDuration_whenSelected_thenOnlyFinalButtonAnswersWithCountdown() {
        for (duration in Remember.entries) {
            val answers = mutableListOf<Pair<Boolean, Remember>>()
            val panel = ClipboardPanel(context, copy, "demo", canRemember = true) { allowed, choice ->
                answers.add(allowed to choice)
            }
            val labels = panel.view.labels()
            val options = durationViews(labels)
            val answer = options.single { it.text == copy.duration(duration) }
            answer.performClick()
            assertTrue(answers.isEmpty())
            assertEquals(answer, options.single { it.isSelected })

            panel.setCountdown("Deny (9s)")
            labels.single { it.text == "Deny (9s)" }.performClick()
            assertEquals(listOf(false to duration), answers)
        }
    }

    @Test
    fun givenRememberSelected_whenSystemTakesAnEdgeGesture_thenDismissWithoutRemembering() {
        val answers = mutableListOf<Pair<Boolean, Remember>>()
        val panel = ClipboardPanel(context, copy, "demo", canRemember = true) { allowed, choice ->
            answers.add(allowed to choice)
        }.view
        panel.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1440, View.MeasureSpec.EXACTLY))
        panel.layout(0, 0, 720, 1440)
        panel.labels().single { it.text == copy.duration(Remember.ALWAYS) }.performClick()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
            val event = MotionEvent.obtain(0L, 1L, action, 1f, 720f, 0)
            panel.dispatchTouchEvent(event)
            event.recycle()
        }
        assertEquals(listOf(false to Remember.ONCE), answers)
    }

    @Test
    fun givenDarkConfiguration_whenResolvingPalette_thenUseDarkTokensDistinctFromLight() {
        val light = ClipboardPalette.resolve(context)
        val darkConfig = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val darkContext = context.createConfigurationContext(darkConfig)
        val dark = ClipboardPalette.resolve(darkContext)
        assertFalse(light.isDark)
        assertTrue(dark.isDark)
        assertNotEquals(light.surface, dark.surface)
        assertNotEquals(light.onSurface, dark.onSurface)
    }

    @Test
    fun givenNullPreview_whenClearPanelOpens_thenOmitsPreviewBoxAndAllowsAnswering() {
        val clearCopy = ClipboardLabels(
            appName = "Reader",
            title = "Allow Reader to clear clipboard?",
            allow = "Allow",
            deny = "Deny",
            duration = { it.name },
        )
        val answers = mutableListOf<Pair<Boolean, Remember>>()
        val panel = ClipboardPanel(context, clearCopy, preview = null, canRemember = true) { allowed, choice ->
            answers.add(allowed to choice)
        }
        val labels = panel.view.labels()
        assertTrue(labels.any { it.text.toString() == clearCopy.title })
        labels.single { it.text == clearCopy.allow }.performClick()
        assertEquals(listOf(true to Remember.ONCE), answers)
    }

    @Test
    fun givenMutedPreview_whenWriteSensitiveOpens_thenStylesPreviewWithVariantColor() {
        val palette = ClipboardPalette.resolve(context)
        val writeCopy = ClipboardLabels(
            appName = "Reader",
            title = "Allow Reader to copy to clipboard?",
            allow = "Allow",
            deny = "Deny",
            duration = { it.name },
        )
        val panel = ClipboardPanel(
            context = context,
            labels = writeCopy,
            preview = "Sensitive content",
            canRemember = true,
            previewMuted = true,
        ) { _, _ -> }
        val previewLabel = panel.view.labels().single { it.text.toString() == "Sensitive content" }
        assertEquals(palette.onSurfaceVariant, previewLabel.currentTextColor)
    }

    private fun durationViews(labels: List<TextView>): List<TextView> {
        val expected = Remember.entries.mapTo(mutableSetOf()) { copy.duration(it) }
        return labels.filter { it.text.toString() in expected }
    }

    private fun View.labels(): List<TextView> = when (this) {
        is TextView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).labels() }
        else -> emptyList()
    }
}
