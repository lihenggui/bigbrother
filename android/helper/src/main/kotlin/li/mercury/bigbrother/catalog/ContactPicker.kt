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

package li.mercury.bigbrother.catalog

import android.content.ContentResolver
import android.os.Bundle
import android.os.Process
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import java.io.Writer
import java.util.Base64
import kotlin.system.exitProcess

/** A single read for the open picker. Contact values never enter the daemon's protocol or logs. */
object ContactPicker {
    private val columns = arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.CONTACT_ID, Data.DATA_VERSION, Data.MIMETYPE, Data.DATA1)
    private val kinds = arrayOf(StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_ROWS = 50_000

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            check(Process.myUid() == 0)
            System.out.bufferedWriter(Charsets.UTF_8).use { out ->
                read(out)
                out.write("end\n")
            }
        } catch (_: Throwable) {
            // Provider exceptions may contain private data.
            exitProcess(1)
        }
    }

    private fun read(out: Writer) {
        val client = FrameworkSettingsClient
        val authority = checkNotNull(Data.CONTENT_URI.authority)
        val token = client.newToken()
        val holder = checkNotNull(client.acquire(authority, 0, token))
        try {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${Data.MIMETYPE} IN (?,?,?)")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, kinds)
            }
            client.query(holder, Data.CONTENT_URI, columns, args).use { cursor ->
                // Bound both the shell buffer and the number of objects the app will need.
                check(cursor.count <= MAX_ROWS)
                var remaining = MAX_BYTES
                val encoder = Base64.getEncoder()
                while (cursor.moveToNext()) {
                    val value = cursor.getString(5)?.takeIf { it.isNotBlank() } ?: continue
                    val prefix = (0..4).joinToString(" ") { cursor.getString(it) }
                    val line = "$prefix ${encoder.encodeToString(value.toByteArray())}\n"
                    remaining -= line.length
                    check(remaining >= 0)
                    out.write(line)
                }
            }
        } finally {
            client.release(authority, 0, token)
        }
    }
}
