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

package li.mercury.bigbrother.canary

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * What this app can tell of the state of the device: the ways in which it finds
 * USB debugging on, the mounts of root managers, the properties of an unlocked
 * bootloader and the accessibility services that are on, each comma-separated.
 */
internal fun Activity.reportDeviceState(view: (String, () -> Any?) -> Unit) {
    view("debugging") {
        val ways = DEBUGGING_SETTINGS.filter { Settings.Global.getString(contentResolver, it) == "1" } +
            DEBUGGING_SETTINGS.flatMap(::tablesTelling) +
            listOf("usb_state").filter { usbStateTells() } +
            DEBUGGING_PROPERTIES.keys.filter { propertyTells(it, ::childProperty) }.map { "getprop:$it" } +
            DEBUGGING_PROPERTIES.keys.filter { propertyTells(it, ::ownProperty) } +
            listOf("socket_list").filter { File("/dev/socket").list().orEmpty().contains("adbd") } +
            listOf("socket").filter { File("/dev/socket/adbd").exists() } +
            listOfNotNull(adbdPort())
        ways.joinToString(",")
    }
    view("root_mounts") { File("/proc/self/mountinfo").readLines().filter(ROOT_MOUNT::containsMatchIn).joinToString(",") { it.split(' ')[4] } }
    view("unlocked") { UNLOCKED_PROPERTIES.filter { (name, value) -> ownProperty(name) == value }.keys.joinToString(",") }
    view("accessibility") {
        val listed = getSystemService(AccessibilityManager::class.java).getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        val setting = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        (listed.map { it.id } + setting.split(':')).filter { it.isNotEmpty() }.distinct().joinToString(",")
    }
}

/** `port` if the one debugging over the network uses can be connected to, or how it differs from a closed one. */
private fun adbdPort(): String? = try {
    Socket().use { it.connect(InetSocketAddress("127.0.0.1", ADB_PORT), CONNECT_TIMEOUT_MS) }
    "port"
} catch (_: ConnectException) {
    null
} catch (e: IOException) {
    "port:${e.javaClass.simpleName}"
}

/** The settings provider answers a query of any table with a setting that moved to another. */
private fun Activity.tablesTelling(name: String): List<String> = listOf("global", "secure", "system").filter { table ->
    contentResolver.query(Uri.parse("content://settings/$table/$name"), arrayOf("value"), null, null, null)?.use { row ->
        row.moveToFirst() && row.getString(0) == "1"
    } ?: false
}.map { "$it/$name" }

private fun Activity.usbStateTells(): Boolean = registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))?.getBooleanExtra("adb", false) ?: false

private fun propertyTells(name: String, read: (String) -> String): Boolean = DEBUGGING_PROPERTIES.getValue(name)(read(name))

/** The property as this process reads it. */
@SuppressLint("PrivateApi")
internal fun ownProperty(name: String): String = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String

/** The property as a program started by this app reads it. */
private fun childProperty(name: String): String = ProcessBuilder("getprop", name).start().inputStream.reader().use { it.readText().trim() }

private const val ADB_PORT = 5555
private const val CONNECT_TIMEOUT_MS = 2_000

/** A mount from a root manager, or from its directory in `/data`. */
private val ROOT_MOUNT = Regex(" - \\S+ (magisk|KSU|APatch) |/adb/| - tmpfs worker ")

private val UNLOCKED_PROPERTIES = mapOf(
    "ro.boot.verifiedbootstate" to "orange",
    "ro.boot.flash.locked" to "0",
    "ro.boot.vbmeta.device_state" to "unlocked",
)

private val DEBUGGING_SETTINGS = listOf("adb_enabled", "adb_wifi_enabled", "development_settings_enabled")

private fun namesAdb(functions: String) = "adb" in functions.split(',')

/** The properties, each with a check of its value for debugging being on. */
private val DEBUGGING_PROPERTIES = mapOf<String, (String) -> Boolean>(
    "init.svc.adbd" to { it == "running" },
    "sys.usb.config" to ::namesAdb,
    "sys.usb.state" to ::namesAdb,
    "persist.sys.usb.config" to ::namesAdb,
    "service.adb.tcp.port" to { (it.toIntOrNull() ?: 0) > 0 },
)
