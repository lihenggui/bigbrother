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

package li.mercury.bigbrother.feature.overview.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import li.mercury.bigbrother.core.data.repository.ModuleUpdate
import li.mercury.bigbrother.core.domain.AppRecords
import li.mercury.bigbrother.core.domain.AppVisibility
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.RecordingPause
import li.mercury.bigbrother.core.model.RestartReason
import li.mercury.bigbrother.core.model.ScopeEntry
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.SearchScaffold
import li.mercury.bigbrother.core.screenshottesting.StoreScreenshotType
import li.mercury.bigbrother.core.screenshottesting.assertSamplesCover
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.captureStoreScreenshot
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.testing.data.sampleScopes
import li.mercury.bigbrother.core.ui.personalDataObtained
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class OverviewScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenDemoRecords_whenShownInEnglish_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "1_overview") { Overview() }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenDemoRecords_whenShownInChinese_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "1_overview") { Overview() }
    }

    @Test
    fun givenUnselectedScopes_whenShown_thenOfferSetupAboveRecords() {
        composeTestRule.captureMultiDevice("OverviewScopeReminder") {
            Overview { it.copy(scopeReminder = sampleScopes()) }
        }
    }

    @Test
    fun givenAnUpdate_whenTheDeviceHasNotRestarted_thenTheReminderSaysOnlyThat() {
        val entry = ScopeEntry(HookTarget.SYSTEM, "system", HookScope.SELECTED, restart = RestartReason.UPDATE)
        capturePhone("OverviewRestartReminder") {
            Overview { it.copy(scopeReminder = HookScopes(listOf(entry), connected = true)) }
        }
    }

    @Test
    fun givenRecordingStoppedAndMissingScopes_whenShown_thenSeparateTheTwoNotices() {
        capturePhone("OverviewStoppedWithScopeReminder") {
            Overview { it.copy(recording = false, scopeReminder = sampleScopes()) }
        }
    }

    @Test
    fun givenUnselectedScopes_whenFontScaleIsDoubled_thenKeepBothActionsVisible() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "OverviewScopeReminder", fontScale = 2f) {
            Overview { it.copy(scopeReminder = sampleScopes()) }
        }
    }

    @Test
    fun givenDemoRecords_whenShownOnEachDevice_thenKindsFillColumns() {
        composeTestRule.captureMultiDevice("Overview") { Overview() }
    }

    @Test
    fun givenDemoRecords_whenFontScaleIsDoubled_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "Overview", fontScale = 2f) {
            Overview()
        }
    }

    @Test
    fun givenDemoRecords_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice(
            deviceName = "phone_dark",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "Overview",
            darkMode = true,
        ) {
            Overview()
        }
    }

    @Test
    fun givenNoRecords_whenShownOnEachDevice_thenSaysNothingIsRecorded() {
        composeTestRule.captureMultiDevice("OverviewEmpty") { Overview(empty = true) }
    }

    @Test
    fun givenNoPersonalDataObtained_whenShown_thenSaysSoAboveTheOtherData() {
        capturePhone("OverviewNoPersonalData") {
            Overview { _ ->
                val records = DemoRecords(clock)
                val shown = AppVisibility(showSystemApps = false, ownPackage = "li.mercury.bigbrother").visibleApps(AppRecords(records.apps, records.appInfo)).apps
                overviewState(records, shown.filter { it.personalDataObtained().isEmpty() })
            }
        }
    }

    @Test
    fun givenSystemAppsShown_whenShown_thenCountsThemApart() {
        capturePhone("OverviewSystemApps") {
            Overview { _ ->
                val records = DemoRecords(clock)
                overviewState(records, records.apps)
            }
        }
    }

    @Test
    fun givenOnlySystemAppsObtainedPersonalData_whenShown_thenCountsThem() {
        capturePhone("OverviewOnlySystemApps") {
            Overview { _ ->
                val records = DemoRecords(clock)
                overviewState(records, records.apps.filter { records.appInfo[it.packageName]?.isSystem == true })
            }
        }
    }

    @Test
    fun givenFirstLoadRunning_whenShown_thenShowsLoadingIndicator() {
        capturePhone("OverviewLoading") { Overview { OverviewUiState() } }
    }

    @Test
    fun givenRefreshing_whenShown_thenShowsRefreshIndicatorOverRecords() {
        capturePhone("OverviewRefreshing") { Overview { it.copy(refreshing = true) } }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("OverviewFailure${failure.screenshotName}") { Overview { OverviewUiState(failure = failure) } }
    }

    @Test
    fun givenModuleMissing_whenEachSetupStepShown_thenMatchesGolden() {
        for (setup in MODULE_SETUPS) {
            capturePhone("OverviewModuleSetup${setup.screenshotName}") {
                Overview { OverviewUiState(failure = LoadFailure.ModuleMissing, moduleSetup = setup) }
            }
        }
    }

    @Test
    fun givenModuleStagedInRootManagerAndNothingInPlace_whenShown_thenStillOffersSetup() {
        capturePhone("OverviewModuleSetupPending") {
            Overview { OverviewUiState(failure = LoadFailure.ModuleMissing, modulePendingReboot = true) }
        }
    }

    @Test
    fun givenDaemonStopped_whenShown_thenOffersToStartIt() {
        capturePhone("OverviewStopped") { Overview { it.copy(recording = false) } }
    }

    @Test
    fun givenLowStorage_whenShown_thenWarnsRecordingPaused() {
        capturePhone("OverviewStorageLow") {
            Overview { it.copy(recording = true, recordingPause = RecordingPause.LOW_STORAGE) }
        }
    }

    @Test
    fun givenStorageBusy_whenShown_thenWarnsRecordingPaused() {
        capturePhone("OverviewStorageBusy") {
            Overview { it.copy(recording = true, recordingPause = RecordingPause.STORAGE_BUSY) }
        }
    }

    @Test
    fun givenDaemonStarting_whenShown_thenShowsProgress() {
        capturePhone("OverviewStoppedStarting") { Overview { it.copy(recording = false, daemonStarting = true) } }
    }

    @Test
    fun givenEachStartFailure_whenShown_thenSaysWhy() {
        for ((name, failure) in START_FAILURES) {
            capturePhone("OverviewStopped$name") {
                Overview { it.copy(recording = false, daemonStartError = failure) }
            }
        }
    }

    @Test
    fun givenUpdateWaitingForRestart_whenShown_thenAsksForRestart() {
        capturePhone("OverviewPendingReboot") { Overview { it.copy(modulePendingReboot = true, recording = false) } }
    }

    @Test
    fun givenEachModuleUpdateStep_whenShown_thenMatchesGolden() {
        for ((name, update) in MODULE_UPDATES) {
            capturePhone("OverviewModuleUpdate$name") { Overview { it.copy(moduleUpdate = update) } }
        }
    }

    @Test
    fun givenModuleSetupCases_whenChecked_thenEveryStepHasOne() {
        assertSamplesCover(ModuleSetup::class.java, MODULE_SETUPS)
    }

    @Test
    fun givenModuleUpdateCases_whenChecked_thenEveryStepHasOne() {
        // Idle is the overview without a card, as in every other case.
        assertSamplesCover(ModuleUpdate::class.java, MODULE_UPDATES.values, excluded = setOf(ModuleUpdate.Idle::class.java))
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** The overview of the demo records, or of none, with the search bar it has in the app. */
    @Composable
    private fun Overview(empty: Boolean = false) {
        Overview { state -> if (empty) overviewState(DemoRecords(clock), emptyList()) else state }
    }

    /** The overview in the state [state] makes of the demo records' overview, with the app's search bar. */
    @Composable
    private fun Overview(state: (OverviewUiState) -> OverviewUiState) {
        val records = remember { DemoRecords(clock) }
        val shown = remember(records) {
            AppVisibility(showSystemApps = false, ownPackage = "li.mercury.bigbrother").visibleApps(AppRecords(records.apps, records.appInfo)).apps
        }
        SearchScaffold {
            OverviewScreen(
                state = remember(records) { state(overviewState(records, shown)) },
                onRange = {},
                onRefresh = {},
                onOpenKind = {},
                onOpenApps = {},
                onOpenJail = {},
                onInstallModule = {},
                onUpdateModule = {},
                onStartDaemon = {},
            )
        }
    }

    private fun overviewState(records: DemoRecords, apps: List<AppSummary>) = OverviewUiState(
        range = TimeRange.DAY,
        summary = overviewOf(apps, records.appInfo),
        appInfo = records.appInfo,
        recording = true,
    )

    private companion object {
        val MODULE_SETUPS = listOf(
            ModuleSetup.Idle,
            ModuleSetup.Installing,
            ModuleSetup.Failed(LoadFailure.Operation.KERNEL_UNSUPPORTED),
        )

        val START_FAILURES = mapOf(
            "ModuleDisabled" to LoadFailure.Operation.MODULE_DISABLED,
            "NotReporting" to LoadFailure.Operation.DAEMON_NOT_REPORTING,
            "Failed" to LoadFailure.Operation.DAEMON_START_FAILED,
        )

        val MODULE_UPDATES = mapOf(
            "Updating" to ModuleUpdate.Updating,
            "Disabled" to ModuleUpdate.Failed(LoadFailure.Operation.MODULE_DISABLED),
            "NotReporting" to ModuleUpdate.Failed(LoadFailure.Operation.DAEMON_NOT_REPORTING),
            "Failed" to ModuleUpdate.Failed(LoadFailure.Operation.KERNEL_UNSUPPORTED),
        )
    }
}
