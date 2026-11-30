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
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxAppStorage
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.feature.jail.impl.JailAppScreen
import li.mercury.bigbrother.feature.jail.impl.JailAppUiState
import li.mercury.bigbrother.feature.jail.impl.JailSettingsScreen
import li.mercury.bigbrother.feature.jail.impl.JailSettingsUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.LocalDateTime
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SandboxStorageScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenSavedFiles_whenShownOnEachDevice_thenMatchesGolden() {
        composeRule.captureMultiDevice("SandboxFiles") {
            FilesScreen(sampleFilesState())
        }
    }

    @Test
    fun givenSavedFiles_whenShownInDarkTheme_thenMatchesGolden() {
        composeRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "SandboxFiles", darkMode = true) {
            FilesScreen(sampleFilesState())
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenSavedFiles_whenShownInChinese_thenMatchesGolden() {
        composeRule.captureForDevice("phone_zh", DefaultTestDevices.PHONE.spec, "SandboxFiles") {
            FilesScreen(sampleFilesState())
        }
    }

    @Test
    fun givenSavedFiles_whenFontScaleIsDoubled_thenMatchesGolden() {
        composeRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "SandboxFiles", fontScale = 2f) {
            FilesScreen(sampleFilesState())
        }
    }

    @Test
    fun givenSelectedFiles_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "SandboxFilesSelecting") {
            FilesScreen(
                sampleFilesState().copy(
                    selected = setOf("Pictures/weekend_trip.jpg", "Download/receipt_2026.pdf"),
                ),
            )
        }
    }

    @Test
    fun givenEmptyStorage_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "SandboxFilesEmpty") {
            FilesScreen(sampleFilesState().copy(files = emptyList(), totalBytes = 0))
        }
    }

    @Test
    fun givenLockedStorage_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "SandboxFilesLocked") {
            FilesScreen(
                sampleFilesState().copy(
                    files = emptyList(),
                    totalBytes = 0,
                    failure = LoadFailure.Operation.STORAGE_LOCKED,
                ),
            )
        }
    }

    @Test
    fun givenTruncatedAndOmittedStorage_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "SandboxFilesNotices") {
            FilesScreen(sampleFilesState().copy(truncated = true, omitted = 2))
        }
    }

    @Test
    fun givenReleasedAppsWithStorage_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "ReleasedStorage") {
            ReleasedScreen()
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenReleasedAppsWithStorage_whenShownInChinese_thenMatchesGolden() {
        composeRule.captureForDevice("phone_zh", DefaultTestDevices.PHONE.spec, "ReleasedStorage") {
            ReleasedScreen()
        }
    }

    @Test
    fun givenIsolatedAppWithSavedFiles_whenReleaseConfirmed_thenMatchesGolden() {
        composeRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAppReleaseWithFiles") {
            BigBrotherTheme {
                val app = SandboxedApp(
                    uid = DemoApp.CHAT.uid,
                    packageName = DemoApp.CHAT.packageName,
                    enabled = true,
                    created = 1_763_390_000L,
                    settings = emptyMap(),
                    items = SandboxItem.entries.associateWith { it.default },
                )
                JailAppScreen(
                    state = JailAppUiState(
                        packageName = app.packageName,
                        app = app,
                        info = DemoApp.CHAT.appInfo(locale()),
                        requested = emptySet(),
                        storage = AppStorageSummaryState.Ready(fileCount = 4, totalBytes = 8_912_896L),
                        releasePrompt = ReleasePrompt.WithFiles(fileCount = 4, totalBytes = 8_912_896L),
                        loading = false,
                    ),
                    showBack = true,
                    onBack = {},
                    onRefresh = {},
                    onOpenRecords = { _, _ -> },
                    onRelease = {},
                    onSetOn = { _, _ -> },
                    onChoose = { _, _ -> },
                    onReset = {},
                    onErrorDismiss = {},
                    onAllowNetwork = {},
                    onSetRecording = {},
                    onOpenNetwork = { _, _ -> },
                )
            }
        }
    }

    @Test
    fun givenSettingsWithReleasedStorage_whenShown_thenMatchesGolden() {
        composeRule.captureForDevice("phone_whole", WHOLE_PAGE, "JailSettingsReleasedStorage") {
            BigBrotherTheme {
                JailSettingsScreen(
                    state = JailSettingsUiState(
                        global = SandboxItem.entries.associateWith { it.default },
                        isolated = 2,
                        releasedStorageApps = 2,
                        releasedStorageFiles = 7,
                        releasedStorageBytes = 15_728_640L,
                    ),
                    showBack = true,
                    onBack = {},
                    onRefresh = {},
                    onSetOn = { _, _ -> },
                    onChoose = { _, _ -> },
                    onSetAutoIsolate = {},
                    onReleaseAll = {},
                    onErrorDismiss = {},
                    onAllowNetwork = {},
                )
            }
        }
    }

    @Composable
    private fun FilesScreen(state: SandboxFilesUiState) {
        BigBrotherTheme {
            SandboxFilesScreen(state = state, actions = SandboxFilesActions())
        }
    }

    @Composable
    private fun ReleasedScreen() {
        BigBrotherTheme {
            ReleasedStorageScreen(
                state = ReleasedStorageUiState(
                    apps = listOf(
                        ReleasedStorageApp(
                            storage = SandboxAppStorage(
                                uid = DemoApp.CHAT.uid,
                                packageName = DemoApp.CHAT.packageName,
                                enabled = false,
                                fileCount = 5,
                                totalBytes = 12_582_912L,
                            ),
                            info = DemoApp.CHAT.appInfo(locale()),
                            otherUser = null,
                        ),
                        ReleasedStorageApp(
                            storage = SandboxAppStorage(
                                uid = DemoApp.PHOTO_EDITOR.uid,
                                packageName = DemoApp.PHOTO_EDITOR.packageName,
                                enabled = false,
                                fileCount = 2,
                                totalBytes = 3_145_728L,
                            ),
                            info = DemoApp.PHOTO_EDITOR.appInfo(locale()),
                            otherUser = null,
                        ),
                    ),
                    loading = false,
                ),
                onBack = {},
                onRefresh = {},
                onOpenStorage = { _, _, _ -> },
            )
        }
    }

    private fun locale(): Locale = RuntimeEnvironment.getApplication().resources.configuration.locales[0]

    private fun sampleFilesState(): SandboxFilesUiState = SandboxFilesUiState(
        packageName = DemoApp.CHAT.packageName,
        info = DemoApp.CHAT.appInfo(locale()),
        enabled = true,
        files = listOf(
            SandboxFile("Pictures/weekend_trip.jpg", 3_145_728L, clock.at(LocalDateTime.of(2025, 11, 17, 12, 0)), SandboxFileKind.IMAGE),
            SandboxFile("Movies/screen_recording.mp4", 4_718_592L, clock.at(LocalDateTime.of(2025, 11, 17, 11, 20)), SandboxFileKind.VIDEO),
            SandboxFile("Download/receipt_2026.pdf", 819_200L, clock.at(LocalDateTime.of(2025, 11, 16, 13, 0)), SandboxFileKind.DOCUMENT),
            SandboxFile("Music/voice_memo.m4a", 229_376L, clock.at(LocalDateTime.of(2025, 11, 15, 10, 0)), SandboxFileKind.AUDIO),
        ),
        totalBytes = 8_912_896L,
        loading = false,
    )

    private companion object {
        const val WHOLE_PAGE = "spec:shape=Normal,width=412,height=2600,unit=dp,dpi=480"
    }
}
