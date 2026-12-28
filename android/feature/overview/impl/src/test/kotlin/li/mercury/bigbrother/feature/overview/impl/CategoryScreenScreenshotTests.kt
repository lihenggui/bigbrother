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
import li.mercury.bigbrother.core.domain.AppRecords
import li.mercury.bigbrother.core.domain.AppVisibility
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoApp
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.DemoLoadFailure
import li.mercury.bigbrother.core.screenshottesting.DemoRecords
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import li.mercury.bigbrother.core.screenshottesting.captureMultiDevice
import li.mercury.bigbrother.core.screenshottesting.screenshotName
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.DataKind
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CategoryScreenScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenAppsThatReadAndLookedForFiles_whenShownOnEachDevice_thenGroupedByWhetherTheyRead() {
        composeTestRule.captureMultiDevice("CategoryFiles") { Category(DataKind.Files, selected = DemoApp.WEATHER) }
    }

    @Test
    fun givenIsolatedApp_whenATopicIsShown_thenListedApartFromAppsThatObtainedIt() {
        capturePhone("CategoryClipboard") { Category(DataKind.Topic("clipboard")) }
    }

    @Test
    fun givenAppsThatObtainedTrackingData_whenShown_thenListedWithWhatEachObtained() {
        capturePhone("CategoryTracking") { Category(DataKind.Tracking) }
    }

    @Test
    fun givenCategoryFromSearch_whenShown_thenListsItsTopics() {
        capturePhone("CategoryDeviceIds") { Category(DataKind.InCategory(DataCategory.DEVICE_IDS)) }
    }

    @Test
    fun givenNoAppInCategory_whenShown_thenSaysNothingIsRecorded() {
        capturePhone("CategoryEmpty") { Category(CategoryUiState(DataKind.Files, apps = emptyMap())) }
    }

    @Test
    fun givenFirstLoadRunning_whenShown_thenShowsLoadingIndicator() {
        capturePhone("CategoryLoading") { Category(CategoryUiState(DataKind.Files)) }
    }

    @Test
    fun givenLoadFailure_whenShown_thenSaysWhy() {
        val failure = DemoLoadFailure
        capturePhone("CategoryFailure${failure.screenshotName}") {
            // As the view model leaves it after a failed load.
            Category(CategoryUiState(DataKind.Files, apps = emptyMap(), failure = failure))
        }
    }

    private fun capturePhone(name: String, body: @Composable () -> Unit) {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, name, body = body)
    }

    /** The demo apps that asked for [kind], grouped as the view model groups them. */
    @Composable
    private fun Category(kind: DataKind, selected: DemoApp? = null) {
        val records = remember { DemoRecords(clock) }
        val apps = AppVisibility(showSystemApps = false, ownPackage = "li.mercury.bigbrother").visibleApps(AppRecords(records.apps, records.appInfo)).apps
        Category(CategoryUiState(kind, apps = appsByOutcome(apps, kind, records.appInfo), appInfo = records.appInfo), selected?.uid)
    }

    @Composable
    private fun Category(state: CategoryUiState, selectedUid: Int? = null) {
        CategoryScreen(state = state, selectedUid = selectedUid, onBack = {}, onRetry = {}, onOpenApp = { _, _ -> })
    }
}
