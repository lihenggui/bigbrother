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
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.RemoteCallbackList

internal const val READER_PACKAGE = "com.example.reader"
private const val CLIPBOARD_SERVICE = "com.android.server.clipboard.ClipboardService"

/** Loads [LegacyService] in place of the system's clipboard service. */
internal fun perUserLoader(reader: Class<*> = LegacyService.Reader::class.java) = object : ClassLoader(LegacyService::class.java.classLoader) {
    override fun loadClass(name: String): Class<*> = when (name) {
        CLIPBOARD_SERVICE -> LegacyService::class.java
        "$CLIPBOARD_SERVICE\$ClipboardImpl" -> reader
        "$CLIPBOARD_SERVICE\$PerUserClipboard" -> Slot::class.java
        "$CLIPBOARD_SERVICE\$ListenerInfo" -> LegacyService.ListenerInfo::class.java
        "android.content.IOnPrimaryClipChangedListener" -> ClipListener::class.java
        else -> super.loadClass(name)
    }
}

/** In place of the system's listener, which the SDK does not have. */
internal class ClipListener(private val onChanged: () -> Unit) : IInterface {
    private val binder = Binder()

    override fun asBinder(): IBinder = binder

    @Suppress("unused")
    fun dispatchPrimaryClipChanged() = onChanged()
}

internal class Slot {
    var userId = 0
    var primaryClip = ClipData.newPlainText("", "sample")
    var primaryClipUid = 0
    val primaryClipListeners = RemoteCallbackList<ClipListener>()
}

@Suppress("unused", "UNUSED_PARAMETER")
internal class LegacyService {
    class ListenerInfo(@JvmField val mUid: Int)

    val mLock = Any()
    val slot = Slot()

    fun getClipboardLocked(user: Int): Slot {
        check(Thread.holdsLock(mLock) && user == 0)
        return slot
    }

    fun setPrimaryClipInternalLocked(slot: Slot, clip: ClipData, uid: Int, pkg: String) = Unit
    fun addActiveOwnerLocked(uid: Int, pkg: String) = Unit

    inner class AttributedReader {
        var checks = 0

        fun getPrimaryClip(pkg: String, tag: String?, user: Int): ClipData = slot.primaryClip
        fun setPrimaryClip(clip: ClipData, pkg: String, tag: String?, user: Int) = Unit
        fun clearPrimaryClip(pkg: String, tag: String?, user: Int) = Unit
        fun getPrimaryClipDescription(pkg: String, tag: String?, user: Int): ClipDescription = slot.primaryClip.description
        fun hasClipboardText(pkg: String, tag: String?, user: Int): Boolean = true

        fun hasPrimaryClip(pkg: String, tag: String?, user: Int): Boolean {
            checks++
            return pkg == READER_PACKAGE && tag == "input" && user == 0
        }
    }

    inner class Reader {
        var checks = 0

        fun getPrimaryClip(pkg: String, user: Int): ClipData = slot.primaryClip
        fun setPrimaryClip(clip: ClipData, pkg: String, user: Int) = Unit
        fun clearPrimaryClip(pkg: String, user: Int) = Unit
        fun getPrimaryClipDescription(pkg: String, user: Int): ClipDescription = slot.primaryClip.description
        fun hasClipboardText(pkg: String, user: Int): Boolean = true

        fun hasPrimaryClip(pkg: String, user: Int): Boolean {
            checks++
            return pkg == READER_PACKAGE && user == 0
        }
    }
}
