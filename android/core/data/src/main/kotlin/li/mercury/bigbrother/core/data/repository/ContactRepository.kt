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

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.IO
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.ModulePaths
import li.mercury.bigbrother.core.data.root.RootShell
import li.mercury.bigbrother.core.model.ContactField
import li.mercury.bigbrother.core.model.ContactGrant
import java.util.Base64
import javax.inject.Inject

interface ContactRepository {
    suspend fun getFields(): List<ContactField>
}

internal class RootContactRepository @Inject constructor(
    private val shell: RootShell,
    @Dispatcher(IO) private val dispatcher: CoroutineDispatcher,
) : ContactRepository {
    override suspend fun getFields(): List<ContactField> = withContext(dispatcher) {
        val command = "${ModulePaths.LOCATE}; CLASSPATH=${ModulePaths.MODULE_DIR}/helper.apk " +
            "timeout -k 2 20 /system/bin/app_process /system/bin li.mercury.bigbrother.catalog.ContactPicker"
        val result = shell.run(command, "Read contacts", bulk = true)
        if (!result.isSuccess) throw RecordsException.CommandFailed()
        decodeFields(result.output)
    }
}

/** Reject partial responses. A missing row must not be mistaken for a deleted contact. */
internal fun decodeFields(output: String): List<ContactField> = try {
    val lines = output.lineSequence().iterator()
    val rows = hashSetOf<Long>()
    buildList {
        while (true) {
            val line = lines.next()
            if (line == "end") break
            val (id, raw, contact, version, mime) = line.split(' ', limit = 6)
            val kind = when (mime) {
                StructuredName.CONTENT_ITEM_TYPE -> ContactField.Kind.NAME
                Phone.CONTENT_ITEM_TYPE -> ContactField.Kind.PHONE
                Email.CONTENT_ITEM_TYPE -> ContactField.Kind.EMAIL
                else -> error("Unknown field")
            }
            val value = Base64.getDecoder().decode(line.substringAfterLast(' ')).decodeToString(throwOnInvalidSequence = true)
            val grant = ContactGrant.forRow(id.toLong(), raw.toLong(), contact.toLong(), version.toLong(), mime, value)
            require(rows.add(grant.rowId) && value.isNotBlank())
            add(ContactField(contact.toLong(), kind, value, grant))
        }
        require(!lines.hasNext())
    }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    throw RecordsException.BadResponse()
}
