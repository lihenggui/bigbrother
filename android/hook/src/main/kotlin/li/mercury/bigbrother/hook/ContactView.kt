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
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.telephony.PhoneNumberUtils
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.SandboxMode.SelectedContacts
import java.util.Locale

/** One request's approved values. No caller SQL, sort key or filter goes to the real database. */
internal class ContactView private constructor(rows: List<Row>) {
    private class Row(val id: Long, val raw: Long, val contact: Long, val kind: String, val value: String, val type: Int) {
        val lookup get() = "selected-$contact"
    }

    private val names = rows.filter { it.kind == StructuredName.CONTENT_ITEM_TYPE }.associateBy { it.contact }
    private val details = rows
    private val people = details.distinctBy { it.contact }.map { names[it.contact] ?: it }
    private val display = people.associate { it.contact to it.value }
    private val phones = details.filter { it.kind == Phone.CONTENT_ITEM_TYPE }.mapTo(mutableSetOf()) { it.contact }

    fun query(uri: Uri, requested: List<String>?, args: Bundle?): Cursor {
        val path = uri.pathSegments
        val root = path.firstOrNull()
        val entity = path.lastOrNull() == "entities"
        val summary = root == "contacts" && !entity && path.lastOrNull() != "data"
        val contactId = entity || summary || root == "phone_lookup"
        val columns = requested ?: when {
            summary -> contactColumns
            else -> dataColumns
        }
        val selection = ContactFilter.parse(args)
        val matches = rows(path).filter { row -> selection.matches { column -> cell(row, column, contactId, entity)?.toString() } }
        val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceAtLeast(0) ?: Int.MAX_VALUE
        val ordered = sort(matches, args?.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER), contactId).take(limit)
        val cursor = MatrixCursor(columns.toTypedArray(), ordered.size)
        if (columns == listOf("_count")) {
            cursor.addRow(arrayOf<Any>(ordered.size))
        } else {
            for (row in ordered) {
                val result = cursor.newRow()
                for (column in columns)result.add(cell(row, column, contactId, entity))
            }
        }
        return cursor
    }

    private fun rows(path: List<String>): List<Row> {
        val key = path.getOrNull(1)
        val target = path.getOrNull(2)
        return when (path.firstOrNull()) {
            "contacts" -> when {
                key == null -> people

                key == "filter" -> people.filter { it.value.contains(target.orEmpty(), true) }

                key == "lookup" -> {
                    val match = people.firstOrNull { it.lookup == target } ?: return emptyList()
                    nested(match.contact, path.drop(3).lastOrNull()?.takeUnless { it.toLongOrNull() != null })
                }

                else -> nested(key.toLongOrNull() ?: return emptyList(), target)
            }

            "data" -> when (key) {
                null -> details
                "phones" -> byKind(Phone.CONTENT_ITEM_TYPE, target, path.getOrNull(3))
                "emails" -> byKind(Email.CONTENT_ITEM_TYPE, target, path.getOrNull(3))
                else -> details.filter { it.id.toString() == key }
            }

            "phone_lookup" -> details.filter { it.kind == Phone.CONTENT_ITEM_TYPE && sameNumber(it.value, key) }

            else -> emptyList()
        }
    }

    private fun nested(id: Long, kind: String?): List<Row> = when (kind) {
        "data" -> details.filter { it.contact == id }
        "entities" -> details.filter { it.contact == id }
        null -> people.filter { it.contact == id }
        else -> emptyList()
    }

    private fun byKind(mime: String, action: String?, value: String?) = details.filter {
        it.kind == mime && when (action) {
            null -> true

            "lookup" -> if (mime == Phone.CONTENT_ITEM_TYPE) sameNumber(it.value, value) else it.value.equals(value, true)

            "filter" -> it.value.contains(value.orEmpty(), true) || display[it.contact]?.contains(value.orEmpty(), true) == true ||
                (mime == Phone.CONTENT_ITEM_TYPE && sameNumber(it.value, value, true))

            else -> it.id.toString() == action
        }
    }

    private fun sameNumber(number: String, query: String?, partial: Boolean = false): Boolean {
        val digits = query?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() } ?: return false
        val actual = number.filter(Char::isDigit)
        if (partial) return actual.contains(digits)
        return actual == digits || PhoneNumberUtils.areSamePhoneNumber(number, query, Locale.getDefault().country)
    }

    private fun id(row: Row, contactId: Boolean) = if (contactId) row.contact else row.id

    private fun cell(r: Row, column: String, contactId: Boolean, entity: Boolean): Any? = when (column) {
        "_id" -> id(r, contactId)
        "deleted", "is_user_profile", "starred", "is_primary", "is_super_primary" -> 0
        "in_visible_group", "in_default_directory" -> 1
        "normalized_number", "data4" -> if (r.kind == Phone.CONTENT_ITEM_TYPE) PhoneNumberUtils.normalizeNumber(r.value) else null
        "data_id" -> if (entity) r.id else null
        "name_raw_contact_id" -> names[r.contact]?.raw
        "lookup" -> r.lookup
        "contact_id" -> r.contact
        "raw_contact_id" -> r.raw
        "display_name", "display_name_alt", "sort_key", "sort_key_alt" -> display[r.contact]
        "has_phone_number" -> if (r.contact in phones) 1 else 0
        "mimetype" -> r.kind
        "data1", "number" -> r.value
        "data2", "type" -> if (r.kind == StructuredName.CONTENT_ITEM_TYPE) r.value else r.type
        else -> null
    }

    private fun sort(rows: List<Row>, order: String?, contactId: Boolean): List<Row> {
        if (order == null) return rows
        val sorted = when (order.trim().substringBefore(' ').lowercase()) {
            "_id" -> rows.sortedBy { id(it, contactId) }
            "display_name", "sort_key", "sort_key_alt" -> rows.sortedBy { display[it.contact]?.lowercase() }
            "data1" -> rows.sortedBy { it.value }
            else -> return rows
        }
        return if (order.endsWith(" DESC", true)) sorted.asReversed() else sorted
    }

    companion object {
        fun status(requested: List<String>?): Cursor {
            val columns = requested ?: listOf("status")
            return MatrixCursor(columns.toTypedArray()).apply { addRow(columns.map { if (it == "status") 0 else null }.toTypedArray()) }
        }

        val columns get() = arrayOf("_id", "raw_contact_id", "contact_id", "data_version", "mimetype", "data1", "data2")
        private val contactColumns = listOf("_id", "display_name", "display_name_alt", "has_phone_number", "lookup", "sort_key", "sort_key_alt", "starred", "photo_id", "photo_uri", "photo_thumb_uri", "in_visible_group", "in_default_directory")
        private val dataColumns = contactColumns + listOf("contact_id", "raw_contact_id", "mimetype", "number", "type", "label", "normalized_number", "is_primary", "is_super_primary") + (1..15).map { "data$it" }
        private val allowed = setOf(StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)

        fun read(cursor: Cursor, selection: SelectedContacts): ContactView {
            check(cursor.columnCount == columns.size)
            val rows = mutableListOf<Row>()
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val expected = selection.rows[id] ?: continue
                val raw = cursor.getLong(1)
                val person = cursor.getLong(2)
                val version = cursor.getLong(3)
                val kind = cursor.getString(4) ?: continue
                if (kind !in allowed || raw <= 0 || person <= 0 || version < 0) continue
                val value = cursor.getString(5) ?: continue
                if (ContactGrant.forRow(id, raw, person, version, kind, value) != expected) continue
                val type = cursor.getString(6)?.toIntOrNull() ?: 0
                rows.add(Row(id, raw, person, kind, value, type))
            }
            return ContactView(rows)
        }
    }
}
