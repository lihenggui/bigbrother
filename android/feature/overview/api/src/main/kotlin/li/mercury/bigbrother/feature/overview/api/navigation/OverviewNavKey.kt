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

package li.mercury.bigbrother.feature.overview.api.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import li.mercury.bigbrother.core.navigation.Navigator

/** What kinds of data were obtained, and by which apps. The app's start destination. */
@Serializable
data object OverviewNavKey : NavKey

/**
 * The apps that asked for one kind of data.
 *
 * @param kind the kind of data, as its id or as a data category's name, which
 *   is all that v0.7.7 saved.
 */
@Serializable
data class CategoryNavKey(@SerialName("category") val kind: String) : NavKey

fun Navigator.navigateToCategory(kind: String) {
    // Categories belong to the overview, wherever they are opened from (the
    // search bar is on every destination). A category replaces whatever was
    // open above the overview, so that back returns to it.
    if (state.currentTopLevelKey != OverviewNavKey) navigate(OverviewNavKey)
    state.currentSubStack.run { if (size > 1) subList(1, size).clear() }
    navigate(CategoryNavKey(kind))
}
