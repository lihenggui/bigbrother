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

import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.testing.data.testAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilesSummaryTest {
    @Test
    fun givenReadsInSeveralFolders_whenSummarised_thenNamesTheOneWithMostFilesBelowItsVolume() {
        val summary = filesSummary(
            listOf(
                testAccess("/storage/emulated/0/DCIM/Camera/a.jpg"),
                testAccess("/storage/emulated/0/DCIM/Camera/b.jpg"),
                // The same file read twice counts once.
                testAccess("/storage/emulated/0/DCIM/Camera/b.jpg", lastSeen = 5),
                testAccess("/storage/emulated/0/Download/c.pdf", lastSeen = 9),
                // Probed or refused files were not read.
                testAccess("/storage/emulated/0/Music/d.mp3", action = Action.PROBE),
                testAccess("/storage/emulated/0/Documents/e.txt", allowed = 0, denied = 1),
            ),
        )
        assertEquals(FolderSummary("DCIM/Camera", files = 2), summary?.mainFolder)
        assertEquals(9, summary?.lastObtained)
    }

    @Test
    fun givenSeveralActionsOnOnePath_whenSummarised_thenPathCountsOnce() {
        val summary = filesSummary(
            listOf(
                testAccess("/storage/emulated/0/DCIM/a.jpg"),
                testAccess("/storage/emulated/0/DCIM/a.jpg", action = Action.PROBE),
                testAccess("/storage/emulated/0/Music", action = Action.LIST),
                testAccess("/storage/emulated/0/x", allowed = 0, denied = 1),
            ),
        )
        assertEquals(1, summary?.mainFolder?.files)
        assertEquals(2, summary?.lookedFor)
    }

    @Test
    fun givenFilesOnlyLookedForOrRefused_whenSummarised_thenNothingObtained() {
        val looked = filesSummary(listOf(testAccess("/storage/emulated/0/Music", action = Action.LIST)))
        val refused = filesSummary(listOf(testAccess(MEDIA, category = Category.PROVIDER, allowed = 0, denied = 1)))

        assertFalse(assertNotNull(looked).obtained)
        assertFalse(looked.refused)
        assertFalse(assertNotNull(refused).obtained)
        assertTrue(refused.refused)
    }

    @Test
    fun givenFilesOpenedInIsolatedStorage_whenSummarised_thenWithheldAndNoFolderNamed() {
        val withheld = testAccess("/storage/emulated/0/DCIM/a.jpg", lastSeen = 7).copy(withheld = true)
        val summary = assertNotNull(filesSummary(listOf(withheld)))

        assertFalse(summary.obtained)
        assertTrue(summary.withheld)
        assertNull(summary.mainFolder)
        assertEquals(7, summary.lastWithheld)
    }

    @Test
    fun givenMediaLibraryObtainedUntilIsolated_whenSummarised_thenBothWithTheirTimes() {
        val media = testAccess(MEDIA, category = Category.PROVIDER, action = Action.QUERY, lastSeen = 9).copy(lastObtained = 4, lastWithheld = 9)
        val summary = assertNotNull(filesSummary(listOf(media)))

        assertTrue(summary.obtained)
        assertTrue(summary.withheld)
        assertEquals(4, summary.lastObtained)
        assertEquals(9, summary.lastWithheld)
        assertNull(summary.mainFolder)
    }

    @Test
    fun givenNoFiles_whenSummarised_thenNull() {
        assertNull(filesSummary(listOf(testAccess("/proc/cpuinfo", category = Category.SYSTEM))))
    }

    private companion object {
        const val MEDIA = "content://media/external/images/media"
    }
}
