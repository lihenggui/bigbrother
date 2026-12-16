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
import li.mercury.bigbrother.core.ui.topicTitle

/**
 * What one record says beyond its row's title, shown in timeline previews and
 * in the record details sheet.
 *
 * Records are stored under identifiers meant for the daemon, such as
 * `binder:android.content.pm.IPackageManager/getPackageInfo#!com.example` or
 * `exec:getprop ro.product.model`. Only what distinguishes records within one
 * topic and means something to the user is kept.
 */
sealed interface RecordDetail {
    /** Another app the app asked the system about. */
    data class App(val packageName: String, val absent: Boolean = false) : RecordDetail

    /** A system property a command read, such as `ro.product.model`. */
    data class Property(val property: String) : RecordDetail

    /** A specific human-readable item within a topic (e.g. IMEI, Nearby Wi-Fi scan, SMS inbox). */
    data class Labeled(@StringRes val labelRes: Int) : RecordDetail

    data class Plain(val text: String) : RecordDetail
}

/** The detail of one record of a row with a title; `null` if the title says it all. */
internal fun recordDetail(subject: String): RecordDetail? = when {
    // Only calls about another app keep an argument, its package name.
    // A `!` before the name: the app was not installed when asked about.
    subject.startsWith(BINDER) -> {
        val raw = subject.substringAfter('#', "")
        if (raw.isEmpty()) {
            subjectSpecificLabel(subject)?.let(RecordDetail::Labeled)
        } else {
            val absent = raw.startsWith('!')
            raw.removePrefix("!").ifEmpty { null }?.let { RecordDetail.App(it, absent = absent) }
        }
    }

    subject.startsWith(EXEC) -> subject.removePrefix(EXEC).let { command ->
        propertyRead(command)?.let(RecordDetail::Property) ?: RecordDetail.Plain(command)
    }

    subject.startsWith(NET) -> RecordDetail.Plain(subject.removePrefix(NET))

    else -> subjectSpecificLabel(subject)?.let(RecordDetail::Labeled)
}

/**
 * The details of a row's records, without repeats, in the records' order.
 * A row without a title (a topic this build does not know) has nothing
 * else to go by, so its records are listed as they are.
 */
internal fun recordDetails(subjects: List<String>, titled: Boolean): List<RecordDetail> = if (titled) {
    subjects.mapNotNull(::recordDetail).distinct()
} else {
    subjects.distinct().map(RecordDetail::Plain)
}

private const val BINDER = "binder:"
private const val EXEC = "exec:"
private const val NET = "net://"

/**
 * What the record sheet lists of [group]'s records: probed or queried apps,
 * commands run, properties read, addresses contacted and specific items.
 */
internal fun sheetDetails(group: TopicGroup): List<RecordDetail> = recordDetails(
    subjects = group.accesses
        .sortedByDescending { it.allowed + it.denied }
        .map { it.path },
    titled = topicTitle(group.topic) != null,
)
