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

package li.mercury.bigbrother.core.data.repository

import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.ContactField
import li.mercury.bigbrother.core.model.ContactGrant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContactRepositoryTest {
    private val mime = "vnd.android.cursor.item/name"
    private val value = "林\nExample + = $"
    private val row = "8 5 4 3 $mime ${Base64.getEncoder().encodeToString(value.toByteArray())}"

    @Test
    fun givenMultilineName_whenDecoded_thenGrantMatchesTheOriginalValue() {
        val field = decodeFields("$row\nend").single()
        assertEquals(ContactField.Kind.NAME, field.kind)
        assertEquals(value, field.value)
        assertEquals(4L, field.contactId)
        assertEquals(ContactGrant.forRow(8, 5, 4, 3, mime, value), field.grant)
    }

    @Test
    fun givenTruncatedOrDuplicateResponse_whenDecoded_thenNoPartialContactsAreReturned() {
        for (invalid in listOf("", row, "$row\n$row\nend", "end\n$row", "bad\nend", "$row?\nend")) {
            assertFailsWith<RecordsException.BadResponse> { decodeFields(invalid) }
        }
        assertEquals(emptyList(), decodeFields("end"))
    }
}
