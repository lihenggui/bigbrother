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

import android.annotation.SuppressLint
import android.app.Activity
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings
import java.io.File

/** The names of the ways in which this app can tell that USB debugging is on, comma-separated. */
internal fun Activity.reportDebugging(view: (String, () -> Any?) -> Unit) {
    view("debugging") {
        val ways = DEBUGGING_SETTINGS.filter { Settings.Global.getString(contentResolver, it) == "1" } +
            DEBUGGING_SETTINGS.flatMap(::tablesTelling) +
            listOf("usb_state").filter { usbStateTells() } +
            DEBUGGING_PROPERTIES.keys.filter { propertyTells(it, ::childProperty) }.map { "getprop:$it" } +
            DEBUGGING_PROPERTIES.keys.filter { propertyTells(it, ::ownProperty) } +
            listOf("socket_list").filter { File("/dev/socket").list().orEmpty().contains("adbd") } +
            listOf("socket").filter { File("/dev/socket/adbd").exists() }
        ways.joinToString(",")
    }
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
private fun ownProperty(name: String): String = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String

/** The property as a program started by this app reads it. */
private fun childProperty(name: String): String = ProcessBuilder("getprop", name).start().inputStream.reader().use { it.readText().trim() }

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
