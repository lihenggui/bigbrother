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
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.ui.LocalWallClock
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.LocalDate
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenSensorsTurnedOn_whenShownOnPhone_thenMatchesGolden() {
        captureSensors("phone", DefaultTestDevices.PHONE.spec)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenSensorsTurnedOn_whenShownOnFoldable_thenMatchesGolden() {
        captureSensors("foldable", DefaultTestDevices.FOLDABLE.spec)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenClipboardReadAndWritten_whenShownOnPhone_thenMatchesGolden() {
        capturePhone("ClipboardRecord") { Record(DemoApp.KEYBOARD, CLIPBOARD) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenIsolatedFromTheClipboard_whenShown_thenSaysItWasWithheld() {
        capturePhone("ClipboardRecordWithheld") { Record(DemoApp.SHOPPING, CLIPBOARD) }
        composeTestRule.onNodeWithText("Withheld · 4 times", substring = true).assertExists()
        composeTestRule.onNodeWithText("Read 3×, withheld", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenObtainedUntilIsolated_whenShown_thenSaysWhenItWasLastObtained() {
        capturePhone("ClipboardRecordWithheldSince") {
            val records = remember { DemoRecords(clock) }
            val obtained = clock.todayAt(11, 5)
            val accesses = records.accesses(DemoApp.SHOPPING).filter { it.path == CLIPBOARD_READ }.map { it.copy(withheld = false, lastObtained = obtained, lastWithheld = it.lastSeen) }
            val isolated = obtained + clock.at(HISTORY_DAY.atStartOfDay()) - clock.todayAt(0, 0)
            Record(DemoApp.SHOPPING, CLIPBOARD) {
                it.copy(
                    group = groupOf(CLIPBOARD, accesses),
                    runs = accessRuns(
                        records.history(DemoApp.SHOPPING, CLIPBOARD, HISTORY_DAY).filter { period -> period.subject == CLIPBOARD_READ }
                            .map { period -> period.copy(withheld = period.time > isolated) },
                    ),
                )
            }
        }
        composeTestRule.onNodeWithText("Withheld · ", substring = true).assertExists()
        composeTestRule.onNodeWithText("Last obtained", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenRefusedBeforeAndWhileIsolated_whenShown_thenSaysWithheldWithoutACount() {
        capturePhone("ClipboardRecordRefused") {
            val records = remember { DemoRecords(clock) }
            val accesses = records.accesses(DemoApp.SHOPPING).map { access ->
                if (access.category == Category.PERMISSION) {
                    access.copy(allowed = 0, denied = 2, withheld = false)
                } else {
                    access.copy(withheld = false, lastObtained = clock.todayAt(11, 5), lastWithheld = access.lastSeen)
                }
            }
            Record(DemoApp.SHOPPING, CLIPBOARD) { it.copy(group = groupOf(CLIPBOARD, accesses)) }
        }
        composeTestRule.onNodeWithText("Withheld · 1 hour ago", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenLocationInPermissionRecordsToo_whenShown_thenEachEntrySaysWhereItIsFrom() {
        capturePhone("LocationRecord") { Record(DemoApp.WEATHER, "location") }
        composeTestRule.onAllNodesWithText("Permission usage", substring = true).onFirst().assertExists()
    }

    @Test
    fun givenSensorSessionsReadFailure_whenShown_thenShowsRetryWithHistory() {
        capturePhone("SensorsRecordSessionsFailure") {
            Record(DemoApp.STEP_COUNTER, SENSORS) {
                it.copy(sensorSessions = null, sensorSessionsFailure = LoadFailure.Operation.DAEMON_UNAVAILABLE)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenScreenRecordedWithoutAsking_whenShownOnPhone_thenMatchesGolden() {
        capturePhone("ScreenCaptureRecord") { ScreenRecord(SCREEN_CAPTURE, PROJECTION_START) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenVirtualDisplays_whenShownOnPhone_thenMatchesGolden() {
        capturePhone("VirtualDisplayRecord") { ScreenRecord(VIRTUAL_DISPLAY, CREATE_VIRTUAL_DISPLAY) }
    }

    @Test
    fun givenScreenSessionsReadFailure_whenShown_thenShowsRetryWithHistory() {
        capturePhone("ScreenCaptureRecordSessionsFailure") {
            ScreenRecord(SCREEN_CAPTURE, PROJECTION_START) {
                it.copy(screenSessions = null, screenSessionsFailure = LoadFailure.Operation.DAEMON_UNAVAILABLE)
            }
        }
    }

    @Test
    fun givenRecordOpening_whenShown_thenShowsLoadingIndicator() {
        capturePhone("RecordLoading") { Record(DemoApp.STEP_COUNTER, SENSORS) { RecordUiState(appInfo = it.appInfo) } }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("RecordFailure${failure.screenshotName}") {
            Record(DemoApp.STEP_COUNTER, SENSORS) { RecordUiState(appInfo = it.appInfo, loaded = true, failure = failure) }
        }
    }

    @Test
    fun givenRecordsAgedOut_whenShown_thenSaysNothingIsRecorded() {
        capturePhone("RecordGone") { Record(DemoApp.STEP_COUNTER, SENSORS) { RecordUiState(appInfo = it.appInfo, loaded = true) } }
    }

    @Test
    fun givenHistoryLoading_whenShown_thenShowsRecordAndLoadingIndicator() {
        capturePhone("RecordHistoryLoading") { Record(DemoApp.KEYBOARD, CLIPBOARD) { it.copy(runs = null) } }
    }

    @Test
    fun givenHistoryFailed_whenShown_thenOffersToRetry() {
        capturePhone("RecordHistoryFailure") {
            Record(DemoApp.KEYBOARD, CLIPBOARD) { it.copy(runs = null, historyFailure = LoadFailure.Operation.DATABASE_BUSY) }
        }
    }

    @Test
    fun givenHistoryOfSomePaths_whenShown_thenSaysHistoryIsPartial() {
        capturePhone("RecordHistoryPartial") { Record(DemoApp.KEYBOARD, CLIPBOARD) { it.copy(partialHistory = true) } }
    }

    @Test
    fun givenSeveralRefusedAccessesInOneSecond_whenShownInLargeText_thenSummaryWraps() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "RecordRefusedRun", fontScale = 2f) {
            CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
                Record(DemoApp.KEYBOARD, CLIPBOARD) {
                    val time = it.runs.orEmpty().first().start
                    val refused = listOf(CLIPBOARD_READ, CLIPBOARD_LISTEN, CLIPBOARD_WRITE).map { subject ->
                        AccessPeriod(Action.CALL, viaProvider = false, allowed = 0, denied = 2, time = time, subject = subject)
                    }
                    it.copy(runs = accessRuns(refused))
                }
            }
        }
    }

    @Test
    fun givenManyCommandsRun_whenShown_thenListsFirstAndOffersTheRest() {
        capturePhone("RecordManyDetails") { PropertiesRecord() }
    }

    @Test
    fun givenRepeatedAccesses_whenRunTapped_thenListsEachTime() {
        composeTestRule.captureForDevice(
            "phone",
            DefaultTestDevices.PHONE.spec,
            "RecordAccessRunExpanded",
            // A semantic click leaves no ripple behind, whose fade would depend on the machine's speed.
            beforeCapture = { composeTestRule.onNodeWithText("Executed 12×", substring = true).performSemanticsAction(SemanticsActions.OnClick) },
        ) {
            CompositionLocalProvider(LocalWallClock provides clock.shownClock) { PropertiesRecord() }
        }
    }

    private fun captureSensors(deviceName: String, deviceSpec: String) {
        capture(deviceName, deviceSpec, "SensorsRecord") {
            Record(DemoApp.STEP_COUNTER, SENSORS)
        }
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        capture("phone", DefaultTestDevices.PHONE.spec, name, body)
    }

    private fun capture(deviceName: String, deviceSpec: String, name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice(deviceName, deviceSpec, name) {
            CompositionLocalProvider(LocalWallClock provides clock.shownClock, content = body)
        }
    }

    /** The record sheet of one of [app]'s kinds of data, from its own records, in the state [state] makes of it. */
    @Composable
    private fun Record(app: DemoApp, topic: String, state: (RecordUiState) -> RecordUiState = { it }) {
        val records = remember { DemoRecords(clock) }
        val group = remember {
            groupOf(topic, records.accesses(app))!!
        }
        RecordScreen(
            state = state(
                RecordUiState(
                    appInfo = records.appInfo.getValue(app.packageName),
                    group = group,
                    details = sheetDetails(group),
                    runs = accessRuns(records.history(app, topic, HISTORY_DAY)),
                    sensorSessions = records.sensorSessions(app).takeIf { topic == SENSORS },
                    loaded = true,
                ),
            ),
            uid = app.uid,
            packageName = app.packageName,
            onClose = {},
            onRetry = {},
        )
    }

    /**
     * The news app's system properties: each read once, at 8:15, from 10:02
     * to 10:04 and every minute from 12:20 to 12:31.
     */
    @Composable
    private fun PropertiesRecord() {
        val records = remember { DemoRecords(clock) }
        // The list shows the dates: fixed ones, not the day of the test.
        val times = listOf(8 to 15, 10 to 2, 10 to 3, 10 to 4) + (20..31).map { 12 to it }
        val periods = times.reversed().mapIndexed { index, (hour, minute) ->
            AccessPeriod(Action.EXEC, viaProvider = false, allowed = 1, denied = 0, time = clock.at(LocalDateTime.of(2026, 10, 5, hour, minute)), subject = "exec:getprop ${PROPERTIES[index % PROPERTIES.size]}")
        }
        val accesses = PROPERTIES.map { property ->
            val ofProperty = periods.filter { it.subject == "exec:getprop $property" }
            Access(
                category = Category.COMMAND,
                path = "exec:getprop $property",
                action = Action.EXEC,
                viaProvider = false,
                items = 0,
                allowed = ofProperty.size,
                denied = 0,
                lastSeen = ofProperty.maxOf { it.time },
                topic = "system_properties",
            )
        }
        val group = groupByTopic(accesses).single()
        RecordScreen(
            state = RecordUiState(
                appInfo = records.appInfo.getValue(DemoApp.NEWS.packageName),
                group = group,
                details = sheetDetails(group),
                runs = accessRuns(periods),
                loaded = true,
            ),
            uid = DemoApp.NEWS.uid,
            packageName = DemoApp.NEWS.packageName,
            onClose = {},
            onRetry = {},
        )
    }

    /**
     * The record of [topic] by the chat app, which shared the screen in
     * calls: a call to [path] at the start of each of its screen sessions
     * of that kind.
     */
    @Composable
    private fun ScreenRecord(topic: String, path: String, state: (RecordUiState) -> RecordUiState = { it }) {
        val records = remember { DemoRecords(clock) }
        val app = DemoApp.CHAT
        val sessions = records.screenSessions(app)
        val starts = sessions.filter { it.kind == screenSessionKind(topic) }.map { it.start }
        val access = Access(Category.SERVICE, path, Action.CALL, viaProvider = false, items = 0, allowed = starts.size, denied = 0, lastSeen = starts.max(), topic = topic)
        val group = groupByTopic(listOf(access)).single()
        // The list of each access shows the date: a fixed day, not the day of the test.
        val shift = clock.at(HISTORY_DAY.atStartOfDay()) - clock.todayAt(0, 0)
        RecordScreen(
            state = state(
                RecordUiState(
                    appInfo = records.appInfo.getValue(app.packageName),
                    group = group,
                    details = sheetDetails(group),
                    runs = accessRuns(starts.map { AccessPeriod(Action.CALL, viaProvider = false, allowed = 1, denied = 0, time = it + shift, subject = null) }),
                    screenSessions = sessions,
                    loaded = true,
                ),
            ),
            uid = app.uid,
            packageName = app.packageName,
            onClose = {},
            onRetry = {},
        )
    }

    private companion object {
        /** The day the list of each access is on: the list shows the date. */
        val HISTORY_DAY: LocalDate = LocalDate.of(2026, 11, 16)

        const val SENSORS = "sensors"
        const val CLIPBOARD = "clipboard"
        const val CLIPBOARD_READ = "binder:android.content.IClipboard/getPrimaryClip"
        const val CLIPBOARD_LISTEN = "binder:android.content.IClipboard/addPrimaryClipChangedListener"
        const val CLIPBOARD_WRITE = "binder:android.content.IClipboard/setPrimaryClip"
        const val SCREEN_CAPTURE = "screen_capture"
        const val VIRTUAL_DISPLAY = "virtual_display"
        const val PROJECTION_START = "binder:android.media.projection.IMediaProjection/start"
        const val CREATE_VIRTUAL_DISPLAY = "binder:android.hardware.display.IDisplayManager/createVirtualDisplay"

        /** System properties an app read one by one: more than the sheet lists before asking. */
        val PROPERTIES = listOf(
            "ro.product.model",
            "ro.product.brand",
            "ro.product.manufacturer",
            "ro.build.fingerprint",
            "ro.build.version.release",
            "ro.build.version.sdk",
            "ro.build.version.security_patch",
            "ro.hardware",
            "ro.boot.verifiedbootstate",
            "ro.debuggable",
            "ro.secure",
            "persist.sys.timezone",
        )
    }
}
