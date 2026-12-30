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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SandboxStatusTest {
    private val appOpsNotHeld = SandboxStatus(gate = true, appOps = false, androidIdHook = true, appListHook = true, uriGrantsHook = true, adIdHook = true, permissionsHook = true)

    @Test
    fun givenAppOpsNotHeld_whenAnAppKeepsPersonalData_thenPersonalDataNotInEffect() {
        val status = appOpsNotHeld.relevantTo(listOf(app(enabled = true, SandboxItem.entries.associateWith { SandboxMode.ON })))

        assertFalse(status.appOps)
        assertEquals(setOf(SandboxPart.APP_OPS), status.unmet(SandboxItem.CONTACTS))
        assertEquals(setOf(SandboxPart.APP_OPS), status.unmet(SandboxItem.STORAGE))
        assertEquals(emptySet(), status.unmet(SandboxItem.CPU_INFO))
    }

    @Test
    fun givenAppOpsNotHeld_whenNoAppKeepsPersonalData_thenNothingMissing() {
        val personalOff = SandboxItem.entries.associateWith { if (SandboxPart.APP_OPS in it.parts) SandboxMode.OFF else SandboxMode.ON }

        val status = appOpsNotHeld.relevantTo(listOf(app(enabled = true, personalOff), app(enabled = false, emptyMap())))

        assertTrue(status.appOps)
        assertEquals(emptySet(), status.unmet(SandboxItem.CONTACTS))
    }

    @Test
    fun givenOldHook_whenOnlyTheExceptionListIsUnsupported_thenSystemFilteringStillWorks() {
        val names = mapOf(SandboxPart.APP_NAMES_HOOK to SandboxHookState.WORKING)
        val status = appOpsNotHeld.copy(appOps = true, hookHealth = names)
        val mode = SandboxMode.Allow(setOf("com.example.one"))
        assertTrue(status.unmet(SandboxItem.INSTALLED_APPS).isEmpty())
        assertEquals(setOf(SandboxPart.VISIBLE_APPS_HOOK), status.unmet(SandboxItem.INSTALLED_APPS, mode))
        val updated = status.copy(hookHealth = names + (SandboxPart.VISIBLE_APPS_HOOK to SandboxHookState.WORKING))
        assertTrue(updated.unmet(SandboxItem.INSTALLED_APPS, mode).isEmpty())
        assertEquals(setOf(SandboxPart.APP_LIST_HOOK), status.copy(appListHook = false).unmet(SandboxItem.INSTALLED_APPS, mode))
    }

    @Test
    fun givenHookMissing_whenItemsChecked_thenOnlyTheHookPartsMissing() {
        val status = SandboxStatus(gate = true, appOps = true, androidIdHook = false, appListHook = true, uriGrantsHook = true, adIdHook = true, permissionsHook = true)

        assertEquals(setOf(SandboxPart.ANDROID_ID_HOOK), status.unmet(SandboxItem.DEVICE_IDS))
        assertEquals(emptySet(), status.unmet(SandboxItem.CONTACTS))
    }

    @Test
    fun givenPermissionOrLegacyHookMissing_whenItemsChecked_thenOnlyDeviceIdsLacksItForEveryApp() {
        val noPerms = SandboxStatus(
            gate = true,
            appOps = true,
            androidIdHook = true,
            appListHook = true,
            uriGrantsHook = true,
            adIdHook = true,
            permissionsHook = false,
            legacyAccessHook = true,
            network = true,
            netRecord = true,
            dnsNames = true,
            hookHealth = NEWER_HOOKS.associateWith { SandboxHookState.WORKING },
        )
        assertTrue(noPerms.lacks(SandboxPart.PERMISSIONS_HOOK))
        assertEquals(setOf(SandboxPart.PERMISSIONS_HOOK), noPerms.unmet(SandboxItem.DEVICE_IDS))
        for (item in SandboxItem.entries.filter { it != SandboxItem.DEVICE_IDS }) {
            assertEquals(emptySet(), noPerms.unmet(item), item.name)
        }

        val noLegacy = noPerms.copy(permissionsHook = true, legacyAccessHook = false)
        assertTrue(noLegacy.lacks(SandboxPart.LEGACY_ACCESS_HOOK))
        assertEquals(setOf(SandboxPart.LEGACY_ACCESS_HOOK), noLegacy.unmet(SandboxItem.DEVICE_IDS))
        for (item in SandboxItem.entries.filter { it != SandboxItem.DEVICE_IDS }) {
            assertEquals(emptySet(), noLegacy.unmet(item), item.name)
        }
    }

    @Test
    fun givenOldHook_whenItemsChecked_thenOnlyThoseItCannotServeLackIt() {
        val status = SandboxStatus(gate = true, appOps = true, androidIdHook = true, appListHook = true, uriGrantsHook = true, adIdHook = true, permissionsHook = true, network = true)
        val lacking = mapOf(
            SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK),
            SandboxItem.ACCESSIBILITY_STATE to setOf(SandboxPart.ACCESSIBILITY_HOOK),
            SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_NAMES_HOOK),
        )
        for (item in SandboxItem.entries) assertEquals(lacking[item].orEmpty(), status.unmet(item), item.name)

        val working = status.copy(hookHealth = NEWER_HOOKS.associateWith { SandboxHookState.WORKING })
        for (item in SandboxItem.entries) assertEquals(emptySet(), working.unmet(item), item.name)
        for (item in listOf(SandboxItem.DEBUG_STATE, SandboxItem.ROOT_STATE, SandboxItem.BOOTLOADER_STATE)) {
            assertEquals(setOf(SandboxPart.MOUNTS), working.copy(gate = false).unmet(item), item.name)
        }
    }

    @Test
    fun givenOnlyASideOfAnItemMissing_whenItemsNotInEffectListed_thenItIsLeftOut() {
        val items = listOf(SandboxItem.INSTALLED_APPS, SandboxItem.DEBUG_STATE, SandboxItem.ROOT_STATE).associateWith { SandboxMode.ON }
        val partly = app(enabled = true, items = items).copy(
            unmet = mapOf(
                SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_NAMES_HOOK),
                SandboxItem.DEBUG_STATE to setOf(SandboxPart.DEBUG_PORTS),
                SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE),
            ),
        )
        assertEquals(setOf(SandboxItem.ROOT_STATE), partly.notInEffect)
    }

    @Test
    fun givenClipboardAsk_whenClipboardHookMissingOrWorking_thenChecksOnlyClipboardHook() {
        val status = appOpsNotHeld.copy(hookHealth = mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.NOT_LOADED))
        assertEquals(setOf(SandboxPart.CLIPBOARD_HOOK), status.unmet(SandboxItem.CLIPBOARD, SandboxMode.ASK))

        val working = status.copy(hookHealth = mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.WORKING))
        assertEquals(emptySet(), working.unmet(SandboxItem.CLIPBOARD, SandboxMode.ASK))
    }

    @Test
    fun givenOnlyFileGrantsHookMissing_whenItemsNotInEffectListed_thenStorageLeftOut() {
        val items = mapOf(SandboxItem.STORAGE to SandboxMode.ON, SandboxItem.DEVICE_IDS to SandboxMode.ON, SandboxItem.CAMERA to SandboxMode.OFF)
        val rootOnly = app(enabled = true, items = items).copy(
            unmet = mapOf(
                SandboxItem.STORAGE to setOf(SandboxPart.URI_GRANTS_HOOK),
                SandboxItem.DEVICE_IDS to setOf(SandboxPart.ANDROID_ID_HOOK),
            ),
        )
        assertEquals(setOf(SandboxItem.DEVICE_IDS), rootOnly.notInEffect)

        val noMounts = rootOnly.copy(unmet = mapOf(SandboxItem.STORAGE to setOf(SandboxPart.MOUNTS, SandboxPart.URI_GRANTS_HOOK)))
        assertEquals(setOf(SandboxItem.STORAGE), noMounts.notInEffect)
        assertEquals(setOf(SandboxPart.MOUNTS), SandboxItem.STORAGE.failing(noMounts.unmet.getValue(SandboxItem.STORAGE)))

        val noMediaFs = app(enabled = true, items = mapOf(SandboxItem.STORAGE to SandboxMode.PHOTOS)).copy(
            unmet = mapOf(SandboxItem.STORAGE to setOf(SandboxPart.MEDIAFS)),
        )
        assertEquals(emptySet(), noMediaFs.notInEffect)
        assertEquals(emptySet(), SandboxItem.STORAGE.failing(noMediaFs.unmet.getValue(SandboxItem.STORAGE)))
    }

    private fun app(enabled: Boolean, items: Map<SandboxItem, SandboxMode>) = SandboxedApp(10156, "com.example.notes", enabled, created = 0, settings = emptyMap(), items = items)

    private companion object {
        /** The hooks an app update can bring before the system restarts with them. */
        val NEWER_HOOKS = setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.ACCESSIBILITY_HOOK, SandboxPart.APP_NAMES_HOOK)
    }
}
