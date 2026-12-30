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
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.isModeSupported
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ItemsTest {
    @Test
    fun givenClipboard_whenListingModes_thenAskDependsOnScopeAcrossAndroidVersions() {
        val clipboard = SandboxItem.CLIPBOARD
        val basic = listOf(SandboxMode.ON, SandboxMode.OFF)
        for (sdk in 31..37) {
            assertEquals(basic, clipboard.availableModes(null, sdk))
            assertEquals(clipboard.modes, clipboard.availableModes(null, sdk, canAsk = true))
            assertEquals(clipboard.modes, clipboard.availableModes(SandboxMode.ASK, sdk))
        }
    }

    @Test
    fun givenAppOfASecondaryUser_whenClipboardPromptsOffered_thenOmitted() {
        fun app(uid: Int, hook: SandboxHookState) = SandboxedApp(
            uid,
            "com.example.notes",
            enabled = true,
            created = 0,
            settings = emptyMap(),
            items = emptyMap(),
            hookHealth = mapOf(SandboxPart.CLIPBOARD_HOOK to hook),
        )

        assertEquals(true, app(10_156, SandboxHookState.WORKING).canAskForClipboard())
        assertEquals(false, app(10_156, SandboxHookState.NOT_LOADED).canAskForClipboard())
        assertNull(app(1_010_156, SandboxHookState.WORKING).canAskForClipboard())
    }

    @Test
    fun givenAndroidVersion_whenStorageModesListed_thenMediaModesMatchPlatformSupportOrCurrentSelection() {
        assertEquals(
            listOf(SandboxMode.ON, SandboxMode.SELECTED_PHOTOS, SandboxMode.PHOTOS, SandboxMode.OFF),
            SandboxItem.STORAGE.availableModes(current = null, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
        assertEquals(
            listOf(SandboxMode.ON, SandboxMode.PHOTOS, SandboxMode.OFF),
            SandboxItem.STORAGE.availableModes(current = null, sdkInt = Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(
            listOf(SandboxMode.ON, SandboxMode.OFF),
            SandboxItem.STORAGE.availableModes(current = null, sdkInt = Build.VERSION_CODES.S_V2),
        )
        assertEquals(
            listOf(SandboxMode.ON, SandboxMode.SELECTED_PHOTOS, SandboxMode.PHOTOS, SandboxMode.OFF),
            SandboxItem.STORAGE.availableModes(current = SandboxMode.SELECTED_PHOTOS, sdkInt = Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(
            listOf(SandboxMode.ON, SandboxMode.PHOTOS, SandboxMode.OFF),
            SandboxItem.STORAGE.availableModes(current = SandboxMode.PHOTOS, sdkInt = Build.VERSION_CODES.S_V2),
        )
        assertEquals(false, isModeSupported(SandboxMode.SELECTED_PHOTOS, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertEquals(true, isModeSupported(SandboxMode.SELECTED_PHOTOS, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertEquals(false, isModeSupported(SandboxMode.PHOTOS, sdkInt = Build.VERSION_CODES.S_V2))
        assertEquals(true, isModeSupported(SandboxMode.PHOTOS, sdkInt = Build.VERSION_CODES.TIRAMISU))
        assertEquals(R.string.jail_mode_photos_unsupported, unsupportedModeReason(SandboxMode.PHOTOS))
        assertEquals(R.string.jail_mode_selected_photos_unsupported, unsupportedModeReason(SandboxMode.SELECTED_PHOTOS))
    }

    @Test
    fun givenPartsMissing_whenAnItemIsUnavailable_thenSaysTheOneThatMattersMost() {
        val hook = SandboxPart.PERMISSIONS_HOOK
        assertEquals(R.string.jail_not_in_effect, notInEffect(SandboxItem.DEVICE_IDS, setOf(hook)))
        assertEquals(R.string.jail_not_in_effect_app_ops, notInEffect(SandboxItem.DEVICE_IDS, setOf(hook, SandboxPart.APP_OPS)))
        assertEquals(R.string.jail_not_in_effect_app_ops, notInEffect(SandboxItem.DEVICE_IDS, setOf(SandboxPart.APP_OPS)))
        assertEquals(R.string.jail_app_ops_retry, notInEffect(SandboxItem.DEVICE_IDS, setOf(SandboxPart.APP_OPS_UNKNOWN)))
        assertEquals(R.string.jail_contacts_retry, notInEffect(SandboxItem.CONTACTS, setOf(SandboxPart.CONTACTS_UNKNOWN)))
        assertEquals(R.string.jail_contacts_enable, notInEffect(SandboxItem.CONTACTS, setOf(SandboxPart.CONTACTS_HOOK), contactScope = HookScope.EXCLUDED))
        assertEquals(R.string.jail_contacts_restart, notInEffect(SandboxItem.CONTACTS, setOf(SandboxPart.CONTACTS_HOOK), contactScope = HookScope.SELECTED))
        assertEquals(R.string.jail_hook_missing, notInEffect(SandboxItem.CLIPBOARD, setOf(SandboxPart.CLIPBOARD_HOOK), SystemHooks(mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.NOT_LOADED), HookScope.EXCLUDED)))
        assertEquals(R.string.jail_gate_missing, notInEffect(SandboxItem.DEBUG_STATE, setOf(SandboxPart.MOUNTS, SandboxPart.USB_STATE_HOOK)))
    }

    @Test
    fun givenAnItemNotInEffectOrRecentlyRequested_whenTheAppHasNoPermissionForIt_thenItIsNotFolded() {
        val requested = setOf("android.permission.CAMERA")
        val unmet = mapOf(SandboxItem.LOCATION to setOf(SandboxPart.PERMISSIONS_HOOK), SandboxItem.CONTACTS to emptySet())
        val folded = foldedItems(requested, recent = setOf(SandboxItem.CALENDAR), unmet = unmet)
        assertEquals(
            listOf(
                SandboxItem.CONTACTS,
                SandboxItem.MESSAGES,
                SandboxItem.NOTIFICATION_CONTENT,
                SandboxItem.SCREEN_CONTENT,
                SandboxItem.MICROPHONE,
                SandboxItem.BODY_SENSORS,
                SandboxItem.NEARBY_DEVICES,
            ),
            folded,
        )
        assertEquals(emptyList(), foldedItems(requested = null, recent = emptySet(), unmet = emptyMap()))
    }

    @Test
    fun givenAdvancedOptions_whenSomeAreUnmet_thenTellsApartNotInEffectAndRestart() {
        val modes = mapOf(SandboxItem.BOOTLOADER_STATE to SandboxMode.OFF)
        val unmet = mapOf(
            SandboxItem.DEBUG_STATE to setOf(SandboxPart.DEBUG_PORTS),
            SandboxItem.ROOT_STATE to setOf(SandboxPart.MOUNTS),
            SandboxItem.BOOTLOADER_STATE to setOf(SandboxPart.MOUNTS),
            SandboxItem.CPU_INFO to setOf(SandboxPart.MOUNTS),
        )
        fun unmetItems(unmet: Map<SandboxItem, Set<SandboxPart>>) = SandboxItemGroup.ADVANCED.unmetItems({ modes[it] ?: it.default }, { unmet[it].orEmpty() }, SystemHooks())
        assertEquals(UnmetItems(notInEffect = listOf(SandboxItem.ROOT_STATE)), unmetItems(unmet))

        val process = mapOf(SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE))
        assertEquals(UnmetItems(restart = SandboxEffect.AFTER_APP_RESTART), unmetItems(process))
        val service = mapOf(SandboxItem.ACCESSIBILITY_STATE to setOf(SandboxPart.ANSWER_KEPT))
        assertEquals(UnmetItems(restart = SandboxEffect.AFTER_DEVICE_RESTART), unmetItems(process + service))
    }
}
