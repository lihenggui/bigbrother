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

package li.mercury.bigbrother.feature.appdetail.impl

import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardCounts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AccessTallyTest {
    private val counter = AccessCounter()

    private fun add(category: Category, allowed: Long, denied: Long = 0, withheld: Boolean = false) = counter.add(category, allowed, denied, withheld)

    @Test
    fun givenCallsAndTheirPermissionRecords_whenTallied_thenEachUseCountedOnce() {
        add(Category.SERVICE, allowed = 3)
        add(Category.PERMISSION, allowed = 3)

        assertEquals(AccessTally(obtained = 3), counter.tally())
    }

    @Test
    fun givenPermissionRecordsAlone_whenTallied_thenCounted() {
        add(Category.PERMISSION, allowed = 2, denied = 1)

        assertEquals(AccessTally(obtained = 2, refused = 1), counter.tally())
    }

    @Test
    fun givenCallsWhosePermissionWasRefused_whenTallied_thenAskingIsNotObtaining() {
        add(Category.SERVICE, allowed = 4)
        add(Category.PERMISSION, allowed = 0, denied = 4)

        assertEquals(AccessTally(refused = 4), counter.tally())
    }

    @Test
    fun givenConfirmedQueriesAndRefusals_whenTallied_thenBothCounted() {
        add(Category.PERSONAL, allowed = 2, denied = 1)

        assertEquals(AccessTally(obtained = 2, refused = 1), counter.tally())
    }

    @Test
    fun givenWithheldCallsAndTheirPermissionRecords_whenTallied_thenWithheldOnceAndNotObtained() {
        add(Category.SERVICE, allowed = 3, withheld = true)
        add(Category.PERMISSION, allowed = 3, denied = 1, withheld = true)

        assertEquals(AccessTally(withheld = 3), counter.tally())
    }

    @Test
    fun givenWithheldQueriesAndRefusedOnes_whenTallied_thenKeptApart() {
        add(Category.PERSONAL, allowed = 3, denied = 1, withheld = true)

        assertEquals(AccessTally(withheld = 3, refused = 1), counter.tally())
    }

    @Test
    fun givenRefusalsWhileIsolated_whenTallied_thenWithheld() {
        add(Category.PERMISSION, allowed = 0, denied = 2, withheld = true)

        assertEquals(AccessTally(withheld = 2), counter.tally())
    }

    @Test
    fun givenWithheldAndObtained_whenTallied_thenKeptApart() {
        add(Category.PERSONAL, allowed = 2)
        add(Category.PERSONAL, allowed = 5, withheld = true)

        assertEquals(AccessTally(obtained = 2, withheld = 5), counter.tally())
    }

    @Test
    fun givenClipboardCallsAndPermissionRecords_whenCounted_thenEachWayCountedOnce() {
        val clipboard = ClipboardCounter()
        clipboard.add(Category.SERVICE, "binder:android.content.IClipboard/getPrimaryClip", 2, 0)
        clipboard.add(Category.PERMISSION, "appop:android:read_clipboard", 2, 0)
        clipboard.add(Category.PERMISSION, "appop:android:write_clipboard", 1, 0)

        assertEquals(ClipboardCounts(read = 2, written = 1), clipboard.counts())
    }

    @Test
    fun givenNoClipboardRecords_whenCounted_thenNull() {
        assertNull(ClipboardCounter().apply { add(Category.SERVICE, "binder:location", 1, 0) }.counts())
    }
}
