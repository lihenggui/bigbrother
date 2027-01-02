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

package li.mercury.bigbrother.hook

/**
 * Pure policy rules for SettingsProvider reads (`call` and `query`) in
 * `system_server`, kept free of framework types for JVM testing.
 */
internal enum class SettingsTable(val segment: String, val getMethod: String, val listMethod: String) {
    GLOBAL("global", "GET_global", "LIST_global"),
    SECURE("secure", "GET_secure", "LIST_secure"),
    SYSTEM("system", "GET_system", "LIST_system"),
    ;

    companion object {
        fun fromGetMethod(method: String?): SettingsTable? = when (method) {
            GLOBAL.getMethod -> GLOBAL
            SECURE.getMethod -> SECURE
            SYSTEM.getMethod -> SYSTEM
            else -> null
        }

        fun fromListMethod(method: String?): SettingsTable? = when (method) {
            GLOBAL.listMethod -> GLOBAL
            SECURE.listMethod -> SECURE
            SYSTEM.listMethod -> SYSTEM
            else -> null
        }

        fun fromSegment(segment: String?): SettingsTable? = when (segment) {
            GLOBAL.segment -> GLOBAL
            SECURE.segment -> SECURE
            SYSTEM.segment -> SYSTEM
            else -> null
        }
    }
}

/** What a SettingsProvider `query` URI asks for. */
internal sealed interface SettingsQuery {
    val table: SettingsTable

    data class Table(override val table: SettingsTable) : SettingsQuery
    data class Row(override val table: SettingsTable, val key: String) : SettingsQuery
}

/** How a SettingsProvider read is answered for a sandboxed caller. */
internal sealed interface SettingsAction {
    data object Pass : SettingsAction

    /** Return [value] immediately without reading the real setting. */
    data class Replace(val value: String) : SettingsAction

    /** Read the real setting, and replace a non-empty value with [value]. */
    data class MaskIfPresent(val value: String) : SettingsAction

    /** Read the real setting, and leave the apps hidden from the caller out of those it names. */
    data object NameShownApps : SettingsAction

    /** Read the real setting, and leave out the accessibility services that are not the caller's own. */
    data object NameOwnServices : SettingsAction

    /** Report the setting as absent (null value / omitted row). */
    data object Hide : SettingsAction
}

/** What the caller gets for a setting that is [value]. [leavesOut] tells which packages not to name. */
internal fun SettingsAction.applied(value: String, leavesOut: (SettingsAction, String) -> Boolean): String = when (this) {
    is SettingsAction.Replace -> this.value
    is SettingsAction.MaskIfPresent -> if (value.isEmpty()) value else this.value
    SettingsAction.NameShownApps, SettingsAction.NameOwnServices -> withoutApps(value) { leavesOut(this, it) }
    SettingsAction.Pass, SettingsAction.Hide -> value
}

/**
 * [value] without the apps [leftOut] tells. It lists packages or components,
 * separated by colons or, in a few settings, commas. An input method has its
 * subtypes behind it (`<component>;<subtype>`).
 */
private fun withoutApps(value: String, leftOut: (String) -> Boolean): String {
    val separator = if (',' in value) "," else ":"
    return value.split(separator)
        .filterNot { entry -> entry.isNotEmpty() && leftOut(entry.substringBefore(';').substringBefore('/')) }
        .joinToString(separator)
}

/** Whether a content URI's authority is the settings provider's (`settings` or `<user>@settings`). */
internal fun isSettingsAuthority(authority: String?): Boolean = authority?.substringAfterLast('@') == "settings"

/** Parses `content://settings/<table>` or `content://settings/<table>/<key>`. */
internal fun parseSettingsQuery(pathSegments: List<String>): SettingsQuery? {
    val table = SettingsTable.fromSegment(pathSegments.firstOrNull()) ?: return null
    return when (pathSegments.size) {
        1 -> SettingsQuery.Table(table)
        2 -> SettingsQuery.Row(table, pathSegments[1])
        else -> null
    }
}

/** Neutral replacement for user-set device and Bluetooth names. */
internal fun neutralDeviceName(model: String?): String = model?.trim()?.takeIf { it.isNotEmpty() } ?: "Android"

/**
 * How the settings are answered for one sandboxed caller. With an [androidId],
 * it gets that one and no other identifier. [hidesApps] hides the lists of
 * apps, [hidesDebugging] shows debugging as turned off, and
 * [hidesAccessibility] hides the accessibility services of other apps.
 */
internal data class SettingsPolicy(
    val androidId: String? = null,
    val hidesApps: Boolean = false,
    val hidesDebugging: Boolean = false,
    val hidesAccessibility: Boolean = false,
)

