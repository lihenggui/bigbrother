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
import li.mercury.bigbrother.core.model.AppReport
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.effect
import li.mercury.bigbrother.core.model.report
import li.mercury.bigbrother.core.model.restart

/** The items by what they keep from the app. */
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
        listOf(
            SandboxItem.DEVICE_IDS,
            SandboxItem.INSTALLED_APPS,
            SandboxItem.NEARBY_DEVICES,
            SandboxItem.CPU_INFO,
        ),
    ),

    /** What the user did to the device, which some apps refuse to run with. */
    ADVANCED(
        R.string.jail_group_advanced,
        listOf(
            SandboxItem.DEBUG_STATE,
            SandboxItem.ROOT_STATE,
            SandboxItem.BOOTLOADER_STATE,
            SandboxItem.ACCESSIBILITY_STATE,
        ),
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
        SandboxItem.DEBUG_STATE -> R.string.jail_item_debug_state
        SandboxItem.ROOT_STATE -> R.string.jail_item_root_state
        SandboxItem.BOOTLOADER_STATE -> R.string.jail_item_bootloader_state
        SandboxItem.ACCESSIBILITY_STATE -> R.string.jail_item_accessibility_state
        SandboxItem.INSTALLED_APPS -> R.string.jail_item_installed_apps
        SandboxItem.NEARBY_DEVICES -> R.string.jail_item_nearby_devices
        SandboxItem.NOTIFICATION_CONTENT -> R.string.jail_item_notification_content
        SandboxItem.SCREEN_CONTENT -> R.string.jail_item_screen_content
        SandboxItem.NETWORK -> R.string.jail_network_block
        SandboxItem.NETWORK_RECORD -> R.string.jail_network_record
    }

/** What the app gets with the item on, in a few words. */
@get:StringRes
val SandboxItem.onLabel: Int
    get() = when (this) {
        SandboxItem.STORAGE -> R.string.jail_item_storage_on
        SandboxItem.CPU_INFO -> Chip.DEFAULT.title
        SandboxItem.CONTACTS -> R.string.jail_item_contacts_on
        SandboxItem.MESSAGES -> R.string.jail_item_messages_on
        SandboxItem.CALENDAR -> R.string.jail_item_calendar_on
        SandboxItem.CLIPBOARD, SandboxItem.ACCOUNTS -> R.string.jail_item_clipboard_on
        SandboxItem.LOCATION -> R.string.jail_item_location_on
        SandboxItem.CAMERA -> R.string.jail_item_camera_on
        SandboxItem.MICROPHONE -> R.string.jail_item_microphone_on
        SandboxItem.BODY_SENSORS -> R.string.jail_item_body_sensors_on
        SandboxItem.DEVICE_IDS -> R.string.jail_item_device_ids_on
        SandboxItem.DEBUG_STATE -> R.string.jail_item_debug_state_on
        SandboxItem.ROOT_STATE -> R.string.jail_item_root_state_on
        SandboxItem.BOOTLOADER_STATE -> R.string.jail_item_bootloader_state_on
        SandboxItem.ACCESSIBILITY_STATE -> R.string.jail_item_accessibility_state_on
        SandboxItem.INSTALLED_APPS -> R.string.jail_item_installed_apps_on
        SandboxItem.NEARBY_DEVICES -> R.string.jail_item_nearby_devices_on
        SandboxItem.NOTIFICATION_CONTENT -> R.string.jail_item_notification_content_on
        SandboxItem.SCREEN_CONTENT -> R.string.jail_item_screen_content_on
        SandboxItem.NETWORK -> R.string.jail_network_blocked_detail
        SandboxItem.NETWORK_RECORD -> R.string.jail_summary_recording
    }

/** The item that keeps from an app the kind of data with a topic id, as in `bbd/src/report/withheld.rs`; null if none is sure to. */
fun sandboxItemOf(topic: String): SandboxItem? = when (topic) {
    "contacts" -> SandboxItem.CONTACTS
    "messages", "call_log" -> SandboxItem.MESSAGES
    "calendar" -> SandboxItem.CALENDAR
    "accounts" -> SandboxItem.ACCOUNTS
    "clipboard" -> SandboxItem.CLIPBOARD
    "location", "wifi_info" -> SandboxItem.LOCATION
    "camera" -> SandboxItem.CAMERA
    "microphone" -> SandboxItem.MICROPHONE
    "android_id", "phone_identity" -> SandboxItem.DEVICE_IDS
    "installed_apps", "app_probe", "usage_stats" -> SandboxItem.INSTALLED_APPS
    "nearby_devices" -> SandboxItem.NEARBY_DEVICES
    else -> null
}

