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
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsRun
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DevicesOther
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.ScreenshotMonitor
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.isModeSupported
import li.mercury.bigbrother.core.ui.onLabel
import li.mercury.bigbrother.core.ui.title
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * The privacy items folded away for an app that asks for [requested]: those it
 * has no permission for. None is when that is not known. An item it recently
 * tried to reach or that is not in effect stays listed, as another package of
 * its uid may have the permission.
 */
internal fun foldedItems(requested: Set<String>?, recent: Set<SandboxItem>, unmet: Map<SandboxItem, Set<SandboxPart>>): List<SandboxItem> {
    if (requested == null) return emptyList()
    return (ITEM_ORDER - SandboxItemGroup.ADVANCED.items.toSet())
        .filterNot { it.concerns(requested) || it in recent || !unmet[it].isNullOrEmpty() }
}

internal val SandboxItem.icon: ImageVector
    get() = when (this) {
        SandboxItem.STORAGE -> Icons.Outlined.Folder
        SandboxItem.CPU_INFO -> Icons.Outlined.Memory
        SandboxItem.CONTACTS -> Icons.Outlined.Contacts
        SandboxItem.MESSAGES -> Icons.Outlined.Sms
        SandboxItem.CALENDAR -> Icons.Outlined.CalendarMonth
        SandboxItem.ACCOUNTS -> Icons.Outlined.AccountCircle
        SandboxItem.CLIPBOARD -> Icons.Outlined.ContentPaste
        SandboxItem.LOCATION -> Icons.Outlined.LocationOn
        SandboxItem.CAMERA -> Icons.Outlined.PhotoCamera
        SandboxItem.MICROPHONE -> Icons.Outlined.Mic
        SandboxItem.BODY_SENSORS -> Icons.AutoMirrored.Outlined.DirectionsRun
        SandboxItem.DEVICE_IDS -> Icons.Outlined.Fingerprint
        SandboxItem.DEBUG_STATE -> Icons.Outlined.Usb
        SandboxItem.ROOT_STATE -> Icons.Outlined.Tag
        SandboxItem.BOOTLOADER_STATE -> Icons.Outlined.LockOpen
        SandboxItem.ACCESSIBILITY_STATE -> Icons.Outlined.AccessibilityNew
        SandboxItem.INSTALLED_APPS -> Icons.Outlined.Apps
        SandboxItem.NEARBY_DEVICES -> Icons.Outlined.DevicesOther
        SandboxItem.NOTIFICATION_CONTENT -> Icons.Outlined.Notifications
        SandboxItem.SCREEN_CONTENT -> Icons.Outlined.ScreenshotMonitor
        SandboxItem.NETWORK -> Icons.Outlined.Public
        SandboxItem.NETWORK_RECORD -> Icons.Outlined.FiberManualRecord
    }

@get:StringRes
private val SandboxItem.onDetail: Int
    get() = when (this) {
        SandboxItem.STORAGE -> R.string.jail_item_storage_on_detail
        SandboxItem.CPU_INFO -> error("Its sheet names the processors")
        SandboxItem.CONTACTS -> R.string.jail_item_contacts_on_detail
        SandboxItem.MESSAGES -> R.string.jail_item_messages_on_detail
        SandboxItem.CALENDAR -> R.string.jail_item_calendar_on_detail
        SandboxItem.ACCOUNTS -> R.string.jail_item_accounts_on_detail
        SandboxItem.CLIPBOARD -> R.string.jail_item_clipboard_on_detail
        SandboxItem.LOCATION -> R.string.jail_item_location_on_detail
        SandboxItem.CAMERA -> R.string.jail_item_camera_on_detail
        SandboxItem.MICROPHONE -> R.string.jail_item_microphone_on_detail
        SandboxItem.BODY_SENSORS -> R.string.jail_item_body_sensors_on_detail
        SandboxItem.DEVICE_IDS -> R.string.jail_item_device_ids_on_detail
        SandboxItem.DEBUG_STATE -> R.string.jail_item_debug_state_on_detail
        SandboxItem.ROOT_STATE -> R.string.jail_item_root_state_on_detail
        SandboxItem.BOOTLOADER_STATE -> R.string.jail_item_bootloader_state_on_detail
        SandboxItem.ACCESSIBILITY_STATE -> R.string.jail_item_accessibility_state_on_detail
        SandboxItem.INSTALLED_APPS -> R.string.jail_item_installed_apps_on_detail
        SandboxItem.NEARBY_DEVICES -> R.string.jail_item_nearby_devices_on_detail
        SandboxItem.NOTIFICATION_CONTENT -> R.string.jail_item_notification_content_on_detail
        SandboxItem.SCREEN_CONTENT -> R.string.jail_item_screen_content_on_detail
        SandboxItem.NETWORK -> UiR.string.jail_network_blocked_detail
        SandboxItem.NETWORK_RECORD -> R.string.jail_network_record_summary
    }

