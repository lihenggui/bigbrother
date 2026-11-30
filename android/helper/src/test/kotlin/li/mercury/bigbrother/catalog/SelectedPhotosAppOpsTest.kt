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

package li.mercury.bigbrother.catalog

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_REVOKED_COMPAT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_IMAGES
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_IMAGES_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VISUAL_USER_SELECTED
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Models Android 14+ selected-photos storage isolation against [FakeAndroid]:
 * holding broad media ops ignored while leaving `read_media_visual_user_selected`
 * to Android's picker grants.
 */
class SelectedPhotosAppOpsTest {
    @Test
    fun givenSelectedPhotosGranted_whenSwitchedBetweenOnSelectedAndDisabled_thenRestoresCleanlyWithMinimalWrites() {
        val android = FakeAndroid()
        android.pmGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        val daemon = DaemonDouble(android)
        daemon.set("storage", "on")
        daemon.enable()
        daemon.check()

        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertTrue(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
        assertEquals(1, android.helperWrites[READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME])
        assertEquals(0, android.revocations.values.sum())

        daemon.set("storage", "selected_photos")
        daemon.check()

        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
        assertEquals(2, android.helperWrites[READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME])
        // No redundant write on a steady-state verify check.
        daemon.check()
        assertEquals(2, android.helperWrites[READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME])

        // Switching back to full isolation re-holds the op; disabling restores both cleanly.
        daemon.set("storage", "on")
        daemon.check()
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertEquals(3, android.helperWrites[READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME])

        daemon.disable()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(0, android.revocations.values.sum())
    }

    @Test
    fun givenFullMediaGranted_whenSelectedPhotosEnabled_thenBroadMediaStaysIgnoredThroughSettingsChangesAndRestarts() {
        val android = FakeAndroid()
        android.pmGrant(READ_MEDIA_IMAGES)
        android.pmGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        val daemon = DaemonDouble(android)
        daemon.set("storage", "selected_photos")
        daemon.enable()
        daemon.check()

        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME, 0))

        // If the user taps "Allow all" in Android Settings, the guard re-ignores broad media
        // without touching selected-photos access.
        android.settingsGrant(READ_MEDIA_IMAGES)
        daemon.check()
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME, 0))

        daemon.restartHelper()
        daemon.restartDaemon()
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))

        daemon.disable()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
    }

    @Test
    fun givenSelectedPhotosGrantedWhileInSelectedMode_whenSwitchedToOnAndOff_thenPreservesUserChoice() {
        val android = FakeAndroid()
        val daemon = DaemonDouble(android)
        daemon.set("storage", "selected_photos")
        daemon.enable()
        daemon.check()

        // The user picks photos in Android's dialog while selected_photos mode is active.
        android.settingsGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        daemon.check()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))

        // Tightening to full isolation captures the new grant and holds it ignored.
        daemon.set("storage", "on")
        daemon.check()
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))

        // Turning storage off restores the user's selected-photos grant.
        daemon.set("storage", "off")
        daemon.check()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
    }
}