/** Decides how a `SettingsProvider` key read should be handled for one sandboxed caller. */
internal fun settingsKeyAction(table: SettingsTable, key: String?, policy: SettingsPolicy, neutralName: String): SettingsAction {
    if (key.isNullOrEmpty()) return SettingsAction.Pass
    // In any table: the provider redirects a key to the table it was moved to.
    if (policy.hidesDebugging && key in DEBUGGING_KEYS) return SettingsAction.MaskIfPresent(TURNED_OFF)
    // `accessibility_enabled` keeps its value: apps adapt to a screen reader by it.
    if (policy.hidesAccessibility && key in ACCESSIBILITY_SERVICE_KEYS) return SettingsAction.NameOwnServices
    val androidId = policy.androidId
    if (androidId != null) {
        if (table == SettingsTable.SECURE && key == "android_id") {
            return SettingsAction.Replace(androidId)
        }
        if (table == SettingsTable.SYSTEM && key == "android_id") {
            // AOSP SettingsProvider redirects System queries for android_id to
            // Secure (MOVED_TO_SECURE), while direct GET_system calls read the
            // System table directly. Mask only when the provider returns a value
            // so redirected queries are replaced without fabricating a value for
            // absent or rejected direct System calls.
            return SettingsAction.MaskIfPresent(androidId)
        }
        if (key in DEVICE_NAME_KEYS) return SettingsAction.MaskIfPresent(neutralName)
        if (isHiddenIdentifierSetting(key)) return SettingsAction.Hide
    }
    if (policy.hidesApps && key in HIDDEN_PACKAGE_LIST_KEYS) return SettingsAction.Hide
    if (policy.hidesApps && (key in APP_NAMING_KEYS || key in ACCESSIBILITY_SERVICE_KEYS)) return SettingsAction.NameShownApps
    return SettingsAction.Pass
}

/**
 * Rewrites `name=value` entries returned by `SettingsProvider`'s `LIST_*` calls
 * according to [settingsKeyAction].
 */
internal fun rewriteSettingsListEntries(
    table: SettingsTable,
    entries: List<String>,
    policy: SettingsPolicy,
    neutralName: String,
    leavesOut: (SettingsAction, String) -> Boolean,
): ArrayList<String> {
    val result = ArrayList<String>(entries.size)
    for (entry in entries) {
        val separator = entry.indexOf('=')
        if (separator <= 0) {
            result.add(entry)
            continue
        }
        val key = entry.substring(0, separator)
        val value = entry.substring(separator + 1)
        when (val action = settingsKeyAction(table, key, policy, neutralName)) {
            SettingsAction.Pass -> result.add(entry)

            SettingsAction.Hide -> Unit

            is SettingsAction.Replace -> result.add("$key=${action.value}")

            // A setting without a value is listed as "null".
            is SettingsAction.MaskIfPresent, SettingsAction.NameShownApps, SettingsAction.NameOwnServices -> result.add(if (value == "null") entry else "$key=${action.applied(value, leavesOut)}")
        }
    }
    return result
}

private fun isHiddenIdentifierSetting(key: String): Boolean {
    if (key in HIDDEN_IDENTIFIER_KEYS) return true
    for (prefix in HIDDEN_IDENTIFIER_PREFIXES) {
        if (key.startsWith(prefix)) return true
    }
    return false
}

/**
 * AOSP keys that tell whether USB debugging, wireless debugging and the
 * developer options are on. One never set stays absent: many devices have none.
 */
private val DEBUGGING_KEYS = setOf("adb_enabled", "adb_wifi_enabled", "development_settings_enabled")
private const val TURNED_OFF = "0"

/** The accessibility services that are on, and those started by a shortcut, a button or a gesture. */
private val ACCESSIBILITY_SERVICE_KEYS = setOf(
    "accessibility_button_target_component",
    "accessibility_button_targets",
    "accessibility_gesture_targets",
    "accessibility_shortcut_target_service",
    "enabled_accessibility_services",
    "notified_non_accessibility_category_services",
    "touch_exploration_granted_accessibility_services",
)

/** Other AOSP keys that name the apps the user gave a role. */
private val APP_NAMING_KEYS = setOf(
    "assistant",
    "autofill_service",
    "call_screening_default_component",
    "debug_app",
    "default_device_input_method",
    "default_input_method",
    "dialer_default_application",
    "disabled_print_services",
    "emergency_assistance_application",
    "enabled_input_methods",
    "enabled_notification_assistant",
    "enabled_notification_listeners",
    "enabled_notification_policy_access_packages",
    "enabled_print_services",
    "enabled_vr_listeners",
    "input_methods_subtype_history",
    "nfc_payment_default_component",
    "screensaver_components",
    "selected_spell_checker",
    "sms_default_application",
    "tts_default_synth",
    "voice_interaction_service",
    "voice_recognition_service",
)

/** AOSP keys that hold the user's custom name for the device. */
private val DEVICE_NAME_KEYS = setOf("device_name", "bluetooth_name")

/**
 * Non-AOSP vendor identifier and account-token keys readable without
 * permission in SettingsProvider. Never includes AOSP public settings.
 */
private val HIDDEN_IDENTIFIER_KEYS = setOf(
    "ad_aaid",
    "mi_health_id",
    "key_mqs_uuid",
    "pref_mipub_random_device_id",
    "com.miui.yellowpage_preferences.pref_uuid",
    "green_kid_device_id",
    "gcbooster_uuid",
    "extm_uuid",
    "miui_dkt",
    "last_synced_account",
    "antispam_sync_token",
    "pps_oaid",
    "pps_track_limit",
    "oplus_customize_oaid",
    "vivo_oaid",
    "mz_oaid",
)

private val HIDDEN_IDENTIFIER_PREFIXES = arrayOf(
    "virtualsim_account_rule_",
    "account_msg_",
    "cloud_msg_account_",
    "agent_sign_",
)

/** Non-AOSP vendor Settings keys whose values list installed apps. */
private val HIDDEN_PACKAGE_LIST_KEYS = setOf(
    "com.xiaomi.market_need_update_app_packages_list",
    "miui_home_hide_app_list",
    "notificationbar_launch_list",
)
