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

import android.content.ContentProviderResult
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.provider.ContactsContract
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ContactTransportTest {
    private val hook = ContactTransport(null).apply { installed = true }
    private val owner = Binder()
    private val contacts = ContactsContract.Contacts.CONTENT_URI

    private fun control(action: String, uid: Int = 0): Any? {
        ShadowBinder.setCallingUid(uid)
        val extras = Bundle().apply {
            putBinder("owner", owner)
            putLong("sent", SystemClock.uptimeMillis())
            putString("rules", "10100 " + "a".repeat(32) + " selected:")
        }
        val chain = TestHookChain(listOf(null, ContactsContract.AUTHORITY, "big_brother.contacts.v1", action, extras)) { "native" }
        return (hook.intercept("call", chain) as? Bundle)?.getString("value")
    }

    @Test fun givenUnprivilegedControlOrIncompleteHook_whenPublishing_thenItCannotActivateASelection() {
        assertNull(control("apply", 10101))
        assertEquals("-", control("check"))
        hook.installed = false
        assertNull(control("apply"))
        hook.installed = true
        assertEquals("-", control("check"))
    }

    @Test fun givenSelection_whenClosed_thenTheDaemonLearnsThatNothingFiltersNow() {
        assertEquals("10100", control("apply"))
        hook.close()
        assertNull(control("check"))
        // One that was on its way as the hook closed.
        hook.installed = true
        assertEquals("error", control("apply"))
    }

    @Test fun givenSelection_whenWritingOrOpeningFiles_thenNothingReachesTheProvider() {
        assertEquals("10100", control("apply"))
        ShadowBinder.setCallingUid(10100)
        val chain = TestHookChain(listOf(null, contacts)) { error("unexpected mutation") }
        for (method in listOf("openFile", "openTypedAssetFile", "openAssetFile", "insert", "canonicalize"))assertNull(hook.intercept(method, chain))
        for (method in listOf("delete", "bulkInsert", "update"))assertEquals(0, hook.intercept(method, chain))
        val batch = TestHookChain(listOf(null, ContactsContract.AUTHORITY, listOf(1, 2))) { error("batch reached provider") }
        val results = hook.intercept("applyBatch", batch) as Array<*>
        assertEquals(listOf(0, 0), results.map { (it as ContentProviderResult).count })
        val other = TestHookChain(listOf(null, Uri.parse("content://call_log/calls"))) { 7 }
        assertEquals(7, hook.intercept("update", other))
        assertEquals(1, other.originalCalls)
        ShadowBinder.setCallingUid(10101)
        val unselected = TestHookChain(listOf(null, contacts)) { 9 }
        assertEquals(9, hook.intercept("update", unselected))
        assertEquals(1, unselected.originalCalls)
    }

    @Test fun givenAnAndroidDenial_whenReading_thenItIsNeverRetriedOrTreatedAsAPluginFailure() {
        control("apply")
        ShadowBinder.setCallingUid(10100)
        val identity = Any()
        val chain = TestHookChain(listOf(identity, contacts, arrayOf("_id"), null, null)) { error("native retry") }
        chain.substituted = { args ->
            assertSame(identity, args[0])
            assertEquals(ContactsContract.Data.CONTENT_URI, args[1])
            throw SecurityException()
        }
        assertFailsWith<SecurityException> { hook.intercept("query", chain) }
        assertEquals(0, chain.originalCalls)
        assertEquals("10100", control("check"))
    }

    @Test fun givenBadArguments_whenCallingTheProvider_thenTheSelectionSurvives() {
        control("apply")
        ShadowBinder.setCallingUid(10100)
        val batch = TestHookChain(listOf(null, ContactsContract.AUTHORITY, null)) { error("unexpected mutation") }
        assertEquals(0, (hook.intercept("applyBatch", batch) as Array<*>).size)
        val query = TestHookChain(listOf(null, contacts, null, null, null)) { error("unexpected retry") }
        query.substituted = { throw IllegalArgumentException() }
        assertFailsWith<IllegalArgumentException> { hook.intercept("query", query) }
        assertEquals("10100", control("check"))
        assertEquals("error", control("unknown"))
        assertEquals("10100", control("check"))
    }

    @Test fun givenIncompatibleProvider_whenTheDataQueryFails_thenAnEmptyCursorIsReturnedAndProbeReportsMissing() {
        control("apply")
        ShadowBinder.setCallingUid(10100)
        val original = MatrixCursor(arrayOf("_id"))
        val query = TestHookChain(listOf(null, contacts, arrayOf("_id"), null, null)) { original }
        query.substituted = { throw android.database.sqlite.SQLiteException() }
        (hook.intercept("query", query) as Cursor).use {
            assertEquals(0, it.count)
            assertEquals(listOf("_id"), it.columnNames.toList())
        }
        assertEquals(0, query.originalCalls)
        assertEquals("-", control("check"))
    }

    @Test fun givenStatusProbe_whenDataReadWouldBeDenied_thenNoContactPermissionIsNeeded() {
        control("apply")
        ShadowBinder.setCallingUid(10100)
        val uri = Uri.parse("content://com.android.contacts/provider_status")
        val query = TestHookChain(listOf(null, uri, null, null, null)) { error("unexpected provider access") }
        query.substituted = { throw SecurityException() }
        (hook.intercept("query", query) as Cursor).use {
            assertEquals(1, it.count)
            assertEquals(listOf("status"), it.columnNames.toList())
        }
    }

    @Test fun givenBrokenProviderProjection_whenReading_thenLaterReadsAndWritesStayBlockedWhileProbeReportsMissing() {
        control("apply")
        ShadowBinder.setCallingUid(10100)
        val original = MatrixCursor(arrayOf("_id"))
        val chain = TestHookChain(listOf(null, contacts, arrayOf("_id"), null, null)) { original }
        chain.substituted = { MatrixCursor(arrayOf("_id")) }
        (hook.intercept("query", chain) as Cursor).use {
            assertEquals(0, it.count)
            assertEquals(listOf("_id"), it.columnNames.toList())
        }
        assertEquals(0, chain.originalCalls)
        // Subsequent queries fail closed without calling the provider again.
        val second = TestHookChain(listOf(null, contacts, arrayOf("_id"), null, null)) { error("unexpected provider read") }
        (hook.intercept("query", second) as Cursor).use {
            assertEquals(0, it.count)
        }
        val writes = TestHookChain(listOf(null, contacts)) { error("unexpected provider write") }
        assertEquals(0, hook.intercept("update", writes))
        assertEquals(0, writes.originalCalls)
        assertEquals("-", control("check"))
    }
}
