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

package li.mercury.bigbrother.feature.applist.api.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import li.mercury.bigbrother.core.navigation.Navigator

/** The list of apps that have records. */
@Serializable
data object AppListNavKey : NavKey

/** Opens the list itself, in place of an app left open from it. */
fun Navigator.navigateToAppList() {
    if (state.currentTopLevelKey != AppListNavKey) navigate(AppListNavKey)
    state.currentSubStack.removeAll { it != AppListNavKey }
}