/** What the app gets from [item] in [mode], in a few words. */
@Composable
internal fun modeLabel(item: SandboxItem, mode: SandboxMode): String = when (mode) {
    is SandboxMode.SelectedContacts -> pluralStringResource(R.plurals.jail_contacts_summary, mode.rows.size, mode.rows.size)

    is SandboxMode.Allow -> stringResource(R.string.jail_visible_count, mode.packages.size)

    is SandboxMode.Processor -> stringResource(mode.chip.title)

    SandboxMode.ON -> stringResource(item.onLabel)

    SandboxMode.COARSE -> stringResource(UiR.string.jail_mode_coarse)

    SandboxMode.FOREGROUND -> stringResource(R.string.jail_mode_foreground)

    SandboxMode.ASK -> stringResource(R.string.jail_mode_ask)

    SandboxMode.SELECTED_PHOTOS -> stringResource(UiR.string.jail_mode_selected_photos)

    SandboxMode.PHOTOS -> stringResource(UiR.string.jail_mode_photos)

    SandboxMode.OFF -> stringResource(
        when (item) {
            SandboxItem.NETWORK -> R.string.jail_network_allowed_detail
            SandboxItem.INSTALLED_APPS -> R.string.jail_visible_off
            in SandboxItemGroup.ADVANCED.items -> R.string.jail_mode_off_state
            else -> R.string.jail_mode_off
        },
    )
}

/**
 * Modes offered in the UI for this item on [sdkInt]. Android 14 introduced
 * `READ_MEDIA_VISUAL_USER_SELECTED` and Android 13 introduced separate
 * photo/video media permissions, so older releases omit unsupported storage
 * modes unless already selected as [current].
 */
internal fun SandboxItem.availableModes(
    current: SandboxMode?,
    sdkInt: Int = Build.VERSION.SDK_INT,
    canAsk: Boolean = false,
): List<SandboxMode> = modes.filter { it == current || (isModeSupported(it, sdkInt) && (it != SandboxMode.ASK || canAsk)) }

@Composable
internal fun clipboardStatus(decisions: ClipboardDecisions): String {
    val parts = buildList {
        decisions.read?.let { add(stringResource(R.string.jail_clipboard_read_status, clipboardChoiceLabel(it))) }
        decisions.write?.let { add(stringResource(R.string.jail_clipboard_write_status, clipboardChoiceLabel(it))) }
    }
    return if (parts.isEmpty()) {
        stringResource(R.string.jail_mode_ask)
    } else {
        parts.joinToString(stringResource(UiR.string.dot_separator))
    }
}

@Composable
private fun clipboardChoiceLabel(choice: ClipboardDecision): String {
    val timed = choice.untilElapsedMillis > 0L
    return stringResource(
        when {
            timed && choice.allowed -> R.string.jail_clipboard_timed_allow
            timed -> R.string.jail_clipboard_timed_deny
            choice.allowed -> R.string.jail_clipboard_always_allow
            else -> R.string.jail_clipboard_always_deny
        },
    )
}

@Composable
internal fun unmetItemReason(item: SandboxItem, unmet: Set<SandboxPart>, hookHealth: Map<SandboxPart, SandboxHookState>, systemScope: HookScope): String {
    val reason = stringResource(notInEffect(item, unmet, hookHealth, systemScope))
    return if (SandboxPart.MOUNT_LAUNCH_REFUSED in unmet) {
        stringResource(R.string.jail_mount_launch_refused, reason)
    } else {
        reason
    }
}

