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

import android.content.ContentResolver
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.SandboxMode.SelectedContacts
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ContactViewTest {
    private val uri = ContactsContract.AUTHORITY_URI
    private val name = StructuredName.CONTENT_ITEM_TYPE
    private val phone = Phone.CONTENT_ITEM_TYPE
    private val grants = SelectedContacts(
        setOf(
            ContactGrant.forRow(1, 1, 1, 0, name, "Casey"),
            ContactGrant.forRow(2, 1, 1, 0, phone, "100"),
            ContactGrant.forRow(3, 1, 1, 0, Email.CONTENT_ITEM_TYPE, "a@example.invalid"),
        ),
    )
    private fun view(value: String = "100", raw: Long = 1): ContactView {
        val c = MatrixCursor(ContactView.columns)
        c.addRow(arrayOf<Any?>(1, 1, 1, 0, name, "Casey", null))
        c.addRow(arrayOf<Any?>(2, raw, 1, 0, phone, value, 2))
        c.addRow(arrayOf<Any?>(3, 1, 1, 1, Email.CONTENT_ITEM_TYPE, "a@example.invalid", 2))
        c.addRow(arrayOf<Any?>(4, 2, 1, 0, phone, "200", 1))
        c.addRow(arrayOf<Any?>(5, 2, 1, 0, Note.CONTENT_ITEM_TYPE, "note", null))
        return c.use { ContactView.read(it, grants) }
    }

    @Test fun givenMergedRowsAndAnEditedEmail_whenReadingDetails_thenOnlyApprovedFieldsAreVisible() {
        val view = view()
        view.query(Uri.parse("$uri/data"), listOf("data1", "photo_uri", "lookup", "account_name", "data15"), null).use {
            assertEquals(2, it.count)
            for (value in listOf("Casey", "100")) {
                assertTrue(it.moveToNext())
                assertEquals(value, it.getString(0))
                assertEquals("selected-1", it.getString(2))
                for (i in listOf(1, 3, 4))assertTrue(it.isNull(i))
            }
        }
        for (changed in listOf(view("200"), view(raw = 2))) {
            assertEquals(0, changed.query(Uri.parse("$uri/data/phones"), null, null).count)
            changed.query(Uri.parse("$uri/contacts/1/data"), listOf("data1"), null).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("Casey", it.getString(0))
            }
        }
        for (path in listOf("data/4", "data/phones/filter/200", "phone_lookup/200", "contacts/filter/other", "raw_contacts", "groups", "profile", "contacts/1/photo", "data/emails")) {
            assertEquals(0, view.query(Uri.parse("$uri/$path"), null, null).count, path)
        }
    }

    @Test fun givenOnlyAPhoneGrant_whenListing_thenOnlyTheApprovedValueIsUsedForDisplay() {
        val c = MatrixCursor(ContactView.columns)
        c.addRow(arrayOf<Any?>(2, 1, 1, 0, phone, "100", 2))
        val view = c.use { ContactView.read(it, grants) }
        view.query(Uri.parse("$uri/contacts"), listOf("_id", "display_name"), null).use {
            assertTrue(it.moveToFirst())
            assertEquals(1L, it.getLong(0))
            assertEquals("100", it.getString(1))
        }
    }

    @Test fun givenUntrustedFilters_whenReading_thenOnlySupportedConditionsMatch() {
        val view = view()
        val args = Bundle()
        fun count(condition: String, vararg values: String): Int {
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, condition)
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(*values))
            return view.query(Uri.parse("$uri/data"), listOf("data1"), args).use { it.count }
        }
        assertEquals(1, count("contact_id=? AND mimetype=?", "1", phone))
        assertEquals(1, count("contact_id=? AND mimetype=?", "1", name))
        assertEquals(1, count("(contact_id = 1) AND mimetype = '$phone' AND has_phone_number != 0"))
        assertEquals(2, count("contact_id IN (?, ?) and data1 IS NOT NULL", "2", "1"))
        assertEquals(0, count("contact_id = 2 AND mimetype = '$phone'"))
        assertEquals(2, count("(data.mimetype = ? OR mimetype = ?) and in_visible_group = 1", name, phone))
        assertEquals(1, count("1=1 AND has_phone_number >= 1 AND data1 LIKE ? AND photo_uri IS NULL", "Ca%"))
        assertEquals(1, count("data1 = 'one and two' OR _id = 2 AND contact_id <= 1"))
        assertEquals(0, count("1 = 1 AND (" + "(".repeat(128) + "1" + ")".repeat(129)))
        assertEquals(0, count("unsupported"))
        view.query(Uri.parse("$uri/phone_lookup/1-00"), null, null).use {
            assertEquals(1, it.count)
            assertTrue(it.getColumnIndex("photo_uri") >= 0)
            assertTrue(it.getColumnIndex("number") >= 0)
            assertTrue(it.moveToFirst())
            assertEquals("100", it.getString(it.getColumnIndexOrThrow("normalized_number")))
        }
        assertEquals(0, count("data1=?", "200"))
        assertEquals(1, view.query(Uri.parse("$uri/contacts?limit=1"), listOf("display_name"), null).count)
    }
}
