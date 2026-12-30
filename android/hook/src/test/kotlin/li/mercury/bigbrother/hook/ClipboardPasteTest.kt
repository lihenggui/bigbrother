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

import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ClipboardPasteTest {
    private val api = ClipboardApi(perUserLoader())
    private val service = LegacyService()
    private val app = ClipboardPolicy(10123, SandboxOwner(READER_PACKAGE, 1, 2), key = null, pasteOnly = true)
    private val offers = PasteOffers { 100L }
    private val shown = mutableListOf<PasteOffers.Offer>()
    private var eligible = true
    private var failures = 0
    private val paste = ClipboardPaste(api, offers, { _, _ -> eligible }, shown::add) { failures++ }

    private fun chain(answer: Any?) = TestHookChain(listOf(READER_PACKAGE, 0), service.Reader()) { answer }

    private fun read(answer: ClipData? = null) = paste.read(chain(answer), app) as ClipData?

    private fun probe(name: String, answer: Any? = false): Any? = paste.probe(chain(answer), api.probes.single { it.name == name }, app)

    private fun copied(clip: ClipData, uid: Int = OTHER): ClipData = clip.also {
        service.slot.primaryClip = it
        service.slot.primaryClipUid = uid
    }

    @Test
    fun givenTextOfAnotherApp_whenRead_thenOnlyATapGivesIt() {
        val clip = copied(ClipData.newPlainText("label", SpannableString("secret")))
        assertNull(read())
        assertNull(read())
        assertTrue(offers.grant(shown.single()))
        val answer = checkNotNull(read())
        assertNotSame(clip, answer)
        assertEquals("secret", answer.getItemAt(0).text)
        assertEquals("", answer.description.label)
        copied(ClipData.newPlainText("", "next"))
        assertNull(read())
        assertEquals(2, shown.size)
        assertEquals(0, failures)
    }

    @Test
    fun givenTextOfAnotherApp_whenAskedAbout_thenOnlyThatThereIsText() {
        copied(ClipData.newHtmlText("label", "text", "<b>text</b>"))
        assertEquals(true, probe("hasPrimaryClip"))
        assertEquals(true, probe("hasClipboardText"))
        val description = probe("getPrimaryClipDescription", null) as ClipDescription
        assertEquals("", description.label)
        assertEquals(1, description.mimeTypeCount)
        assertEquals(ClipDescription.MIMETYPE_TEXT_PLAIN, description.getMimeType(0))
        assertTrue(shown.isEmpty())
    }

    @Test
    fun givenAnotherClip_whenAskedAbout_thenItsTimeIsLaterButNotThatOfTheCopy() {
        fun time() = (probe("getPrimaryClipDescription", null) as ClipDescription).timestamp
        val clip = copied(ClipData.newPlainText("", "one"))
        ClipDescription::class.java.getMethod("setTimestamp", java.lang.Long.TYPE).invoke(clip.description, 1L)
        val before = System.currentTimeMillis()
        val first = time()
        assertTrue(first >= before)
        Thread.sleep(2)
        assertEquals(first, time())
        copied(ClipData.newPlainText("", "two"))
        assertTrue(time() > first)
    }

    @Test
    fun givenListenersOfTwoApps_whenTheClipIsAnnounced_thenOnlyTheOneItIsFor() {
        val heard = mutableListOf<Int>()
        for (uid in listOf(app.uid, OTHER)) {
            service.slot.primaryClipListeners.register(ClipListener { heard += uid }, LegacyService.ListenerInfo(uid))
        }
        api.announce(app.uid)
        assertTrue(heard.isEmpty(), "no app asked yet")
        copied(ClipData.newPlainText("", "text"))
        read()
        api.announce(app.uid)
        assertEquals(listOf(app.uid), heard)
    }

    @Test
    fun givenAFileOfAnotherApp_whenAskedAboutOrRead_thenTheClipboardIsEmpty() {
        copied(ClipData.newRawUri("image", Uri.parse("content://example/1")))
        assertEquals(false, probe("hasPrimaryClip"))
        assertEquals(false, probe("hasClipboardText"))
        assertNull(probe("getPrimaryClipDescription", null))
        assertNull(read())
        assertTrue(shown.isEmpty())
    }

    @Test
    fun givenItsOwnClip_whenRead_thenItGetsAllOfItWithoutATap() {
        val clip = copied(ClipData.newIntent("own", Intent("com.example.ACTION")), uid = app.uid)
        assertEquals(true, probe("hasPrimaryClip"))
        assertEquals(false, probe("hasClipboardText"))
        assertSame(clip.description, probe("getPrimaryClipDescription", null))
        assertSame(clip, read())
        assertTrue(shown.isEmpty())
    }

    @Test
    fun givenAnAppThatIsNotEligible_whenItAsksOrReads_thenAndroidsAnswerStands() {
        copied(ClipData.newPlainText("", "text"), uid = app.uid)
        eligible = false
        assertEquals(false, probe("hasPrimaryClip"))
        assertNull(probe("getPrimaryClipDescription", null))
        assertNull(read())
    }

    @Test
    fun givenAnAnswerOfAndroid_whenItIsNotRefused_thenItIsPassedOn() {
        val clip = ClipData.newPlainText("", "allowed")
        assertSame(clip, read(clip))
        assertEquals(true, probe("hasPrimaryClip", true))
    }

    @Test
    fun givenAServiceThatFails_whenItAsksOrReads_thenTheClipboardIsEmpty() {
        val broken = TestHookChain(listOf(READER_PACKAGE, 0), receiver = Any()) { null }
        assertNull(paste.read(broken, app))
        assertNull(paste.probe(broken, api.probes.last(), app))
        assertEquals(2, failures)
    }

    @Test
    fun givenSeveralItems_whenPasted_thenTheirTextsAsLines() {
        val clip = ClipData.newPlainText("", "one")
        clip.addItem(ClipData.Item(Uri.parse("content://example/1")))
        clip.addItem(ClipData.Item("two"))
        assertEquals("one\ntwo", pasteText(clip))
    }

    private companion object {
        const val OTHER = 10200
    }
}
