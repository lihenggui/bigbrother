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

import android.os.Build
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SandboxItemsTest {
    @Test
    fun givenAndroid14_whenBalancedModesBuilt_thenUsesSelectedPhotosAndForegroundSensorsOnly() {
        val balanced = GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertEquals(SandboxMode.SELECTED_PHOTOS, balanced[SandboxItem.STORAGE])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.LOCATION])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.CAMERA])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.MICROPHONE])
        assertNull(balanced[SandboxItem.NETWORK])
        assertNull(balanced[SandboxItem.NETWORK_RECORD])
        val strictRest = ITEM_ORDER - setOf(SandboxItem.STORAGE, SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE)
        strictRest.forEach { assertEquals(SandboxMode.ON, balanced[it], it.id) }
    }

    @Test
    fun givenAndroid13_whenBalancedModesBuilt_thenKeepsStorageFullyIsolated() {
        val balanced = GlobalPreset.BALANCED.modes(Build.VERSION_CODES.TIRAMISU)

        assertEquals(SandboxMode.ON, balanced[SandboxItem.STORAGE])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.LOCATION])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.CAMERA])
        assertEquals(SandboxMode.FOREGROUND, balanced[SandboxItem.MICROPHONE])
    }

    @Test
    fun givenGlobalSettings_whenMatchedAgainstPresets_thenIgnoresNetworkAndDetectsCustom() {
        val strict = SandboxItem.entries.associateWith { it.default }
        assertEquals(GlobalPreset.STRICT, matchingGlobalPreset(strict, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertEquals(
            GlobalPreset.STRICT,
            matchingGlobalPreset(strict + (SandboxItem.NETWORK to SandboxMode.ON), Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )

        val balanced = strict + GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(GlobalPreset.BALANCED, matchingGlobalPreset(balanced, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))

        val custom = balanced + (SandboxItem.CONTACTS to SandboxMode.OFF)
        assertNull(matchingGlobalPreset(custom, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun givenChosenChip_whenMatchedAgainstPresets_thenCountsAsOn() {
        val strict = SandboxItem.entries.associateWith { it.default }
        for (chip in Chip.entries) {
            val global = strict + (SandboxItem.CPU_INFO to SandboxMode.showing(chip))
            assertEquals(GlobalPreset.STRICT, matchingGlobalPreset(global, Build.VERSION_CODES.UPSIDE_DOWN_CAKE), chip.id)
        }
        assertNull(matchingGlobalPreset(strict + (SandboxItem.CPU_INFO to SandboxMode.OFF), Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun givenKindsOfData_whenAskedWhatKeepsThem_thenAnAnswerOnlyWhereItsItemNamesOne() {
        assertEquals(SandboxItem.LOCATION, sandboxItemOf("wifi_info"))
        assertEquals(R.string.jail_item_location_on, withheldAnswer("location"))
        // Its item says that there is no location, not what a scan returned.
        assertNull(withheldAnswer("wifi_info"))
        assertEquals(SandboxItem.INSTALLED_APPS, sandboxItemOf("app_probe"))
        assertEquals(R.string.withheld_installed_apps, withheldAnswer("app_probe"))
        // An app always sees the accounts it manages.
        assertEquals(R.string.withheld_accounts, withheldAnswer("accounts"))
        assertNull(sandboxItemOf("battery"))
        assertNull(withheldAnswer("battery"))
    }
}