/** What an isolated app got when it asked for a kind of data by topic id, or null where no short name fits. */
@StringRes
fun withheldAnswer(topic: String): Int? = when (topic) {
    // Their item says something else than what an app gets when it asks for them.
    "wifi_info", "phone_identity", "usage_stats" -> null

    "accounts" -> R.string.withheld_accounts

    // Whichever apps were made visible at the time.
    "installed_apps", "app_probe" -> R.string.withheld_installed_apps

    else -> sandboxItemOf(topic)?.onLabel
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

/** The settings as presets see them, whichever chip is chosen. */
private fun Map<SandboxItem, SandboxMode>.withoutChosenChip(): Map<SandboxItem, SandboxMode> = mapValues { (_, mode) -> if (mode is SandboxMode.Processor) SandboxMode.ON else mode }

/** The preset that matches every item in [ITEM_ORDER], or null for a custom combination. */
fun matchingGlobalPreset(
    global: Map<SandboxItem, SandboxMode>,
    sdkInt: Int = Build.VERSION.SDK_INT,
): GlobalPreset? {
    val effective = ITEM_ORDER.associateWith { global[it] ?: it.default }.withoutChosenChip()
    return GlobalPreset.entries.firstOrNull { it.modes(sdkInt) == effective }
}

/** How the global settings isolate, in one line: the preset they match, or what differs from the strict one. */
@Composable
fun globalSummary(global: Map<SandboxItem, SandboxMode>): String {
    val preset = when (matchingGlobalPreset(global)) {
        GlobalPreset.BALANCED -> stringResource(R.string.jail_preset_balanced)
        GlobalPreset.STRICT -> stringResource(R.string.jail_preset_strict)
        null -> null
    }
    val rest = itemsDifference(
        items = if (preset == null) global.withoutChosenChip() else global.filterKeys { it in NETWORK_ITEMS },
        from = GlobalPreset.STRICT.modes(),
    )
    return listOfNotNull(preset, rest).joinToString(stringResource(R.string.dot_separator))
}

/**
 * How [items] differ from [from], in one line: which are off, whether the
 * app is kept from the network and its connections are recorded, and which
 * are set in another way. Null when nothing does.
 */
@Composable
private fun itemsDifference(items: Map<SandboxItem, SandboxMode>, from: Map<SandboxItem, SandboxMode>): String? {
    val changed = (ITEM_ORDER + NETWORK_ITEMS).filter { item -> (items[item] ?: from[item] ?: item.default) != (from[item] ?: item.default) }
    val off = changed.filter { items[it] == SandboxMode.OFF }
    val network = changed.filter { it in NETWORK_ITEMS && it !in off }
    val named = changed.mapNotNull { item -> items[item]?.nameAlone?.let { item to it } }
    val custom = changed - off.toSet() - network.toSet() - named.map { it.first }.toSet()
    val parts = listOfNotNull(
        when {
            off.isEmpty() -> null
            off.containsAll(ITEM_ORDER) -> stringResource(R.string.jail_no_items_on)
            else -> stringResource(R.string.jail_items_off, titles(off))
        },
        stringResource(R.string.jail_summary_no_network).takeIf { SandboxItem.NETWORK in network },
        stringResource(R.string.jail_summary_recording).takeIf { SandboxItem.NETWORK_RECORD in network },
    ) + named.map { stringResource(it.second) } + listOfNotNull(
        if (custom.isEmpty()) null else stringResource(R.string.jail_items_custom, titles(custom)),
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.dot_separator))
}

/** The name of a mode that says which item it is of. */
private val SandboxMode.nameAlone: Int?
    get() = when (this) {
        SandboxMode.COARSE -> R.string.jail_mode_coarse
        SandboxMode.SELECTED_PHOTOS -> R.string.jail_mode_selected_photos.takeIf { isModeSupported(this) }
        SandboxMode.PHOTOS -> R.string.jail_mode_photos.takeIf { isModeSupported(this) }
        else -> null
    }

@Composable
private fun titles(items: List<SandboxItem>): String = items.map { stringResource(it.title) }.joinToString(stringResource(R.string.summary_separator))

/** Names the [items] that are on but not enforced. */
@Composable
fun notInEffectSummary(items: List<SandboxItem>): String = stringResource(R.string.jail_items_not_in_effect, titles(items))

/** A line of status. [problem] marks something that should be in effect and is not. */
data class StatusLine(val text: String, val problem: Boolean = false)

/** What an item says until a restart puts it in effect, or null if it does not wait for one. */
@get:StringRes
val SandboxEffect.afterRestart: Int?
    get() = when (this) {
        SandboxEffect.AFTER_APP_RESTART -> R.string.jail_not_in_effect_until_app_restart
        SandboxEffect.AFTER_DEVICE_RESTART -> R.string.jail_not_in_effect_until_restart
        SandboxEffect.FULL, SandboxEffect.PARTLY, SandboxEffect.PARTLY_UNTIL_DEVICE_RESTART, SandboxEffect.NONE -> null
    }

/**
 * What sets an isolated app apart, in one line: the [report] of what is wrong
 * with it, or else how its settings differ from the [global] ones. Null when
 * it is isolated as every other app is.
 */
@Composable
fun sandboxedAppSummary(app: SandboxedApp, global: Map<SandboxItem, SandboxMode>, report: AppReport?): StatusLine? = when (report) {
    is AppReport.NotInEffect -> StatusLine(notInEffectSummary((ITEM_ORDER + NETWORK_ITEMS).filter { it in report.items }), problem = true)
    AppReport.Checking -> StatusLine(stringResource(R.string.jail_checking_app_ops))
    is AppReport.Restart -> report.effect.afterRestart?.let { StatusLine(stringResource(it)) }
    null -> itemsDifference(app.settings, global)?.let { StatusLine(it) }
}

private val NETWORK_ITEMS = listOf(SandboxItem.NETWORK, SandboxItem.NETWORK_RECORD)
