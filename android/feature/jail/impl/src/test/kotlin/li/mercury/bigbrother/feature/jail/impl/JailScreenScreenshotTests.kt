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

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SYSTEM_HOOKS
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.SearchScaffold
import li.mercury.bigbrother.core.screenshottesting.assertSamplesCover
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.feature.jail.impl.storage.AppStorageSummaryState
import li.mercury.bigbrother.feature.jail.impl.storage.SharedFolderActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class JailScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenEmptyJail_whenFontScaleIsDoubled_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "JailEmpty", fontScale = 2f) {
            Jail(emptyList())
        }
    }

    @Test
    fun givenIsolatedApps_whenShownOnEachDevice_thenMatchesGolden() {
        composeTestRule.captureMultiDevice("Jail") { Jail(jail()) }
    }

    @Test
    fun givenNoRequestsRead_whenShown_thenListsAppsInOneSection() {
        capturePhone("JailNoRequests") { Jail(jail().copy(requests = emptyMap())) }
    }

    @Test
    fun givenIsolatedApps_whenShownInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "Jail", darkMode = true) {
            Jail(jail())
        }
    }

    @Test
    fun givenNoIsolatedApp_whenShown_thenExplainsIsolationAndOffersToAdd() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailEmpty") { Jail(emptyList()) }
    }

    @Test
    fun givenHookNotActive_whenShown_thenSaysWhatIsNotInEffect() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailHookMissing") {
            Jail(isolatedApps(), FULL_STATUS.copy(androidIdHook = false, appListHook = false, uriGrantsHook = false, adIdHook = false, permissionsHook = false, hookHealth = HOOKS_NOT_LOADED))
        }
    }

    @Test
    fun givenAnUpdate_whenTheDeviceHasNotRestarted_thenOneCardSaysSo() {
        val process = mapOf(SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE))
        capturePhone("JailRestartDevice") { Jail(isolatedApps(process), FULL_STATUS.copy(hookHealth = HOOKS_UPDATED)) }
    }

    @Test
    fun givenAppsRunningFromBefore_whenShown_thenTheirRowsAskForTheirRestart() {
        val process = mapOf(SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE))
        capturePhone("JailRestartApp") { Jail(isolatedApps(process)) }
    }

    @Test
    fun givenAHookThatStopped_whenShown_thenOnlyAnAppsOwnProblemIsInItsRow() {
        val own = mapOf(SandboxItem.STORAGE to setOf(SandboxPart.MOUNT_START_FAILED))
        val apps = isolatedApps().mapIndexed { index, app -> if (index == 1) app.copy(app = app.app.copy(unmet = own)) else app }
        capturePhone("JailHookStopped") {
            Jail(apps, FULL_STATUS.copy(androidIdHook = false, appListHook = false, hookHealth = HOOKS_STOPPED))
        }
    }

    @Test
    fun givenAnUpdate_whenAnAppIsOpened_thenItsItemsSayWhatTheyAwait() {
        captureWhole("JailAppRestartDevice") {
            JailApp(
                expanded = null,
                unmet = mapOf(
                    SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_NAMES_HOOK),
                    SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.DEVICE_STATE),
                    SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE),
                ),
                hookHealth = HOOKS_UPDATED,
            )
        }
    }

    @Test
    fun givenAHookThatStopped_whenAnAppIsOpened_thenTheCardSaysWhyAndTheItemsOnlyThat() {
        captureWhole("JailAppHookStopped") {
            JailApp(
                expanded = null,
                unmet = mapOf(
                    SandboxItem.DEVICE_IDS to setOf(SandboxPart.ANDROID_ID_HOOK),
                    SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_LIST_HOOK),
                ),
                hookHealth = HOOKS_STOPPED,
            )
        }
    }

    @Test
    fun givenAHookThatStopped_whenTheGlobalSettingsAreOpened_thenItsCauseIsToldOnceAndOtherProblemsInTheStatus() {
        val status = FULL_STATUS.copy(appOps = false, androidIdHook = false, appListHook = false, hookHealth = HOOKS_STOPPED)
        captureWhole("JailSettingsHookStopped") { JailSettings(globalSettings().copy(status = status)) }
    }

    @Test
    fun givenIsolatedApp_whenOpened_thenItemsGroupedByKind() {
        composeTestRule.captureMultiDevice("JailApp") { JailApp() }
    }

    @Test
    fun givenIsolatedApp_whenOpenedInDarkTheme_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "JailApp", darkMode = true) { JailApp() }
    }

    @Test
    fun givenRecentActivityOnIsolatedItems_whenOpened_thenShowsCueAndPromotesItem() {
        val now = clock.shownClock.instant().epochSecond
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAppRecentActivity") {
            CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
                JailApp(expanded = null) {
                    it.copy(
                        recentActivity = mapOf(
                            SandboxItem.STORAGE to now - 120,
                            SandboxItem.CAMERA to now - 300,
                        ),
                    )
                }
            }
        }
        composeTestRule.onNodeWithText("Camera").assertIsDisplayed()
        composeTestRule.onNodeWithText("Requested · 2 minutes ago").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun givenRecentActivityOnIsolatedItems_whenOpenedInChinese_thenShowsCueAndPromotesItem() {
        val now = clock.shownClock.instant().epochSecond
        composeTestRule.captureForDevice("phone_zh", DefaultTestDevices.PHONE.spec, "JailAppRecentActivity") {
            CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
                JailApp(expanded = null) {
                    it.copy(
                        recentActivity = mapOf(
                            SandboxItem.STORAGE to now - 120,
                            SandboxItem.CAMERA to now - 300,
                        ),
                    )
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenRecentActivityOnDisabledItem_whenOpened_thenHidesCueAndDoesNotPromote() {
        val now = clock.shownClock.instant().epochSecond
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
                    JailApp(expanded = null) { state ->
                        state.withSettings(state.app!!.settings + (SandboxItem.CAMERA to SandboxMode.OFF))
                            .copy(recentActivity = mapOf(SandboxItem.CAMERA to now - 120))
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("Camera").assertDoesNotExist()
        composeTestRule.onNodeWithText("Requested", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenExpiredRecentActivity_whenOpened_thenHidesCueAndDoesNotPromote() {
        val now = clock.shownClock.instant().epochSecond
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalWallClock provides clock.shownClock) {
                    JailApp(expanded = null) { state ->
                        state.copy(recentActivity = mapOf(SandboxItem.CAMERA to now - 3_601))
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("Camera").assertDoesNotExist()
        composeTestRule.onNodeWithText("Requested", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp")
    fun givenRecentActivityNearExpiry_whenClockAdvancesAcrossMultipleTicks_thenExpiresCueAndPromotion() {
        var currentSeconds = 1_700_000_000L
        val mutableClock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = Instant.ofEpochSecond(currentSeconds)
        }
        // 90 seconds left in the 1-hour window so expiration requires more than one 60s tick.
        val timestamp = currentSeconds - 3_510L
        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            BigBrotherTheme {
                CompositionLocalProvider(LocalWallClock provides mutableClock) {
                    JailApp(expanded = null) { state ->
                        state.copy(recentActivity = mapOf(SandboxItem.CAMERA to timestamp))
                    }
                }
            }
        }
        composeTestRule.mainClock.advanceTimeBy(1_000)
        composeTestRule.onNodeWithText("Camera").assertIsDisplayed()

        currentSeconds += 60
        composeTestRule.mainClock.advanceTimeBy(60_000)
        composeTestRule.onNodeWithText("Camera").assertIsDisplayed()

        currentSeconds += 31
        composeTestRule.mainClock.advanceTimeBy(31_000)
        composeTestRule.mainClock.advanceTimeBy(1_000)
        composeTestRule.onNodeWithText("Camera").assertDoesNotExist()
    }

    @Test
    fun givenIsolatedAppWithSelectedPhotos_whenStorageExpanded_thenShowsSelectedPhotosChoice() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAppSelectedPhotos") {
            JailApp(expanded = SandboxItem.STORAGE) { state ->
                state.withSettings(checkNotNull(state.app).settings + (SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS))
            }
        }
    }

    @Test
    fun givenIsolatedAppWithPhotos_whenStorageExpanded_thenShowsPhotosChoice() {
        capturePhone("JailAppPhotos") {
            JailApp(expanded = SandboxItem.STORAGE) { state ->
                state.withSettings(checkNotNull(state.app).settings + (SandboxItem.STORAGE to SandboxMode.PHOTOS))
            }
        }
    }

    @Test
    fun givenSharedFolders_whenShownWhole_thenListsThemUnderTheIsolatedStorage() {
        captureWhole("JailAppSharedFolders") {
            JailApp(expanded = null, sharedFolders = SharedFolderActions(onAdd = {})) { state ->
                state.copy(
                    app = checkNotNull(state.app).copy(sharedFolders = listOf("DCIM/Camera", "Documents/Notes")),
                    storage = AppStorageSummaryState.Ready(fileCount = 0, totalBytes = 0),
                )
            }
        }
    }

    @Test
    fun givenItemWithOneWayToBeOn_whenOpened_thenExplainsWhatItDoes() {
        capturePhone("JailAppOneWayOpened") {
            JailApp(expanded = SandboxItem.ACCOUNTS) { it.withSettings(emptyMap()) }
        }
    }

    @Test
    fun givenOwnOffForItemWithOneWayToBeOn_whenOpened_thenExplainsItAndOffersReset() {
        capturePhone("JailAppCustomOffReset") {
            JailApp(expanded = SandboxItem.ACCOUNTS) { it.withSettings(mapOf(SandboxItem.ACCOUNTS to SandboxMode.OFF)) }
        }
    }

    @Test
    fun givenAdvancedOptions_whenOneOpened_thenSaysWhatItHidesAndHowTheOthersAre() {
        captureWhole("JailAppAdvancedOpened") { JailAppAdvancedUnmet(expanded = SandboxItem.ROOT_STATE) }
    }

    @Test
    fun givenAdvancedOptionsNotInEffect_whenClosed_thenTheirRowSaysSo() {
        captureWhole("JailAppAdvancedNotInEffect") { JailAppAdvancedUnmet(expanded = null) }
    }

    @Composable
    private fun JailAppAdvancedUnmet(expanded: SandboxItem?) {
        JailApp(
            expanded = expanded,
            unmet = mapOf(
                SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_NAMES_HOOK),
                SandboxItem.DEBUG_STATE to setOf(SandboxPart.DEBUG_PORTS),
                SandboxItem.ACCESSIBILITY_STATE to setOf(SandboxPart.ACCESSIBILITY_HOOK),
            ),
            hookHealth = HOOKS_NOT_LOADED,
        ) { it.withSettings(mapOf(SandboxItem.BOOTLOADER_STATE to SandboxMode.OFF)) }
    }

    @Test
    fun givenWorkingClipboardHook_whenChoosingAsk_thenRequestsClipboardConsent() {
        var chosen: Pair<SandboxItem, SandboxMode?>? = null
        capturePhone("JailAppClipboard") {
            JailApp(
                expanded = SandboxItem.CLIPBOARD,
                hookHealth = mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.WORKING),
                onChoose = { item, mode -> chosen = item to mode },
            ) { it.withSettings(emptyMap()) }
        }
        composeTestRule.onNodeWithText("Ask each time").assertIsEnabled().performClick()
        composeTestRule.runOnIdle { assertEquals(SandboxItem.CLIPBOARD to SandboxMode.ASK, chosen) }
    }

    @Test
    fun givenClipboardOffWithoutHook_whenOpened_thenDisablesAskAndOffersReset() {
        capturePhone("JailAppClipboardUnavailable") {
            JailApp(
                expanded = SandboxItem.CLIPBOARD,
                hookHealth = mapOf(SandboxPart.CLIPBOARD_HOOK to SandboxHookState.NOT_LOADED),
            ) { it.withSettings(mapOf(SandboxItem.CLIPBOARD to SandboxMode.OFF)) }
        }
        composeTestRule.onNodeWithText("Ask each time").assertIsNotEnabled()
    }

    @Test
    fun givenOwnOffForItemWithSeveralWaysToBeOn_whenOpened_thenListsThemWithNoneChosen() {
        capturePhone("JailAppOffLocationOpened") {
            JailApp(expanded = SandboxItem.LOCATION) { it.withSettings(mapOf(SandboxItem.LOCATION to SandboxMode.OFF)) }
        }
    }

    @Test
    fun givenItemsNotInEffect_whenOpened_thenSaysWhyForEach() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAppNotInEffect") {
            JailApp(
                unmet = mapOf(
                    SandboxItem.DEVICE_IDS to setOf(SandboxPart.ANDROID_ID_HOOK),
                    SandboxItem.STORAGE to setOf(SandboxPart.APP_OPS),
                ),
                hookHealth = HOOKS_NOT_LOADED,
                expanded = null,
            )
        }
    }

    @Test
    fun givenOnlyRoot_whenOpened_thenStorageShownPartlyInEffect() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAppRootOnly") {
            JailApp(
                unmet = mapOf(
                    SandboxItem.STORAGE to setOf(SandboxPart.URI_GRANTS_HOOK),
                    SandboxItem.DEVICE_IDS to setOf(SandboxPart.ANDROID_ID_HOOK, SandboxPart.AD_ID_HOOK),
                    SandboxItem.INSTALLED_APPS to setOf(SandboxPart.APP_LIST_HOOK),
                ),
                hookHealth = HOOKS_NOT_LOADED,
                expanded = null,
            )
        }
    }

    @Test
    fun givenGlobalSettings_whenShown_thenItemsGroupedByKind() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailSettings") {
            JailSettingsScreen(
                state = JailSettingsUiState(
                    global = SandboxItem.entries.associateWith { it.default } + (SandboxItem.CLIPBOARD to SandboxMode.OFF),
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
    }

    @Test
    fun givenCustomVisibleApps_whenExpanded_thenShowsPreviewAndGlobalReset() {
        capturePhone("JailVisibleAppsCustom") {
            val chat = DemoApp.CHAT
            val notes = DemoApp.NOTES
            val controls = VisibleAppsControls(
                caller = DemoApp.WEATHER.appInfo(demoLocale()).label,
                preview = listOf(chat, notes).associate { it.packageName to it.appInfo(demoLocale()) },
            )
            JailApp(expanded = SandboxItem.INSTALLED_APPS, visibleApps = controls) {
                val item = SandboxItem.INSTALLED_APPS
                it.copy(global = mapOf(item to SandboxMode.Allow(setOf(notes.packageName)))).withSettings(mapOf(item to SandboxMode.Allow(setOf(chat.packageName))))
            }
        }
    }

    @Test
    fun givenVisibleAppExceptions_whenEditing_thenSelectionIsShownOnPhoneAndTablet() {
        for (device in listOf(DefaultTestDevices.PHONE, DefaultTestDevices.TABLET)) {
            val compact = device == DefaultTestDevices.PHONE
            composeTestRule.captureForDevice(if (compact) "phone" else "tablet", device.spec, "JailVisibleApps") {
                val apps = installedApps().filterNot { it.info.isSystem }
                AddApps(AppPickerState(apps = apps, selected = setOf(apps.first().packageName), visibility = VisibilityEditor(caller = "Weather", inherited = true)), compact)
            }
        }
    }

    @Test
    fun givenInstalledApps_whenAdding_thenListedByNameWithChoiceCounted() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailAddApps") {
            val locale = demoLocale()
            val apps = listOf(DemoApp.CHAT, DemoApp.PUZZLE, DemoApp.NEWS, DemoApp.KEYBOARD, DemoApp.NOTES, DemoApp.PHOTO_EDITOR, DemoApp.STEP_COUNTER)
                .map { InstalledApp(it.packageName, it.uid, it.appInfo(locale)) }
                .sortedByName { it.info.label }
            AppPickerSheet(
                state = AppPickerState(apps = apps, selected = setOf(DemoApp.PUZZLE.packageName, DemoApp.NEWS.packageName)),
                query = rememberTextFieldState(),
                compact = true,
                onToggle = {},
                onDismiss = {},
                onConfirm = {},
                onRetry = {},
            )
        }
    }

    @Test
    fun givenInstalledAppsReadFailure_whenPickerShown_thenShowsRetry() {
        capturePhone("JailAddAppsFailure") { AddApps(AppPickerState(failure = LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE)) }
    }

    @Test
    fun givenSandboxNotYetRead_whenShown_thenShowsLoadingIndicator() {
        capturePhone("JailLoading") { Jail(JailUiState()) }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("JailFailure${failure.screenshotName}") { Jail(JailUiState(failure = failure)) }
    }

    @Test
    fun givenRefreshing_whenShown_thenShowsRefreshIndicatorOverList() {
        capturePhone("JailRefreshing") { Jail(JailUiState(apps = isolatedApps(), status = FULL_STATUS, refreshing = true)) }
    }

    @Test
    fun givenNothingInPlace_whenShown_thenSaysWhatIsNotInEffect() {
        capturePhone("JailNothingInPlace") { Jail(isolatedApps(), NOTHING_IN_PLACE) }
    }

    @Test
    fun givenStatusNotYetKnown_whenShown_thenListsAppsWithoutStatus() {
        capturePhone("JailStatusUnknown") { Jail(JailUiState(apps = isolatedApps())) }
    }

    @Test
    fun givenAppOfAnotherUser_whenShown_thenNamesTheUser() {
        capturePhone("JailOtherUser") {
            val apps = isolatedApps()
            Jail(apps.take(1) + apps.drop(1).map { it.copy(otherUser = OTHER_USER) }, FULL_STATUS)
        }
    }

    @Test
    fun givenEachMessage_whenShown_thenSnackbarSaysWhatHappened() {
        for ((name, message) in messages()) {
            capturePhone("JailMessage$name") {
                SearchScaffold {
                    JailScreen(
                        state = JailUiState(apps = isolatedApps(), status = FULL_STATUS, message = message),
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

    @Test
    fun givenMessageCases_whenChecked_thenEveryKindHasOne() {
        assertSamplesCover(JailMessage::class.java, messages().map { it.second })
    }

    @Test
    fun givenAppPageOpening_whenShown_thenShowsLoadingIndicator() {
        capturePhone("JailAppLoading") { JailApp { JailAppUiState(packageName = it.packageName) } }
    }

    @Test
    fun givenLoadFailureOnAppPage_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("JailAppFailure${failure.screenshotName}") {
            JailApp { JailAppUiState(packageName = it.packageName, loading = false, failure = failure) }
        }
    }

    @Test
    fun givenAppLeftSandbox_whenShownWhileLeaving_thenShowsOnlyTitle() {
        capturePhone("JailAppLeaving") { JailApp { JailAppUiState(packageName = it.packageName, loading = false, left = true) } }
    }

    @Test
    fun givenItemsTheAppHasNoPermissionFor_whenShown_thenListedUnderTheirButton() {
        captureWhole("JailAppAllItems") { JailApp(expanded = null, foldedOpen = true) }
    }

    @Test
    fun givenAppOfAnotherUserWithoutOwnSettings_whenOpened_thenNamesUserWithoutReset() {
        capturePhone("JailAppOtherUser") {
            JailApp(expanded = null) { state -> state.withSettings(emptyMap()).copy(otherUser = OTHER_USER) }
        }
    }

    @Test
    fun givenChangeFailure_whenShownOnAppPage_thenSnackbarSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("JailAppError${failure.screenshotName}") { JailApp { it.copy(error = failure) } }
    }

    @Test
    fun givenSettingsNotYetRead_whenShown_thenShowsLoadingIndicator() {
        capturePhone("JailSettingsLoading") { JailSettings(JailSettingsUiState()) }
    }

    @Test
    fun givenLoadFailureOnSettings_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("JailSettingsFailure${failure.screenshotName}") { JailSettings(JailSettingsUiState(failure = failure)) }
    }

    @Test
    fun givenSandboxPartsMissing_whenSettingsShownWhole_thenItemsAndStatusSayWhy() {
        captureWhole("JailSettingsNothingInPlace") { JailSettings(globalSettings().copy(status = NOTHING_IN_PLACE)) }
    }

    @Test
    fun givenAdvancedOptions_whenOpenedInSettings_thenListedUnderTheirRow() {
        captureWhole("JailSettingsAdvancedOpened") { JailSettings(globalSettings(), advancedOpen = true) }
    }

    @Test
    fun givenStatusNotYetKnown_whenSettingsShownWhole_thenStatusIsNeitherGoodNorBad() {
        captureWhole("JailSettingsStatusUnknown") { JailSettings(globalSettings().copy(status = null)) }
    }

    @Test
    fun givenChangeFailed_whenSettingsShown_thenSnackbarSaysWhy() {
        capturePhone("JailSettingsError") { JailSettings(globalSettings().copy(error = LoadFailure.NoRoot)) }
    }

    @Test
    fun givenAppsLeftAfterReleasingAll_whenSettingsShown_thenSnackbarCountsThem() {
        capturePhone("JailSettingsNotReleased") { JailSettings(globalSettings().copy(notReleased = 2)) }
    }

    @Test
    fun givenInstalledAppsNotYetRead_whenAdding_thenShowsLoadingIndicator() {
        capturePhone("JailAddAppsLoading") { AddApps(AppPickerState()) }
    }

    @Test
    fun givenNoAppMatches_whenAdding_thenSaysSo() {
        capturePhone("JailAddAppsEmpty") { AddApps(AppPickerState(apps = emptyList())) }
    }

    @Test
    fun givenNothingChosen_whenAddingOnTablet_thenShownAsCardWithConfirmDisabled() {
        composeTestRule.captureForDevice("tablet", DefaultTestDevices.TABLET.spec, "JailAddApps") {
            AddApps(AppPickerState(apps = installedApps()), compact = false)
        }
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    private fun captureWhole(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone_whole", WHOLE_PAGE, name, body = body)
    }

    /** One of each message the jail tells in a snackbar, by the name its screenshot takes. */
    private fun messages(): List<Pair<String, JailMessage>> {
        val apps = installedApps()
        return listOf(
            "Isolated" to JailMessage.Isolated(apps.take(2)),
            "IsolatedPartly" to JailMessage.Isolated(apps.take(1), notIsolated = apps.subList(1, 2)),
            "IsolatedPartlyCount" to JailMessage.Isolated(apps.take(1), notIsolated = apps.subList(1, 4)),
            "NotIsolated" to JailMessage.NotIsolated(apps.take(1), LoadFailure.ModuleOutdated),
            "NotIsolatedCount" to JailMessage.NotIsolated(apps.take(3), LoadFailure.Operation.TIMED_OUT),
            "NotReleased" to JailMessage.NotReleased(apps.take(1), LoadFailure.NoRoot),
        )
    }

    private fun installedApps(): List<InstalledApp> {
        val locale = demoLocale()
        return listOf(DemoApp.CHAT, DemoApp.PUZZLE, DemoApp.NEWS, DemoApp.KEYBOARD, DemoApp.NOTES, DemoApp.PHOTO_EDITOR, DemoApp.STEP_COUNTER)
            .map { InstalledApp(it.packageName, it.uid, it.appInfo(locale)) }
            .sortedByName { it.info.label }
    }

    private fun globalSettings() = JailSettingsUiState(
        global = SandboxItem.entries.associateWith { it.default } + (SandboxItem.CLIPBOARD to SandboxMode.OFF),
        status = FULL_STATUS,
        isolated = 3,
    )

    @Composable
    private fun JailSettings(state: JailSettingsUiState, advancedOpen: Boolean = false) {
        JailSettingsScreen(
            state = state,
            showBack = true,
            onBack = {},
            onRefresh = {},
            onSetOn = { _, _ -> },
            onChoose = { _, _ -> },
            onSetAutoIsolate = {},
            onReleaseAll = {},
            onErrorDismiss = {},
            groups = rememberItemGroupsState(advancedOpen = advancedOpen),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h880dp")
    fun givenAddAppsDialog_whenPredictiveBackCancelsThenCommits_thenOnlyCommitDismissesTheDialog() {
        val shown = mutableStateOf(true)
        composeTestRule.setContent {
            BigBrotherTheme {
                if (shown.value) {
                    AppPickerDialog(
                        state = AppPickerState(apps = emptyList()),
                        query = rememberTextFieldState(),
                        onToggle = {},
                        onDismiss = { shown.value = false },
                        onConfirm = {},
                        onRetry = {},
                    )
                }
            }
        }
        val title = composeTestRule.onNodeWithText(composeTestRule.activity.getString(R.string.jail_add_apps))
        title.assertIsDisplayed()
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        val dispatcher = dialog.onBackPressedDispatcher
        val fullBounds = title.fetchSemanticsNode().boundsInRoot
        fun beginSwipe() {
            composeTestRule.runOnUiThread {
                dispatcher.dispatchOnBackStarted(BackEventCompat(1f, 400f, 0f, BackEventCompat.EDGE_LEFT))
                dispatcher.dispatchOnBackProgressed(BackEventCompat(140f, 400f, 0.75f, BackEventCompat.EDGE_LEFT))
            }
            composeTestRule.waitForIdle()
        }

        beginSwipe()
        check(title.fetchSemanticsNode().boundsInRoot != fullBounds)
        composeTestRule.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        title.assertIsDisplayed()
        assertEquals(fullBounds, title.fetchSemanticsNode().boundsInRoot)

        beginSwipe()
        composeTestRule.runOnUiThread { dispatcher.onBackPressed() }
        title.assertDoesNotExist()
    }

    @Composable
    private fun AddApps(state: AppPickerState, compact: Boolean = true) {
        AppPickerSheet(state = state, query = rememberTextFieldState(), compact = compact, onToggle = {}, onDismiss = {}, onConfirm = {}, onRetry = {})
    }

    /** Three apps put in the sandbox over the last days, one with settings of its own. */
    private fun isolatedApps(unmet: Map<SandboxItem, Set<SandboxPart>> = emptyMap()): List<IsolatedApp> {
        val locale = demoLocale()
        val day = 24 * 60 * 60L
        return listOf(
            Triple(DemoApp.WEATHER, clock.todayAt(9, 12) - 2 * day, mapOf(SandboxItem.LOCATION to SandboxMode.COARSE)),
            Triple(
                DemoApp.SHOPPING,
                clock.todayAt(20, 5) - 6 * day,
                mapOf(SandboxItem.CAMERA to SandboxMode.OFF, SandboxItem.NETWORK_RECORD to SandboxMode.ON),
            ),
            Triple(DemoApp.FLASHLIGHT, clock.todayAt(11, 40), mapOf(SandboxItem.NETWORK to SandboxMode.ON)),
        ).map { (app, created, settings) ->
            IsolatedApp(sandboxedApp(app, created, settings).copy(unmet = unmet), app.appInfo(locale))
        }.sortedByName { it.name }
    }

    /** Two apps that asked for personal data, and one that asked only for what every app does. */
    private fun jail() = JailUiState(
        apps = isolatedApps(),
        requests = mapOf(
            DemoApp.SHOPPING.uid to mapOf(SandboxItem.CLIPBOARD to clock.todayAt(14, 36), SandboxItem.CONTACTS to clock.todayAt(9, 5)),
            DemoApp.WEATHER.uid to mapOf(SandboxItem.LOCATION to clock.todayAt(8, 41)),
            DemoApp.FLASHLIGHT.uid to mapOf(SandboxItem.INSTALLED_APPS to clock.todayAt(14, 8)),
        ),
        status = FULL_STATUS,
    )

    @Composable
    private fun Jail(apps: List<IsolatedApp>, status: SandboxStatus = FULL_STATUS) {
        // As the daemon lists them: with what the device lacks for the items that are on.
        val listed = apps.map { it.copy(app = it.app.copy(unmet = status.lacking(it.app.items) + it.app.unmet, hookHealth = status.hookHealth)) }
        Jail(JailUiState(apps = listed, status = status))
    }

    @Composable
    private fun Jail(state: JailUiState) {
        SearchScaffold {
            JailScreen(
                state = state,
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

    @Composable
    private fun JailApp(
        unmet: Map<SandboxItem, Set<SandboxPart>> = emptyMap(),
        hookHealth: Map<SandboxPart, SandboxHookState> = emptyMap(),
        expanded: SandboxItem? = SandboxItem.LOCATION,
        foldedOpen: Boolean = false,
        visibleApps: VisibleAppsControls = VisibleAppsControls(),
        onChoose: (SandboxItem, SandboxMode?) -> Unit = { _, _ -> },
        sharedFolders: SharedFolderActions = SharedFolderActions(),
        state: (JailAppUiState) -> JailAppUiState = { it },
    ) {
        val app = DemoApp.WEATHER
        val settings = mapOf(SandboxItem.LOCATION to SandboxMode.COARSE)
        val records = remember { DemoRecords(clock) }
        JailAppScreen(
            state = state(
                JailAppUiState(
                    packageName = app.packageName,
                    records = records.summary(app),
                    app = sandboxedApp(app, clock.todayAt(9, 12) - 2 * 24 * 60 * 60L, settings).copy(unmet = unmet, hookHealth = hookHealth),
                    info = app.appInfo(demoLocale()),
                    requested = setOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"),
                    loading = false,
                ),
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
            groups = rememberItemGroupsState(expanded, foldedOpen),
            visibleApps = visibleApps,
            sharedFolders = sharedFolders,
        )
    }

    /** The state with the app's own [settings], and what applies to it derived from them over the global settings. */
    private fun JailAppUiState.withSettings(settings: Map<SandboxItem, SandboxMode>): JailAppUiState {
        val app = checkNotNull(app)
        return copy(app = app.copy(settings = settings, items = SandboxItem.entries.associateWith { settings[it] ?: globalMode(it) }))
    }

    private fun sandboxedApp(app: DemoApp, created: Long, settings: Map<SandboxItem, SandboxMode>) = SandboxedApp(
        uid = app.uid,
        packageName = app.packageName,
        enabled = true,
        created = created,
        settings = settings,
        items = SandboxItem.entries.associateWith { settings[it] ?: it.default },
    )

    /** The language the screenshot is taken in, as the test's qualifiers set it. */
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
            network = true,
            netRecord = true,
            dnsNames = true,
            traffic = true,
            hookHealth = setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.ACCESSIBILITY_HOOK, SandboxPart.APP_NAMES_HOOK).associateWith { SandboxHookState.WORKING },
        )
        val HOOKS_NOT_LOADED = SYSTEM_HOOKS.associateWith { SandboxHookState.NOT_LOADED }

        /** Until the device restarts, the hook of the version before does not know the newest parts. */
        val HOOKS_UPDATED = SYSTEM_HOOKS.associateWith { SandboxHookState.WORKING } + FULL_STATUS.hookHealth.mapValues { SandboxHookState.NOT_LOADED }
        val HOOKS_STOPPED = SYSTEM_HOOKS.associateWith { SandboxHookState.WORKING } +
            setOf(SandboxPart.ANDROID_ID_HOOK, SandboxPart.APP_LIST_HOOK).associateWith { SandboxHookState.DEGRADED }
        val NOTHING_IN_PLACE = SandboxStatus(gate = false, appOps = false, androidIdHook = false, appListHook = false, uriGrantsHook = false, adIdHook = false, permissionsHook = false, hookHealth = HOOKS_NOT_LOADED)

        /** An Android user other than the one the app runs as: a work profile. */
        const val OTHER_USER = 10

        /** A phone tall enough for the whole of the global settings, down to the status at their end. */
        const val WHOLE_PAGE = "spec:shape=Normal,width=412,height=3400,unit=dp,dpi=480"
    }
}