/** A missing mount or packet filter changes what the whole item can do. */
@StringRes
internal fun notInEffect(item: SandboxItem, unmet: Set<SandboxPart>, hookHealth: Map<SandboxPart, SandboxHookState>, systemScope: HookScope = HookScope.UNKNOWN): Int = when {
    SandboxPart.VISIBLE_APPS_HOOK in unmet -> when (hookHealth[SandboxPart.VISIBLE_APPS_HOOK]) {
        SandboxHookState.NOT_LOADED, null -> R.string.jail_not_in_effect_until_restart
        else -> R.string.jail_visible_unavailable_hook
    }

    SandboxPart.CONTACTS_HOOK in unmet -> R.string.jail_contacts_inactive

    SandboxPart.CONTACTS_UNKNOWN in unmet -> R.string.jail_contacts_unknown

    SandboxPart.CLIPBOARD_HOOK in unmet -> R.string.jail_ask_unavailable

    SandboxPart.PACKET_FILTER in unmet -> R.string.jail_not_in_effect_packet_filter

    item == SandboxItem.NETWORK -> R.string.jail_not_in_effect_resolver

    SandboxPart.MOUNT_START_FAILED in unmet -> R.string.jail_mount_start_failed

    SandboxPart.MOUNT_SETUP_FAILED in unmet -> R.string.jail_mount_setup_failed

    SandboxPart.MOUNT_TIMED_OUT in unmet -> R.string.jail_mount_timed_out

    SandboxPart.MOUNTS in unmet -> if (item == SandboxItem.STORAGE) R.string.jail_not_in_effect_mounts else R.string.jail_gate_missing

    unmet.any { it in HOOK_PARTS } -> when (hookFailure(unmet, hookHealth)) {
        SandboxHookState.NOT_LOADED -> {
            if (needsSystemRestart(systemScope, hookHealth)) R.string.jail_not_in_effect_until_restart else R.string.jail_not_in_effect_hook
        }

        SandboxHookState.INCOMPATIBLE -> R.string.jail_hook_incompatible

        SandboxHookState.DEGRADED -> R.string.jail_hook_degraded

        else -> R.string.jail_hook_unavailable
    }

    SandboxPart.ANSWER_KEPT in unmet -> R.string.jail_not_in_effect_until_restart

    SandboxPart.AUDIO_ANSWERS in unmet -> R.string.jail_not_in_effect_audio_answers

    SandboxPart.APP_OPS_UNKNOWN in unmet -> R.string.jail_app_ops_unknown

    SandboxPart.DEVICE_STATE in unmet -> R.string.jail_not_in_effect_device_state

    else -> R.string.jail_not_in_effect_app_ops
}

/** What an item leaves the app that is in effect with only a side of it missing ([SandboxItem.failing]). */
@StringRes
internal fun SandboxItem.partlyInEffect(unmet: Set<SandboxPart> = emptySet()): Int = when {
    this == SandboxItem.STORAGE && SandboxPart.MEDIAFS in unmet -> R.string.jail_partly_in_effect_photos
    this == SandboxItem.INSTALLED_APPS -> R.string.jail_partly_in_effect_installed_apps
    this == SandboxItem.DEBUG_STATE -> R.string.jail_partly_in_effect_debug_state
    else -> R.string.jail_partly_in_effect_storage
}

private val HOOK_PARTS = setOf(
    SandboxPart.ANDROID_ID_HOOK,
    SandboxPart.APP_LIST_HOOK,
    SandboxPart.URI_GRANTS_HOOK,
    SandboxPart.AD_ID_HOOK,
    SandboxPart.PERMISSIONS_HOOK,
    SandboxPart.LEGACY_ACCESS_HOOK,
    SandboxPart.PROJECTION_HOOK,
    SandboxPart.GROUPS_HOOK,
    SandboxPart.KEPT_ANSWERS_HOOK,
    SandboxPart.USB_STATE_HOOK,
    SandboxPart.ACCESSIBILITY_HOOK,
    SandboxPart.APP_NAMES_HOOK,
)

