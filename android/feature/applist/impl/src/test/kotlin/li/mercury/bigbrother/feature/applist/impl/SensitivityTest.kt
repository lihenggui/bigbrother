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

import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.Tier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SensitivityTest {
    @Test
    fun givenOnePersonalKindAgainstManyOthers_whenSorted_thenThePersonalKindLeads() {
        val clipboard = app(1, obtained = listOf("clipboard"))
        val tracker = app(2, obtained = listOf("android_id", "installed_apps", "mac_address", "cpu_model", "root_check"))

        assertEquals(listOf(1, 2), sorted(tracker, clipboard))
    }

    @Test
    fun givenMoreKindsInATier_whenSorted_thenLeadsAMoreRecentApp() {
        val two = app(1, obtained = listOf("camera", "contacts"))
        val one = app(2, obtained = listOf("camera"))

        assertEquals(listOf(1, 2), sorted(one, two))
    }

    @Test
    fun givenTheSameTopTier_whenOneObtainedMoreBelow_thenItLeadsWhateverItWasRefused() {
        val battery = app(1, obtained = listOf("camera", "battery"))
        val refused = app(2, obtained = listOf("camera"), refused = listOf("contacts"))

        assertEquals(listOf(1, 2), sorted(refused, battery))
    }

    @Test
    fun givenFilesReadAndTheMediaLibrary_whenSorted_thenTheyCountAsTwoKinds() {
        val both = app(1, counts = mapOf(Category.STORAGE to 1, Category.PROVIDER to 1), filesRead = 1)
        val files = app(2, counts = mapOf(Category.STORAGE to 1), filesRead = 1)

        assertEquals(listOf(1, 2), sorted(files, both))
    }

    @Test
    fun givenAFileFound_whenOthersWereNotThere_thenTheMissedOnesDoNotCount() {
        val foundAndMissed = app(1, counts = mapOf(Category.STORAGE to 3), filesFound = 1)
        val found = app(2, counts = mapOf(Category.STORAGE to 1), filesFound = 1)
        val missedOnly = app(3, counts = mapOf(Category.STORAGE to 2))

        assertEquals(Tier.ENVIRONMENT, found.sensitivity().highest)
        assertNull(missedOnly.sensitivity().highest)
        // The two that found a file tie, so the more recent one leads.
        assertEquals(listOf(2, 1, 3), sorted(foundAndMissed, found, missedOnly))
    }

    @Test
    fun givenTheSameKindsObtained_whenOneWasRefusedMore_thenThatOneLeads() {
        val pushy = app(1, obtained = listOf("clipboard"), refused = listOf("contacts"))
        val quiet = app(2, obtained = listOf("clipboard"))

        assertEquals(listOf(1, 2), sorted(quiet, pushy))
    }

    @Test
    fun givenOnlyRefusals_whenSorted_thenComesAfterAnyKindObtained() {
        val battery = app(1, obtained = listOf("battery"))
        val refused = app(2, refused = listOf("contacts", "location", "device_serial"))

        assertEquals(listOf(1, 2), sorted(refused, battery))
        assertNull(refused.sensitivity().highest)
    }

    @Test
    fun givenUserFiles_whenRanked_thenReadsAndTheMediaLibraryArePersonalAndFoundFilesAChecks() {
        val reader = app(1, counts = mapOf(Category.STORAGE to 2), filesRead = 1)
        val media = app(2, counts = mapOf(Category.PROVIDER to 1))
        val prober = app(3, counts = mapOf(Category.STORAGE to 1), filesFound = 1)

        assertEquals(Tier.PERSONAL, reader.sensitivity().highest)
        assertEquals(Tier.PERSONAL, media.sensitivity().highest)
        assertEquals(Tier.ENVIRONMENT, prober.sensitivity().highest)
    }

    @Test
    fun givenAppsOfEveryTier_whenPresented_thenGroupedByTheirMostSensitiveTierInOrder() {
        val apps = listOf(
            app(1, obtained = listOf("battery")),
            app(2, obtained = listOf("root_check")),
            app(3, obtained = listOf("running_apps")),
            app(4, refused = listOf("contacts")),
            app(5, obtained = listOf("sensors", "location")),
            app(6, obtained = listOf("virtual_display")),
        )

        val groups = AppListUiState(apps = apps).present(AppListFilter()) { app, _ -> app.packageName }.groups!!

        assertEquals(
            listOf(
                R.plurals.list_group_personal to listOf(5),
                R.plurals.list_group_tracking to listOf(6, 3),
                R.plurals.list_group_environment to listOf(2),
                R.plurals.list_group_other to listOf(1, 4),
            ),
            groups.map { (title, entries) -> title to entries.map { it.app.uid } },
        )
    }

    /** As the list sorts them: most recent first where the kinds tie. */
    private fun sorted(vararg apps: AppSummary) = apps.sortedWith(compareBy<AppSummary> { it.sensitivity() }.thenByDescending { it.lastSeen })
        .map { it.uid }

    private fun app(
        uid: Int,
        obtained: List<String> = emptyList(),
        refused: List<String> = emptyList(),
        counts: Map<Category, Int> = emptyMap(),
        filesRead: Int = 0,
        filesFound: Int = 0,
    ) = AppSummary(
        uid = uid,
        packageName = "com.example.app",
        counts = counts,
        // Later uids are more recent, so that ties show in the order.
        lastSeen = uid.toLong(),
        filesRead = filesRead,
        filesFound = filesFound,
        topics = (obtained + refused).sorted(),
        obtained = obtained.sorted(),
    )
}
