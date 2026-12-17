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

import android.database.MatrixCursor
import android.os.Bundle
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class SettingsHookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun sandboxList(content: String): SandboxList {
        val file = temporary.newFile().apply { writeText(content) }
        return SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
    }

    @Test
    fun givenDeviceNameRead_whenPresent_thenMaskedInFreshBundleWithoutMutatingOriginal() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, neutralName = "Pixel 9")
        val original = Bundle().apply { putString("value", "Alice's Phone") }
        val chain = TestHookChain(listOf(null, "settings", "GET_global", "device_name", null)) { original }

        val result = hooker.intercept(chain) as Bundle
        assertEquals(1, chain.originalCalls)
        assertNotSame(original, result)
        assertEquals("Pixel 9", result.getString("value"))
        assertEquals("Alice's Phone", original.getString("value"))
    }

    @Test
    fun givenUnsetBluetoothName_whenRead_thenOriginalBundleReturnedUntouched() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, neutralName = "Pixel 9")
        val original = Bundle().apply { putString("value", null) }
        val chain = TestHookChain(listOf(null, "settings", "GET_secure", "bluetooth_name", null)) { original }

        val result = hooker.intercept(chain)
        assertSame(original, result)
    }

    @Test
    fun givenVendorIdentifierAndPackageListKeys_whenRead_thenHiddenWithoutCallingProvider() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids,installed_apps\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, neutralName = "Pixel 9")

        val idChain = TestHookChain(listOf(null, "settings", "GET_secure", "ad_aaid", null)) { error("should not run") }
        val idResult = hooker.intercept(idChain) as Bundle
        assertEquals(0, idChain.originalCalls)
        assertNull(idResult.getString("value"))

        val appsChain = TestHookChain(listOf(null, "settings", "GET_secure", "miui_home_hide_app_list", null)) { error("should not run") }
        val appsResult = hooker.intercept(appsChain) as Bundle
        assertEquals(0, appsChain.originalCalls)
        assertNull(appsResult.getString("value"))
    }

    @Test
    fun givenSettingsTableQuery_whenRewritten_thenMasksNamesHidesVendorKeysAndKeepsNormalRows() {
        val columns = arrayOf("name", "value")
        val original = MatrixCursor(columns).apply {
            addRow(arrayOf("android_id", "real_id"))
            addRow(arrayOf("bluetooth_name", "Alice's Buds"))
            addRow(arrayOf("ad_aaid", "secret_vendor_id"))
            addRow(arrayOf("miui_home_hide_app_list", "com.example.secret"))
            addRow(arrayOf("default_input_method", "com.example.ime"))
        }
        val list = SandboxList(File(temporary.root, "sandbox"), {}, { _, _ -> })
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, neutralName = "Pixel 9")

        hooker.rewriteCursor(
            original,
            SettingsQuery.Table(SettingsTable.SECURE),
            androidId = "00000000000000aa",
            hidesApps = true,
        ).use { copy ->
            val rows = mutableListOf<Pair<String, String?>>()
            while (copy.moveToNext()) rows += copy.getString(0) to copy.getString(1)
            assertEquals<List<Pair<String, String?>>>(
                listOf(
                    "android_id" to "00000000000000aa",
                    "bluetooth_name" to "Pixel 9",
                    "default_input_method" to "com.example.ime",
                ),
                rows,
            )
            assertFalse(original.isClosed)
        }
        assertTrue(original.isClosed)
    }

    @Test
    fun givenHiddenRowQueryWithoutValueColumn_whenRewritten_thenReturnsEmptyCursor() {
        val original = MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf(1L)) }
        val list = SandboxList(File(temporary.root, "sandbox"), {}, { _, _ -> })
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, neutralName = "Pixel 9")

        hooker.rewriteCursor(
            original,
            SettingsQuery.Row(SettingsTable.SECURE, "ad_aaid"),
            androidId = "00000000000000aa",
            hidesApps = false,
        ).use { copy ->
            assertEquals(0, copy.count)
        }
        assertTrue(original.isClosed)
    }
}
