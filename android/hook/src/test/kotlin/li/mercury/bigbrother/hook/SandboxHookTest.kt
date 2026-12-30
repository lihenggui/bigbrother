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

import android.database.Cursor
import android.database.MatrixCursor
import io.github.libxposed.api.XposedInterface
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class SandboxHookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun givenTypedColumnsInAnAndroidIdRow_whenCopied_thenOnlyTheIdChangesAndAllTypesArePreserved() {
        val blob = byteArrayOf(0x00, 0x42, 0x7f)
        val largeInteger = Int.MAX_VALUE.toLong() + 1
        val columns = arrayOf("name", "value", "missing", "count", "ratio", "label", "bytes")
        val original = MatrixCursor(columns).apply {
            addRow(arrayOf("android_id", "original", null, largeInteger, 1.25, "sample", blob))
            addRow(arrayOf("another_setting", "preserved", null, 1L, 2.5, "sample", blob))
        }
        val list = SandboxList(File(temporary.root, "sandbox"), {}, { _, _ -> })
        val none = AppFilter(SandboxHook.Health {}, { false }) { _, _ -> false }
        val hooker = SettingsQueryHooker(SandboxHook.Health {}, list, AppFilters(none, none), neutralName = "Pixel")

        hooker.rewriteCursor(original, SettingsQuery.Table(SettingsTable.SECURE), SettingsPolicy("replacement"), uid = 10_205).use { copy ->
            assertContentEquals(columns, copy.columnNames)
            assertTrue(copy.moveToFirst())
            assertEquals("replacement", copy.getString(1))
            assertEquals(Cursor.FIELD_TYPE_NULL, copy.getType(2))
            assertTrue(copy.isNull(2))
            assertEquals(Cursor.FIELD_TYPE_INTEGER, copy.getType(3))
            assertEquals(largeInteger, copy.getLong(3))
            assertEquals(Cursor.FIELD_TYPE_FLOAT, copy.getType(4))
            assertEquals(1.25, copy.getDouble(4))
            assertEquals(Cursor.FIELD_TYPE_STRING, copy.getType(5))
            assertEquals("sample", copy.getString(5))
            assertEquals(Cursor.FIELD_TYPE_BLOB, copy.getType(6))
            assertContentEquals(blob, copy.getBlob(6))
            assertTrue(copy.moveToNext())
            assertEquals("preserved", copy.getString(1))
            assertFalse(original.isClosed)
        }
        assertTrue(original.isClosed)
    }

    class TestTarget(val packageName: String, val broken: Boolean = false) {
        val appId: Int get() = if (broken) error("target no longer available") else 10_150
        val isSystem: Boolean get() = false
    }

    @Test
    fun givenVisibleAppExceptions_whenIntercepting_thenAndroidStillDecidesAndReloadRevokesAccess() {
        val file = temporary.newFile()
        val list = SandboxList(file, { error("unreadable") }, { _, _ -> })
        val entry = "10205 0000000000000001\n"
        file.writeText(entry + "visible 10205 com.example.one\n")
        list.reload()
        val base = SandboxHook.Health {}
        val access = requireNotNull(AppVisibilityTarget.resolve(TestTarget::class.java, SandboxHook.Health {}))
        val hooker = SandboxHook.AppListHooker(base, list, FilterArguments(0, 1, 2), access)
        val allowed = TestHookChain(listOf(10_205, TestTarget("com.example.one"), 0)) { false }
        val denied = TestHookChain(listOf(10_205, TestTarget("com.example.one"), 0)) { true }
        val other = TestHookChain(listOf(10_205, TestTarget("com.example.other"), 0)) { false }
        assertEquals(false, hooker.intercept(allowed))
        assertEquals(true, hooker.intercept(denied))
        assertEquals(true, hooker.intercept(other))
        assertEquals(1, denied.originalCalls)
        assertEquals(0, other.originalCalls)

        file.writeText(entry)
        list.reload()
        assertEquals(true, hooker.intercept(allowed))
        assertEquals(1, allowed.originalCalls)
        assertTrue(base.active)
    }

    @Test
    fun givenBrokenBaseGetter_whenIntercepting_thenAndroidDecidesAndBaseHealthDegrades() {
        val file = temporary.newFile().apply { writeText("10205 0000000000000001\n") }
        val list = SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
        val base = SandboxHook.Health {}
        val access = requireNotNull(AppVisibilityTarget.resolve(TestTarget::class.java, SandboxHook.Health {}))
        val hooker = SandboxHook.AppListHooker(base, list, FilterArguments(0, 1, 2), access)
        val chain = TestHookChain(listOf(10_205, TestTarget("com.example.one", broken = true), 0)) { false }
        assertEquals(false, hooker.intercept(chain))
        assertEquals(1, chain.originalCalls)
        assertEquals(HookState.DEGRADED, base.state)
    }

    open class FakeAppsFilter(private val allowedPairs: Set<Pair<Int, Int>>, private val retainedPairs: Set<Pair<Int, Int>> = emptySet()) {
        protected fun isImplicitlyQueryable(callingUid: Int, targetUid: Int): Boolean = (callingUid to targetUid) in allowedPairs
        protected fun isRetainedImplicitlyQueryable(callingUid: Int, targetUid: Int): Boolean = (callingUid to targetUid) in retainedPairs
    }

    class FakeAppsFilterSubclass(allowedPairs: Set<Pair<Int, Int>>, retainedPairs: Set<Pair<Int, Int>> = emptySet()) : FakeAppsFilter(allowedPairs, retainedPairs)

    @Test
    fun givenImplicitlyQueryableTarget_whenIntercepting_thenInteractionPassesThroughExceptForModuleItself() {
        val file = temporary.newFile().apply { writeText("10205 0000000000000001\n") }
        val list = SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
        val base = SandboxHook.Health {}
        val access = requireNotNull(AppVisibilityTarget.resolve(TestTarget::class.java, SandboxHook.Health {}))
        val interactions = SandboxHook.AppInteractions.resolve(FakeAppsFilterSubclass::class.java)
        val filter = FakeAppsFilterSubclass(
            allowedPairs = setOf(10_205 to 10_150),
            retainedPairs = setOf(10_205 to 1_010_150),
        )
        val hooker = SandboxHook.AppListHooker(
            base,
            list,
            FilterArguments(0, 1, 2),
            access,
            modulePackage = "li.mercury.bigbrother",
            interactions = interactions,
        )

        val sharedApp = TestHookChain(listOf(10_205, TestTarget("com.example.partner"), 0), receiver = filter) { false }
        val retainedApp = TestHookChain(listOf(10_205, TestTarget("com.example.partner"), 10), receiver = filter) { false }
        val unrelatedApp = TestHookChain(listOf(10_205, TestTarget("com.example.unrelated"), 1), receiver = filter) { false }
        val selfModule = TestHookChain(listOf(10_205, TestTarget("li.mercury.bigbrother"), 0), receiver = filter) { false }

        assertEquals(false, hooker.intercept(sharedApp))
        assertEquals(1, sharedApp.originalCalls)
        assertEquals(false, hooker.intercept(retainedApp))
        assertEquals(1, retainedApp.originalCalls)
        assertEquals(true, hooker.intercept(unrelatedApp))
        assertEquals(0, unrelatedApp.originalCalls)
        assertEquals(true, hooker.intercept(selfModule))
        assertEquals(0, selfModule.originalCalls)
        assertTrue(base.active)
    }

    @Test
    fun givenUnknownModuleIdentity_whenTargetIsImplicitlyQueryable_thenDefaultFilterIsRetained() {
        val file = temporary.newFile().apply {
            writeText("10205 0000000000000001\nvisible 10205 com.example.allowed\n")
        }
        val list = SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
        val base = SandboxHook.Health {}
        val access = requireNotNull(AppVisibilityTarget.resolve(TestTarget::class.java, SandboxHook.Health {}))
        val interactions = SandboxHook.AppInteractions.resolve(FakeAppsFilterSubclass::class.java)
        val filter = FakeAppsFilterSubclass(allowedPairs = setOf(10_205 to 10_150))
        val hooker = SandboxHook.AppListHooker(
            base,
            list,
            FilterArguments(0, 1, 2),
            access,
            modulePackage = null,
            interactions = interactions,
        )

        val implicitOnly = TestHookChain(listOf(10_205, TestTarget("com.example.other"), 0), receiver = filter) { false }
        val explicit = TestHookChain(listOf(10_205, TestTarget("com.example.allowed"), 0), receiver = filter) { false }

        assertEquals(true, hooker.intercept(implicitOnly))
        assertEquals(0, implicitOnly.originalCalls)
        assertEquals(false, hooker.intercept(explicit))
        assertEquals(1, explicit.originalCalls)
    }

    @Test
    fun givenAThrowingReplacementAndDiagnostic_whenIntercepting_thenOriginalRunsAndTheHookStopsReplacing() {
        var replacements = 0
        val health = SandboxHook.Health { error("diagnostic failed") }
        val hooker = object : SandboxHook.FailSafeHooker(health, "test") {
            override fun replacement(chain: XposedInterface.Chain): Any? {
                replacements++
                throw AssertionError("replacement failed")
            }
        }
        val original = Any()
        val chain = TestHookChain { original }

        assertSame(original, hooker.intercept(chain))
        assertSame(original, hooker.intercept(chain))
        assertEquals(2, chain.originalCalls)
        assertEquals(1, replacements)
        assertEquals(HookState.DEGRADED, health.state)
    }

    @Test
    fun givenAnOriginalMethodException_whenFallingThrough_thenItsExceptionPassesThroughOnce() {
        val health = SandboxHook.Health {}
        val hooker = object : SandboxHook.FailSafeHooker(health, "test") {
            override fun replacement(chain: XposedInterface.Chain): Any? = null
        }
        val failure = IllegalArgumentException("from original")
        val chain = TestHookChain { throw failure }

        assertSame(failure, assertFailsWith<IllegalArgumentException> { hooker.intercept(chain) })
        assertEquals(1, chain.originalCalls)
        assertEquals(HookState.WORKING, health.state)
    }

    @Test
    fun givenAWorkingHook_whenDegradedTwice_thenOnlyItsFirstTransitionIsReported() {
        val messages = mutableListOf<String>()
        val health = SandboxHook.Health { messages += it }
        assertEquals(HookState.WORKING, health.state)
        assertTrue(health.active)

        health.degrade("first")
        health.degrade("second")

        assertEquals(HookState.DEGRADED, health.state)
        assertFalse(health.active)
        assertEquals(listOf("first"), messages)
    }

    @Test
    fun givenAnIncompatibleHook_whenDegradationIsReported_thenIncompatibleStatusIsKept() {
        val messages = mutableListOf<String>()
        val health = SandboxHook.Health { messages += it }
        health.markIncompatible()

        health.degrade("failed")

        assertEquals(HookState.INCOMPATIBLE, health.state)
        assertFalse(health.active)
        assertTrue(messages.isEmpty())
    }
}
