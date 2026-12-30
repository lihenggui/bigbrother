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
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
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
    fun givenDifferentHookStates_whenAnItemIsUnavailable_thenOnlyMissingScopeSuggestsLSPosed() {
        val item = SandboxItem.DEVICE_IDS
        val part = SandboxPart.ANDROID_ID_HOOK
        val unmet = setOf(part, SandboxPart.APP_OPS)
        assertEquals(R.string.jail_not_in_effect_hook, notInEffect(item, unmet, mapOf(part to SandboxHookState.NOT_LOADED)))
        assertEquals(R.string.jail_hook_incompatible, notInEffect(item, unmet, mapOf(part to SandboxHookState.INCOMPATIBLE)))
        assertEquals(R.string.jail_hook_degraded, notInEffect(item, unmet, mapOf(part to SandboxHookState.DEGRADED)))
        assertEquals(R.string.jail_hook_unavailable, notInEffect(item, unmet, emptyMap()))
    }

    @Test
    fun givenAnAnswerAServiceKeeps_whenAnItemIsUnavailable_thenItTakesEffectAfterARestart() {
        val unmet = setOf(SandboxPart.ANSWER_KEPT)
        assertEquals(R.string.jail_not_in_effect_until_restart, notInEffect(SandboxItem.SCREEN_CONTENT, unmet, emptyMap()))
        // A hook that is not there says more.
        val health = mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.DEGRADED)
        assertEquals(R.string.jail_hook_degraded, notInEffect(SandboxItem.SCREEN_CONTENT, unmet + health.keys, health))
    }

    @Test
    fun givenSubHookNotLoadedOrAudioPending_whenAnItemIsUnavailable_thenShowsTheExactCause() {
        // When other hooks are already loaded, an unloaded sub-hook only needs a restart.
        assertEquals(
            R.string.jail_not_in_effect_until_restart,
            notInEffect(
                SandboxItem.SCREEN_CONTENT,
                setOf(SandboxPart.PROJECTION_HOOK),
                mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING, SandboxPart.PROJECTION_HOOK to SandboxHookState.NOT_LOADED),
            ),
        )
        // When no hook is loaded at all, ask the user to enable the LSPosed scope.
        assertEquals(
            R.string.jail_not_in_effect_hook,
            notInEffect(
                SandboxItem.SCREEN_CONTENT,
                setOf(SandboxPart.PROJECTION_HOOK),
                mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.NOT_LOADED, SandboxPart.PROJECTION_HOOK to SandboxHookState.NOT_LOADED),
            ),
        )
        assertEquals(
            R.string.jail_hook_incompatible,
            notInEffect(
                SandboxItem.DEVICE_IDS,
                setOf(SandboxPart.LEGACY_ACCESS_HOOK),
                mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING, SandboxPart.LEGACY_ACCESS_HOOK to SandboxHookState.INCOMPATIBLE),
            ),
        )
        assertEquals(
            R.string.jail_not_in_effect_audio_answers,
            notInEffect(
                SandboxItem.MICROPHONE,
                setOf(SandboxPart.AUDIO_ANSWERS),
                mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING),
            ),
        )
    }

    @Test
    fun givenAProcessThatStillSeesTheDevice_whenTheItemIsUnavailable_thenSaysToRestartTheApp() {
        val item = SandboxItem.DEBUG_STATE
        val unmet = setOf(SandboxPart.DEVICE_STATE)
        assertEquals(R.string.jail_not_in_effect_device_state, notInEffect(item, unmet, emptyMap()))
        // A hook that is not there says more.
        val health = mapOf(SandboxPart.USB_STATE_HOOK to SandboxHookState.INCOMPATIBLE)
        assertEquals(R.string.jail_hook_incompatible, notInEffect(item, unmet + health.keys, health))
        assertEquals(R.string.jail_gate_missing, notInEffect(item, setOf(SandboxPart.MOUNTS), emptyMap()))
    }

    @Test
    fun givenMissingAndDegradedHooks_whenAnItemNeedsBoth_thenShowsDegradation() {
        val health = mapOf(
            SandboxPart.ANDROID_ID_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.AD_ID_HOOK to SandboxHookState.DEGRADED,
        )
        assertEquals(R.string.jail_hook_degraded, notInEffect(SandboxItem.DEVICE_IDS, health.keys, health))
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
    fun givenAdvancedOptions_whenSomeAreUnmet_thenTellsApartNotInEffectPartlyAndOff() {
        val modes = mapOf(SandboxItem.BOOTLOADER_STATE to SandboxMode.OFF)
        val unmet = mapOf(
            SandboxItem.DEBUG_STATE to setOf(SandboxPart.DEBUG_PORTS),
            SandboxItem.ROOT_STATE to setOf(SandboxPart.MOUNTS),
            SandboxItem.BOOTLOADER_STATE to setOf(SandboxPart.MOUNTS),
            SandboxItem.CPU_INFO to setOf(SandboxPart.MOUNTS),
        )
        assertEquals(
            UnmetItems(notInEffect = listOf(SandboxItem.ROOT_STATE), partly = listOf(SandboxItem.DEBUG_STATE)),
            SandboxItemGroup.ADVANCED.unmetItems({ modes[it] ?: it.default }, { unmet[it].orEmpty() }),
        )
    }
}
