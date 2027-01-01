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

import android.view.inputmethod.InputMethodInfo
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class InputMethodsHookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val health = SandboxHook.Health {}

    private val list by lazy {
        val file = temporary.newFile().apply {
            writeText("10205 00000000000000aa\nitems 10205 installed_apps\n10206 00000000000000bb\nitems 10206 device_ids\n")
        }
        SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
    }
    private val hidden by lazy { AppFilter(health, list::hidesAppsFrom) { name, _ -> name.startsWith("com.hidden") } }

    private fun ime(pkg: String): InputMethodInfo = InputMethodInfo(pkg, "$pkg.ImeService", pkg, null)

    @Test
    fun givenCurrentInputMethod_whenHiddenFromCaller_thenReturnsNullAndKeepsVisible() {
        val hiddenIme = ime("com.hidden.ime")
        val shownIme = ime("com.android.inputmethod.latin")
        val hooker = CurrentInputMethodHooker(health, hidden)

        ShadowBinder.setCallingUid(10_205)
        assertNull(hooker.intercept(TestHookChain { hiddenIme }))
        assertSame(shownIme, hooker.intercept(TestHookChain { shownIme }))
        assertNull(hooker.intercept(TestHookChain { null }))

        ShadowBinder.setCallingUid(10_206)
        assertSame(hiddenIme, hooker.intercept(TestHookChain { hiddenIme }))
        assertTrue(health.active)
    }

    @Test
    fun givenSafeListOfInputMethods_whenHiddenAppPresent_thenRebuiltWithoutMutatingOriginal() {
        val adapter = requireNotNull(ReflectiveSafeListAdapter.find(javaClass.classLoader!!))
        val safeListClass = Class.forName("com.android.internal.inputmethod.InputMethodInfoSafeList")
        val create = safeListClass.getMethod("create", List::class.java)
        val extractFrom = safeListClass.getMethod("extractFrom", safeListClass)

        val shown = ime("com.android.inputmethod.latin")
        val secret = ime("com.hidden.ime")
        val original = create.invoke(null, listOf(secret, shown))!!
        val hooker = InputMethodSafeListHooker(health, hidden, adapter)

        ShadowBinder.setCallingUid(10_205)
        val filtered = hooker.intercept(TestHookChain { original })!!
        assertNotSame(original, filtered)

        val filteredItems = (extractFrom.invoke(null, filtered) as List<*>).filterIsInstance<InputMethodInfo>()
        assertEquals(listOf(shown.packageName), filteredItems.map { it.packageName })

        // Original buffer remains intact for fail-safe fallback.
        val originalItems = (extractFrom.invoke(null, original) as List<*>).filterIsInstance<InputMethodInfo>()
        assertEquals(listOf(secret.packageName, shown.packageName), originalItems.map { it.packageName })
    }

    @Test
    fun givenSafeListWithoutHiddenApps_whenFiltered_thenReturnsOriginalInstance() {
        val adapter = requireNotNull(ReflectiveSafeListAdapter.find(javaClass.classLoader!!))
        val safeListClass = Class.forName("com.android.internal.inputmethod.InputMethodInfoSafeList")
        val create = safeListClass.getMethod("create", List::class.java)

        val original = create.invoke(null, listOf(ime("com.android.inputmethod.latin")))!!
        val hooker = InputMethodSafeListHooker(health, hidden, adapter)

        ShadowBinder.setCallingUid(10_205)
        assertSame(original, hooker.intercept(TestHookChain { original }))
        assertTrue(health.active)
    }

    @Test
    fun givenFailingFilterOnSafeList_whenIntercepted_thenDegradesAndReturnsIntactOriginal() {
        val adapter = requireNotNull(ReflectiveSafeListAdapter.find(javaClass.classLoader!!))
        val safeListClass = Class.forName("com.android.internal.inputmethod.InputMethodInfoSafeList")
        val create = safeListClass.getMethod("create", List::class.java)
        val extractFrom = safeListClass.getMethod("extractFrom", safeListClass)

        val original = create.invoke(null, listOf(ime("com.hidden.ime"), ime("com.android.inputmethod.latin")))!!
        val broken = AppFilter(health, list::hidesAppsFrom) { _, _ -> error("pm unavailable") }
        val hooker = InputMethodSafeListHooker(health, broken, adapter)

        ShadowBinder.setCallingUid(10_205)
        val result = hooker.intercept(TestHookChain { original })!!
        assertSame(original, result)
        assertFalse(health.active)

        val intact = (extractFrom.invoke(null, result) as List<*>).filterIsInstance<InputMethodInfo>()
        assertEquals(2, intact.size)
    }

    @Test
    fun givenAndroid17Framework_whenResolvingInputMethodTargets_thenFindsSafeListsAndCurrentMethod() {
        val targets = InputMethodTargets.find(javaClass.classLoader!!, api = 37)
        assertNotNull(targets)
        assertEquals(setOf("getInputMethodList", "getEnabledInputMethodList"), targets.safeListMethods.map { it.name }.toSet())
        assertEquals("getCurrentInputMethodInfoAsUser", targets.currentMethod?.name)
        assertNotNull(targets.safeList)
    }
}
