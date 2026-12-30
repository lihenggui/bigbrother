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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasteOffersTest {
    private var now = 100L
    private val offers = PasteOffers { now }
    private val app = recipient(10100)
    private val clip = Any()

    private fun recipient(uid: Int) = ClipboardPolicy(uid, SandboxOwner("com.example.reader", 1, 2), key = null, pasteOnly = true)

    private fun opened(clip: Any = this.clip) = assertNotNull(offers.open(app, clip))

    @Test
    fun givenAnOffer_whenNotTapped_thenTheAppReadsNothing() {
        val offer = opened()
        assertFalse(offers.mayRead(app, clip))
        assertNull(offers.open(app, clip), "one button at a time")
        now += PasteOffers.SHOWN_MS + 2_000
        assertFalse(offers.grant(offer), "a late tap")
        assertFalse(offers.mayRead(app, clip))
    }

    @Test
    fun givenATap_whenReading_thenOnlyThisAppReadsOnlyThisClipForAWhile() {
        val offer = opened()
        assertTrue(offers.grant(offer))
        assertFalse(offers.used(offer))
        assertFalse(offers.mayRead(recipient(10101), clip))
        assertFalse(offers.mayRead(app.copy(owner = SandboxOwner("com.example.reader", 1, 3)), clip), "another installation")
        assertFalse(offers.mayRead(app, Any()), "another clip")
        assertFalse(offers.used(offer))
        assertTrue(offers.mayRead(app, clip))
        assertTrue(offers.used(offer))
        assertTrue(offers.mayRead(app, clip), "a text field can read it twice")
        assertNull(offers.open(app, clip))
        now += PasteOffers.GRANT_MS
        assertFalse(offers.mayRead(app, clip))
        assertNotNull(offers.open(app, clip), "pasting again needs another tap")
    }

    @Test
    fun givenAnAppThatKeepsReading_whenIgnored_thenItWaitsLongerEachTime() {
        for (pause in listOf(2_000L, 4_000L, 8_000L)) {
            offers.ignore(opened())
            now += pause - 1
            assertNull(offers.open(app, clip))
            now++
        }
        offers.ignore(opened())
        val next = opened(clip = Any())
        assertTrue(offers.grant(next), "a new clip is offered at once")
        assertNotNull(offers.open(app, clip))
    }

    @Test
    fun givenAnIgnoredOffer_whenAnotherAppReads_thenItIsOffered() {
        offers.ignore(opened())
        assertNull(offers.open(app, clip))
        assertNotNull(offers.open(recipient(10101), clip))
    }

    @Test
    fun givenATap_whenTheButtonGoes_thenTheAppMayStillRead() {
        val offer = opened()
        assertTrue(offers.grant(offer))
        offers.ignore(offer)
        assertTrue(offers.mayRead(app, clip))
        assertFalse(offers.grant(offer), "a second tap does not extend it")
    }

    @Test
    fun givenANewerOffer_whenTheOldButtonIsTapped_thenNothingIsGranted() {
        val old = opened()
        val newer = opened(clip = Any())
        assertFalse(offers.grant(old))
        offers.drop(old)
        assertTrue(offers.live(newer))
    }
}
