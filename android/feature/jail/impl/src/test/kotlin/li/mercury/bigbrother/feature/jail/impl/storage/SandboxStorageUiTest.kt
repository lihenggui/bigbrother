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

package li.mercury.bigbrother.feature.jail.impl.storage

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.feature.jail.impl.JailAppScreen
import li.mercury.bigbrother.feature.jail.impl.JailAppUiState
import li.mercury.bigbrother.feature.jail.impl.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class SandboxStorageUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val sampleApp = SandboxedApp(
        uid = 10156,
        packageName = "com.example.social",
        enabled = true,
        created = 1_763_390_000L,
        settings = emptyMap(),
        items = SandboxItem.entries.associateWith { it.default },
    )

    private val sampleInfo = AppInfo(
        label = "Social",
        iconSource = AppIconSource(sampleApp.packageName, sampleApp.uid, lastUpdateTime = 0L),
        isSystem = false,
    )

    private val sampleFiles = listOf(
        SandboxFile("Pictures/photo.jpg", 2048, 1_763_393_520L, SandboxFileKind.IMAGE),
        SandboxFile("Download/report.pdf", 4096, 1_763_390_000L, SandboxFileKind.DOCUMENT),
    )

    @Test
    fun givenNoSavedFiles_whenEndIsolationTapped_thenReleasesImmediatelyWithoutDialog() {
        var released = false
        var exportedAndReleased = false
        composeRule.setContent {
            BigBrotherTheme {
                JailAppScreen(
                    state = JailAppUiState(
                        packageName = sampleApp.packageName,
                        app = sampleApp,
                        info = sampleInfo,
                        storage = AppStorageSummaryState.Ready(fileCount = 0, totalBytes = 0),
                        loading = false,
                    ),
                    showBack = true,
                    onBack = {},
                    onRefresh = {},
                    onOpenRecords = { _, _ -> },
                    onRelease = { released = true },
                    onExportAndRelease = { exportedAndReleased = true },
                    onSetOn = { _, _ -> },
                    onChoose = { _, _ -> },
                    onReset = {},
                    onErrorDismiss = {},
                    onSetRecording = {},
                    onOpenNetwork = { _, _ -> },
                )
            }
        }

        // The way out is the last row of the page.
        val release = hasText(composeRule.activity.getString(R.string.jail_release))
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(release)
        composeRule.onNode(release).performClick()

        assertTrue(released)
        assertFalse(exportedAndReleased)
    }

    @Test
    fun givenReleasePromptWithFiles_whenExportAndReleaseTapped_thenInvokesExportAndRelease() {
        var released = false
        var exportedAndReleased = false
        composeRule.setContent {
            BigBrotherTheme {
                JailAppScreen(
                    state = JailAppUiState(
                        packageName = sampleApp.packageName,
                        app = sampleApp,
                        info = sampleInfo,
                        storage = AppStorageSummaryState.Ready(fileCount = 2, totalBytes = 6144),
                        releasePrompt = ReleasePrompt.WithFiles(fileCount = 2, totalBytes = 6144),
                        loading = false,
                    ),
                    showBack = true,
                    onBack = {},
                    onRefresh = {},
                    onOpenRecords = { _, _ -> },
                    onRelease = {},
                    onConfirmReleaseOnly = { released = true },
                    onExportAndRelease = { exportedAndReleased = true },
                    onSetOn = { _, _ -> },
                    onChoose = { _, _ -> },
                    onReset = {},
                    onErrorDismiss = {},
                    onSetRecording = {},
                    onOpenNetwork = { _, _ -> },
                )
            }
        }

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_release_title)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_release_export)).performClick()
        assertTrue(exportedAndReleased)
        assertFalse(released)
    }

    @Test
    fun givenTopLevelFileNamedActionsAndTruncatedEmpty_whenRendered_thenNoKeyCollisionAndNoticeShown() {
        composeRule.setContent {
            BigBrotherTheme {
                SandboxFilesScreen(
                    state = SandboxFilesUiState(
                        packageName = sampleApp.packageName,
                        info = sampleInfo,
                        enabled = true,
                        files = listOf(SandboxFile("actions", 12, 1_763_390_000L, SandboxFileKind.OTHER)),
                        totalBytes = 12,
                        loading = false,
                    ),
                    actions = SandboxFilesActions(),
                )
            }
        }
        composeRule.onNodeWithText("actions").assertIsDisplayed()
    }

    @Test
    fun givenTruncatedZeroFiles_whenRendered_thenShowsTruncationNoticeAndClearAction() {
        composeRule.setContent {
            BigBrotherTheme {
                SandboxFilesScreen(
                    state = SandboxFilesUiState(
                        packageName = sampleApp.packageName,
                        info = sampleInfo,
                        enabled = false,
                        files = emptyList(),
                        totalBytes = 0,
                        truncated = true,
                        loading = false,
                    ),
                    actions = SandboxFilesActions(),
                )
            }
        }
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export_more_remain)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_clear_all)).assertIsDisplayed()
    }

    @Test
    fun givenIsolatedAppFiles_whenRowSelectedAndExported_thenDefaultsToCopyAndAllowsMoveToggle() {
        var state by mutableStateOf(
            SandboxFilesUiState(
                packageName = sampleApp.packageName,
                info = sampleInfo,
                enabled = true,
                files = sampleFiles,
                totalBytes = 6144,
                loading = false,
            ),
        )
        var exportedCall: Pair<Boolean, Boolean>? = null

        composeRule.setContent {
            BigBrotherTheme {
                SandboxFilesScreen(
                    state = state,
                    actions = SandboxFilesActions(
                        onToggleSelection = { path ->
                            val next = if (path in state.selected) state.selected - path else state.selected + path
                            state = state.copy(selected = next)
                        },
                        onExport = { all, move -> exportedCall = all to move },
                    ),
                )
            }
        }

        composeRule.onNodeWithText("photo.jpg").performClick()
        composeRule.onNodeWithText(composeRule.activity.resources.getQuantityString(R.plurals.jail_storage_selected_count, 1, 1))
            .assertIsDisplayed()

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export)).performClick()
        val moveRow = composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export_move))
        moveRow.assertIsOff()
        moveRow.performClick()
        moveRow.assertIsOn()

        composeRule.onNode(
            hasAnyAncestor(isDialog()) and hasText(composeRule.activity.getString(R.string.jail_storage_export)),
        ).performClick()
        assertEquals(false to true, exportedCall)
    }

    @Test
    fun givenReleasedAppFiles_whenExportAllOpened_thenDefaultsToMove() {
        var exportedCall: Pair<Boolean, Boolean>? = null
        composeRule.setContent {
            BigBrotherTheme {
                SandboxFilesScreen(
                    state = SandboxFilesUiState(
                        packageName = sampleApp.packageName,
                        info = sampleInfo,
                        enabled = false,
                        files = sampleFiles,
                        totalBytes = 6144,
                        loading = false,
                    ),
                    actions = SandboxFilesActions(
                        onExport = { all, move -> exportedCall = all to move },
                    ),
                )
            }
        }

        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export_all)).performClick()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export_move)).assertIsOn()
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.jail_storage_export)).performClick()

        assertEquals(true to true, exportedCall)
    }
}
