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
import android.os.Build
import android.os.PersistableBundle
import io.github.libxposed.api.XposedInterface.Chain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ClipboardApiTest {
    private val loader = checkNotNull(javaClass.classLoader)

    @Test
    fun givenFramework_whenResolvingClipboard_thenAllCallbacksUseTheSameLayout() {
        val api = ClipboardApi(loader)
        val devices = Build.VERSION.SDK_INT >= 34
        assertEquals(if (devices) 4 else 2, api.read.parameterCount)
        assertEquals(if (devices) 3 else 2, api.owner.parameterCount)
        assertEquals(3, api.probes.size)
        for (probe in api.probes) assertEquals(api.read.parameterTypes.toList(), probe.parameterTypes.toList())
        assertEquals(api.read.parameterTypes.toList(), api.clearClip.parameterTypes.toList())
        assertEquals(listOf(ClipData::class.java) + api.read.parameterTypes.toList(), api.setClip.parameterTypes.toList())
        val write = if (Build.VERSION.SDK_INT >= 33) "setPrimaryClipInternalNoClassifyLocked" else "setPrimaryClipInternalLocked"
        assertEquals(write, api.write.name)
    }

    @Test
    fun givenFramework_whenCheckingRecipient_thenRejectOtherUsersDevicesAndPackages() {
        val api = ClipboardApi(loader)
        val devices = Build.VERSION.SDK_INT >= 34
        fun request(user: Int, device: Int = 0) = if (devices) chain(PKG, "feature", user, device) else chain(PKG, user)
        fun writeRequest(user: Int, device: Int = 0): Chain {
            val clip = ClipData.newPlainText("", "text")
            return if (devices) chain(clip, PKG, "feature", user, device) else chain(clip, PKG, user)
        }
        fun owner(uid: Int, pkg: String, device: Int = 0) = if (devices) chain(uid, device, pkg) else chain(uid, pkg)

        assertTrue(api.primaryRequest(request(0)))
        assertFalse(api.primaryRequest(request(10)))
        assertTrue(api.primaryWriteRequest(writeRequest(0)))
        assertFalse(api.primaryWriteRequest(writeRequest(10)))
        assertTrue(api.matchesOwner(owner(UID, PKG), UID, PKG))
        assertFalse(api.matchesOwner(owner(UID + 1, PKG), UID, PKG))
        assertFalse(api.matchesOwner(owner(UID, "other"), UID, PKG))
        if (devices) {
            assertFalse(api.primaryRequest(request(0, 1)))
            assertFalse(api.primaryWriteRequest(writeRequest(0, 1)))
            assertFalse(api.matchesOwner(owner(UID, PKG, 1), UID, PKG))
        }
    }

    @Test
    fun givenWriteClip_whenClassifyingContent_thenPreviewPlainTextRedactSensitiveAndLabelNonText() {
        val plain = ClipData.newPlainText("label", "Hello\u202e world")
        assertEquals(ClipboardPromptContent.Write("Hello world"), writeContent(plain))

        val longClip = ClipData.newPlainText("label", "a".repeat(600))
        val longContent = writeContent(longClip) as ClipboardPromptContent.Write
        assertEquals("a".repeat(512) + "…", longContent.text)

        val sensitive = ClipData.newPlainText("secret", "hunter2").apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        assertEquals(ClipboardPromptContent.WriteSensitive, writeContent(sensitive))

        val uriOnly = ClipData.newRawUri("image", Uri.parse("content://example/1"))
        assertEquals(ClipboardPromptContent.Write(null), writeContent(uriOnly))

        val nonBooleanSensitive = ClipData.newPlainText("secret", "hunter2").apply {
            description.extras = PersistableBundle().apply {
                putInt(ClipDescription.EXTRA_IS_SENSITIVE, 1)
            }
        }
        assertEquals(ClipboardPromptContent.WriteSensitive, writeContent(nonBooleanSensitive))

        val multiItem = ClipData.newPlainText("label", "harmless").apply {
            addItem(ClipData.Item(Uri.parse("content://example/secret")))
        }
        assertEquals(ClipboardPromptContent.Write(null), writeContent(multiItem))

        val textAndUri = ClipData(
            ClipDescription("mixed", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item("harmless", null, Uri.parse("content://example/secret")),
        )
        assertEquals(ClipboardPromptContent.Write(null), writeContent(textAndUri))

        val textAndIntent = ClipData(
            ClipDescription("mixed", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item("harmless", Intent("com.example.ACTION"), null),
        )
        assertEquals(ClipboardPromptContent.Write(null), writeContent(textAndIntent))
    }

    @Test
    fun givenPerUserClipboard_whenApproving_thenRecheckThePreviewUnderTheServiceLock() {
        val api = ClipboardApi(perUserLoader())
        val service = LegacyService()
        val reader = service.Reader()
        val request = call(reader, PKG, 0)
        assertEquals("setPrimaryClipInternalLocked", api.write.name)
        assertTrue(api.primaryRequest(request))
        assertFalse(api.primaryRequest(call(reader, PKG, 10)))
        assertTrue(api.defaultDevice(request, UID))
        assertTrue(api.present(request))
        assertEquals(1, reader.checks)
        assertTrue(api.matchesOwner(chain(UID, PKG), UID, PKG))
        assertFalse(api.matchesOwner(chain(UID, "other"), UID, PKG))
        assertFalse(api.matchesOwner(chain(UID + 1, PKG), UID, PKG))

        val preview = assertNotNull(api.preview(request))
        val delivery = call(service, UID, PKG)
        assertFalse(api.unchanged(delivery, preview))
        assertFalse(api.holdsLock(request))
        synchronized(service.mLock) {
            assertTrue(api.holdsLock(request))
            assertNull(api.preview(request))
            assertTrue(api.unchanged(delivery, preview))
            service.slot.primaryClip = ClipData.newPlainText("", preview.text)
            assertFalse(api.unchanged(delivery, preview))
        }
        service.slot.userId = 10
        assertFalse(api.primary(service.slot))
        assertNull(api.preview(request))
    }

    @Test
    fun givenAttributedPerUserClipboard_whenCheckingPresence_thenPreserveAttributionAndCheckUser() {
        val api = ClipboardApi(perUserLoader(LegacyService.AttributedReader::class.java))
        val reader = LegacyService().AttributedReader()
        val request = call(reader, PKG, "input", 0)
        assertTrue(api.primaryRequest(request))
        assertFalse(api.primaryRequest(call(reader, PKG, null, 10)))
        assertTrue(api.present(request))
        assertEquals(1, reader.checks)
        assertTrue(api.matchesOwner(chain(UID, PKG), UID, PKG))
    }

    @Test
    fun givenUnknownReadSignature_whenResolvingClipboard_thenRejectBeforeInstallingCallbacks() {
        assertFailsWith<IllegalStateException> { ClipboardApi(perUserLoader(UnknownReader::class.java)) }
    }

    private fun perUserLoader(reader: Class<*> = LegacyService.Reader::class.java) = object : ClassLoader(loader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            SERVICE -> LegacyService::class.java
            "$SERVICE\$ClipboardImpl" -> reader
            "$SERVICE\$PerUserClipboard" -> Slot::class.java
            else -> super.loadClass(name)
        }
    }

    private fun chain(vararg args: Any?): Chain = TestHookChain(args.toList()) { error("Unexpected system call") }

    private fun call(receiver: Any, vararg args: Any?): Chain = object : Chain by chain(*args) {
        override fun getThisObject(): Any = receiver
    }

    private class Slot {
        var userId = 0
        var primaryClip = ClipData.newPlainText("", "sample")
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class LegacyService {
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
                return pkg == PKG && tag == "input" && user == 0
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
                return pkg == PKG && user == 0
            }
        }
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class UnknownReader {
        fun getPrimaryClip(pkg: String, user: Int, device: Int): ClipData? = null
    }

    private companion object {
        const val SERVICE = "com.android.server.clipboard.ClipboardService"
        const val PKG = "com.example.reader"
        const val UID = 10123
    }
}
