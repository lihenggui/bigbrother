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
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp

/** The items by what they keep from the app, as the global settings list them. */
enum class SandboxItemGroup(@StringRes val title: Int, val items: List<SandboxItem>) {
    FILES(R.string.jail_group_files, listOf(SandboxItem.STORAGE)),
    PERSONAL(
        R.string.jail_group_personal,
        listOf(
            SandboxItem.CONTACTS,
            SandboxItem.MESSAGES,
            SandboxItem.CALENDAR,
            SandboxItem.CLIPBOARD,
            SandboxItem.ACCOUNTS,
            SandboxItem.NOTIFICATION_CONTENT,
            SandboxItem.SCREEN_CONTENT,
        ),
    ),
    SENSORS(
        R.string.jail_group_sensors,
        listOf(SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE, SandboxItem.BODY_SENSORS),
    ),
    DEVICE(
        R.string.jail_group_device,
        listOf(SandboxItem.DEVICE_IDS, SandboxItem.INSTALLED_APPS, SandboxItem.NEARBY_DEVICES, SandboxItem.CPU_INFO),
    ),
}

/**
 * Every isolation item in the order the groups list them: files first, then
 * personal data. The network is not one of them: it has a section of its own.
 */
val ITEM_ORDER: List<SandboxItem> = SandboxItemGroup.entries.flatMap { it.items }

@get:StringRes
val SandboxItem.title: Int
    get() = when (this) {
        SandboxItem.STORAGE -> R.string.jail_item_storage
        SandboxItem.CPU_INFO -> R.string.jail_item_cpu_info
        SandboxItem.CONTACTS -> R.string.jail_item_contacts
        SandboxItem.MESSAGES -> R.string.jail_item_messages
        SandboxItem.CALENDAR -> R.string.jail_item_calendar
        SandboxItem.ACCOUNTS -> R.string.jail_item_accounts
        SandboxItem.CLIPBOARD -> R.string.jail_item_clipboard
        SandboxItem.LOCATION -> R.string.jail_item_location
        SandboxItem.CAMERA -> R.string.jail_item_camera
        SandboxItem.MICROPHONE -> R.string.jail_item_microphone
        SandboxItem.BODY_SENSORS -> R.string.jail_item_body_sensors
        SandboxItem.DEVICE_IDS -> R.string.jail_item_device_ids
        SandboxItem.INSTALLED_APPS -> R.string.jail_item_installed_apps
        SandboxItem.NEARBY_DEVICES -> R.string.jail_item_nearby_devices
        SandboxItem.NOTIFICATION_CONTENT -> R.string.jail_item_notification_content
        SandboxItem.SCREEN_CONTENT -> R.string.jail_item_screen_content
        SandboxItem.NETWORK -> R.string.jail_network_block
        SandboxItem.NETWORK_RECORD -> R.string.jail_network_record
    }

/** Clipboard consent depends on the installed hook. Storage media modes require the matching Android media APIs. */
fun isModeSupported(mode: SandboxMode, sdkInt: Int = Build.VERSION.SDK_INT): Boolean = when (mode) {
    SandboxMode.SELECTED_PHOTOS -> sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    SandboxMode.PHOTOS -> sdkInt >= Build.VERSION_CODES.TIRAMISU
    else -> true
}

/**
 * Built-in global isolation presets for items in [ITEM_ORDER].
 * Network access and connection recording are left untouched.
 */
enum class GlobalPreset {
    BALANCED,
    STRICT,
    ;

    fun modes(sdkInt: Int = Build.VERSION.SDK_INT): Map<SandboxItem, SandboxMode> = when (this) {
        STRICT -> ITEM_ORDER.associateWith { SandboxMode.ON }

        BALANCED -> ITEM_ORDER.associateWith { item ->
            when (item) {
                SandboxItem.STORAGE -> if (isModeSupported(SandboxMode.SELECTED_PHOTOS, sdkInt)) {
                    SandboxMode.SELECTED_PHOTOS
                } else {
                    SandboxMode.ON
                }

                SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE -> SandboxMode.FOREGROUND

                else -> SandboxMode.ON
            }
        }
    }
}

/** The preset that matches every item in [ITEM_ORDER], or null for a custom combination. */
fun matchingGlobalPreset(
    global: Map<SandboxItem, SandboxMode>,
    sdkInt: Int = Build.VERSION.SDK_INT,
): GlobalPreset? {
    val effective = ITEM_ORDER.associateWith { global[it] ?: it.default }
    return GlobalPreset.entries.firstOrNull { it.modes(sdkInt) == effective }
}

/**
 * What applies to an app, in one line: which items are off, if any, then
 * whether it is kept from the network and whether its connections are
 * recorded. What is so by default is not said.
 */
@Composable
fun itemsSummary(items: Map<SandboxItem, SandboxMode>): String {
    val off = ITEM_ORDER.filter { items[it] == SandboxMode.OFF }
    val balanced = off.isEmpty() && matchingGlobalPreset(items) == GlobalPreset.BALANCED
    val isolation = when {
        balanced -> stringResource(R.string.jail_preset_balanced)
        off.isEmpty() -> stringResource(R.string.jail_all_items_on)
        off.size == ITEM_ORDER.size -> stringResource(R.string.jail_no_items_on)
        else -> stringResource(R.string.jail_items_off, off.map { stringResource(it.title) }.joinToString(stringResource(R.string.summary_separator)))
    }
    val storageMode = items[SandboxItem.STORAGE]
    val storageExtra = when {
        balanced -> null
        storageMode == SandboxMode.SELECTED_PHOTOS && isModeSupported(SandboxMode.SELECTED_PHOTOS) -> R.string.jail_mode_selected_photos
        storageMode == SandboxMode.PHOTOS && isModeSupported(SandboxMode.PHOTOS) -> R.string.jail_mode_photos
        else -> null
    }
    val extras = listOfNotNull(
        storageExtra?.let { stringResource(it) },
        stringResource(R.string.jail_summary_no_network).takeIf { items[SandboxItem.NETWORK]?.isOn == true },
        stringResource(R.string.jail_summary_recording).takeIf { items[SandboxItem.NETWORK_RECORD]?.isOn == true },
    )
    return (listOf(isolation) + extras).joinToString(stringResource(R.string.dot_separator))
}

/**
 * What applies to an isolated app, in one line, as far as it is in effect:
 * items that are on but not enforced are named before anything is claimed,
 * and while Android's restrictions are still being read back, that is said.
 */
@Composable
fun sandboxedAppSummary(app: SandboxedApp): String {
    val notInEffect = app.notInEffect
    val named = (ITEM_ORDER + NETWORK_ITEMS).filter { it in notInEffect }
    val checking = app.appOpsChecking && named.all { it.failing(app.unmet.getValue(it)) == setOf(SandboxPart.APP_OPS) }
    return when {
        named.isEmpty() -> itemsSummary(app.items)
        checking -> stringResource(R.string.jail_checking_app_ops)
        else -> stringResource(R.string.jail_items_not_in_effect, named.map { stringResource(it.title) }.joinToString(stringResource(R.string.summary_separator)))
    }
}

private val NETWORK_ITEMS = listOf(SandboxItem.NETWORK, SandboxItem.NETWORK_RECORD)
