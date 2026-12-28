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

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.AppTimelinePage
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.model.TimelineGranularity
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestFileAccessRepository
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.isolateLtr
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppRecordsScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenRecordsOfADay_whenShownOnEachDevice_thenMatchesGolden() {
        composeTestRule.captureMultiDevice("AppRecords") { RecordsPage() }
    }

    @Test
    fun givenRecordsOfADay_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "AppRecords", darkMode = true) { RecordsPage() }
    }

    @Test
    fun givenPageJustOpened_whenShown_thenShowsLoadingIndicator() {
        capturePhone("AppRecordsLoading") { RecordsPage { it.copy(timeline = AppRecordsTimeline()) } }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("AppRecordsFailure${failure.screenshotName}") {
            RecordsPage { it.copy(timeline = AppRecordsTimeline(failure = failure, loadedRange = TimeRange.DAY)) }
        }
    }

    @Test
    fun givenNoRecordsInRange_whenShown_thenSaysNothingIsRecorded() {
        capturePhone("AppRecordsEmpty") {
            RecordsPage { it.copy(timeline = AppRecordsTimeline(entries = emptyList(), loadedRange = TimeRange.DAY)) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenTimelineBarFocused_whenShown_thenHighlightsBarAndClearsOnViewAll() {
        var cleared = false
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppRecordsFocused",
            beforeCapture = {
                composeTestRule.onNodeWithContentDescription("View all").assertIsDisplayed()
                composeTestRule.onNodeWithContentDescription("View all").performSemanticsAction(SemanticsActions.OnClick)
                assertEquals(true, cleared)
            },
        ) {
            RecordsPage(onSelectWindow = { if (it == null) cleared = true }) { state ->
                val focusedHour = state.timeline.activity?.firstOrNull { it.denied > 0L }?.hourStart
                    ?: state.timeline.activity?.last()?.hourStart
                    ?: 0L
                val focusedWindow = TimeWindow(focusedHour, focusedHour + 3_600L)
                val focusedEntries = state.timeline.entries.orEmpty().filter { it.lastSeen in focusedWindow.since until focusedWindow.until }
                state.copy(
                    timeline = state.timeline.copy(
                        entries = focusedEntries,
                        focusedWindow = focusedWindow,
                    ),
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenTimelineWeekRange_whenShown_thenDisplaysDailyActivityChart() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppRecordsWeek",
            beforeCapture = {
                composeTestRule.onNodeWithText("Daily activity").assertIsDisplayed()
            },
        ) {
            RecordsPage { state ->
                // Fixed calendar week with entries, bounds and activity derived from the same shifted events.
                val startDay = LocalDateTime.of(2026, 11, 9, 0, 0)
                val since = clock.at(startDay)
                val until = clock.at(startDay.plusDays(7))
                val shift = clock.at(startDay.plusDays(6)) - clock.todayAt(0, 0)
                val lastDayEntries = state.timeline.entries.orEmpty().map { e ->
                    e.copy(firstSeen = e.firstSeen + shift, lastSeen = e.lastSeen + shift)
                }
                val lastDayBuckets = state.timeline.activity.orEmpty().map { b ->
                    b.copy(hourStart = b.hourStart + shift)
                }
                val earlierEntries = (5 downTo 0).map { offset ->
                    val ts = clock.at(startDay.plusDays(offset.toLong()).withHour(12))
                    AppTimelineEntry(
                        id = "w:earlier:$offset",
                        granularity = TimelineGranularity.HOUR,
                        hourStart = ts,
                        firstSeen = ts,
                        lastSeen = ts,
                        category = Category.SERVICE,
                        topic = "location",
                        paths = 1L,
                        filesRead = 0L,
                        allowed = (6 + offset).toLong(),
                        denied = if (offset % 2 == 0) 2L else 0L,
                        modes = 512,
                        items = null,
                        folder = null,
                        samplePath = null,
                    )
                }
                val earlierDays = earlierEntries.reversed().map { e ->
                    TimelineActivityBucket(e.hourStart!!, allowed = e.allowed, denied = e.denied)
                }
                val weekEntries = lastDayEntries + earlierEntries
                val weekBuckets = earlierDays + lastDayBuckets
                state.copy(
                    range = TimeRange.WEEK,
                    timeline = state.timeline.copy(
                        entries = weekEntries,
                        activity = weekBuckets,
                        rangeSince = since,
                        rangeUntil = until,
                        loadedRange = TimeRange.WEEK,
                    ),
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h1200dp")
    fun givenPersonalQueryWriteLargeCountsAndMixedOutcomes_whenShown_thenFormatsAccurately() {
        val now = clock.todayAt(14, 30)
        val entries = listOf(
            // Personal query without attributable item count -> must say Queried, never Read.
            AppTimelineEntry(
                id = "b:q0",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now,
                lastSeen = now,
                category = Category.PERSONAL,
                topic = "contacts",
                paths = 1L,
                filesRead = 0L,
                allowed = 1L,
                denied = 0L,
                modes = 64,
                items = null,
                folder = null,
                samplePath = null,
            ),
            // Personal write -> must say Modified, never Read.
            AppTimelineEntry(
                id = "b:w1",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 10,
                lastSeen = now - 10,
                category = Category.PERSONAL,
                topic = "calendar",
                paths = 1L,
                filesRead = 0L,
                allowed = 2L,
                denied = 0L,
                modes = 2,
                items = null,
                folder = null,
                samplePath = null,
            ),
            // Provider query with singular 1 entry and >Int.MAX_VALUE count -> no clamping and singular grammar.
            AppTimelineEntry(
                id = "b:big",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 20,
                lastSeen = now - 20,
                category = Category.PROVIDER,
                topic = null,
                paths = 1L,
                filesRead = 0L,
                allowed = 2_147_483_648L,
                denied = 0L,
                modes = 64,
                items = 1L,
                folder = null,
                samplePath = "content://media/external/images/media",
            ),
            // Storage read + denied mixed outcome -> must keep denied count.
            AppTimelineEntry(
                id = "b:mix",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 30,
                lastSeen = now - 30,
                category = Category.STORAGE,
                topic = null,
                paths = 2L,
                filesRead = 1L,
                allowed = 1L,
                denied = 5L,
                modes = 1,
                items = null,
                folder = "DCIM",
                samplePath = "/storage/emulated/0/DCIM/a.jpg",
            ),
            // Denied-only recognized sensor -> must say Denied, not 0-use sensor name.
            AppTimelineEntry(
                id = "b:sens",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 40,
                lastSeen = now - 40,
                category = Category.SERVICE,
                topic = "sensors",
                paths = 1L,
                filesRead = 0L,
                allowed = 0L,
                denied = 3L,
                modes = 512,
                items = null,
                folder = null,
                samplePath = null,
                subjects = listOf(SubjectCount("binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer", 0L, 3L)),
            ),
            // Combined query + write burst -> must stay neutral ("Used 2 times"), never falsely "Queried".
            AppTimelineEntry(
                id = "b:combo",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 50,
                lastSeen = now - 50,
                category = Category.PERSONAL,
                topic = "messages",
                paths = 1L,
                filesRead = 0L,
                allowed = 2L,
                denied = 0L,
                modes = 64 or 2,
                items = null,
                folder = null,
                samplePath = null,
            ),
            // Write-only storage open -> must say Opened 1 file, never Read 1 file.
            AppTimelineEntry(
                id = "b:wfile",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 60,
                lastSeen = now - 60,
                category = Category.STORAGE,
                topic = null,
                paths = 1L,
                filesRead = 1L,
                allowed = 1L,
                denied = 0L,
                modes = 2,
                items = null,
                folder = "Download",
                samplePath = "/storage/emulated/0/Download/out.txt",
            ),
            // Combined read + write via provider -> stays neutral ("Used 2 times"), never "Modified via provider 2×".
            AppTimelineEntry(
                id = "b:rwprov",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 70,
                lastSeen = now - 70,
                category = Category.PERSONAL,
                topic = "call_log",
                paths = 1L,
                filesRead = 0L,
                allowed = 2L,
                denied = 0L,
                modes = 1 or 2 or 32,
                items = null,
                folder = null,
                samplePath = null,
            ),
            // Clipboard read + denied listener -> must preserve denied count.
            AppTimelineEntry(
                id = "b:clipmix",
                granularity = TimelineGranularity.BURST,
                hourStart = null,
                firstSeen = now - 80,
                lastSeen = now - 80,
                category = Category.SERVICE,
                topic = "clipboard",
                paths = 2L,
                filesRead = 0L,
                allowed = 1L,
                denied = 3L,
                modes = 512,
                items = null,
                folder = null,
                samplePath = null,
                subjects = listOf(
                    SubjectCount("binder:android.content.IClipboard/getPrimaryClip", 1L, 0L),
                    SubjectCount("binder:android.content.IClipboard/addPrimaryClipChangedListener", 0L, 3L),
                ),
            ),
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage { state ->
                    state.copy(
                        timeline = state.timeline.copy(entries = entries, activity = null),
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("Queried 1 time").assertExists()
        composeTestRule.onNodeWithText("Modified 2×").assertExists()
        composeTestRule.onNodeWithText("Queried 2147483648 times · up to 1 entry").assertExists()
        composeTestRule.onNodeWithText("Read 1 file (5 denied) · ${isolateLtr("DCIM")}").assertExists()
        composeTestRule.onNodeWithText(isolateLtr("a.jpg")).assertExists()
        composeTestRule.onNodeWithText("Denied 3 times").assertExists()
        composeTestRule.onNodeWithText("Opened 1 file · ${isolateLtr("Download")}").assertExists()
        composeTestRule.onNodeWithText(isolateLtr("out.txt")).assertExists()
        composeTestRule.onNodeWithText("Read once (3 denied)").assertExists()
        assertEquals(2, composeTestRule.onAllNodes(hasText("Used 2 times")).fetchSemanticsNodes().size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenRtlLayoutWithAsymmetricBars_whenChartTappedAndPickerUsed_thenSelectsSwitchesAndClears() {
        var focused by mutableStateOf<TimeWindow?>(null)
        val start = clock.todayAt(0, 0)
        val asymmetricBuckets = listOf(
            TimelineActivityBucket(start, allowed = 10L, denied = 0L),
            TimelineActivityBucket(start + 2 * 3_600L, allowed = 2L, denied = 1L),
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    RecordsPage(onSelectWindow = { focused = it }) { state ->
                        state.copy(
                            timeline = state.timeline.copy(
                                activity = asymmetricBuckets,
                                rangeSince = start,
                                rangeUntil = start + 24 * 3_600L,
                                focusedWindow = focused,
                            ),
                        )
                    }
                }
            }
        }

        // Physical left edge tap in RTL must still select the earliest (leftmost) bar.
        composeTestRule.onNodeWithContentDescription("Choose a period").performTouchInput {
            click(Offset(x = width * 0.02f, y = height * 0.5f))
        }
        composeTestRule.waitForIdle()
        assertEquals(TimeWindow(start, start + 3_600L), focused)

        // Activating the chart opens the accessible period picker sheet to switch or clear periods.
        composeTestRule.onNodeWithContentDescription("Choose a period").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("2 allowed, 1 denied").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        assertEquals(TimeWindow(start + 2 * 3_600L, start + 3 * 3_600L), focused)

        // Clear button in the focused header restores all periods.
        composeTestRule.onNodeWithContentDescription("View all").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertNull(focused)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 1.5f)
    fun givenCompactLargeFontScreen_whenHourlySummaryEntryScrolledIntoView_thenInlineTimestampAndSummaryAreVisible() {
        val now = clock.todayAt(14, 0)
        val hourlyEntry = AppTimelineEntry(
            id = "h:1",
            granularity = TimelineGranularity.HOUR,
            hourStart = now,
            firstSeen = now,
            lastSeen = now + 3_540L,
            category = Category.SERVICE,
            topic = "location",
            paths = 1L,
            filesRead = 0L,
            allowed = 12L,
            denied = 0L,
            modes = 512,
            items = null,
            folder = null,
            samplePath = null,
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage { state ->
                    state.copy(timeline = state.timeline.copy(entries = listOf(hourlyEntry), activity = null))
                }
            }
        }

        val expectedTime = formatEntryCompactTime(
            composeTestRule.activity,
            hourlyEntry,
            ZoneId.systemDefault(),
        )
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasText("Hourly summary", substring = true))
        composeTestRule.onNodeWithText(expectedTime, useUnmergedTree = true).assertIsDisplayed()
        val node = composeTestRule.onNodeWithText("Hourly summary", substring = true, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val resolved = node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue(
            resolved == true && layouts.isNotEmpty() && !layouts.first().hasVisualOverflow,
            "Hourly summary must not ellipsize (resolved=$resolved, layouts=${layouts.size}, overflow=${layouts.firstOrNull()?.hasVisualOverflow})",
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenFocusedTimelineState_whenViewAllTapped_thenClearsFocusAndRestoresFullEntries() {
        val records = DemoRecords(clock)
        val fullPage = records.appTimeline(DemoApp.WEATHER)
        val focusedHour = fullPage.activity.orEmpty().maxByOrNull { it.allowed + it.denied }!!.hourStart
        val focusedWindow = TimeWindow(focusedHour, focusedHour + 3_600L)
        val focusedEntries = fullPage.entries.filter { it.lastSeen in focusedWindow.since until focusedWindow.until }
        var activeFocus by mutableStateOf<TimeWindow?>(focusedWindow)

        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage(onSelectWindow = { activeFocus = it }) { state ->
                    state.copy(
                        timeline = state.timeline.copy(
                            entries = if (activeFocus != null) focusedEntries else fullPage.entries,
                            focusedWindow = activeFocus,
                        ),
                    )
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("View all").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertNull(activeFocus)
        composeTestRule.onNodeWithContentDescription("View all").assertDoesNotExist()
        val locationNodes = composeTestRule.onAllNodesWithText("Location")
        assertTrue(locationNodes.fetchSemanticsNodes().size >= 2, "Clearing focus should restore full timeline entries")
        locationNodes.onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenTimelineFileAndRecordEntries_whenTapped_thenForwardsObservationMetadata() {
        val tsFile = clock.todayAt(14, 10)
        val tsRecord = clock.todayAt(14, 20)
        val fileEntry = AppTimelineEntry(
            id = "file:1",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = tsFile,
            lastSeen = tsFile,
            category = Category.STORAGE,
            topic = null,
            paths = 1L,
            filesRead = 1L,
            allowed = 1L,
            denied = 0L,
            modes = 1,
            items = null,
            folder = "DCIM/Camera",
            samplePath = "/storage/emulated/0/DCIM/Camera/IMG_1.jpg",
        )
        val recordEntry = AppTimelineEntry(
            id = "rec:1",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = tsRecord,
            lastSeen = tsRecord,
            category = Category.SERVICE,
            topic = "location",
            paths = 1L,
            filesRead = 0L,
            allowed = 2L,
            denied = 0L,
            modes = 512,
            items = null,
            folder = null,
            samplePath = null,
        )
        var capturedFile: List<Any?>? = null
        var capturedRecord: List<Any?>? = null

        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage(
                    onOpenFiles = { location, _, targetPath, targetTimestamp, targetEndTimestamp ->
                        capturedFile = listOf(location, targetPath, targetTimestamp, targetEndTimestamp)
                    },
                    onOpenRecord = { entryId, topic, _, targetTimestamp, targetEndTimestamp ->
                        capturedRecord = listOf(entryId, topic, targetTimestamp, targetEndTimestamp)
                    },
                ) { state ->
                    state.copy(
                        timeline = state.timeline.copy(entries = listOf(recordEntry, fileEntry), activity = null),
                    )
                }
            }
        }

        composeTestRule.onNodeWithText("Location").performClick()
        assertEquals(listOf("rec:1", "location", tsRecord, tsRecord), capturedRecord)

        composeTestRule.onNodeWithText("Read files").performClick()
        assertEquals(
            listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/DCIM/Camera/IMG_1.jpg", tsFile, tsFile),
            capturedFile,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenRecordsOfAnApp_whenRowsTapped_thenDeliversRangeAndObservation() {
        val records = DemoRecords(clock)
        val page = records.appTimeline(DemoApp.WEATHER)
        val expectedLocation = page.entries.first { it.topic == "location" }
        val expectedFolder = page.entries.first { it.folder == "DCIM" }
        var openedRecord: List<Any?>? = null
        var openedFiles: List<Any?>? = null
        val model = AppRecordsViewModel(
            accessRepository = TestAccessRepository(appTimelinePages = mapOf(null to page)),
            appInfoRepository = TestAppInfoRepository(records.appInfo),
            fileAccessRepository = TestFileAccessRepository(),
            currentUserId = 0,
            defaultDispatcher = Dispatchers.Unconfined,
            savedStateHandle = SavedStateHandle(),
            uid = DemoApp.WEATHER.uid,
            packageName = DemoApp.WEATHER.packageName,
            initialRange = TimeRange.DAY,
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                AppRecordsScreen(
                    openRecord = false,
                    onBack = {},
                    onOpenFiles = { location, range, _, focused, path, start, end -> openedFiles = listOf(location, range, focused, path, start, end) },
                    onOpenRecord = { topic, _, range, focused, entryId, start, end -> openedRecord = listOf(topic, range, focused, entryId, start, end) },
                    onRangeChange = {},
                    viewModel = model,
                )
            }
        }

        composeTestRule.onAllNodesWithText("Location").onFirst().performClick()
        assertEquals(
            listOf("location", TimeRange.DAY, false, expectedLocation.id, expectedLocation.firstSeen, expectedLocation.lastSeen),
            openedRecord,
        )

        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasText("Read files"))
        composeTestRule.onAllNodesWithText("Read files").onFirst().performClick()
        composeTestRule.onNodeWithText("All file records").assertIsDisplayed().performClick()
        assertEquals(
            listOf("/storage/emulated/0/DCIM", TimeRange.DAY, false, expectedFolder.samplePath, expectedFolder.firstSeen, expectedFolder.lastSeen),
            openedFiles,
        )
    }

    @Test
    fun givenPageBesideTheList_whenGoingBack_thenReturnsToTheAppPage() {
        var back = 0
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalShowsDetailBesideList provides true) { RecordsPage(onBack = { back++ }) }
            }
        }

        composeTestRule.runOnIdle { composeTestRule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, back)
        composeTestRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(2, back)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenProviderMediaCollectionDetails_whenSheetShown_thenOmitsOpenFileButtonAndHighlightsObservation() {
        val t1 = clock.todayAt(14, 10)
        val t2 = clock.todayAt(14, 15)
        val uri = "content://media/external/images/media"
        val details = FileDetails(
            path = uri,
            periods = listOf(
                li.mercury.bigbrother.core.model.AccessPeriod(
                    action = li.mercury.bigbrother.core.model.Action.QUERY,
                    viaProvider = true,
                    allowed = 1,
                    denied = 0,
                    time = t2,
                ),
                li.mercury.bigbrother.core.model.AccessPeriod(
                    action = li.mercury.bigbrother.core.model.Action.QUERY,
                    viaProvider = true,
                    allowed = 1,
                    denied = 0,
                    time = t1,
                ),
            ),
            highlightedRunIndex = 0,
            highlightedTimestamp = t2,
        )

        composeTestRule.setContent {
            BigBrotherTheme {
                FileDetailsSheet(details = details, onOpen = {}, onDismiss = {})
            }
        }

        val activity = composeTestRule.activity
        val expectedTitle = activity.getString(
            R.string.media_collection,
            activity.getString(li.mercury.bigbrother.core.ui.collectionLabel(uri)!!),
        )
        composeTestRule.onNodeWithText(activity.getString(R.string.open_file)).assertDoesNotExist()
        composeTestRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        composeTestRule.onNodeWithText(uri).assertIsDisplayed()
        val labelT2 = li.mercury.bigbrother.core.ui.timeOfDay(activity, t2, includeDate = false, includeSeconds = false)
        val labelT1 = li.mercury.bigbrother.core.ui.timeOfDay(activity, t1, includeDate = false, includeSeconds = false)
        // Runs start collapsed; tapping expands the timestamp chips and preserves the selected target.
        composeTestRule.onNodeWithText("Queried 2×").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(labelT2, useUnmergedTree = true).assertIsSelected()
        composeTestRule.onNode(
            hasText(labelT1) and androidx.compose.ui.test.isSelected(),
            useUnmergedTree = true,
        ).assertDoesNotExist()
    }

    @Test
    @OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenSameRunWithTwoTimestamps_whenRenderedForEachObservation_thenSelectsOnlyMatchingTime() {
        val t1 = clock.todayAt(14, 0)
        val t2 = t1 + 120L
        val run = accessRuns(
            listOf(
                li.mercury.bigbrother.core.model.AccessPeriod(
                    action = li.mercury.bigbrother.core.model.Action.CALL,
                    viaProvider = false,
                    allowed = 1,
                    denied = 0,
                    time = t2,
                ),
                li.mercury.bigbrother.core.model.AccessPeriod(
                    action = li.mercury.bigbrother.core.model.Action.CALL,
                    viaProvider = false,
                    allowed = 1,
                    denied = 0,
                    time = t1,
                ),
            ),
            fromPermissions = false,
        ).single()
        var target by mutableStateOf(t2)

        composeTestRule.setContent {
            BigBrotherTheme {
                AccessRunItem(
                    run = run,
                    shapes = androidx.compose.material3.ListItemDefaults.segmentedShapes(0, 1),
                    highlighted = true,
                    highlightedTime = target,
                )
            }
        }

        val labelT2 = li.mercury.bigbrother.core.ui.timeOfDay(composeTestRule.activity, t2, includeDate = false, includeSeconds = false)
        val labelT1 = li.mercury.bigbrother.core.ui.timeOfDay(composeTestRule.activity, t1, includeDate = false, includeSeconds = false)
        // Runs start collapsed even when highlighted; tapping reveals the chips with only the target selected.
        composeTestRule.onNodeWithText("Requested 2×").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(labelT2, useUnmergedTree = true).assertIsSelected()
        composeTestRule.onNode(
            hasText(labelT1) and androidx.compose.ui.test.isSelected(),
            useUnmergedTree = true,
        ).assertDoesNotExist()

        target = t1
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(labelT1, useUnmergedTree = true).assertIsSelected()
        composeTestRule.onNode(
            hasText(labelT2) and androidx.compose.ui.test.isSelected(),
            useUnmergedTree = true,
        ).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenLosAngelesFallBackAndKolkataMidnight_whenFormatted_thenOffsetsAndDatesAreUnambiguous() {
        val context = composeTestRule.activity
        val la = ZoneId.of("America/Los_Angeles")
        val first0100 = ZonedDateTime.of(2026, 11, 1, 1, 0, 0, 0, la).withEarlierOffsetAtOverlap().toEpochSecond()
        val second0100 = ZonedDateTime.of(2026, 11, 1, 1, 0, 0, 0, la).withLaterOffsetAtOverlap().toEpochSecond()
        val laLabel = formatWindowRange(context, TimeWindow(first0100, second0100), la, LocalDate.of(2026, 11, 1))
        assertTrue(laLabel.contains("UTC-7") && laLabel.contains("UTC-8"), "Expected distinct offsets, got: $laLabel")

        val kolkata = ZoneId.of("Asia/Kolkata")
        val eventUtc = ZonedDateTime.of(2026, 12, 14, 18, 45, 0, 0, ZoneId.of("UTC")).toEpochSecond()
        val bucketStart = eventUtc - Math.floorMod(eventUtc, 3_600L)
        val chart = buildActivityChart(
            range = TimeRange.WEEK,
            since = bucketStart - 3_600L * 24 * 6,
            until = bucketStart + 3_600L,
            buckets = listOf(TimelineActivityBucket(bucketStart, allowed = 2L, denied = 0L)),
            zone = kolkata,
        )!!
        val activeBar = chart.bars.single { it.total > 0L }
        val tick = formatBarAxisTick(context, activeBar, chart.kind, kolkata)
        val header = formatBarHeaderLabel(context, activeBar, chart.kind, kolkata, LocalDate.of(2026, 12, 15))
        assertTrue(tick.contains("15"), "Expected Kolkata cross-date axis tick to include day 15, got: $tick")
        assertTrue(header.contains("15"), "Expected Kolkata cross-date header label to include day 15, got: $header")

        // Short (<2h) clipped daily bar a week ago must still include its calendar date.
        val clippedStart = ZonedDateTime.of(2026, 12, 15, 0, 10, 0, 0, kolkata).toEpochSecond()
        val clippedEnd = ZonedDateTime.of(2026, 12, 15, 0, 30, 0, 0, kolkata).toEpochSecond()
        val clippedBar = AppTimelineChartBar(TimeWindow(clippedStart, clippedEnd), 1L, 0L, clippedStart, clippedStart)
        val clippedHeader = formatBarHeaderLabel(context, clippedBar, ActivityBucketKind.DAY, kolkata, LocalDate.of(2026, 12, 22))
        assertTrue(clippedHeader.contains("Dec 15"), "Expected short clipped daily header to include date, got: $clippedHeader")
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenUnmatchedFocusWindowOrRtlLayout_whenShown_thenClearControlRemainsAccessible() {
        var cleared = false
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    RecordsPage(onSelectWindow = { if (it == null) cleared = true }) { state ->
                        // Unmatched focus window (e.g. after a device timezone change).
                        state.copy(
                            timeline = state.timeline.copy(
                                focusedWindow = TimeWindow(123L, 456L),
                            ),
                        )
                    }
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("View all").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("View all").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(true, cleared)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenEmptyFocusedTimelinePeriod_whenChartBarTapped_thenShowsEmptyMessageAndClearsFocus() {
        var focused by mutableStateOf<TimeWindow?>(null)
        val start = clock.todayAt(0, 0)
        val populatedHour = start + 23 * 3_600L
        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage(onSelectWindow = { focused = it }) { state ->
                    val activeWindow = focused
                    val entries = if (activeWindow == null) {
                        state.timeline.entries
                    } else {
                        state.timeline.entries.orEmpty().filter {
                            it.lastSeen in activeWindow.since until activeWindow.until
                        }
                    }
                    state.copy(
                        timeline = state.timeline.copy(
                            entries = entries,
                            nextCursor = null,
                            activity = listOf(TimelineActivityBucket(populatedHour, allowed = 1L, denied = 5L)),
                            rangeSince = start,
                            rangeUntil = start + 24 * 3_600L,
                            focusedWindow = activeWindow,
                        ),
                    )
                }
            }
        }

        // Tapping an empty hour selects that window and renders the empty-period message inside the LazyColumn.
        composeTestRule.onNodeWithContentDescription("Choose a period").performTouchInput {
            click(Offset(x = width * 0.1f, y = height * 0.5f))
        }
        composeTestRule.waitForIdle()

        assertTrue(focused != null && focused != TimeWindow(populatedHour, populatedHour + 3_600L))
        composeTestRule.onNodeWithText("No records in this period").assertIsDisplayed()
        composeTestRule.onNodeWithText("View all").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()

        assertNull(focused)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenSameMissingAppProbedByTwoMethods_whenTimelineRendered_thenCountsOneApp() {
        val now = clock.todayAt(14, 15)
        val probeEntry = AppTimelineEntry(
            id = "b:probe",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = now,
            lastSeen = now,
            category = Category.SERVICE,
            topic = "app_probe",
            paths = 2L,
            filesRead = 0L,
            allowed = 2L,
            denied = 0L,
            modes = 512,
            items = null,
            folder = null,
            samplePath = null,
            subjects = listOf(
                SubjectCount("binder:android.content.pm.IPackageManager/getPackageInfo#!com.example.missing", 1L, 0L),
                SubjectCount("binder:android.content.pm.IPackageManager/getApplicationInfo#!com.example.missing", 1L, 0L),
            ),
        )
        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage { state ->
                    state.copy(timeline = state.timeline.copy(entries = listOf(probeEntry), activity = null))
                }
            }
        }
        composeTestRule.onNodeWithText("Looked for 1 app not on this device").assertExists()
        composeTestRule.onNodeWithText(isolateLtr("com.example.missing")).assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-xxhdpi")
    fun givenCompactPhoneWithFocusedChart_whenCountsRendered_thenNeitherCountOverflows() {
        composeTestRule.setContent {
            BigBrotherTheme {
                RecordsPage { state ->
                    val focusedHour = state.timeline.activity?.firstOrNull { it.denied > 0L }?.hourStart ?: 0L
                    state.copy(
                        timeline = state.timeline.copy(
                            focusedWindow = TimeWindow(focusedHour, focusedHour + 3_600L),
                        ),
                    )
                }
            }
        }
        for (label in listOf("23 allowed", "2 denied")) {
            val node = composeTestRule.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            val resolved = node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val result = layouts.firstOrNull()
            assertTrue(
                resolved == true && result != null && result.lineCount == 1 &&
                    !result.isLineEllipsized(0) && result.getLineRight(0) <= result.size.width,
                "Chart count '$label' overflowed on compact 320dp width (w=${result?.size?.width}, lineRight=${result?.getLineRight(0)}, lines=${result?.lineCount})",
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h915dp")
    fun givenWriteAndMixedOutcomeFileBurst_whenSheetShown_thenDistinguishesOpenedDeniedAndOpenability() {
        val now = clock.todayAt(14, 0)
        val entry = AppTimelineEntry(
            id = "b:files",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = now,
            lastSeen = now,
            category = Category.STORAGE,
            topic = null,
            paths = 3L,
            filesRead = 1L,
            allowed = 2L,
            denied = 6L,
            modes = 2 or 4,
            items = null,
            folder = "Download",
            folders = listOf("Download"),
            folderCount = 1,
            samplePath = "/storage/emulated/0/Download/README",
            subjects = listOf(
                SubjectCount("/storage/emulated/0/Download/README", 1L, 5L),
                SubjectCount("/storage/emulated/0/Download/dir.test", 1L, 0L),
                SubjectCount("/storage/emulated/0/Download/secret.txt", 0L, 1L),
            ),
        )
        var opened: String? = null
        composeTestRule.setContent {
            BigBrotherTheme {
                TimelineFileBurstSheet(
                    entry = entry,
                    appName = "Notes",
                    zone = ZoneId.systemDefault(),
                    today = LocalDate.now(clock.shownClock),
                    onOpenFile = { opened = it },
                    onBrowseAll = {},
                    onDismiss = {},
                )
            }
        }
        composeTestRule.waitForIdle()
        // Write-only/mixed-write opened section must not be labeled "Read".
        composeTestRule.onNodeWithText("Read").assertDoesNotExist()
        // Separate allowed and denied outcomes are preserved rather than summed to "6×".
        composeTestRule.onNodeWithText("1× (5 denied)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Denied", substring = true).assertIsDisplayed()
        // Extensionless opened file README opens directly; looked-for dir.test does not.
        composeTestRule.onNodeWithText("dir.test").performClick()
        assertNull(opened)
        composeTestRule.onNodeWithText("README").performClick()
        assertEquals("/storage/emulated/0/Download/README", opened)
    }

    private fun AppTimelinePage.toTimelineState(range: TimeRange) = AppRecordsTimeline(
        entries = entries,
        nextCursor = nextCursor,
        activity = activity,
        rangeSince = since,
        rangeUntil = until,
        loadedRange = range,
    )

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** Every record of the weather app, the demo app that did the most, or of another [app], in the state [state] makes of it. */
    @Composable
    private fun RecordsPage(
        app: DemoApp = DemoApp.WEATHER,
        onBack: () -> Unit = {},
        onSelectWindow: (TimeWindow?) -> Unit = {},
        onOpenFiles: OpenTimelineFilesCallback = { _, _, _, _, _ -> },
        onOpenRecord: OpenTimelineRecordCallback = { _, _, _, _, _ -> },
        state: (AppRecordsUiState) -> AppRecordsUiState = { it },
    ) {
        val records = remember { DemoRecords(clock) }
        val shown = state(
            AppRecordsUiState(
                app = records.summary(app),
                appInfo = records.appInfo.getValue(app.packageName),
                timeline = records.appTimeline(app).toTimelineState(TimeRange.DAY),
                range = TimeRange.DAY,
            ),
        )
        AppRecordsScreen(
            presentation = remember(shown) { shown.present(ZoneId.systemDefault()) },
            today = LocalDate.now(clock.shownClock),
            selectedEntryId = null,
            onBack = onBack,
            onRetry = {},
            onRange = {},
            onSelectWindow = { window, _ -> onSelectWindow(window) },
            onLoadMore = {},
            onOpenFiles = onOpenFiles,
            onOpenFile = {},
            onOpenRecord = onOpenRecord,
        )
    }
}
