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

package li.mercury.bigbrother.feature.applist.impl

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.domain.AppRecords
import li.mercury.bigbrother.core.domain.AppVisibility
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailures
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.SearchScaffold
import li.mercury.bigbrother.core.screenshottesting.assertSamplesCover
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.ui.AppListItem
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.appDisplayName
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
class AppListScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenDemoRecords_whenShownOnEachDevice_thenGroupedByWhatTheyObtained() {
        composeTestRule.captureMultiDevice("AppList") { AppList() }
    }

    @Test
    fun givenDemoRecords_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "AppList", darkMode = true) { AppList() }
    }

    @Test
    fun givenSystemAppsShown_whenShown_thenListsThemToo() {
        capturePhone("AppListSystemApps") { AppList(showSystemApps = true) }
    }

    @Test
    fun givenAnotherOrder_whenShown_thenSaysWhatEachAppObtainedOrWasKeptFrom() {
        capturePhone("AppListRecent") { AppList(showSystemApps = true, filter = AppListFilter(SortOrder.RECENT)) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenOneKindOfData_whenShown_thenSaysWhatEachAppGotOfIt() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppListOneKind",
            beforeCapture = { composeTestRule.onNodeWithText("Clipboard · Isolated").assertExists() },
        ) {
            AppList(filter = AppListFilter(category = DataCategory.PERSONAL_INFO))
        }
    }

    @Test
    fun givenFoldedGroups_whenTapped_thenTheirAppsAreListedInPlace() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppListExpanded",
            beforeCapture = {
                composeTestRule.onNodeWithText("Device fingerprint and environment detection").performScrollTo().performClick()
                composeTestRule.onNodeWithText("Tracking and profiling").performClick()
            },
        ) { AppList(showSystemApps = true) { state -> state.copy(apps = withoutPersonalData(state.apps.orEmpty())) } }
    }

    @Test
    fun givenDemoRecords_whenFontScaleIsDoubled_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "AppList", fontScale = 2f) { AppList(showSystemApps = true) }
    }

    @Test
    fun givenRecordsOnlyOfSystemApps_whenShown_thenOffersToShowThem() {
        capturePhone("AppListOnlySystemApps") {
            AppList { it.copy(apps = emptyList(), hiddenApps = 1) }
        }
    }

    @Test
    fun givenNoRecords_whenShown_thenSaysNothingIsRecorded() {
        capturePhone("AppListEmpty") { AppList { it.copy(apps = emptyList(), hiddenApps = 0) } }
    }

    @Test
    fun givenFirstLoadRunning_whenShown_thenShowsLoadingIndicator() {
        capturePhone("AppListLoading") { AppList { AppListUiState() } }
    }

    @Test
    fun givenRefreshing_whenShown_thenShowsRefreshIndicatorOverList() {
        capturePhone("AppListRefreshing") { AppList { it.copy(refreshing = true) } }
    }

    @Test
    fun givenEachLoadFailure_whenShown_thenSaysWhy() {
        // The other screens show the same message, and are captured with DemoLoadFailure only.
        for (failure in DemoLoadFailures) {
            capturePhone("AppListFailure${failure.screenshotName}") { AppList { AppListUiState(failure = failure) } }
        }
    }

    @Test
    fun givenSummaryTooLongForTheRow_whenShortened_thenScreenReadersGetTheFullestForm() {
        val fullest = "Files and media, Location and 2 more"
        composeTestRule.setContent {
            val records = remember { DemoRecords(clock) }
            BigBrotherTheme {
                Box(Modifier.width(240.dp)) {
                    AppListItem(records.apps.first(), null, listOf(fullest, "Files and media and 3 more"), trailing = null, index = 0, count = 1, onClick = {})
                }
            }
        }
        composeTestRule.onNodeWithText(fullest, useUnmergedTree = true).assertExists()
    }

    @Test
    fun givenLoadFailureCases_whenChecked_thenEveryKindHasOne() {
        assertSamplesCover(LoadFailure::class.java, DemoLoadFailures)
    }

    /** Apps for each group that obtained no personal data: isolated, folded ones and processes of unknown apps. */
    private fun withoutPersonalData(apps: List<AppSummary>): List<AppSummary> {
        val nothing = apps.map {
            it.copy(topics = emptyList(), obtained = emptyList(), withheld = emptyList(), filesRead = 0, filesFound = 0, filesWithheld = 0, collectionsRead = 0, collectionsWithheld = 0)
        }
        return nothing.mapIndexed { index, app ->
            when (index) {
                0 -> app.copy(topics = listOf("clipboard", "location"), withheld = listOf("clipboard", "location"))
                1, 2 -> app.copy(topics = listOf("android_id", "running_apps"), obtained = listOf("android_id", "running_apps"))
                3, 4, 5 -> app.copy(topics = listOf("battery"), obtained = listOf("battery"))
                else -> app
            }
        } + List(3) { nothing.first().copy(uid = FIRST_ISOLATED_UID + it, packageName = "") }
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** The list of the demo apps in the state [state] makes of it, with the search bar it has in the app. */
    @Composable
    private fun AppList(showSystemApps: Boolean = false, filter: AppListFilter = AppListFilter(), state: (AppListUiState) -> AppListUiState = { it }) {
        val records = remember { DemoRecords(clock) }
        val shown = remember(records, showSystemApps) {
            AppVisibility(showSystemApps, ownPackage = "li.mercury.bigbrother").visibleApps(AppRecords(records.apps, records.appInfo))
        }
        SearchScaffold {
            val uiState = state(AppListUiState(apps = shown.apps, appInfo = records.appInfo, hiddenApps = shown.hiddenCount, showSystemApps = showSystemApps))
            val resources = LocalResources.current
            AppListScreen(
                presentation = uiState.present(filter) { app, info -> appDisplayName(app, info, resources) },
                onSort = {},
                onCategory = {},
                selectedUid = null,
                onRange = {},
                onRefresh = {},
                onOpen = { _, _, _ -> },
                onShowSystemApps = {},
            )
        }
    }

    private companion object {
        const val FIRST_ISOLATED_UID = 99_001
    }
}
