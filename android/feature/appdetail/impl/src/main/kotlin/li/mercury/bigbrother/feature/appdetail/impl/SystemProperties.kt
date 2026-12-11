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

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.annotation.StringRes

/**
 * The system property a command line reads: `getprop ro.serialno`, also
 * through a shell (`sh -c getprop …`) or a multi-call binary
 * (`toybox getprop …`), with or without a default value after it. Null for
 * other commands, for `getprop` listing every property, and for anything
 * with quotes or shell operators, which the line as recorded cannot tell
 * apart from what they act on.
 */
internal fun propertyRead(command: String): String? {
    var words = command.split(' ').filter { it.isNotEmpty() }
    while (true) {
        words = when {
            words.size >= 2 && words[0] in SHELLS && words[1] == "-c" -> words.drop(2)
            words.size >= 2 && words[0] in MULTI_CALL -> words.drop(1)
            else -> break
        }
    }
    val program = words.firstOrNull()?.substringAfterLast('/')
    val args = words.drop(1)
    if (program != "getprop" || args.size !in 1..2) return null
    val default = args.getOrNull(1)
    return args[0].takeIf { PROPERTY.matches(it) && (default == null || default.none { c -> c in SHELL_SYNTAX }) }
}

/** What a system property says about the device, as people call it; null for those not named here. */
@StringRes
internal fun propertyName(property: String): Int? = PROPERTY_NAMES[property]

/** Properties apps read to tell devices apart or to check them. */
private val PROPERTY_NAMES = mapOf(
    "ro.product.model" to R.string.property_model,
    "ro.product.brand" to R.string.property_brand,
    "ro.product.manufacturer" to R.string.property_manufacturer,
    "ro.product.device" to R.string.property_device,
    "ro.product.name" to R.string.property_product_name,
    "ro.build.fingerprint" to R.string.property_build_fingerprint,
    "ro.build.version.release" to R.string.property_android_version,
    "ro.build.version.sdk" to R.string.property_api_level,
    "ro.build.version.security_patch" to R.string.property_security_patch,
    "ro.build.tags" to R.string.property_build_tags,
    "ro.build.type" to R.string.property_build_type,
    "ro.hardware" to R.string.property_hardware_platform,
    "ro.board.platform" to R.string.property_hardware_platform,
    "ro.serialno" to R.string.property_serial_number,
    "ro.boot.serialno" to R.string.property_serial_number,
    "ro.bootloader" to R.string.property_bootloader,
    "ro.boot.verifiedbootstate" to R.string.property_verified_boot_state,
    "ro.debuggable" to R.string.property_debuggable,
    "ro.secure" to R.string.property_secure,
    "persist.sys.timezone" to R.string.property_time_zone,
)

/** A property name as Android allows it. A leading `-` would be an option. */
private val PROPERTY = Regex("[A-Za-z0-9_.@:][A-Za-z0-9_.@:-]*")

/** Characters that quote, redirect, chain or substitute in a shell. */
private const val SHELL_SYNTAX = "|&;<>()\$`'\"\\*?[]{}~#!"

private val SHELLS = setOf("sh", "bash", "ash")
private val MULTI_CALL = setOf("toybox", "toolbox")
