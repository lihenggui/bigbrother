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

import androidx.compose.runtime.Immutable
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppReport
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.PackageDetails
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.TimeRange

@Immutable
internal data class AppDetailUiState(
    /** The app the page was opened for: its uid and package, whichever range is shown. */
    val app: AppSummary,
    val appInfo: AppInfo? = null,
    /** Everything the app touched in [recordsRange]; null until loaded. */
    val records: AppDetailRecords? = null,
    /** There were more records than are shown. */
    val truncated: Boolean = false,
    /** Why the records of [recordsRange] could not be read. */
    val failure: LoadFailure? = null,
    /** The range [records] or [failure] answer; null until the first answer. */
    val recordsRange: TimeRange? = null,
    /** The time range chosen on this page alone. */
    val range: TimeRange = TimeRange.DAY,
    /** Version and install facts; null until loaded or when not installed. */
    val packageDetails: PackageDetails? = null,
    /** Whether the app can be isolated from here: installed as recorded, for this user, and not this app. */
    val canOpenJail: Boolean = false,
    /** The Android user the app belongs to, if not the one this app runs as. */
    val otherUser: Int? = null,
    /** Whether the app is in the jail; null while not known, or when it cannot be read. */
    val isolation: Isolation? = null,
    val jailAction: JailAction? = null,
) {
    /** The records belong to another range than the one chosen, or none came yet. */
    val loadingRecords: Boolean get() = recordsRange != range
}

internal sealed interface Isolation {
    data object NotIsolated : Isolation

    /**
     * In the jail, as [app] reports what applies to it; [global] applies where it has no setting of its own.
     * [report] tells what is not in effect.
     */
    data class Isolated(
        val app: SandboxedApp,
        val global: Map<SandboxItem, SandboxMode>,
        val report: AppReport?,
    ) : Isolation
}

internal sealed interface JailAction {
    data object Checking : JailAction
    data object Confirm : JailAction
    data object Isolating : JailAction
    data class Open(val packageName: String) : JailAction
    data class Failed(val failure: LoadFailure) : JailAction
}
