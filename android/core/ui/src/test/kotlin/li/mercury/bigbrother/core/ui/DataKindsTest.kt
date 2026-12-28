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

package li.mercury.bigbrother.core.ui

import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataKindsTest {
    @Test
    fun givenObtainedKinds_whenNamed_thenListsPersonalDataWithFilesFirst() {
        val app = app(filesRead = 1, obtained = listOf("location", "android_id", "contacts"))

        assertEquals(listOf(R.string.category_files, R.string.topic_contacts_title, R.string.topic_location_title), app.personalDataObtained())
        assertTrue(app.obtainedTracking)
        assertFalse(app.obtainedDeviceFacts)
    }

    @Test
    fun givenIsolatedApp_whenNamed_thenTellsWhatItWasKeptFrom() {
        val app = app(collectionsWithheld = 1, withheld = listOf("clipboard", "installed_apps"))

        assertEquals(emptyList(), app.personalDataObtained())
        assertEquals(listOf(R.string.category_files, R.string.topic_clipboard_title), app.personalDataWithheld())
        assertFalse(app.obtainedTracking)
    }

    @Test
    fun givenFilesObtainedAndWithheld_whenNamed_thenCountsThemAsObtained() {
        val app = app(filesRead = 1, filesWithheld = 3)

        assertEquals(listOf(R.string.category_files), app.personalDataObtained())
        assertEquals(emptyList(), app.personalDataWithheld())
    }

    private fun app(
        filesRead: Int = 0,
        filesWithheld: Int = 0,
        collectionsWithheld: Int = 0,
        obtained: List<String> = emptyList(),
        withheld: List<String> = emptyList(),
    ) = AppSummary(
        uid = 10100,
        packageName = "com.example.app",
        counts = mapOf(Category.STORAGE to filesRead + filesWithheld, Category.PROVIDER to collectionsWithheld),
        lastSeen = 0,
        filesRead = filesRead,
        topics = obtained + withheld,
        obtained = obtained,
        withheld = withheld,
        filesWithheld = filesWithheld,
        collectionsRead = 0,
        collectionsWithheld = collectionsWithheld,
    )
}
