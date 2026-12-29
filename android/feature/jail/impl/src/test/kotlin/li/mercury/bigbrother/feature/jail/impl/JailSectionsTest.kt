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

package li.mercury.bigbrother.feature.jail.impl

import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import org.junit.Test
import kotlin.test.assertEquals

class JailSectionsTest {
    private val now = 1_700_100_000L
    private val notes = app(10156, "com.example.notes")
    private val weather = app(10187, "com.example.weather")
    private val shopping = app(10204, "com.example.shopping")

    @Test
    fun givenRequestsForPersonalData_whenSectioned_thenLatestFirstAndItemsInSettingsOrder() {
        val requests = mapOf(
            10156 to mapOf(SandboxItem.LOCATION to now - 900, SandboxItem.CLIPBOARD to now - 600),
            10204 to mapOf(SandboxItem.CONTACTS to now - 60),
        )

        val sections = jailSections(listOf(notes, shopping, weather), requests, now)

        assertEquals(
            listOf(
                PersonalRequests(shopping, listOf(SandboxItem.CONTACTS), now - 60),
                PersonalRequests(notes, listOf(SandboxItem.CLIPBOARD, SandboxItem.LOCATION), now - 600),
            ),
            sections.requesting,
        )
        assertEquals(listOf(weather), sections.others)
    }

    @Test
    fun givenRequestOlderThanSevenDays_whenSectioned_thenNotCounted() {
        val requests = mapOf(
            10156 to mapOf(SandboxItem.CLIPBOARD to now - 7 * 24 * 3_600L - 1),
            10187 to mapOf(SandboxItem.LOCATION to now - 7 * 24 * 3_600L),
        )

        val sections = jailSections(listOf(notes, weather), requests, now)

        assertEquals(listOf(weather), sections.requesting.map { it.app })
        assertEquals(listOf(notes), sections.others)
    }

    @Test
    fun givenOnlyDeviceInformationRequested_whenSectioned_thenListedWithTheOthers() {
        val requests = mapOf(10156 to mapOf(SandboxItem.DEVICE_IDS to now, SandboxItem.INSTALLED_APPS to now, SandboxItem.CPU_INFO to now, SandboxItem.DEBUG_STATE to now))

        val sections = jailSections(listOf(notes), requests, now)

        assertEquals(JailSections(emptyList(), emptyList(), listOf(notes)), sections)
    }

    @Test
    fun givenItemOffForApp_whenSectioned_thenItsRequestsNotCounted() {
        val camera = app(10156, "com.example.notes", mapOf(SandboxItem.CAMERA to SandboxMode.OFF))
        val requests = mapOf(10156 to mapOf(SandboxItem.CAMERA to now, SandboxItem.CLIPBOARD to now - 60))

        val sections = jailSections(listOf(camera), requests, now)

        assertEquals(listOf(PersonalRequests(camera, listOf(SandboxItem.CLIPBOARD), now - 60)), sections.requesting)
    }

    @Test
    fun givenNewlyIsolatedAppWithRequests_whenSectioned_thenListedOnce() {
        val fresh = notes.copy(app = notes.app.copy(autoIsolatedAt = now - 60))

        val sections = jailSections(listOf(fresh, weather), mapOf(10156 to mapOf(SandboxItem.CONTACTS to now)), now)

        assertEquals(JailSections(listOf(fresh), emptyList(), listOf(weather)), sections)
    }

    private fun app(uid: Int, packageName: String, items: Map<SandboxItem, SandboxMode> = emptyMap()) = IsolatedApp(SandboxedApp(uid, packageName, true, 0, items, items), info = null)
}
