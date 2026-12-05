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

package li.mercury.bigbrother.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class)
class FirstLaunchGuideScreenshotTests {
    @get:Rule(order = 0)
    val registration = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenGuidePages_whenShownOnPhone_thenEachPageMatchesItsDesign() {
        val device = DefaultTestDevices.PHONE
        for (page in GuidePage.entries) {
            compose.captureForDevice(device.description, device.spec, "FirstLaunch${page.name}") {
                FirstLaunchGuide(
                    onDismiss = {},
                    pager = rememberPagerState(initialPage = page.ordinal) { GuidePage.entries.size },
                )
            }
        }
    }

    @Test
    fun givenJailPage_whenFontScaleIsDoubled_thenMatchesGolden() {
        compose.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "FirstLaunchJail", fontScale = 2f) {
            FirstLaunchGuide(
                onDismiss = {},
                pager = rememberPagerState(initialPage = GuidePage.Jail.ordinal) { GuidePage.entries.size },
            )
        }
    }

    @Test
    fun givenFirstPage_whenShownInDarkTheme_thenTheSearchlightMatchesItsDesign() {
        val device = DefaultTestDevices.PHONE
        compose.captureForDevice(device.description, device.spec, "FirstLaunchAccessDark", darkMode = true) {
            FirstLaunchGuide(onDismiss = {})
        }
    }

    @Test
    fun givenJailPage_whenShownOnTablet_thenArtAndCopyAreSideBySide() {
        val device = DefaultTestDevices.TABLET
        compose.captureForDevice(device.description, device.spec, "FirstLaunchJail") {
            FirstLaunchGuide(
                onDismiss = {},
                pager = rememberPagerState(initialPage = GuidePage.Jail.ordinal) { GuidePage.entries.size },
            )
        }
    }
}
