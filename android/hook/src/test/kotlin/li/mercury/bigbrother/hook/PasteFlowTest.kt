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

import android.app.Application
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowUsageStatsManager.EventBuilder
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** From the read of an app to the paste. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "en")
class PasteFlowTest {
    private val application: Application = RuntimeEnvironment.getApplication()
    private val app = ClipboardPolicy(10123, SandboxOwner(READER_PACKAGE, 1, 2), key = null, pasteOnly = true)
    private val clip = ClipData.newPlainText("", "text")
    private val offers = PasteOffers(SystemClock::uptimeMillis)
    private val done = mutableListOf<String>()
    private var inFront = true
    private var readsForTheKey = true
    private var failures = 0

    /** The button's texts are in the app's resources, which this module does not have. */
    @Suppress("DEPRECATION")
    private val texts = object : Resources(application.assets, application.resources.displayMetrics, application.resources.configuration) {
        override fun getIdentifier(name: String?, defType: String?, defPackage: String?) = mapOf("clipboard_paste" to PASTE, "clipboard_paste_again" to AGAIN).getValue(checkNotNull(name))
    }
    private val screen = object : PasteButton.Screen {
        override fun ui(): Context = object : ContextWrapper(application) {
            override fun createPackageContext(packageName: String?, flags: Int): Context = object : ContextWrapper(application) {
                override fun getResources() = texts
            }
        }

        override fun inFront(recipient: ClipboardPolicy) = inFront
        override fun keyboardHeight() = 0
        override fun announce(uid: Int) {
            done += "announced to $uid"
        }

        override fun pressPaste(uid: Int) {
            done += "paste in $uid"
            if (readsForTheKey) assertTrue(offers.mayRead(app, clip))
        }
    }
    private val button = PasteButton(offers, screen, "module") { failures++ }

    @After
    fun close() {
        // The looper only runs while the test lets it.
        looper()?.let { shadowOf(it).unPause() }
        button.close()
        assertEquals(0, failures)
    }

    private fun looper() = ShadowLooper.getAllLoopers().firstOrNull { it.thread.name == "BigBrother paste" && it.thread.isAlive }

    private fun pass(ms: Long) = shadowOf(checkNotNull(looper())).idleFor(Duration.ofMillis(ms))

    private fun onScreen(): List<View> = Shadow.extract<ShadowWindowManagerImpl>(application.getSystemService(WindowManager::class.java)).views

    private fun shows(text: Int) = assertEquals(application.getString(text), (onScreen().single() as TextView).text.toString())

    private fun readAndShow() {
        button.show(checkNotNull(offers.open(app, clip)))
        pass(0)
    }

    private fun tap() {
        val shown = onScreen().single()
        Handler(checkNotNull(looper())).post { shown.callOnClick() }
        pass(0)
    }

    @Test
    fun givenAButton_whenTapped_thenTheAppHearsOfTheClipBeforeTheOneKey() {
        readAndShow()
        shows(PASTE)
        assertFalse(offers.mayRead(app, clip))
        tap()
        assertTrue(onScreen().isEmpty())
        assertEquals(listOf("announced to 10123"), done)
        pass(100)
        pass(2_000)
        assertEquals(listOf("announced to 10123", "paste in 10123"), done)
        assertTrue(onScreen().isEmpty())
    }

    @Test
    fun givenAnAppThatDoesNotReadForTheKey_whenTapped_thenTheUserIsAskedToPasteAgain() {
        readsForTheKey = false
        readAndShow()
        tap()
        pass(1_000)
        shows(AGAIN)
        assertTrue(offers.mayRead(app, clip))
        pass(300)
        assertTrue(onScreen().isEmpty())
        assertEquals(1, done.count { it.startsWith("paste") })
    }

    @Test
    fun givenATappedButton_whenTheAppLosesTheFocus_thenNoKeyIsSent() {
        readAndShow()
        tap()
        inFront = false
        pass(2_000)
        assertEquals(listOf("announced to 10123"), done)
        assertTrue(onScreen().isEmpty())
    }

    @Test
    fun givenAButtonNobodyTaps_whenItsTimeIsOver_thenItGoesAndNothingIsPasted() {
        readAndShow()
        pass(PasteOffers.SHOWN_MS + 500)
        assertTrue(onScreen().isEmpty())
        assertTrue(done.isEmpty())
        assertFalse(offers.mayRead(app, clip))
    }

    @Test
    fun givenAnAppThatHasJustOpened_whenItReads_thenNoButtonAppears() {
        val usage = shadowOf(application.getSystemService(UsageStatsManager::class.java))
        val opened = EventBuilder.buildEvent().setPackage(READER_PACKAGE).setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
        usage.addEvent(opened.setTimeStamp(System.currentTimeMillis()).build())
        readAndShow()
        assertTrue(onScreen().isEmpty())
    }

    @Test
    fun givenAClosedModule_whenAnAppReads_thenNoThreadStarts() {
        button.close()
        button.show(checkNotNull(offers.open(app, clip)))
        assertEquals(null, looper())
    }

    private companion object {
        const val PASTE = android.R.string.paste
        const val AGAIN = android.R.string.ok
    }
}
