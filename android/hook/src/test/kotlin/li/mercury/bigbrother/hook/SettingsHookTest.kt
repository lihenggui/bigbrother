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
import android.net.Uri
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
import kotlin.test.assertFailsWith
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

    /** The apps with names that start with `com.hidden` are hidden, and `com.own` is the caller. */
    private fun apps(list: SandboxList) = AppFilters(
        hidden = AppFilter(SandboxHook.Health {}, list::hidesAppsFrom) { name, _ -> name.startsWith("com.hidden") },
        otherServices = AppFilter(SandboxHook.Health {}, list::hidesAccessibilityFrom) { name, _ -> name != "com.own" },
    )

    @Test
    fun givenDeviceNameRead_whenPresent_thenMaskedInFreshBundleWithoutMutatingOriginal() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        val original = Bundle().apply { putString("value", "Alice's Phone") }
        val chain = TestHookChain(listOf(null, "settings", "GET_global", "device_name", null)) { original }

        val result = hooker.intercept(chain) as Bundle
        assertEquals(1, chain.originalCalls)
        assertNotSame(original, result)
        assertEquals("Pixel 9", result.getString("value"))
        assertEquals("Alice's Phone", original.getString("value"))
    }

    @Test
    fun givenTrackedDeviceNameRead_whenMasked_thenAppIsNotToldHowToKeepTheAnswer() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        val original = Bundle().apply {
            putString("value", "Alice's Phone")
            putBundle("_track_generation", Bundle())
            putInt("_generation_index", 3)
            putInt("_generation", 7)
        }
        val chain = TestHookChain(listOf(null, "settings", "GET_global", "device_name", null)) { original }

        val result = hooker.intercept(chain) as Bundle
        assertEquals(setOf("value"), result.keySet())
        assertEquals(4, original.size())
    }

    @Test
    fun givenUnsetBluetoothName_whenRead_thenOriginalBundleReturnedUntouched() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        val original = Bundle().apply { putString("value", null) }
        val chain = TestHookChain(listOf(null, "settings", "GET_secure", "bluetooth_name", null)) { original }

        val result = hooker.intercept(chain)
        assertSame(original, result)
    }

    @Test
    fun givenVendorIdentifierAndPackageListKeys_whenRead_thenHiddenWithoutCallingProvider() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids,installed_apps\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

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
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

        hooker.rewriteCursor(
            original,
            SettingsQuery.Table(SettingsTable.SECURE),
            SettingsPolicy("00000000000000aa", hidesApps = true),
            uid = 10_205,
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
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

        hooker.rewriteCursor(
            original,
            SettingsQuery.Row(SettingsTable.SECURE, "ad_aaid"),
            SettingsPolicy("00000000000000aa"),
            uid = 10_205,
        ).use { copy ->
            assertEquals(0, copy.count)
        }
        assertTrue(original.isClosed)
    }

    @Test
    fun givenBulkListSettingsCalls_whenIntercepted_thenRewritesMasksAndHidesEntries() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids,installed_apps\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

        val secureLines = arrayListOf(
            "android_id=real_id",
            "bluetooth_name=Alice's Buds",
            "ad_aaid=secret_vendor_id",
            "miui_home_hide_app_list=com.example.secret",
            "default_input_method=com.example.ime",
        )
        val originalSecure = Bundle().apply { putStringArrayList("result_settings_list", secureLines) }
        val secureChain = TestHookChain(listOf(null, "settings", "LIST_secure", null, null)) { originalSecure }
        val secureResult = hooker.intercept(secureChain) as Bundle
        assertNotSame(originalSecure, secureResult)
        assertEquals<List<String>?>(
            listOf(
                "android_id=00000000000000aa",
                "bluetooth_name=Pixel 9",
                "default_input_method=com.example.ime",
            ),
            secureResult.getStringArrayList("result_settings_list"),
        )
        assertEquals(5, originalSecure.getStringArrayList("result_settings_list")?.size)

        val globalLines = arrayListOf("device_name=Alice's Phone", "screen_brightness=128")
        val originalGlobal = Bundle().apply { putStringArrayList("result_settings_list", globalLines) }
        val globalChain = TestHookChain(listOf(null, "settings", "LIST_global", null, null)) { originalGlobal }
        val globalResult = hooker.intercept(globalChain) as Bundle
        assertEquals<List<String>?>(
            listOf("device_name=Pixel 9", "screen_brightness=128"),
            globalResult.getStringArrayList("result_settings_list"),
        )
    }

    @Test
    fun givenValueOnlyTableQuery_whenIntercepted_thenAppendsNamePreservesUnrelatedAndTrimsProjection() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids,installed_apps\n")
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        val uri = Uri.parse("content://settings/global")
        val chain = TestHookChain(listOf(null, uri, arrayOf("value"), null, null)) { error("expected augmented proceed") }
        chain.substituted = { args ->
            @Suppress("UNCHECKED_CAST")
            val projection = args[2] as Array<String>
            assertEquals(listOf("value", "name"), projection.toList())
            MatrixCursor(projection).apply {
                addRow(arrayOf("128", "screen_brightness"))
                addRow(arrayOf("Alice's Phone", "device_name"))
                addRow(arrayOf("secret", "ad_aaid"))
            }
        }

        val cursor = hooker.intercept(chain) as android.database.Cursor
        cursor.use { copy ->
            assertEquals(listOf("value"), copy.columnNames.toList())
            val values = mutableListOf<String?>()
            while (copy.moveToNext()) values += copy.getString(0)
            assertEquals<List<String?>>(listOf("128", "Pixel 9"), values)
        }
    }

    @Test
    fun givenRepeatedValueColumns_whenRewritten_thenEveryValueColumnIsMaskedOrReplaced() {
        val original = MatrixCursor(arrayOf("name", "value", "value")).apply {
            addRow(arrayOf("device_name", "Alice's Phone", "Alice's Phone"))
            addRow(arrayOf("android_id", "real_id", "real_id"))
        }
        val list = SandboxList(File(temporary.root, "sandbox"), {}, { _, _ -> })
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

        hooker.rewriteCursor(
            original,
            SettingsQuery.Table(SettingsTable.SECURE),
            SettingsPolicy("00000000000000aa"),
            uid = 10_205,
        ).use { copy ->
            assertTrue(copy.moveToFirst())
            assertEquals("Pixel 9", copy.getString(1))
            assertEquals("Pixel 9", copy.getString(2))
            assertTrue(copy.moveToNext())
            assertEquals("00000000000000aa", copy.getString(1))
            assertEquals("00000000000000aa", copy.getString(2))
        }
        assertTrue(original.isClosed)
    }

    @Test
    fun givenRedirectedSystemAndroidIdQuery_whenIntercepted_thenReplacesWithVirtualAndroidId() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        val uri = Uri.parse("content://settings/system")
        val chain = TestHookChain(listOf(null, uri, arrayOf("value"), null, null)) { error("expected augmented proceed") }
        chain.substituted = { args ->
            @Suppress("UNCHECKED_CAST")
            val projection = args[2] as Array<String>
            MatrixCursor(projection).apply {
                addRow(arrayOf("real_android_id", "android_id"))
            }
        }

        val cursor = hooker.intercept(chain) as android.database.Cursor
        cursor.use { copy ->
            assertEquals(listOf("value"), copy.columnNames.toList())
            assertTrue(copy.moveToFirst())
            assertEquals("00000000000000aa", copy.getString(0))
        }
    }

    @Test
    fun givenFailingRewriteOfAugmentedQuery_whenIntercepted_thenClosesAugmentedCursorAndReturnsOriginalProjection() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val health = SandboxHook.Health {}
        val hooker = SettingsQueryHooker(health, list, apps(list), neutralName = "Pixel 9")
        val uri = Uri.parse("content://settings/global")
        val fallback = MatrixCursor(arrayOf("value")).apply { addRow(arrayOf("128")) }
        val augmented = object : MatrixCursor(arrayOf("value", "name")) {
            init {
                addRow(arrayOf("128", "screen_brightness"))
            }

            override fun getType(column: Int): Int = if (column == 1) error("corrupt column") else super.getType(column)
        }
        val chain = TestHookChain(listOf(null, uri, arrayOf("value"), null, null)) { fallback }
        chain.substituted = { augmented }

        val result = hooker.intercept(chain) as android.database.Cursor
        assertSame(fallback, result)
        assertEquals(listOf("value"), result.columnNames.toList())
        assertTrue(augmented.isClosed)
        assertEquals(1, chain.originalCalls)
        assertEquals(HookState.DEGRADED, health.state)
    }

    @Test
    fun givenDirectSystemAndroidIdCall_whenIntercepted_thenInvokesProviderPreservesAbsentAndMasksPresent() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 device_ids\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")

        val absent = Bundle().apply { putString("value", null) }
        val absentChain = TestHookChain(listOf(null, "settings", "GET_system", "android_id", null)) { absent }
        assertSame(absent, hooker.intercept(absentChain))
        assertEquals(1, absentChain.originalCalls)

        val present = Bundle().apply { putString("value", "real_android_id") }
        val presentChain = TestHookChain(listOf(null, "settings", "GET_system", "android_id", null)) { present }
        val masked = hooker.intercept(presentChain) as Bundle
        assertEquals(1, presentChain.originalCalls)
        assertNotSame(present, masked)
        assertEquals("00000000000000aa", masked.getString("value"))

        val rejectedChain = TestHookChain(listOf(null, "settings", "GET_system", "android_id", null)) {
            throw SecurityException("denied")
        }
        assertFailsWith<SecurityException> { hooker.intercept(rejectedChain) }
        assertEquals(1, rejectedChain.originalCalls)
    }

    @Test
    fun givenOnlyDebuggingHidden_whenSettingsAreRead_thenPresentOnesAreOffAndTheRestIsReal() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 debug_state\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        fun read(method: String, key: String, value: String?): Bundle {
            val chain = TestHookChain(listOf(null, "settings", method, key, null)) { Bundle().apply { putString("value", value) } }
            return (hooker.intercept(chain) as Bundle).also { assertEquals(1, chain.originalCalls) }
        }

        for (key in listOf("adb_enabled", "adb_wifi_enabled", "development_settings_enabled")) {
            assertEquals("0", read("GET_global", key, "1").getString("value"), key)
            assertNull(read("GET_global", key, null).getString("value"), key)
        }
        assertEquals("0", read("GET_secure", "adb_enabled", "1").getString("value"))
        assertEquals("Alice's Phone", read("GET_global", "device_name", "Alice's Phone").getString("value"))
        assertEquals("real_id", read("GET_secure", "android_id", "real_id").getString("value"))

        val lines = arrayListOf("adb_enabled=1", "device_name=Alice's Phone", "development_settings_enabled=1")
        val all = TestHookChain(listOf(null, "settings", "LIST_global", null, null)) {
            Bundle().apply { putStringArrayList("result_settings_list", lines) }
        }
        assertEquals<List<String>?>(
            listOf("adb_enabled=0", "device_name=Alice's Phone", "development_settings_enabled=0"),
            (hooker.intercept(all) as Bundle).getStringArrayList("result_settings_list"),
        )
    }

    @Test
    fun givenDebuggingHidden_whenQueriedThroughATableItMovedFrom_thenItIsOff() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 debug_state\n")
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        for (table in listOf("global", "secure", "system")) {
            val uri = Uri.parse("content://settings/$table/adb_enabled")
            val chain = TestHookChain(listOf(null, uri, null, null, null)) {
                MatrixCursor(arrayOf("name", "value")).apply { addRow(arrayOf("adb_enabled", "1")) }
            }
            (hooker.intercept(chain) as android.database.Cursor).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("0", rows.getString(1), table)
            }
        }
    }

    @Test
    fun givenServicesThatAreOn_whenAccessibilityIsHidden_thenOnlyTheAppsOwnAreNamed() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 accessibility_state\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        fun read(key: String, value: String?): String? {
            val chain = TestHookChain(listOf(null, "settings", "GET_secure", key, null)) { Bundle().apply { putString("value", value) } }
            return (hooker.intercept(chain) as Bundle).getString("value")
        }

        assertEquals("", read("enabled_accessibility_services", "com.shown/.Service:com.hidden/.Service"))
        assertEquals("com.own/.Service", read("enabled_accessibility_services", "com.shown/.Service:com.own/.Service"))
        assertEquals("", read("touch_exploration_granted_accessibility_services", "com.shown/.Service"))
        assertEquals("1", read("accessibility_enabled", "1"))
        assertNull(read("enabled_accessibility_services", null))
        // Those are of the installed apps, which are not hidden here.
        assertEquals("com.hidden/.Listener", read("enabled_notification_listeners", "com.hidden/.Listener"))
    }

    @Test
    fun givenSettingsThatNameApps_whenAppsAreHidden_thenOnlyThoseAreLeftOut() {
        ShadowBinder.setCallingUid(10_205)
        val list = sandboxList("10205 00000000000000aa\nitems 10205 installed_apps\n")
        val hooker = SettingsCallHooker(SandboxHook.Health {}, list, apps(list), neutralName = "Pixel 9")
        fun read(key: String, value: String): String? {
            val original = Bundle().apply {
                putString("value", value)
                putInt("_generation", 7)
            }
            val result = hooker.intercept(TestHookChain(listOf(null, "settings", "GET_secure", key, null)) { original }) as Bundle
            assertEquals(setOf("value"), result.keySet())
            return result.getString("value")
        }

        assertEquals("com.shown/.A:com.shown/.B", read("enabled_accessibility_services", "com.shown/.A:com.hidden/.Service:com.shown/.B"))
        assertEquals("", read("enabled_notification_listeners", "com.hidden/.Listener:com.hidden.two"))
        assertEquals("com.shown/.Ime;1;2", read("enabled_input_methods", "com.shown/.Ime;1;2:com.hidden/.Ime;3"))
        assertEquals("", read("default_input_method", "com.hidden/.Ime"))
        assertEquals("com.shown/.Ime", read("default_input_method", "com.shown/.Ime"))
        assertEquals("", read("default_device_input_method", "com.hidden/.Ime"))
        assertEquals("com.shown/.Clock", read("screensaver_components", "com.hidden/.Photos,com.shown/.Clock"))
        assertEquals("", read("sms_default_application", "com.hidden.sms"))

        val listed = TestHookChain(listOf(null, "settings", "LIST_secure", null, null)) {
            Bundle().apply {
                putStringArrayList(
                    "result_settings_list",
                    arrayListOf(
                        "enabled_notification_listeners=com.hidden/.L:com.shown/.L",
                        "default_input_method=com.hidden/.Ime",
                        "assistant=null",
                        "accessibility_enabled=1",
                    ),
                )
            }
        }
        assertEquals(
            listOf(
                "enabled_notification_listeners=com.shown/.L",
                "default_input_method=",
                "assistant=null",
                "accessibility_enabled=1",
            ),
            (hooker.intercept(listed) as Bundle).getStringArrayList("result_settings_list")!!.toList(),
        )
    }
}
