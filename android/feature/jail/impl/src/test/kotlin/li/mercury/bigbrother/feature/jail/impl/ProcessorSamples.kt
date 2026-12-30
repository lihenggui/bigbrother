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

import androidx.compose.runtime.Composable
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp

/** The newest chip of the default one's maker, and one of another maker. */
internal val NEWER_CHIP = Chip.entries.first { it.maker == Chip.DEFAULT.maker && it != Chip.DEFAULT }
internal val OTHER_CHIP = Chip.entries.first { it.maker != Chip.DEFAULT.maker }

private const val PACKAGE = "com.example.weather"

/** The page of an app that follows the global settings, unless it has a mode of its [own] for the processor. */
@Composable
internal fun ProcessorAppPage(
    own: SandboxMode? = null,
    global: SandboxMode = SandboxMode.ON,
    exceeding: Set<Chip> = emptySet(),
    expanded: SandboxItem? = null,
    onChoose: (SandboxItem, SandboxMode?) -> Unit = { _, _ -> },
) {
    val modes = SandboxItem.entries.associateWith { it.default } + (SandboxItem.CPU_INFO to global)
    val settings = own?.let { mapOf(SandboxItem.CPU_INFO to it) }.orEmpty()
    JailAppScreen(
        state = JailAppUiState(
            packageName = PACKAGE,
            app = SandboxedApp(
                uid = 10187,
                packageName = PACKAGE,
                enabled = true,
                created = 0,
                settings = settings,
                items = modes + settings,
            ),
            global = modes,
            requested = emptySet(),
            exceedingChips = exceeding,
            loading = false,
        ),
        showBack = true,
        onBack = {},
        onRefresh = {},
        onOpenRecords = { _, _ -> },
        onRelease = {},
        onSetOn = { _, _ -> },
        onChoose = onChoose,
        onReset = {},
        onErrorDismiss = {},
        onSetRecording = {},
        onOpenNetwork = { _, _ -> },
        groups = rememberItemGroupsState(expanded),
    )
}

/** The page of the global settings with the processor in [mode]. */
@Composable
internal fun ProcessorSettingsPage(mode: SandboxMode, exceeding: Set<Chip> = emptySet()) {
    JailSettingsScreen(
        state = JailSettingsUiState(
            global = SandboxItem.entries.associateWith { it.default } + (SandboxItem.CPU_INFO to mode),
            status = SandboxStatus(
                gate = true,
                appOps = true,
                androidIdHook = true,
                appListHook = true,
                uriGrantsHook = true,
                adIdHook = true,
                permissionsHook = true,
                exceedingChips = exceeding,
            ),
        ),
        showBack = true,
        onBack = {},
        onRefresh = {},
        onSetOn = { _, _ -> },
        onChoose = { _, _ -> },
        onSetAutoIsolate = {},
        onReleaseAll = {},
        onErrorDismiss = {},
    )
}
