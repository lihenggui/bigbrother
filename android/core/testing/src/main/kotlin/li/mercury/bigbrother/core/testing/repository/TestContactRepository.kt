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

package li.mercury.bigbrother.core.testing.repository

import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.ContactRepository
import li.mercury.bigbrother.core.model.ContactField

class TestContactRepository(val rows: List<ContactField>) : ContactRepository {
    var failure: RecordsException? = null
    var reads = 0
        private set

    override suspend fun getFields(): List<ContactField> {
        reads++
        failure?.let { throw it }
        return rows
    }
}
