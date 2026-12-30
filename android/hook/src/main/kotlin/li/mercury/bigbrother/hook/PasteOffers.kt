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

import java.lang.ref.WeakReference

/**
 * Which clip the button is shown for, and which an app may read after the user's tap. Each clip needs a tap of its
 * own. No framework calls while holding this monitor.
 */
internal class PasteOffers(private val now: () -> Long) {
    class Offer(val recipient: ClipboardPolicy, clip: Any, internal var until: Long) {
        // Weak, so that a clip the user has replaced does not stay in memory.
        private val clip = WeakReference(clip)
        internal var granted = false
        internal var used = false

        fun about(recipient: ClipboardPolicy, clip: Any): Boolean = this.recipient == recipient && this.clip.get() === clip

        fun sameAs(other: Offer): Boolean = other.clip.get()?.let { about(other.recipient, it) } == true
    }

    private class Pause(val offer: Offer, val ignored: Int, val until: Long)

    private var current: Offer? = null
    private val pauses = mutableMapOf<Int, Pause>()

    /** An offer to show, or null while this one is open already or was left unanswered a moment ago. */
    @Synchronized
    fun open(recipient: ClipboardPolicy, clip: Any): Offer? {
        val at = now()
        if (current?.let { at < it.until && it.about(recipient, clip) } == true) return null
        if (pauses[recipient.uid]?.let { at < it.until && it.offer.about(recipient, clip) } == true) return null
        return Offer(recipient, clip, at + SETUP_MS + SHOWN_MS).also { current = it }
    }

    @Synchronized
    fun live(offer: Offer): Boolean = current === offer && now() < offer.until

    /** The user tapped the button of [offer]. */
    @Synchronized
    fun grant(offer: Offer): Boolean {
        if (!live(offer) || offer.granted) return false
        offer.granted = true
        offer.until = now() + GRANT_MS
        pauses.remove(offer.recipient.uid)
        return true
    }

    @Synchronized
    fun mayRead(recipient: ClipboardPolicy, clip: Any): Boolean {
        val offer = current?.takeIf { it.granted && live(it) && it.about(recipient, clip) } ?: return false
        offer.used = true
        return true
    }

    @Synchronized
    fun used(offer: Offer): Boolean = offer.used

    /**
     * The button of [offer] went away without a tap. An app that keeps reading the clipboard would bring it back at
     * once, so each time the same clip is ignored the app waits longer for the next one.
     */
    @Synchronized
    fun ignore(offer: Offer) {
        if (offer.granted) return
        val uid = offer.recipient.uid
        val ignored = pauses[uid]?.takeIf { it.offer.sameAs(offer) }?.ignored ?: 0
        pauses[uid] = Pause(offer, ignored + 1, now() + (PAUSE_MS shl minOf(ignored, MOST_DOUBLED)))
        drop(offer)
    }

    @Synchronized
    fun drop(offer: Offer) {
        if (current === offer) current = null
    }

    companion object {
        /** How long the button stays. */
        const val SHOWN_MS = 6_000L

        /** How long after the tap the app may read the clip. */
        const val GRANT_MS = 10_000L
        const val PAUSE_MS = 2_000L
        private const val SETUP_MS = 2_000L
        private const val MOST_DOUBLED = 7
    }
}
