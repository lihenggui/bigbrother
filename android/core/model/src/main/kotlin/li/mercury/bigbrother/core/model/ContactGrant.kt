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

package li.mercury.bigbrother.core.model

import java.security.MessageDigest

/** A reference to one exact ContactsContract.Data row. Never serialize the value itself. */
class ContactGrant private constructor(val rowId: Long, val token: String) {
    override fun equals(other: Any?) = other is ContactGrant && token == other.token
    override fun hashCode() = token.hashCode()
    override fun toString() = "ContactGrant"

    companion object {
        const val MAX_ROWS = 48
        private const val HEX = "0123456789abcdef"
        private val pattern = Regex("[1-9][0-9]{0,18}[.][a-f0-9]{32}")

        internal fun parse(token: String): ContactGrant? {
            if (!pattern.matches(token)) return null
            val id = token.substringBefore('.').toLongOrNull() ?: return null
            return ContactGrant(id, token)
        }

        /** Bind the value too. Recreating a contacts database can reuse both IDs and versions. */
        fun forRow(id: Long, rawId: Long, contactId: Long, version: Long, mime: String, value: String): ContactGrant {
            require(id > 0 && rawId > 0 && contactId > 0 && version >= 0)
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update("v1:$id:$rawId:$contactId:$version:${mime.length}:$mime".toByteArray())
            val bytes = hash.digest(value.toByteArray())
            val token = buildString {
                append(id).append('.')
                repeat(16) {
                    val n = bytes[it].toInt() and 255
                    append(HEX[n shr 4]).append(HEX[n and 15])
                }
            }
            return ContactGrant(id, token)
        }
    }
}
