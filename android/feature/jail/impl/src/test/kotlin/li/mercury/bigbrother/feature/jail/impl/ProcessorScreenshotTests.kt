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

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToNode
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.screenshottesting.DefaultTestDevices
import li.mercury.bigbrother.core.screenshottesting.DemoClockRule
import li.mercury.bigbrother.core.screenshottesting.captureForDevice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ProcessorScreenshotTests {
    @get:Rule(order = 0)
    val clock = DemoClockRule()

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenDefaultChip_whenSheetOpenedOnPhoneAndTablet_thenListsTheChipsOfItsMaker() {
        for (device in listOf(DefaultTestDevices.PHONE, DefaultTestDevices.TABLET)) {
            composeTestRule.captureForDevice(device.description, device.spec, "JailProcessorSheet") {
                ProcessorAppPage(exceeding = setOf(NEWER_CHIP), expanded = SandboxItem.CPU_INFO)
            }
        }
    }

    @Test
    fun givenDarkTheme_whenSheetOpened_thenMatchesGolden() {
        composeTestRule.captureForDevice("phone_dark", DefaultTestDevices.PHONE.spec, "JailProcessorSheet", darkMode = true) {
            ProcessorAppPage(exceeding = setOf(NEWER_CHIP), expanded = SandboxItem.CPU_INFO)
        }
    }

    @Test
    fun givenLargeText_whenSheetOpened_thenMakersAreNotCutOff() {
        composeTestRule.captureForDevice("phone_large_text", DefaultTestDevices.PHONE.spec, "JailProcessorSheet", fontScale = 2f) {
            ProcessorAppPage(exceeding = setOf(NEWER_CHIP), expanded = SandboxItem.CPU_INFO)
        }
    }

    @Test
    fun givenExceedingChipChosen_whenSheetOpened_thenItsRowWarns() {
        composeTestRule.captureForDevice("phone", DefaultTestDevices.PHONE.spec, "JailProcessorSheetExceeding") {
            ProcessorAppPage(own = SandboxMode.showing(NEWER_CHIP), exceeding = setOf(NEWER_CHIP), expanded = SandboxItem.CPU_INFO)
        }
    }

    @Test
    fun givenExceedingChipChosen_whenRowShown_thenItWarnsAfterTheName() {
        composeTestRule.captureForDevice(
            "phone",
            DefaultTestDevices.PHONE.spec,
            "JailProcessorRowExceeding",
            beforeCapture = { composeTestRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Advanced options")) },
        ) { ProcessorAppPage(own = SandboxMode.showing(NEWER_CHIP), exceeding = setOf(NEWER_CHIP)) }
    }
}
