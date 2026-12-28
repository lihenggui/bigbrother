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
import li.mercury.bigbrother.core.ui.collectionLabel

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

private const val BINDER_PREFIX = "binder:"
internal const val APPOP_PREFIX = "appop:"
internal const val CONTENT_PREFIX = "content://"

/** The other apps a row's calls were about, by package name. */
internal fun TimelineRow.namedApps(): List<String> = records.mapNotNull { (recordDetail(it.path) as? RecordDetail.App)?.packageName }.distinct()

/** The collections of the media library or of personal data a row's queries were of, where they have a name. */
internal fun TimelineRow.collectionLabels(): List<Int> = (
    collections.mapNotNull(::collectionLabel) +
        records.mapNotNull { record -> record.path.takeIf { it.startsWith(CONTENT_PREFIX) }?.let(::subjectSpecificLabel) }
    ).distinct()
