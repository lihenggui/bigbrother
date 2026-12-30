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
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.LayoutDirection
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.report
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.StoreScreenshotType
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.captureStoreScreenshot
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.ui.DataCategory
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AppDetailScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenAppThatReadPhotos_whenShownInEnglish_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "2_app_detail") { AppPage() }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenAppThatReadPhotos_whenShownInChinese_thenMatchesStoreScreenshot() {
        composeTestRule.captureStoreScreenshot(StoreScreenshotType.PHONE, "2_app_detail") { AppPage() }
    }

    @Test
    fun givenAppThatReadPhotos_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice(
            deviceName = "phone_dark",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetail",
            darkMode = true,
        ) {
            AppPage()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenIsolatedApp_whenShownWithLargeText_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "AppDetailIsolated", fontScale = 1.5f) {
            AppPage(DemoApp.SHOPPING) { it.copy(isolation = isolated(DemoApp.SHOPPING, SandboxItem.CAMERA)) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenRightToLeft_whenShown_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_rtl", DefaultTestDevices.PHONE.spec, "AppDetail") {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { AppPage() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenKindsOfDeviceData_whenGroupTapped_thenListsThemInPlace() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailGroupsOpen",
            beforeCapture = {
                composeTestRule.onNodeWithText("Root detection").assertDoesNotExist()
                composeTestRule.onNodeWithText("Device fingerprint and environment detection").performSemanticsAction(SemanticsActions.OnClick)
                composeTestRule.waitForIdle()
                composeTestRule.onNodeWithText("Root detection").assertExists()
            },
        ) {
            AppPage(DemoApp.PUZZLE)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h500dp")
    fun givenPageOpenedForAKindInAGroup_whenShown_thenGroupOpenAndKindInView() {
        composeTestRule.setContent { BigBrotherTheme { AppPage(DemoApp.PUZZLE, focusCategory = DataCategory.ENVIRONMENT.name) } }

        composeTestRule.onNodeWithText("Root detection").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h1600dp")
    fun givenRows_whenTapped_thenOpenFilesOrTheRecord() {
        val opened = mutableListOf<Any?>()
        composeTestRule.setContent {
            BigBrotherTheme { AppPage(onOpenFiles = { location, all -> opened += location to all }, onOpenRecord = { opened += it }) }
        }

        composeTestRule.onNodeWithText("Files and media").performClick()
        composeTestRule.onNodeWithText("Location").performClick()
        assertEquals(listOf<Any?>(null to false, "location"), opened)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenAppThatReadTheClipboard_whenShown_thenMatchesGolden() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailClipboard",
        ) {
            AppPage(DemoApp.KEYBOARD)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenAppThatTurnedSensorsOn_whenShown_thenMatchesGolden() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailSensors",
        ) {
            AppPage(DemoApp.STEP_COUNTER)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenAppThatAskedOnSomeDays_whenShownForAWeek_thenSaysOnHowManyDays() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailWeek",
            beforeCapture = {
                composeTestRule.onNodeWithText("Every day").assertExists()
                composeTestRule.onNodeWithText("On 5 of 7 days").assertExists()
            },
        ) {
            AppPage { it.copy(range = TimeRange.WEEK, recordsRange = TimeRange.WEEK) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenRefusedOnSomeDaysWithLargeText_whenShownForAWeek_thenHowOftenWraps() {
        composeTestRule.captureForDevice(
            deviceName = "phone_large_text",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailWeek",
            fontScale = 1.5f,
            beforeCapture = {
                val tracking = hasText("Tracking and profiling")
                composeTestRule.onNode(hasScrollAction()).performScrollToNode(tracking)
                composeTestRule.onNode(tracking).performSemanticsAction(SemanticsActions.OnClick)
                composeTestRule.waitForIdle()
                composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasText("MAC address"))
                composeTestRule.onNodeWithText("Denied · on 3 of 7 days").assertIsDisplayed()
            },
        ) {
            AppPage { it.copy(range = TimeRange.WEEK, recordsRange = TimeRange.WEEK) }
        }
    }

    @Test
    fun givenAppThatReadPhotos_whenShownOnEachDevice_thenMatchesGolden() {
        composeTestRule.captureMultiDevice("AppDetail") { AppPage() }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenIsolatedApp_whenShown_thenSaysWhatAppliesAndLinksToJail() {
        var opened: String? = null
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailIsolated",
            beforeCapture = {
                composeTestRule.onNodeWithText("Isolated").performSemanticsAction(SemanticsActions.OnClick)
                assertEquals(DemoApp.SHOPPING.packageName, opened)
                // The camera is left open to it.
                composeTestRule.onNodeWithText("Not isolated · In 1 of 24 hours").assertExists()
            },
        ) {
            AppPage(DemoApp.SHOPPING, onOpenJail = { opened = it }) { it.copy(isolation = isolated(DemoApp.SHOPPING, SandboxItem.CAMERA)) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenNetworkBlockedWithoutPacketFilter_whenShown_thenSaysItIsNotInEffect() {
        val app = isolated().app
        val unmet = app.copy(unmet = mapOf(SandboxItem.NETWORK to setOf(SandboxPart.PACKET_FILTER)))
        composeTestRule.setContent { BigBrotherTheme { AppPage { it.copy(isolation = isolated(unmet)) } } }

        composeTestRule.onNodeWithText("Not in effect: Block network").assertExists()
        composeTestRule.onNodeWithText("No network", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenAndroidRestrictionsBeingReadBack_whenShown_thenSaysTheyAreChecked() {
        val app = isolated().app
        val checking = app.copy(unmet = mapOf(SandboxItem.CONTACTS to setOf(SandboxPart.APP_OPS)), appOpsChecking = true)
        composeTestRule.setContent { BigBrotherTheme { AppPage { it.copy(isolation = isolated(checking)) } } }

        composeTestRule.onNodeWithText("Checking Android restriction…").assertExists()
    }

    @Test
    @Config(qualifiers = "ru")
    fun givenNotIsolatedOnNarrowScreenWithLargeText_whenShown_thenButtonGoesUnderTheStatus() {
        composeTestRule.captureForDevice(
            deviceName = "phone_compact_large_text",
            deviceSpec = "spec:shape=Normal,width=320,height=640,unit=dp,dpi=480",
            screenshotName = "AppDetailNotIsolated",
            fontScale = 1.5f,
        ) {
            AppPage()
        }
    }

    @Test
    fun givenIsolationNotKnown_whenShown_thenSaysNothingAboutIt() {
        capturePhone("AppDetailIsolationUnknown") { AppPage { it.copy(isolation = null) } }
    }

    @Test
    fun givenPageJustOpened_whenShown_thenShowsLoadingIndicator() {
        capturePhone("AppDetailLoading") {
            AppPage { AppDetailUiState(app = AppSummary(it.app.uid, it.app.packageName, emptyMap(), 0)) }
        }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("AppDetailFailure${failure.screenshotName}") {
            AppPage {
                it.copy(
                    records = null,
                    failure = failure,
                )
            }
        }
    }

    @Test
    fun givenNoRecordsInRange_whenShown_thenSaysNothingIsRecordedAboveAppInfo() {
        capturePhone("AppDetailEmpty") {
            AppPage {
                it.copy(
                    records = summarizeAccesses(emptyList()),
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenMoreRecordsThanShown_whenScrolledToEnd_thenSaysListIsCut() {
        composeTestRule.captureForDevice(
            deviceName = "phone",
            deviceSpec = DefaultTestDevices.PHONE.spec,
            screenshotName = "AppDetailTruncated",
            beforeCapture = {
                val note = hasText("Showing the most recent", substring = true)
                composeTestRule.onNode(hasScrollAction()).performScrollToNode(note)
                composeTestRule.onNode(note).assertIsDisplayed()
            },
        ) {
            AppPage(DemoApp.FLASHLIGHT) { it.copy(truncated = true, packageDetails = null) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun givenRangeChip_whenOpened_thenSaysWhichRangeIsChosen() {
        var chosen: TimeRange? = null
        composeTestRule.setContent {
            BigBrotherTheme { AppPage(onRange = { chosen = it }) }
        }

        composeTestRule.onNodeWithContentDescription("Last 24 hours").assertIsSelected()
        composeTestRule.onNodeWithContentDescription("Last 7 days").assertIsNotSelected()
        composeTestRule.onNodeWithContentDescription("Last 24 hours").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()

        // The range shown already is no change.
        assertNull(chosen)

        composeTestRule.onNodeWithContentDescription("Last 7 days").performSemanticsAction(SemanticsActions.OnClick)
        composeTestRule.waitForIdle()
        assertEquals(TimeRange.WEEK, chosen)
    }

    @Test
    fun givenAppNoLongerInstalled_whenShown_thenNamedByPackage() {
        capturePhone("AppDetailUninstalled") { AppPage(DemoApp.NEWS) { it.copy(appInfo = null, packageDetails = null, canOpenJail = false) } }
    }

    @Test
    fun givenProcessWithoutPackage_whenShown_thenNamedByUid() {
        capturePhone("AppDetailNoPackage") {
            val records = remember { DemoRecords(clock) }
            val app = records.apps.first { it.packageName.isEmpty() }
            AppDetailScreen(
                state = AppDetailUiState(
                    app = app,
                    records = summarizeAccesses(records.accesses(app.uid)),
                    recordsRange = TimeRange.DAY,
                ),
                focusCategory = null,
                openRecord = null,
                onBack = {},
                onRetry = {},
                onRange = {},
                onOpenFiles = { _, _ -> },
                onOpenRecord = {},
                onOpenAllRecords = {},
                onOpenJail = {},
                onRequestJail = {},
                onConfirmIsolation = {},
                onDismissJailAction = {},
            )
        }
    }

    /** [app] in the jail, kept from the network, with [open] left to it. */
    private fun isolated(app: DemoApp = DemoApp.WEATHER, open: SandboxItem? = null): Isolation.Isolated {
        val items = SandboxItem.entries.associateWith { it.default } + (SandboxItem.NETWORK to SandboxMode.ON) +
            listOfNotNull(open).associateWith { SandboxMode.OFF }
        return isolated(SandboxedApp(app.uid, app.packageName, true, 0, items, items))
    }

    private fun isolated(app: SandboxedApp) = Isolation.Isolated(app, global = emptyMap(), app.report(SystemHooks()))

    private val isRangeOption = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** The weather app's page, the demo app that did the most, or another [app]'s, in the state [state] makes of it. */
    @Composable
    private fun AppPage(
        app: DemoApp = DemoApp.WEATHER,
        onRange: (TimeRange) -> Unit = {},
        onOpenJail: (String) -> Unit = {},
        onOpenFiles: (String?, Boolean) -> Unit = { _, _ -> },
        onOpenRecord: (String) -> Unit = {},
        focusCategory: String? = null,
        state: (AppDetailUiState) -> AppDetailUiState = { it },
    ) {
        val records = remember { DemoRecords(clock) }
        AppDetailScreen(
            state = state(
                AppDetailUiState(
                    app = records.summary(app),
                    canOpenJail = true,
                    isolation = Isolation.NotIsolated,
                    appInfo = records.appInfo.getValue(app.packageName),
                    records = summarizeAccesses(records.accesses(app)),
                    range = TimeRange.DAY,
                    recordsRange = TimeRange.DAY,
                    packageDetails = records.packageDetails,
                ),
            ),
            focusCategory = focusCategory,
            openRecord = null,
            onBack = {},
            onRetry = {},
            onRange = onRange,
            onOpenFiles = onOpenFiles,
            onOpenRecord = onOpenRecord,
            onOpenAllRecords = {},
            onOpenJail = onOpenJail,
            onRequestJail = {},
            onConfirmIsolation = {},
            onDismissJailAction = {},
        )
    }
}
