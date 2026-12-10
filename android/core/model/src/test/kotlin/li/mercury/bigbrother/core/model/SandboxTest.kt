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
import li.mercury.bigbrother.core.model.SandboxMode.SELECTED_PHOTOS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxTest {
    @Test
    fun givenEachItem_whenModesListed_thenOnlyWhileInUseForLocationCameraAndMicrophone() {
        assertEquals(listOf(ON, SELECTED_PHOTOS, OFF), SandboxItem.STORAGE.modes)
        assertEquals(listOf(ON, COARSE, FOREGROUND, OFF), SandboxItem.LOCATION.modes)
        assertEquals(listOf(ON, FOREGROUND, OFF), SandboxItem.CAMERA.modes)
        assertEquals(listOf(ON, FOREGROUND, OFF), SandboxItem.MICROPHONE.modes)
        val network = setOf(SandboxItem.NETWORK, SandboxItem.NETWORK_RECORD)
        network.forEach { assertEquals(listOf(OFF, ON), it.modes, it.id) }
        val others = SandboxItem.entries - setOf(SandboxItem.STORAGE, SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE) - network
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
    fun givenNothingSet_whenModeAsked_thenNetworkLeftToTheAppAndNotRecorded() {
        val app = SandboxedApp(10_204, "com.example.shopping", enabled = true, created = 0, settings = emptyMap(), items = emptyMap())

        assertEquals(OFF, app.modeOf(SandboxItem.NETWORK))
        assertEquals(OFF, app.modeOf(SandboxItem.NETWORK_RECORD))
        assertEquals(ON, app.modeOf(SandboxItem.CONTACTS))
    }

    @Test
    fun givenModeNamesFromTheDaemon_whenParsed_thenEachModeAndNothingElse() {
        SandboxMode.entries.forEach { assertEquals(it, SandboxMode.fromId(it.id)) }
        assertEquals(FOREGROUND, SandboxMode.fromId("foreground"))
        assertEquals(SELECTED_PHOTOS, SandboxMode.fromId("selected_photos"))
        assertNull(SandboxMode.fromId("deny"))
    }

    @Test
    fun givenOnlyWhileInUse_whenAskedWhetherOn_thenOn() {
        assertTrue(FOREGROUND.isOn)
        assertTrue(COARSE.isOn)
        assertTrue(SELECTED_PHOTOS.isOn)
    }
}
