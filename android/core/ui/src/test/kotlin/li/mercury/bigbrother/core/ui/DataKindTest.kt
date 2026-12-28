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
import kotlin.test.assertNull

class DataKindTest {
    @Test
    fun givenAnyKind_whenFoundByItsId_thenTheSameKind() {
        val kinds = listOf(DataKind.Files, DataKind.Topic("location"), DataKind.Tracking, DataKind.DeviceFacts) +
            DataCategory.entries.filter { it != DataCategory.FILES }.map(DataKind::InCategory)

        assertEquals(kinds, kinds.map { DataKind.of(it.id) })
        assertEquals(kinds.size, kinds.map { it.id }.toSet().size)
    }

    @Test
    fun givenTrackingTopic_whenAsked_thenCountsForItsTierAndCategory() {
        val app = app(topics = listOf("android_id"), obtained = listOf("android_id"))

        assertEquals(KindOutcome.OBTAINED, app.outcomeOf(DataKind.Tracking))
        assertEquals(KindOutcome.OBTAINED, app.outcomeOf(DataKind.InCategory(DataCategory.DEVICE_IDS)))
        assertNull(app.outcomeOf(DataKind.DeviceFacts))
        assertNull(app.outcomeOf(DataKind.Files))
    }

    @Test
    fun givenTopicObtainedOrWithheldOrRefused_whenAsked_thenTellsWhich() {
        val app = app(topics = listOf("location", "clipboard", "contacts"), obtained = listOf("location"), withheld = listOf("clipboard"))

        assertEquals(KindOutcome.OBTAINED, app.outcomeOf(DataKind.Topic("location")))
        assertEquals(KindOutcome.WITHHELD, app.outcomeOf(DataKind.Topic("clipboard")))
        assertEquals(KindOutcome.NOT_OBTAINED, app.outcomeOf(DataKind.Topic("contacts")))
        assertNull(app.outcomeOf(DataKind.Topic("camera")))
    }

    @Test
    fun givenMediaLibraryQueries_whenAskedForFiles_thenTellsWhatCameOfThem() {
        assertEquals(KindOutcome.OBTAINED, app(collections = 1, collectionsRead = 1).outcomeOf(DataKind.Files))
        assertEquals(KindOutcome.WITHHELD, app(collections = 1, collectionsWithheld = 1).outcomeOf(DataKind.Files))
        assertEquals(KindOutcome.NOT_OBTAINED, app(collections = 1).outcomeOf(DataKind.Files))
    }

    private fun app(
        topics: List<String> = emptyList(),
        obtained: List<String> = emptyList(),
        withheld: List<String> = emptyList(),
        collections: Int = 0,
        collectionsRead: Int = 0,
        collectionsWithheld: Int = 0,
    ) = AppSummary(
        uid = 10100,
        packageName = "com.example.app",
        counts = mapOf(Category.PROVIDER to collections),
        lastSeen = 0,
        topics = topics,
        obtained = obtained,
        withheld = withheld,
        collectionsRead = collectionsRead,
        collectionsWithheld = collectionsWithheld,
    )
}
