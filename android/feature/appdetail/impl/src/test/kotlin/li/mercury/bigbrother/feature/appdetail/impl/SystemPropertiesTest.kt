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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SystemPropertiesTest {
    @Test
    fun givenGetpropOfOneProperty_whenRead_thenThatProperty() {
        assertEquals("ro.serialno", propertyRead("getprop ro.serialno"))
        assertEquals("ro.serialno", propertyRead("getprop ro.serialno unknown"))
    }

    @Test
    fun givenGetpropThroughShellOrMultiCallBinary_whenRead_thenThatProperty() {
        assertEquals("ro.build.fingerprint", propertyRead("sh -c getprop ro.build.fingerprint"))
        assertEquals("ro.hardware", propertyRead("toybox getprop ro.hardware"))
        assertEquals("ro.hardware", propertyRead("sh -c /system/bin/getprop ro.hardware"))
    }

    @Test
    fun givenOtherCommands_whenRead_thenNoProperty() {
        assertNull(propertyRead("getprop"))
        assertNull(propertyRead("toybox getprop"))
        assertNull(propertyRead("getprop -T ro.serialno"))
        assertNull(propertyRead("setprop ro.serialno x"))
        assertNull(propertyRead("which su"))
    }

    @Test
    fun givenShellSyntax_whenRead_thenNoProperty() {
        assertNull(propertyRead("sh -c getprop | wc"))
        assertNull(propertyRead("sh -c getprop | grep ro.serialno"))
        assertNull(propertyRead("sh -c getprop ro.serialno; id"))
        assertNull(propertyRead("sh -c getprop ro.serialno;id"))
        assertNull(propertyRead("sh -c getprop ro.serialno && id"))
        assertNull(propertyRead("sh -c getprop ro.serialno&&id"))
        assertNull(propertyRead("sh -c getprop 'ro.serialno'"))
        assertNull(propertyRead("sh -c getprop \"ro.serialno\""))
        assertNull(propertyRead("sh -c getprop ro.serialno > /sdcard/x"))
        assertNull(propertyRead("sh -c getprop ro.serialno >/sdcard/x"))
        assertNull(propertyRead("sh -c getprop ro.serialno 2>/dev/null"))
        assertNull(propertyRead("sh -c getprop \$(id)"))
    }

    @Test
    fun givenPropertyNamesAndroidAllows_whenRead_thenKept() {
        assertEquals("persist.vendor.radio.adb_log_on", propertyRead("getprop persist.vendor.radio.adb_log_on"))
        assertEquals("ro.boot.hardware.sku", propertyRead("getprop ro.boot.hardware.sku 0"))
        assertEquals("init.svc.vendor.wifi-hal@1:0", propertyRead("getprop init.svc.vendor.wifi-hal@1:0"))
    }

    @Test
    fun givenKnownProperties_whenNamed_thenTheirNames() {
        assertEquals(R.string.property_model, propertyName("ro.product.model"))
        assertEquals(R.string.property_security_patch, propertyName("ro.build.version.security_patch"))
        assertEquals(R.string.property_time_zone, propertyName("persist.sys.timezone"))
        // Two properties of the same meaning share a name.
        assertEquals(R.string.property_hardware_platform, propertyName("ro.hardware"))
        assertEquals(R.string.property_hardware_platform, propertyName("ro.board.platform"))
        assertEquals(R.string.property_serial_number, propertyName("ro.boot.serialno"))
    }

    @Test
    fun givenUnknownProperty_whenNamed_thenNoName() {
        assertNull(propertyName("ro.vendor.example"))
        assertNull(propertyName("ro.product"))
    }
}
