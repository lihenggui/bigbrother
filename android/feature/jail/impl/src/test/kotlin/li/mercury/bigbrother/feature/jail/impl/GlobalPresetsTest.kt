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

import android.os.Build
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GlobalPresetsTest {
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
    fun givenStrictDefaults_whenDiffComputedForBalanced_thenIncludesOnlyChangedItems() {
        val strict = SandboxItem.entries.associateWith { it.default }

        assertEquals(
            mapOf(
                SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS,
                SandboxItem.LOCATION to SandboxMode.FOREGROUND,
                SandboxItem.CAMERA to SandboxMode.FOREGROUND,
                SandboxItem.MICROPHONE to SandboxMode.FOREGROUND,
            ),
            GlobalPreset.BALANCED.changesFrom(strict, Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
        assertEquals(
            mapOf(
                SandboxItem.LOCATION to SandboxMode.FOREGROUND,
                SandboxItem.CAMERA to SandboxMode.FOREGROUND,
                SandboxItem.MICROPHONE to SandboxMode.FOREGROUND,
            ),
            GlobalPreset.BALANCED.changesFrom(strict, Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(emptyMap(), GlobalPreset.STRICT.changesFrom(strict, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }
}
