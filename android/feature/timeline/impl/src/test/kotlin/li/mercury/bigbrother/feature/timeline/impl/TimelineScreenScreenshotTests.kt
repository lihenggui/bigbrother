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

package li.mercury.bigbrother.feature.timeline.impl

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.domain.AppVisibility
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.SearchScaffold
import li.mercury.bigbrother.core.screenshottesting.StoreScreenshotType
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.captureStoreScreenshot
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TimelineScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenDayOfRecords_whenShownInEnglish_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "3_timeline") { Timeline() }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenDayOfRecords_whenShownInChinese_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "3_timeline") { Timeline() }
    }

    @Test
    fun givenDayOfRecords_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice(
            deviceName = "phone_dark",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "Timeline",
            darkMode = true,
        ) {
            Timeline()
        }
    }

    @Test
    fun givenDayOfRecords_whenShownOnEachDevice_thenMatchesGolden() {
        composeTestRule.captureMultiDevice("Timeline") { Timeline() }
    }

    @Test
    fun givenFirstPageLoading_whenShown_thenShowsLoadingIndicator() {
        capturePhone("TimelineLoading") { Timeline { TimelineUiState() } }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("TimelineFailure${failure.screenshotName}") { Timeline { TimelineUiState(failure = failure) } }
    }

    @Test
    fun givenNoRecords_whenShown_thenSaysNothingIsRecorded() {
        capturePhone("TimelineEmpty") { Timeline { it.copy(entries = emptyList()) } }
    }

    @Test
    fun givenRefreshing_whenShown_thenShowsRefreshIndicatorOverRecords() {
        capturePhone("TimelineRefreshing") { Timeline { it.copy(refreshing = true) } }
    }

    @Test
    fun givenOlderPageLoading_whenShown_thenShowsLoadingIndicatorAtEnd() {
        capturePhone("TimelineLoadingMore") { Timeline { it.firstPage().copy(loadingMore = true) } }
    }

    @Test
    fun givenOlderPageFailed_whenShown_thenOffersToRetryAtEnd() {
        capturePhone("TimelineLoadMoreFailed") { Timeline { it.firstPage().copy(loadMoreFailure = LoadFailure.Operation.COMMAND_FAILED) } }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenOneKindOfRecordInARun_whenShown_thenNamesItWithoutCountingCalls() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "TimelineOneKind",
            beforeCapture = {
                composeTestRule.onNodeWithText("Android ID").assertExists()
                composeTestRule.onNodeWithText("MAC address · Denied").assertExists()
            },
        ) {
            Timeline(filter = TimelineFilter(TimelineData.All)) { state ->
                // The flashlight's first Android ID request, in the morning, and its refused MAC address read, after 2 PM.
                val entries = state.entries.orEmpty()
                state.copy(entries = listOf(entries.first { it.topic == "mac_address" }, entries.last { it.topic == "android_id" }))
            }
        }
    }

    @Test
    fun givenAllData_whenShown_thenOffersTheRecordsOfLookups() {
        capturePhone("TimelineAllData") { Timeline(filter = TimelineFilter(TimelineData.All, includeLookups = true)) }
    }

    @Test
    fun givenDayOfRecords_whenFontScaleIsDoubled_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "Timeline", fontScale = 2f) { Timeline() }
    }

    @Test
    fun givenSystemAppsShown_whenShown_thenListsThemToo() {
        capturePhone("TimelineSystemApps") { Timeline(showSystemApps = true) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenPagesOfHiddenRecords_whenShown_thenStopsLoadingUntilAsked() {
        var pages by mutableIntStateOf(0)
        composeTestRule.setContent {
            BigBrotherTheme {
                TimelineScreen(
                    presentation = TimelineUiState(entries = emptyList(), nextBefore = 1_000_000L - pages).present(TimelineFilter(), ZoneId.systemDefault()),
                    onData = {},
                    onIncludeLookups = {},
                    selectedUid = null,
                    onRefresh = {},
                    onLoadMore = { pages++ },
                    onOpenRow = { _, _ -> },
                )
            }
        }
        composeTestRule.waitForIdle()
        val loaded = pages
        assertTrue(loaded in 1..20)

        composeTestRule.onNodeWithText("Load earlier records").performClick()
        composeTestRule.waitForIdle()
        assertEquals(2 * loaded, pages)
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** The first hours of the records, as a page with older ones still to load. */
    private fun TimelineUiState.firstPage(): TimelineUiState {
        val page = entries.orEmpty().take(FIRST_PAGE)
        return copy(entries = page, nextBefore = page.last().hourStart)
    }

    /** Today's demo records by the hour in the state [state] makes of them, with the search bar the timeline has in the app. */
    @Composable
    private fun Timeline(showSystemApps: Boolean = false, filter: TimelineFilter = TimelineFilter(), state: (TimelineUiState) -> TimelineUiState = { it }) {
        val records = remember { DemoRecords(clock) }
        val page = state(TimelineUiState(entries = records.timeline, appInfo = records.appInfo))
        val visibility = AppVisibility(showSystemApps, ownPackage = "li.mercury.bigbrother")
        SearchScaffold {
            val uiState = page.copy(entries = page.entries?.let { visibility.visibleEntries(it, page.appInfo) })
            TimelineScreen(
                presentation = uiState.present(filter, ZoneId.systemDefault()),
                onData = {},
                onIncludeLookups = {},
                selectedUid = null,
                onRefresh = {},
                onLoadMore = {},
                onOpenRow = { _, _ -> },
            )
        }
    }

    private companion object {
        /** Entries few enough for the end of the list to show on a phone. */
        const val FIRST_PAGE = 4
    }
}
