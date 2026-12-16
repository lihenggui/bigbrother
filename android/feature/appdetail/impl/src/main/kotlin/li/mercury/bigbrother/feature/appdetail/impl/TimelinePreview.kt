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
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.R as UiR

/** One-line concrete preview shown under a timeline entry's summary when available. */
internal data class TimelinePreview(
    val text: String,
    val monospace: Boolean = false,
)

/**
 * Human-readable label for a specific binder method, app-op or personal-data
 * collection path stored by the daemon, or null when the topic title already
 * says everything.
 */
@StringRes
internal fun subjectSpecificLabel(subject: String): Int? = when {
    subject.startsWith(BINDER_PREFIX) -> binderMethodLabel(subject.substringAfterLast('/').substringBefore('#').substringBefore('@'))
    subject.startsWith(APPOP_PREFIX) -> appOpLabel(subject.removePrefix(APPOP_PREFIX))
    subject.startsWith(CONTENT_PREFIX) -> personalCollectionLabel(subject.removePrefix(CONTENT_PREFIX))
    else -> null
}

private fun binderMethodLabel(method: String): Int? = when (method) {
    "getImeiForSlot", "getImeiForSubscriber" -> R.string.detail_phone_imei

    "getMeidForSlot" -> R.string.detail_phone_meid

    "getDeviceId", "getDeviceIdForPhone", "getDeviceIdWithFeature" -> R.string.detail_phone_device_id

    "getSubscriberId", "getSubscriberIdForSubscriber", "getSubscriberIdWithFeature" -> R.string.detail_phone_imsi

    "getIccSerialNumber", "getIccSerialNumberForSubscriber", "getIccSerialNumberWithFeature",
    "getUiccCardsInfo", "getUiccSlotsInfo",
    -> R.string.detail_phone_sim_serial

    "getLine1Number", "getLine1NumberForSubscriber", "getLine1NumberForDisplay" -> R.string.detail_phone_number

    "getScanResults" -> R.string.detail_wifi_scan

    "getConnectionInfo" -> R.string.detail_wifi_connection

    "getConfiguredNetworks", "getPrivilegedConfiguredNetworks" -> R.string.detail_wifi_saved

    "getAllCellInfo", "getCellLocation", "requestCellInfoUpdate", "getNeighboringCellInfo" -> R.string.detail_location_cell

    "registerGnssStatusCallback" -> R.string.detail_location_gps

    "getInstalledPackages", "getInstalledApplications" -> R.string.detail_apps_all_list

    "getPackagesHoldingPermissions" -> R.string.detail_apps_by_permission

    else -> null
}

private fun appOpLabel(op: String): Int? = when (op) {
    "android:fine_location" -> R.string.detail_location_precise
    "android:coarse_location" -> R.string.detail_location_approximate
    else -> null
}

private fun personalCollectionLabel(authorityAndSegment: String): Int? = when (authorityAndSegment) {
    "sms/inbox" -> R.string.detail_collection_sms_inbox
    "sms/sent" -> R.string.detail_collection_sms_sent
    "sms/draft" -> R.string.detail_collection_sms_draft
    "mms-sms/conversations" -> R.string.detail_collection_conversations
    "icc/adn", "icc/fdn", "icc/sdn" -> R.string.detail_collection_sim_contacts
    "com.android.contacts/phones" -> R.string.detail_collection_phone_numbers
    "com.android.contacts/profile" -> R.string.detail_collection_profile
    "com.android.calendar/events", "com.android.calendar/instances" -> R.string.detail_collection_calendar_events
    "com.android.calendar/calendars" -> R.string.detail_collection_calendars
    else -> null
}

