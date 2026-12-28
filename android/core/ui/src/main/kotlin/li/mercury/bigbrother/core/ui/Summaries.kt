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

package li.mercury.bigbrother.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.model.clipboardCounts
import li.mercury.bigbrother.core.model.sensorsUsed

/** How many names a summary spells out before counting the rest. */
private const val NAMED_IN_SUMMARY = 2

/** "A, B and 3 more", or null for an empty list. [total] counts names not in [names] too; at most [most] are spelled out. */
@Composable
fun namedList(names: List<String>, total: Int = names.size, most: Int = NAMED_IN_SUMMARY): String? = namedListForms(names, total, most).firstOrNull()

/**
 * [namedList] in each length it can take, longest first: "A, B and 3 more",
 * then "A and 4 more", for a line that may have no room for two names
 * (see [AppListItem]). Empty for an empty list.
 */
@Composable
fun namedListForms(names: List<String>, total: Int = names.size, most: Int = NAMED_IN_SUMMARY): List<String> {
    val separator = stringResource(R.string.summary_separator)
    return (minOf(names.size, most) downTo 1).map { count ->
        val named = names.take(count).joinToString(separator)
        val more = total - count
        if (more > 0) pluralStringResource(R.plurals.summary_more, more, named, more) else named
    }
}

/** The topic ids whose records say more than a count (see [topicRecordsSummary]). */
private const val CLIPBOARD = "clipboard"
private const val SENSORS = "sensors"

/** How a summary of records says how many times. */
enum class SummaryCounts {
    /** Not at all, for a line that says on how many days or in how many hours instead: "Read · Written". */
    NONE,

    /** In words, for the page of one record: "Read 3 times · Written once". */
    FULL,
}

/**
 * What the records of one kind say beyond how often, for the kinds where
 * they differ: which way the clipboard went ("Read 3 times · Written once"),
 * which sensors were turned on ("Accelerometer, Gyroscope (high rate) · 12
 * times"), with how many times as [style] says. Null for other kinds, and
 * for records that do not say it.
 */
@Composable
fun topicRecordsSummary(topic: String?, records: List<SubjectCount>, style: SummaryCounts): String? = when (topic) {
    CLIPBOARD -> clipboardCounts(records)?.let { clipboardSummary(it, style).takeIf(String::isNotEmpty) }
    SENSORS -> sensorsUsed(records)?.let { sensorsSummary(it, style) }
    else -> null
}

/** The kinds of data an app accessed, most sensitive first: "Files and media, Location and 3 more", in each length of [namedListForms]. */
@Composable
fun categoriesSummary(categories: List<DataCategory>): List<String> = namedListForms(categories.map { stringResource(it.title) })

/** Whether an app read any user file, directly or through the media library. */
val AppSummary.readFiles: Boolean
    get() = filesRead > 0 || count(Category.PROVIDER) > 0

/** What the app accessed within [category]: folders for files, item names for the rest. */
@Composable
fun categoryDetail(app: AppSummary, category: DataCategory): String? {
    if (category == DataCategory.FILES) {
        val parts = buildList {
            if (app.folders.isNotEmpty()) {
                namedList(app.folders.map(::isolateLtr), total = app.folderCount)?.let(::add)
            } else if (app.count(Category.STORAGE) > 0) {
                add(
                    pluralStringResource(
                        R.plurals.summary_storage,
                        app.count(Category.STORAGE),
                        app.count(Category.STORAGE),
                    ),
                )
            }
            if (app.count(Category.PROVIDER) > 0) add(stringResource(R.string.summary_media_library))
        }
        val summary = parts.takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.summary_separator))
            ?: return null
        // Folders an app only listed, or was refused, are marked as such.
        return if (app.readFiles) summary else stringResource(R.string.summary_not_read, summary)
    }
    val titles = app.topics
        .filter { (topicCategory(it) ?: DataCategory.DEVICE_PROFILE) == category }
        .map { topic -> topicTitle(topic)?.let { stringResource(it) } ?: isolateLtr(topic) }
    return namedList(titles)
}
