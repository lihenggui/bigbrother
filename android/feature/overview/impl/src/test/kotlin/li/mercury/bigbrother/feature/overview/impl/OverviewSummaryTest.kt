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

package li.mercury.bigbrother.feature.overview.impl

import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.KindOutcome
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OverviewSummaryTest {
    @Test
    fun givenUserAndSystemApps_whenSummarised_thenCountedApartAndUserAppsNamedFirst() {
        val summary = overviewOf(
            listOf(
                app(SYSTEM_UID, lastSeen = 50, filesRead = 1),
                app(1, lastSeen = 10, filesRead = 2),
                app(2, lastSeen = 30, collectionsRead = 1),
                app(3, lastSeen = 40, obtained = listOf("android_id")),
            ),
            appInfo,
        )

        assertEquals(listOf(2, 1), summary.personalApps.uids())
        assertEquals(listOf(SYSTEM_UID), summary.systemApps.uids())
        assertEquals(listOf(DataKind.Files to listOf(2, 1, SYSTEM_UID)), summary.personal.map { it.kind to it.apps.uids() })
    }

    @Test
    fun givenSeveralKinds_whenSummarised_thenFilesLeadAndOnlyAppsThatObtainedThemAreNamed() {
        val summary = overviewOf(
            listOf(
                app(1, lastSeen = 1, obtained = listOf("clipboard", "location")),
                app(2, lastSeen = 2, obtained = listOf("contacts"), refused = listOf("location")),
                app(3, lastSeen = 3, filesRead = 1),
            ),
            appInfo,
        )

        assertEquals(
            listOf(
                DataKind.Files to listOf(3),
                DataKind.Topic("contacts") to listOf(2),
                DataKind.Topic("location") to listOf(1),
                DataKind.Topic("clipboard") to listOf(1),
            ),
            summary.personal.map { it.kind to it.apps.uids() },
        )
    }

    @Test
    fun givenAppsThatObtainedEverything_whenSummarised_thenOtherKindsCountThemToo() {
        val summary = overviewOf(
            listOf(
                app(1, lastSeen = 1, obtained = listOf("contacts", "android_id", "battery")),
                app(2, lastSeen = 2, obtained = listOf("android_id")),
                app(3, lastSeen = 3, refused = listOf("mac_address")),
            ),
            appInfo,
        )

        assertEquals(
            listOf(DataKind.Tracking to listOf(2, 1), DataKind.DeviceFacts to listOf(1)),
            summary.other.map { it.kind to it.apps.uids() },
        )
    }

    @Test
    fun givenProcessesOfUnknownApps_whenSummarised_thenCountedOnlyForPersonalData() {
        val process = app(PROCESS_UID, lastSeen = 3, obtained = listOf("android_id")).copy(packageName = "")
        val summary = overviewOf(listOf(app(1, lastSeen = 1, obtained = listOf("android_id")), process), appInfo)
        assertEquals(listOf(DataKind.Tracking to listOf(1)), summary.other.map { it.kind to it.apps.uids() })

        val withFiles = overviewOf(listOf(process.copy(filesRead = 1)), appInfo)
        assertEquals(listOf(PROCESS_UID), withFiles.personalApps.uids())
        assertEquals(listOf(DataKind.Tracking to listOf(PROCESS_UID)), withFiles.other.map { it.kind to it.apps.uids() })
    }

    @Test
    fun givenIsolatedApps_whenSummarised_thenOnlyThoseKeptFromPersonalDataAreNamed() {
        val summary = overviewOf(
            listOf(
                app(1, lastSeen = 1, obtained = listOf("camera"), withheld = listOf("clipboard")),
                app(2, lastSeen = 2, withheld = listOf("android_id")),
                app(3, lastSeen = 3, collectionsWithheld = 1),
            ),
            appInfo,
        )

        assertEquals(listOf(3, 1), summary.isolated.uids())
        assertEquals(listOf(1), summary.personalApps.uids())
    }

    @Test
    fun givenOnlyARefusedMediaQuery_whenSummarised_thenThereAreRecordsAndTheAppIsListed() {
        val refused = app(1, lastSeen = 1, collectionsAsked = 1)
        val summary = overviewOf(listOf(refused), appInfo)

        assertTrue(summary.hasRecords)
        assertTrue(summary.personal.isEmpty())
        assertEquals(mapOf(KindOutcome.NOT_OBTAINED to listOf(refused)), appsByOutcome(listOf(refused), DataKind.Files, appInfo))
        assertFalse(overviewOf(emptyList(), appInfo).hasRecords)
    }

    @Test
    fun givenEachOutcome_whenAKindIsListed_thenGroupedWithObtainedFirst() {
        val apps = listOf(
            app(1, lastSeen = 4, refused = listOf("location")),
            app(2, lastSeen = 3, withheld = listOf("location")),
            app(3, lastSeen = 2, obtained = listOf("location")),
            app(4, lastSeen = 1, obtained = listOf("contacts")),
        )

        for (kind in listOf(DataKind.Topic("location"), DataKind.InCategory(DataCategory.LOCATION))) {
            assertEquals(
                listOf(KindOutcome.OBTAINED to listOf(3), KindOutcome.WITHHELD to listOf(2), KindOutcome.NOT_OBTAINED to listOf(1)),
                appsByOutcome(apps, kind, appInfo).map { (outcome, members) -> outcome to members.uids() },
            )
        }
    }

    private fun List<AppSummary>.uids() = map { it.uid }

    private fun app(
        uid: Int,
        lastSeen: Long,
        filesRead: Int = 0,
        collectionsRead: Int = 0,
        collectionsWithheld: Int = 0,
        collectionsAsked: Int = collectionsRead + collectionsWithheld,
        obtained: List<String> = emptyList(),
        withheld: List<String> = emptyList(),
        refused: List<String> = emptyList(),
    ) = AppSummary(
        uid = uid,
        packageName = "app$uid",
        counts = mapOf(Category.STORAGE to filesRead, Category.PROVIDER to collectionsAsked),
        lastSeen = lastSeen,
        filesRead = filesRead,
        topics = obtained + withheld + refused,
        obtained = obtained,
        withheld = withheld,
        collectionsRead = collectionsRead,
        collectionsWithheld = collectionsWithheld,
    )

    private companion object {
        const val SYSTEM_UID = 1000
        const val PROCESS_UID = 99_001
        val appInfo = mapOf("app$SYSTEM_UID" to AppInfo("System", AppIconSource("app$SYSTEM_UID", SYSTEM_UID, lastUpdateTime = 0), isSystem = true))
    }
}
