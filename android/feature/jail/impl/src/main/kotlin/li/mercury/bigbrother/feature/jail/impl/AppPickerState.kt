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

package li.mercury.bigbrother.feature.jail.impl

import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode

data class VisibilityEditor(
    val caller: String? = null,
    val inherited: Boolean = false,
    val selectedOnly: Boolean = false,
    val changed: Boolean = false,
    val saving: Boolean = false,
    val confirmDiscard: Boolean = false,
    val error: LoadFailure? = null,
)

data class AppPickerState(
    /** Matching apps in name order, or null until the list loads. */
    val apps: List<InstalledApp>? = null,
    /** Chosen, by package name. */
    val selected: Set<String> = emptySet(),
    val failure: LoadFailure? = null,
    val visibility: VisibilityEditor? = null,
    /** Exceptions outside this profile must still be removable. */
    val unavailable: List<String> = emptyList(),
) {
    val forVisibility get() = visibility != null
    val invalidSelection = forVisibility && selected.isNotEmpty() && !SandboxMode.validSelection(selected)
    val canConfirm = apps != null && failure == null && when {
        visibility == null -> selected.isNotEmpty()
        else -> !invalidSelection && !visibility.saving && (visibility.inherited || visibility.changed)
    }
}

internal fun InstalledApp.matches(query: String): Boolean = query.isBlank() ||
    info.label.contains(query, ignoreCase = true) || packageName.contains(query, ignoreCase = true)
