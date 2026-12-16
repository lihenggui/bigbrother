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

import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.feature.appdetail.impl.RecordDetail.App
import li.mercury.bigbrother.feature.appdetail.impl.RecordDetail.Labeled
import li.mercury.bigbrother.feature.appdetail.impl.RecordDetail.Plain
import li.mercury.bigbrother.feature.appdetail.impl.RecordDetail.Property
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordDetailTest {
    @Test
    fun givenServiceCallAboutAnApp_whenDetailed_thenOnlyTheAppIsKept() {
        assertEquals(
            App("com.devadvance.rootcloak"),
            recordDetail("binder:android.content.pm.IPackageManager/getPackageInfo#com.devadvance.rootcloak"),
        )
        assertNull(recordDetail("binder:android.content.IClipboard/getPrimaryClip"))
        assertEquals(
            App("eu.chainfire.supersu", absent = true),
            recordDetail("binder:android.content.pm.IPackageManager/getPackageInfo#!eu.chainfire.supersu"),
        )
    }

    @Test
    fun givenCommandOrAddress_whenDetailed_thenKeptAsIs() {
        assertEquals(Plain("which su"), recordDetail("exec:which su"))
        assertEquals(Plain("127.0.0.1:8080"), recordDetail("net://127.0.0.1:8080"))
    }

    @Test
    fun givenPropertyRead_whenDetailed_thenOnlyThePropertyIsKept() {
        assertEquals(Property("ro.product.model"), recordDetail("exec:getprop ro.product.model"))
        assertEquals(
            listOf(Property("ro.serialno")),
            recordDetails(listOf("exec:getprop ro.serialno", "exec:sh -c getprop ro.serialno"), titled = true),
        )
        assertEquals(Plain("getprop"), recordDetail("exec:getprop"))
    }

    @Test
    fun givenRecordTheTitleNames_whenDetailed_thenNoDetail() {
        assertNull(recordDetail("/proc/version"))
        assertNull(recordDetail("content://sms"))
        assertNull(recordDetail("setting:secure/android_id"))
        assertNull(recordDetail("appop:android:read_clipboard"))
    }

    @Test
    fun givenCallsAboutTheSameApp_whenDetailed_thenAppListedOnce() {
        assertEquals(
            listOf(App("com.a"), Labeled(R.string.detail_apps_all_list)),
            recordDetails(
                listOf(
                    "binder:android.content.pm.IPackageManager/getPackageInfo#com.a",
                    "binder:android.content.pm.IPackageManager/getApplicationInfo#com.a",
                    "binder:android.content.pm.IPackageManager/getInstalledPackages",
                ),
                titled = true,
            ),
        )
    }

    @Test
    fun givenProbedAppsAndSpecificMethods_whenSheetDetailed_thenAppsAndLabelsIncluded() {
        val accesses = listOf(
            Access(
                Category.SERVICE,
                "binder:android.content.pm.IPackageManager/getPackageInfo#!com.topjohnwu.magisk",
                Action.CALL,
                viaProvider = false,
                items = 0,
                allowed = 3,
                denied = 0,
                lastSeen = 10,
                topic = "app_probe",
            ),
            Access(
                Category.SERVICE,
                "binder:android.content.pm.IPackageManager/getPackageInfo#!org.lsposed.manager",
                Action.CALL,
                viaProvider = false,
                items = 0,
                allowed = 1,
                denied = 0,
                lastSeen = 10,
                topic = "app_probe",
            ),
        )
        assertEquals(
            listOf(
                App("com.topjohnwu.magisk", absent = true),
                App("org.lsposed.manager", absent = true),
            ),
            sheetDetails(TopicGroup("app_probe", accesses, DataCategory.ENVIRONMENT, RecordSource.APP)),
        )
        assertEquals(
            Labeled(R.string.detail_phone_imei),
            recordDetail("binder:com.android.internal.telephony.ITelephony/getImeiForSlot"),
        )
        assertEquals(
            Labeled(R.string.detail_phone_meid),
            recordDetail("binder:com.android.internal.telephony.ITelephony/getMeidForSlot"),
        )
        assertEquals(
            Labeled(R.string.detail_phone_device_id),
            recordDetail("binder:com.android.internal.telephony.ITelephony/getDeviceId"),
        )
        assertEquals(
            Labeled(R.string.detail_wifi_scan),
            recordDetail("binder:android.net.wifi.IWifiManager/getScanResults"),
        )
        assertEquals(
            Labeled(R.string.detail_collection_sms_inbox),
            recordDetail("content://sms/inbox"),
        )
        // Generic location requests must not infer GPS; only GNSS callback does.
        assertNull(recordDetail("binder:android.location.ILocationManager/getLastLocation"))
        assertEquals(
            Labeled(R.string.detail_location_gps),
            recordDetail("binder:android.location.ILocationManager/registerGnssStatusCallback"),
        )
        // Lowercase daemon AppOp names for precise and approximate location.
        assertEquals(
            Labeled(R.string.detail_location_precise),
            recordDetail("appop:android:fine_location"),
        )
        assertEquals(
            Labeled(R.string.detail_location_approximate),
            recordDetail("appop:android:coarse_location"),
        )
        // Filtered permission package queries stay distinct from general installed-app lists.
        assertEquals(
            Labeled(R.string.detail_apps_all_list),
            recordDetail("binder:android.content.pm.IPackageManager/getInstalledPackages"),
        )
        assertEquals(
            Labeled(R.string.detail_apps_by_permission),
            recordDetail("binder:android.content.pm.IPackageManager/getPackagesHoldingPermissions"),
        )
    }

    @Test
    fun givenUntitledRow_whenDetailed_thenEachRecordListedOnceAsIs() {
        assertEquals(
            listOf(Plain("/sys/x"), Plain("/sys/y")),
            recordDetails(listOf("/sys/x", "/sys/y", "/sys/x"), titled = false),
        )
    }

    @Test
    fun givenSensorTurnedOn_whenDetailed_thenNotTakenForAnApp() {
        assertNull(recordDetail("binder:android.gui.SensorEventConnection/enableDisable@android.sensor.gyroscope:fast"))
        assertNull(recordDetail("binder:android.gui.SensorEventConnection/enableDisable"))
    }

    @Test
    fun givenSensorRecords_whenAppsAskedCounted_thenNone() {
        val calls = listOf(
            "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer",
            "binder:android.gui.SensorEventConnection/enableDisable@android.sensor.gyroscope:fast",
        ).map {
            Access(Category.SERVICE, it, Action.CALL, viaProvider = false, items = 0, allowed = 1, denied = 0, lastSeen = 0, topic = "sensors")
        }
        assertEquals(0, appsAsked(TopicGroup("sensors", calls, DataCategory.SENSORS, RecordSource.APP)))
    }
}
