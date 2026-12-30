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

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.SearchScaffold
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.LocalWallClock
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class JailPresetsScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenBalancedPresetAndAutoIsolate_whenGlobalSettingsShown_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailSettingsBalanced") {
            BalancedSettings()
        }
    }

    @Test
    fun givenNewlyAutoIsolatedApps_whenJailShown_thenGroupsThemAtTop() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailNewlyIsolated") {
            NewlyIsolatedJail()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenNewlyAutoIsolatedAppNear24hExpiry_whenClockAdvances_thenMovesToIsolatedSection() {
        var currentSeconds = 1_700_100_000L
        val mutableClock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = Instant.ofEpochSecond(currentSeconds)
        }
        val autoAt = currentSeconds - NEWLY_ISOLATED_WINDOW_SECONDS + 30L
        val balanced = SandboxItem.entries.associateWith { it.default } + GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        val app = IsolatedApp(
            app = SandboxedApp(
                uid = DemoApp.CHAT.uid,
                packageName = DemoApp.CHAT.packageName,
                enabled = true,
                created = autoAt,
                settings = emptyMap(),
                items = balanced,
                autoIsolatedAt = autoAt,
            ),
            info = DemoApp.CHAT.appInfo(Locale.US),
        )
        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalWallClock provides mutableClock) {
                    SearchScaffold {
                        JailScreen(
                            state = JailUiState(apps = listOf(app), global = balanced, autoIsolate = true, status = FULL_STATUS),
                            selectedUid = null,
                            settingsSelected = false,
                            onRefresh = {},
                            onOpenApp = {},
                            onOpenSettings = {},
                            onAdd = {},
                            onUndo = {},
                            onMessageDismiss = {},
                        )
                    }
                }
            }
        }
        composeTestRule.mainClock.advanceTimeBy(1_000)
        composeTestRule.onNodeWithText("Newly isolated").assertIsDisplayed()

        currentSeconds += 60
        composeTestRule.mainClock.advanceTimeBy(60_000)
        composeTestRule.mainClock.advanceTimeBy(1_000)
        composeTestRule.onNodeWithText("Newly isolated").assertDoesNotExist()
        composeTestRule.onNodeWithText("Isolated apps").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenIdleJailScreen_whenNewAutoIsolatedAppArrivesLater_thenRefreshesClockAndShowsNewlyIsolated() {
        var currentSeconds = 1_700_100_000L
        val mutableClock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = Instant.ofEpochSecond(currentSeconds)
        }
        val balanced = SandboxItem.entries.associateWith { it.default } + GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        var apps by mutableStateOf(emptyList<IsolatedApp>())
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalWallClock provides mutableClock) {
                    SearchScaffold {
                        JailScreen(
                            state = JailUiState(apps = apps, global = balanced, autoIsolate = true, status = FULL_STATUS),
                            selectedUid = null,
                            settingsSelected = false,
                            onRefresh = {},
                            onOpenApp = {},
                            onOpenSettings = {},
                            onAdd = {},
                            onUndo = {},
                            onMessageDismiss = {},
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("Newly isolated").assertDoesNotExist()

        // 10 minutes pass while idle (> 5-minute future-skew tolerance), then a new app arrives.
        currentSeconds += 600L
        apps = listOf(
            IsolatedApp(
                app = SandboxedApp(
                    uid = DemoApp.CHAT.uid,
                    packageName = DemoApp.CHAT.packageName,
                    enabled = true,
                    created = currentSeconds - 5L,
                    settings = emptyMap(),
                    items = balanced,
                    autoIsolatedAt = currentSeconds - 5L,
                ),
                info = DemoApp.CHAT.appInfo(Locale.US),
            ),
        )
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Newly isolated").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenCustomSelectedPhotosOnly_whenJailRowRendered_thenSummaryNamesSelectedPhotos() {
        val strict = SandboxItem.entries.associateWith { it.default }
        val customSelected = strict + (SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS)
        val app = IsolatedApp(
            app = SandboxedApp(
                uid = DemoApp.CHAT.uid,
                packageName = DemoApp.CHAT.packageName,
                enabled = true,
                created = 1_700_000_000L,
                settings = mapOf(SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS),
                items = customSelected,
            ),
            info = DemoApp.CHAT.appInfo(Locale.US),
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                SearchScaffold {
                    JailScreen(
                        state = JailUiState(apps = listOf(app), global = strict, status = FULL_STATUS),
                        selectedUid = null,
                        settingsSelected = false,
                        onRefresh = {},
                        onOpenApp = {},
                        onOpenSettings = {},
                        onAdd = {},
                        onUndo = {},
                        onMessageDismiss = {},
                    )
                }
            }
        }
        composeTestRule.onNodeWithText("Selected photos and videos").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenCustomPhotosOnly_whenJailRowRendered_thenSummaryNamesPhotos() {
        val strict = SandboxItem.entries.associateWith { it.default }
        val customPhotos = strict + (SandboxItem.STORAGE to SandboxMode.PHOTOS)
        val app = IsolatedApp(
            app = SandboxedApp(
                uid = DemoApp.CHAT.uid,
                packageName = DemoApp.CHAT.packageName,
                enabled = true,
                created = 1_700_000_000L,
                settings = mapOf(SandboxItem.STORAGE to SandboxMode.PHOTOS),
                items = customPhotos,
            ),
            info = DemoApp.CHAT.appInfo(Locale.US),
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                SearchScaffold {
                    JailScreen(
                        state = JailUiState(apps = listOf(app), global = strict, status = FULL_STATUS),
                        selectedUid = null,
                        settingsSelected = false,
                        onRefresh = {},
                        onOpenApp = {},
                        onOpenSettings = {},
                        onAdd = {},
                        onUndo = {},
                        onMessageDismiss = {},
                    )
                }
            }
        }
        composeTestRule.onNodeWithText("Allow photos and videos").assertIsDisplayed()
    }

    @androidx.compose.runtime.Composable
    private fun BalancedSettings() {
        val balanced = SandboxItem.entries.associateWith { it.default } + GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        JailSettingsScreen(
            state = JailSettingsUiState(
                global = balanced,
                autoIsolate = true,
                status = FULL_STATUS,
                isolated = 3,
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

    @androidx.compose.runtime.Composable
    private fun NewlyIsolatedJail() {
        val locale = demoLocale()
        val now = clock.shownClock.instant().epochSecond
        val balanced = SandboxItem.entries.associateWith { it.default } + GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        val apps = listOf(
            IsolatedApp(
                app = SandboxedApp(
                    uid = DemoApp.CHAT.uid,
                    packageName = DemoApp.CHAT.packageName,
                    enabled = true,
                    created = now - 600,
                    settings = emptyMap(),
                    items = balanced,
                    autoIsolatedAt = now - 600,
                ),
                info = DemoApp.CHAT.appInfo(locale),
            ),
            IsolatedApp(
                app = SandboxedApp(
                    uid = DemoApp.SHOPPING.uid,
                    packageName = DemoApp.SHOPPING.packageName,
                    enabled = true,
                    created = now - 7_200,
                    settings = emptyMap(),
                    items = balanced,
                    autoIsolatedAt = now - 7_200,
                ),
                info = DemoApp.SHOPPING.appInfo(locale),
            ),
            IsolatedApp(
                app = SandboxedApp(
                    uid = DemoApp.WEATHER.uid,
                    packageName = DemoApp.WEATHER.packageName,
                    enabled = true,
                    created = now - 3 * 24 * 3600,
                    settings = mapOf(SandboxItem.LOCATION to SandboxMode.COARSE),
                    items = balanced + (SandboxItem.LOCATION to SandboxMode.COARSE),
                ),
                info = DemoApp.WEATHER.appInfo(locale),
            ),
        ).sortedByName { it.name }
        CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
            SearchScaffold {
                JailScreen(
                    state = JailUiState(
                        apps = apps,
                        global = balanced,
                        autoIsolate = true,
                        status = FULL_STATUS,
                    ),
                    selectedUid = null,
                    settingsSelected = false,
                    onRefresh = {},
                    onOpenApp = {},
                    onOpenSettings = {},
                    onAdd = {},
                    onUndo = {},
                    onMessageDismiss = {},
                )
            }
        }
    }

    private fun demoLocale(): Locale = RuntimeEnvironment.getApplication().resources.configuration.locales[0]

    private companion object {
        val FULL_STATUS = SandboxStatus(
            gate = true,
            appOps = true,
            androidIdHook = true,
            appListHook = true,
            uriGrantsHook = true,
            adIdHook = true,
            permissionsHook = true,
            hookHealth = setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.ACCESSIBILITY_HOOK, SandboxPart.APP_NAMES_HOOK).associateWith { SandboxHookState.WORKING },
        )
    }
}
