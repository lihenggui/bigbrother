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

package li.mercury.bigbrother.core.model

import li.mercury.bigbrother.core.model.SandboxMode.COARSE
import li.mercury.bigbrother.core.model.SandboxMode.FOREGROUND
import li.mercury.bigbrother.core.model.SandboxMode.OFF
import li.mercury.bigbrother.core.model.SandboxMode.ON
import li.mercury.bigbrother.core.model.SandboxMode.PHOTOS
import li.mercury.bigbrother.core.model.SandboxMode.SELECTED_PHOTOS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxTest {
    @Test
    fun givenEachItem_whenModesListed_thenOnlyWhileInUseForLocationCameraAndMicrophone() {
        assertEquals(listOf(ON, SELECTED_PHOTOS, PHOTOS, OFF), SandboxItem.STORAGE.modes)
        assertEquals(listOf(ON, COARSE, FOREGROUND, OFF), SandboxItem.LOCATION.modes)
        assertEquals(listOf(ON, FOREGROUND, OFF), SandboxItem.CAMERA.modes)
        assertEquals(listOf(ON, FOREGROUND, OFF), SandboxItem.MICROPHONE.modes)
        val network = setOf(SandboxItem.NETWORK, SandboxItem.NETWORK_RECORD)
        network.forEach { assertEquals(listOf(OFF, ON), it.modes, it.id) }
        assertEquals(listOf(ON, SandboxMode.ASK, OFF), SandboxItem.CLIPBOARD.modes)
        val others = SandboxItem.entries - setOf(SandboxItem.STORAGE, SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE, SandboxItem.CLIPBOARD) - network
        others.forEach { assertEquals(listOf(ON, OFF), it.modes, it.id) }
    }

    @Test
    fun givenAPreinstalledAppAskingOnlyToCapture_whenItemsShown_thenTheScreenAndTheMicrophoneConcernIt() {
        val requested = setOf("android.permission.CAPTURE_VIDEO_OUTPUT", "android.permission.CAPTURE_AUDIO_OUTPUT")

        assertTrue(SandboxItem.SCREEN_CONTENT.concerns(requested))
        assertTrue(SandboxItem.MICROPHONE.concerns(requested))
        assertFalse(SandboxItem.CAMERA.concerns(requested))
    }

    @Test
    fun givenEachChip_whenItsModeIsReadBack_thenShowsThatChip() {
        for (chip in Chip.entries) {
            val mode = SandboxMode.showing(chip)
            assertEquals(mode, SandboxMode.fromId(mode.id))
            assertEquals(chip, mode.shownChip)
        }
        // One mode for the default, however it is written.
        assertEquals(ON, SandboxMode.fromId("chip:${Chip.DEFAULT.id}"))
        assertNull(SandboxMode.fromId("chip:unknown"))
        assertNull(OFF.shownChip)
    }

    @Test
    fun givenNothingSet_whenModeAsked_thenNetworkLeftToTheAppAndNotRecorded() {
        val app = SandboxedApp(10_204, "com.example.shopping", enabled = true, created = 0, settings = emptyMap(), items = emptyMap())

        assertEquals(OFF, app.modeOf(SandboxItem.NETWORK))
        assertEquals(OFF, app.modeOf(SandboxItem.NETWORK_RECORD))
        assertEquals(ON, app.modeOf(SandboxItem.CONTACTS))
    }

    @Test
    fun givenModeNamesFromTheDaemon_whenParsed_thenEachModeAndNothingElse() {
        SandboxItem.entries.flatMap { it.modes }.distinct().forEach { assertEquals(it, SandboxMode.fromId(it.id)) }
        assertEquals(FOREGROUND, SandboxMode.fromId("foreground"))
        assertEquals(SELECTED_PHOTOS, SandboxMode.fromId("selected_photos"))
        assertEquals(PHOTOS, SandboxMode.fromId("photos"))
        assertNull(SandboxMode.fromId("deny"))
    }

    @Test
    fun givenVisibleApps_whenParsed_thenNamesAreExactAndOrderDoesNotMatter() {
        val mode = SandboxMode.fromId("allow:com.example.two+com.example.one+com.example.one")
        assertEquals(SandboxMode.Allow(setOf("com.example.one", "com.example.two")), mode)
        assertEquals("allow:com.example.one+com.example.two", mode?.id)
        assertTrue(mode!!.isOn)
        for (bad in listOf("", "a.b+", "a.b+*", "a.b,camera=off", "a.b\n", "a.'b", "a..b", "a.0", "a." + "x".repeat(254))) {
            assertNull(SandboxMode.fromId("allow:$bad"))
        }
    }

    @Test
    fun givenMutablePackages_whenSelectionChanges_thenSavedModeKeepsItsOriginalNames() {
        val names = mutableSetOf("com.example.one", "com.example.two")
        val saved = SandboxMode.Allow(names)
        names.clear()
        assertEquals(setOf("com.example.one", "com.example.two"), saved.packages)
        assertEquals(saved, SandboxMode.fromId(saved.id))
    }

    @Test
    fun givenDuplicatePackages_whenParsed_thenSizeLimitAppliesBeforeDeduplication() {
        val atLimit = "allow:" + "a.b+".repeat(4095) + "a.bc"
        assertEquals(SandboxMode.Allow(setOf("a.b", "a.bc")), SandboxMode.fromId(atLimit))
        assertNull(SandboxMode.fromId(atLimit + "d"))
    }

    @Test
    fun givenOnlyWhileInUse_whenAskedWhetherOn_thenOn() {
        assertTrue(FOREGROUND.isOn)
        assertTrue(COARSE.isOn)
        assertTrue(SELECTED_PHOTOS.isOn)
        assertTrue(PHOTOS.isOn)
    }
}
