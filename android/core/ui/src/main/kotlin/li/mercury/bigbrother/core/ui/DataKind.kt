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

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category

/** A kind of data whose apps are listed on a page of their own. */
sealed interface DataKind {
    /** Names it in a navigation key. */
    val id: String

    @get:StringRes
    val title: Int
    val icon: ImageVector

    /** User files, read directly or through the media library. */
    data object Files : DataKind {
        override val id: String get() = DataCategory.FILES.name
        override val title: Int get() = DataCategory.FILES.title
        override val icon: ImageVector get() = DataCategory.FILES.icon
    }

    /** What the records of one topic id reveal. */
    data class Topic(val topic: String) : DataKind {
        override val id: String get() = TOPIC_PREFIX + topic
        override val title: Int get() = topicTitle(topic) ?: DataCategory.DEVICE_PROFILE.title
        override val icon: ImageVector get() = topicIcon(topic)
    }

    /** What recognizes the device over time or profiles its owner. */
    data object Tracking : DataKind {
        override val id: String get() = "tracking"
        override val title: Int get() = R.string.kinds_tracking
        override val icon: ImageVector get() = DataCategory.DEVICE_IDS.icon
    }

    /** What describes the device, and checks of what is on it. */
    data object DeviceFacts : DataKind {
        override val id: String get() = "device"
        override val title: Int get() = R.string.kinds_device
        override val icon: ImageVector get() = DataCategory.DEVICE_PROFILE.icon
    }

    /** Every topic of a category other than files, for which there is [Files]. */
    data class InCategory(val category: DataCategory) : DataKind {
        override val id: String get() = category.name
        override val title: Int get() = category.title
        override val icon: ImageVector get() = category.icon
    }

    companion object {
        private const val TOPIC_PREFIX = "topic:"

        /** The kind of an [id], also of a [DataCategory] by its name; [Files] for one this build does not know. */
        fun of(id: String): DataKind = when {
            id == Tracking.id -> Tracking
            id == DeviceFacts.id -> DeviceFacts
            id.startsWith(TOPIC_PREFIX) -> Topic(id.removePrefix(TOPIC_PREFIX))
            else -> DataCategory.entries.firstOrNull { it.name == id && it != DataCategory.FILES }?.let(::InCategory) ?: Files
        }
    }
}

/** The category in which an app's page shows the kind, or null for one that spans several. */
val DataKind.category: DataCategory?
    get() = when (this) {
        DataKind.Files -> DataCategory.FILES
        is DataKind.Topic -> topicCategory(topic)
        is DataKind.InCategory -> category
        DataKind.Tracking, DataKind.DeviceFacts -> null
    }

/** What became of an app's requests for a kind of data. */
enum class KindOutcome {
    OBTAINED,

    /** The app is isolated from it and got nothing. */
    WITHHELD,

    /** Refused, not there, or, for files, only looked for. */
    NOT_OBTAINED,
}

/** What an app got of [kind], or null when it did not ask for any. */
fun AppSummary.outcomeOf(kind: DataKind): KindOutcome? = when {
    kind == DataKind.Files -> filesOutcome()
    kind == DataKind.DeviceFacts && filesFound > 0 -> KindOutcome.OBTAINED
    obtained.any(kind::covers) -> KindOutcome.OBTAINED
    withheld.any(kind::covers) -> KindOutcome.WITHHELD
    topics.any(kind::covers) -> KindOutcome.NOT_OBTAINED
    else -> null
}

private fun AppSummary.filesOutcome(): KindOutcome? = when {
    readFiles -> KindOutcome.OBTAINED
    filesWithheld > 0 || collectionsWithheld > 0 -> KindOutcome.WITHHELD
    count(Category.STORAGE) > 0 || count(Category.PROVIDER) > 0 -> KindOutcome.NOT_OBTAINED
    else -> null
}

/** Whether the records of [topic] are of this kind. */
internal fun DataKind.covers(topic: String): Boolean = when (this) {
    DataKind.Files -> false
    is DataKind.Topic -> topic == this.topic
    DataKind.Tracking -> topicTier(topic) == Tier.TRACKING
    DataKind.DeviceFacts -> topicTier(topic).let { it == Tier.ENVIRONMENT || it == Tier.DEVICE }
    is DataKind.InCategory -> (topicCategory(topic) ?: DataCategory.DEVICE_PROFILE) == category
}
