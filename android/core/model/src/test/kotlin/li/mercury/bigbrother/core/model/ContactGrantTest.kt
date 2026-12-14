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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ContactGrantTest {
    @Test
    fun givenChosenField_whenItsValueOrOwnerChanges_thenItNeedsAnotherGrant() {
        val grant = ContactGrant.forRow(5, 2, 1, 0, "kind", "synthetic")
        assertNotEquals(grant, ContactGrant.forRow(5, 2, 1, 0, "kind", "changed"))
        assertNotEquals(grant, ContactGrant.forRow(5, 2, 1, 1, "kind", "synthetic"))
        assertNotEquals(grant, ContactGrant.forRow(5, 3, 1, 0, "kind", "synthetic"))
        assertNotEquals(grant, ContactGrant.forRow(5, 2, 3, 0, "kind", "synthetic"))
        val mode = SandboxMode.SelectedContacts(setOf(grant))
        assertEquals(mode, SandboxMode.fromId(mode.id))
        assertFalse(mode.id.contains("synthetic"))
        assertFalse(mode.toString().contains(grant.token))
        assertNull(SandboxMode.fromId(mode.id + "+" + grant.token))
        assertNull(SandboxMode.fromId("selected:0." + "a".repeat(32)))
        assertEquals(SandboxMode.SelectedContacts(emptySet()), SandboxMode.fromId("selected:"))
    }
}