/** Builds a single-line concrete preview for [entry], or null when nothing adds signal. */
@Composable
internal fun timelineEntryPreview(entry: AppTimelineEntry): TimelinePreview? {
    if (entry.category == Category.STORAGE) return storagePreview(entry)
    val topic = entry.topic ?: return null
    if (topic == CLIPBOARD_TOPIC || topic == SENSORS_TOPIC || entry.subjects.isEmpty()) return null
    val details = entry.subjects.mapNotNull { recordDetail(it.path) }.distinct()
    if (details.isNotEmpty()) return formatDetailPreview(details, entry.paths.toInt(), entry.subjectsTruncated)
    val labels = entry.subjects.mapNotNull { subjectSpecificLabel(it.path) }.distinct()
    if (labels.isEmpty()) return null
    val separator = stringResource(UiR.string.dot_separator)
    val text = labels.take(PREVIEW_NAMED_COUNT).map { stringResource(it) }.joinToString(separator)
    return TimelinePreview(text = text, monospace = false)
}

@Composable
private fun storagePreview(entry: AppTimelineEntry): TimelinePreview? {
    val names = if (entry.subjects.isNotEmpty()) {
        val openedCount = entry.filesRead.coerceAtMost(entry.subjects.size.toLong()).toInt()
        val source = if (openedCount > 0) entry.subjects.take(openedCount) else entry.subjects
        source.mapNotNull { it.path.substringAfterLast('/').takeIf(String::isNotEmpty) }.distinct()
    } else {
        listOfNotNull(entry.samplePath?.substringAfterLast('/')?.takeIf(String::isNotEmpty))
    }
    if (names.isEmpty()) return null
    val total = if (entry.filesRead > 0L) entry.filesRead.toInt() else entry.paths.toInt()
    val shown = names.take(PREVIEW_NAMED_COUNT).map(::isolateLtr)
    val text = formatPreviewList(shown, total, stringResource(UiR.string.summary_separator))
    return TimelinePreview(text = text, monospace = false)
}

@Composable
private fun formatDetailPreview(
    details: List<RecordDetail>,
    totalPaths: Int,
    truncated: Boolean,
): TimelinePreview? {
    val properties = details.filterIsInstance<RecordDetail.Property>()
    if (properties.isNotEmpty() && properties.size == details.size) {
        val labels = properties.map { prop ->
            propertyName(prop.property)?.let { stringResource(it) } ?: isolateLtr(prop.property)
        }.distinct()
        val total = if (truncated) maxOf(totalPaths, labels.size) else labels.size
        val text = formatPreviewList(
            shown = labels.take(PREVIEW_NAMED_COUNT),
            total = total,
            separator = stringResource(UiR.string.dot_separator),
        )
        return TimelinePreview(text = text, monospace = false)
    }
    val rawItems = details.map { detail ->
        when (detail) {
            is RecordDetail.App -> detail.packageName
            is RecordDetail.Property -> detail.property
            is RecordDetail.Plain -> detail.text
            is RecordDetail.Labeled -> stringResource(detail.labelRes)
        }
    }.distinct()
    if (rawItems.isEmpty()) return null
    val isMonospace = details.any { it is RecordDetail.Plain || it is RecordDetail.App }
    // Multiple Binder methods can reference the same package or label, so only trust
    // `totalPaths` as a distinct-item count when subjects are plain 1:1 records.
    val oneToOnePaths = details.none { it is RecordDetail.App || it is RecordDetail.Labeled }
    val total = if (truncated && oneToOnePaths) maxOf(totalPaths, rawItems.size) else rawItems.size
    val text = formatPreviewList(
        shown = rawItems.take(PREVIEW_NAMED_COUNT),
        total = total,
        separator = stringResource(UiR.string.dot_separator),
    )
    return TimelinePreview(text = text, monospace = isMonospace)
}

@Composable
private fun formatPreviewList(shown: List<String>, total: Int, separator: String): String {
    val joined = shown.joinToString(separator)
    val more = total - shown.size
    return if (more > 0) pluralStringResource(UiR.plurals.summary_more, more, joined, more) else joined
}

private const val PREVIEW_NAMED_COUNT = 2
private const val BINDER_PREFIX = "binder:"
private const val APPOP_PREFIX = "appop:"
private const val CONTENT_PREFIX = "content://"
private const val CLIPBOARD_TOPIC = "clipboard"
private const val SENSORS_TOPIC = "sensors"
