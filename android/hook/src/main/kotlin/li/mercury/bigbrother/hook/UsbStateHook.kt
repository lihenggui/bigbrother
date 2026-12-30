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

import android.content.Intent

/** `UsbManager.ACTION_USB_STATE`: sticky, and any app may read it. */
internal const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

/** This extra is true while USB debugging is on, with or without a cable. */
private const val ADB = "adb"
private const val MTP = "mtp"

/** What else the port can be used for. Each has an extra of its own. */
private val OTHER_FUNCTIONS = listOf(MTP, "ptp", "rndis", "midi", "accessory", "audio_source", "ncm", "uvc")

/** Gives apps from which debugging is hidden the state the USB port has with debugging off. */
internal class UsbStateRule(private val list: SandboxList) : BroadcastRule {
    override val name = "USB state"

    override fun concerns(intent: Intent): Boolean = intent.action == ACTION_USB_STATE && intent.getBooleanExtra(ADB, false)

    /** A port left without a function is reported with MTP, as the system does. */
    override fun shown(intent: Intent, uid: Int): Intent? {
        if (!list.hidesDebuggingFrom(uid)) return null
        return Intent(intent).apply {
            removeExtra(ADB)
            if (OTHER_FUNCTIONS.none { getBooleanExtra(it, false) }) putExtra(MTP, true)
        }
    }
}
