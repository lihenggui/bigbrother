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

package li.mercury.bigbrother.feature.appdetail.api.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.navigation.Navigator

/**
 * What one app accessed, by kind of data.
 *
 * @param uid the app's uid, which also identifies the Android user it runs as.
 * @param packageName the app's package, empty for an isolated process.
 * @param rangeHours the time range to show, as [TimeRange.hours].
 * @param category the data category to scroll to, as its name, or null to
 *   start at the top.
 */
@Serializable
data class AppDetailNavKey(
    val uid: Int,
    val packageName: String,
    val rangeHours: Int,
    val category: String? = null,
) : NavKey

/** Every record of one app in time order, opened from its page. */
@Serializable
data class AppRecordsNavKey(val uid: Int, val packageName: String, val rangeHours: Int) : NavKey

/**
 * One app's files, browsed as folders.
 *
 * @param location the folder to open, as its full path, or null for the top.
 */
@Serializable
data class AppFilesNavKey(
    val uid: Int,
    val packageName: String,
    val rangeHours: Int,
    val location: String? = null,
    val showAllAccess: Boolean = false,
    val fromFocusedPeriod: Boolean = false,
    val targetPath: String? = null,
    val targetTimestamp: Long? = null,
    val targetEndTimestamp: Long? = null,
) : NavKey

/**
 * One kind of data an app accessed: what exactly, and each time.
 *
 * @param topic the topic id, or the path for records without a topic.
 * @param source where the records come from, as a record source's name.
 */
@Serializable
data class RecordNavKey(
    val uid: Int,
    val packageName: String,
    val rangeHours: Int,
    val topic: String,
    val source: String,
    val fromFocusedPeriod: Boolean = false,
    val entryId: String? = null,
    val targetTimestamp: Long? = null,
    val targetEndTimestamp: Long? = null,
) : NavKey

fun Navigator.navigateToAppDetail(uid: Int, packageName: String, range: TimeRange, category: String? = null) {
    // Only one app is open at a time. Without this, picking app after app in
    // the two-pane layout would stack their screens.
    state.currentSubStack.removeAll { it is AppDetailNavKey || it is AppRecordsNavKey || it is AppFilesNavKey || it is RecordNavKey }
    navigate(AppDetailNavKey(uid, packageName, range.hours, category))
}

fun Navigator.navigateToAppRecords(uid: Int, packageName: String, range: TimeRange) {
    // What is open beside the app's page belongs to that page.
    state.currentSubStack.removeAll { it is AppRecordsNavKey || it is AppFilesNavKey || it is RecordNavKey }
    navigate(AppRecordsNavKey(uid, packageName, range.hours))
}

fun Navigator.navigateToAppFiles(
    uid: Int,
    packageName: String,
    range: TimeRange,
    location: String? = null,
    showAllAccess: Boolean = false,
    fromFocusedPeriod: Boolean = false,
    targetPath: String? = null,
    targetTimestamp: Long? = null,
    targetEndTimestamp: Long? = null,
) {
    state.currentSubStack.removeAll { it is AppFilesNavKey || it is RecordNavKey }
    navigate(
        AppFilesNavKey(
            uid,
            packageName,
            range.hours,
            location,
            showAllAccess,
            fromFocusedPeriod,
            targetPath,
            targetTimestamp,
            targetEndTimestamp,
        ),
    )
}

fun Navigator.navigateToRecord(
    uid: Int,
    packageName: String,
    range: TimeRange,
    topic: String,
    source: String,
    fromFocusedPeriod: Boolean = false,
    entryId: String? = null,
    targetTimestamp: Long? = null,
    targetEndTimestamp: Long? = null,
) {
    // The files and a record share the pane beside the app.
    state.currentSubStack.removeAll { it is AppFilesNavKey || it is RecordNavKey }
    navigate(RecordNavKey(uid, packageName, range.hours, topic, source, fromFocusedPeriod, entryId, targetTimestamp, targetEndTimestamp))
}