/** The hooks not in place on this device, whichever items need them. */
internal fun SandboxStatus.unmetHooks(): Set<SandboxPart> = HOOK_PARTS.filterTo(mutableSetOf(), ::lacks)

/** Some frameworks do not expose scope. A working sibling then points to an older loaded module. */
internal fun needsSystemRestart(scope: HookScope, health: Map<SandboxPart, SandboxHookState>): Boolean = when (scope) {
    HookScope.EXCLUDED -> false
    HookScope.SELECTED, HookScope.LOADED -> true
    HookScope.UNKNOWN -> health.any { (part, state) -> part in HOOK_PARTS && state != SandboxHookState.NOT_LOADED }
}

/**
 * Whether this app's page can choose clipboard prompts: false to show why not, or null to omit
 * them for an app of a secondary user, which is blocked where the global settings say to ask.
 */
internal fun SandboxedApp.canAskForClipboard(): Boolean? = if (userId == 0) hookHealth[SandboxPart.CLIPBOARD_HOOK] == SandboxHookState.WORKING else null

@StringRes
internal fun askHint(scope: HookScope, health: Map<SandboxPart, SandboxHookState>): Int = when (health[SandboxPart.CLIPBOARD_HOOK]) {
    SandboxHookState.WORKING -> R.string.jail_ask_unavailable
    SandboxHookState.NOT_LOADED -> if (needsSystemRestart(scope, health)) R.string.jail_not_in_effect_until_restart else R.string.jail_hook_missing
    SandboxHookState.INCOMPATIBLE -> R.string.jail_hook_incompatible
    SandboxHookState.DEGRADED -> R.string.jail_hook_degraded
    else -> R.string.jail_hook_status_unknown
}

internal fun hookFailure(unmet: Set<SandboxPart>, health: Map<SandboxPart, SandboxHookState>): SandboxHookState? {
    val states = unmet.filter { it in HOOK_PARTS }.map { health[it] }
    return when {
        SandboxHookState.DEGRADED in states -> SandboxHookState.DEGRADED
        SandboxHookState.INCOMPATIBLE in states -> SandboxHookState.INCOMPATIBLE
        states.isNotEmpty() && states.all { it == SandboxHookState.NOT_LOADED } -> SandboxHookState.NOT_LOADED
        else -> null
    }
}

/**
 * Whether the item's row opens to explain it. The network's one way to be
 * on is all its status line says, so its row opens only to offer the way
 * back to the global settings. A sheet explains the processors.
 */
internal val SandboxItem.explained: Boolean get() = this != SandboxItem.NETWORK && !opensSheet

/**
 * The global mode [item] is reset to, in a few words. For the network, the
 * words of the jail's list rather than its status line.
 */
@Composable
internal fun resetLabel(item: SandboxItem, mode: SandboxMode): String = when {
    item != SandboxItem.NETWORK -> modeLabel(item, mode)
    mode.isOn -> stringResource(UiR.string.jail_summary_no_network)
    else -> stringResource(R.string.jail_network_allowed)
}

/** What [mode] of [item] means for the app; only the ways to be on are offered as choices. */
@Composable
internal fun modeDetail(item: SandboxItem, mode: SandboxMode): String = stringResource(
    when (mode) {
        is SandboxMode.SelectedContacts -> R.string.jail_contacts_detail
        is SandboxMode.Allow -> R.string.jail_visible_detail
        is SandboxMode.Processor -> error("Its sheet names the processors")
        SandboxMode.ON -> item.onDetail
        SandboxMode.COARSE -> R.string.jail_mode_coarse_detail
        SandboxMode.FOREGROUND -> R.string.jail_mode_foreground_detail
        SandboxMode.ASK -> R.string.jail_mode_ask_detail
        SandboxMode.SELECTED_PHOTOS -> R.string.jail_mode_selected_photos_detail
        SandboxMode.PHOTOS -> R.string.jail_mode_photos_detail
        SandboxMode.OFF -> error("Off is chosen with the switch")
    },
)

@StringRes
internal fun unsupportedModeReason(mode: SandboxMode): Int = when (mode) {
    SandboxMode.PHOTOS -> R.string.jail_mode_photos_unsupported
    else -> R.string.jail_mode_selected_photos_unsupported
}
