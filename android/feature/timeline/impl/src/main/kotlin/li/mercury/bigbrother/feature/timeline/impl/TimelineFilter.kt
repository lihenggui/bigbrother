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

package li.mercury.bigbrother.feature.timeline.impl

import androidx.annotation.StringRes
import li.mercury.bigbrother.core.model.TimelineEntry
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.topicTier
import li.mercury.bigbrother.core.ui.R as UiR

/** The kinds of data the timeline can be narrowed to. */
sealed interface TimelineData {
    @get:StringRes
    val title: Int

    /** Whether it has files that apps only looked for, which are left out unless asked for. */
    val hasLookups: Boolean

    /**
     * The owner's data that apps obtained or were kept from: files read, and
     * the topics of [Tier.PERSONAL]. Many apps ask over and over for what
     * they have no permission for, so what the system refused is left to [All].
     */
    data object Personal : TimelineData {
        override val title: Int get() = UiR.string.jail_group_personal
        override val hasLookups: Boolean get() = false
    }

    data object All : TimelineData {
        override val title: Int get() = R.string.all_data
        override val hasLookups: Boolean get() = true
    }

    data class Only(val category: DataCategory) : TimelineData {
        override val title: Int get() = category.title
        override val hasLookups: Boolean get() = category == DataCategory.FILES
    }

    companion object {
        /** The choices, in the order the menu lists them. */
        val options: List<TimelineData> = listOf(Personal, All) + DataCategory.entries.map(::Only)
    }
}

/** What the timeline shows. */
data class TimelineFilter(
    val data: TimelineData = TimelineData.Personal,
    /**
     * Also entries in which an app only looked for files: listed folders,
     * probed paths, watched them, or was refused. Nearly every app does it,
     * so it is left out unless asked for.
     */
    val includeLookups: Boolean = false,
) {
    internal fun shows(entry: TimelineEntry, outcome: EntryOutcome): Boolean {
        val ofKind = when (data) {
            TimelineData.Personal -> entry.isPersonal && (outcome == EntryOutcome.OBTAINED || outcome == EntryOutcome.WITHHELD)
            TimelineData.All -> true
            is TimelineData.Only -> entry.dataCategory == data.category
        }
        return ofKind && (includeLookups || !entry.onlyLookedForFiles)
    }
}

private val TimelineEntry.isPersonal: Boolean
    get() = topic?.let { topicTier(it) == Tier.PERSONAL } ?: (dataCategory == DataCategory.FILES)
