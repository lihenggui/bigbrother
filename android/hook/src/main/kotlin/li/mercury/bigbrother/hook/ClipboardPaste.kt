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
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets the user paste into an app whose clipboard is empty.
 *
 * Android goes on refusing the app the clipboard, and this answers only what Android refused: without the hook the
 * clipboard stays empty. The app gets what it copied itself, and is told that there is a text to paste, or its text
 * field would not offer to. When it reads the text of another app, a button of the system appears, and only the
 * user's tap on it gives the app that one text.
 */
internal class ClipboardPaste(
    private val api: ClipboardApi,
    private val offers: PasteOffers,
    private val eligible: (Chain, ClipboardPolicy) -> Boolean,
    private val offer: (PasteOffers.Offer) -> Unit,
    private val failed: () -> Unit,
) {
    private class Told(clip: ClipData, val at: Long) {
        val clip = WeakReference(clip)
    }

    private val told = ConcurrentHashMap<Int, Told>()

    fun probe(chain: Chain, probe: Method, recipient: ClipboardPolicy): Any? {
        val answer = chain.proceed()
        if (answer != null && answer != false) return answer
        return try {
            val clip = readable(chain, recipient) ?: return answer
            if (clip.uid == recipient.uid) api.describeOwn(probe, clip.data) else api.describe(probe, clip.data, firstTold(recipient, clip.data))
        } catch (_: Throwable) {
            failed()
            answer
        }
    }

    fun read(chain: Chain, recipient: ClipboardPolicy): Any? {
        val answer = chain.proceed()
        if (answer != null) return answer
        return try {
            val clip = readable(chain, recipient) ?: return null
            if (clip.uid == recipient.uid) clip.data else pasted(clip.data, recipient)
        } catch (_: Throwable) {
            failed()
            null
        }
    }

    /**
     * Browsers paste what they read before unless the clip has a later time. The time it was copied would be the same
     * for every app that asks, and so tell them that they are on the same device.
     */
    private fun firstTold(recipient: ClipboardPolicy, clip: ClipData): Long = checkNotNull(
        told.compute(recipient.uid) { _, last -> last?.takeIf { it.clip.get() === clip } ?: Told(clip, System.currentTimeMillis()) },
    ).at

    private fun readable(chain: Chain, recipient: ClipboardPolicy): CurrentClip? = if (eligible(chain, recipient)) api.current(chain) else null

    /** Never waits for the user: the app's own window would stand still, and Android would report it as not responding. */
    private fun pasted(clip: ClipData, recipient: ClipboardPolicy): ClipData? {
        val text = pasteText(clip)
        if (text.isEmpty()) return null
        if (offers.mayRead(recipient, clip)) return ClipData(api.textDescription(firstTold(recipient, clip)), ClipData.Item(text))
        offers.open(recipient, clip)?.let(offer)
        return null
    }
}
