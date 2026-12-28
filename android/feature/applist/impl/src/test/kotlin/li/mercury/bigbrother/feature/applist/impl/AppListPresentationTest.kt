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

package li.mercury.bigbrother.feature.applist.impl

import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.DataCategory
import org.junit.Test
import kotlin.test.assertEquals

class AppListPresentationTest {
    @Test
    fun givenAppsOfEveryResult_whenOrderedBySensitivity_thenEachIsInOneSection() {
        val apps = listOf(
            app(1, obtained = listOf("battery")),
            app(2, obtained = listOf("running_apps", "root_check")),
            app(3, refused = listOf("contacts")),
            app(4, obtained = listOf("location"), withheld = listOf("clipboard")),
            app(5, obtained = listOf("android_id"), withheld = listOf("clipboard")),
            app(6, collectionsWithheld = 1),
            app(7, filesFound = 1),
            app(SYSTEM_UID, filesRead = 1),
            app(PROCESS_UID, packageName = "", obtained = listOf("cpu_model")),
            app(PROCESS_UID + 1, packageName = "", obtained = listOf("clipboard")),
        )

        assertEquals(
            listOf(
                AppGroup.PERSONAL to setOf(4, PROCESS_UID + 1),
                AppGroup.PERSONAL_SYSTEM to setOf(SYSTEM_UID),
                AppGroup.WITHHELD to setOf(5, 6),
                AppGroup.TRACKING to setOf(2),
                AppGroup.DEVICE to setOf(1, 7),
                AppGroup.NOTHING to setOf(3),
                AppGroup.PROCESSES to setOf(PROCESS_UID),
            ),
            sections(apps, AppListFilter()).map { section -> section.group to section.apps.map { it.uid }.toSet() },
        )
    }

    @Test
    fun givenOnlyTrackingDataWithheld_whenOrderedBySensitivity_thenNotListedWithIsolatedApps() {
        val sections = sections(listOf(app(1, withheld = listOf("android_id"))), AppListFilter())

        assertEquals(listOf(AppGroup.NOTHING), sections.map { it.group })
    }

    @Test
    fun givenAnotherOrderOrACategory_whenPresented_thenListsAppsTogether() {
        val apps = listOf(app(1, obtained = listOf("battery")), app(2, obtained = listOf("location")), app(3, withheld = listOf("location")))

        val recent = sections(apps, AppListFilter(SortOrder.RECENT))
        assertEquals(listOf(null to listOf(1, 2, 3)), recent.map { section -> section.group to section.apps.map { it.uid } })
        val located = sections(apps, AppListFilter(category = DataCategory.LOCATION))
        assertEquals(listOf(null to listOf(2, 3)), located.map { section -> section.group to section.apps.map { it.uid } })
    }

    private fun sections(apps: List<AppSummary>, filter: AppListFilter) = AppListUiState(apps = apps, appInfo = appInfo).present(filter) { app, _ -> app.packageName }.sections!!

    private fun app(
        uid: Int,
        packageName: String = "app$uid",
        obtained: List<String> = emptyList(),
        withheld: List<String> = emptyList(),
        refused: List<String> = emptyList(),
        filesRead: Int = 0,
        filesFound: Int = 0,
        collectionsWithheld: Int = 0,
    ) = AppSummary(
        uid = uid,
        packageName = packageName,
        counts = mapOf(Category.STORAGE to filesRead + filesFound, Category.PROVIDER to collectionsWithheld),
        lastSeen = uid.toLong(),
        filesRead = filesRead,
        filesFound = filesFound,
        topics = obtained + withheld + refused,
        obtained = obtained,
        withheld = withheld,
        collectionsRead = 0,
        collectionsWithheld = collectionsWithheld,
    )

    private companion object {
        const val SYSTEM_UID = 1000
        const val PROCESS_UID = 99_001
        val appInfo = mapOf("app$SYSTEM_UID" to AppInfo("System", AppIconSource("app$SYSTEM_UID", SYSTEM_UID, lastUpdateTime = 0), isSystem = true))
    }
}
