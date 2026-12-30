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
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.globalSummary
import li.mercury.bigbrother.core.ui.sandboxedAppSummary
import li.mercury.bigbrother.core.ui.title
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import li.mercury.bigbrother.core.ui.R as UiR

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ProcessorPickerTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val chosen = mutableListOf<SandboxMode?>()

    private fun noteChoice(item: SandboxItem, mode: SandboxMode?) {
        assertEquals(SandboxItem.CPU_INFO, item)
        chosen += mode
    }

    @Test
    fun givenChipOfAnotherMaker_whenAppRowTapped_thenSheetOpensOnThatMakerWithTheChipChosen() {
        setPage { ProcessorAppPage(own = SandboxMode.showing(OTHER_CHIP)) }

        processorRow().assert(hasText(string(OTHER_CHIP.title))).performClick()

        assertSheetShows(OTHER_CHIP)
    }

    @Test
    fun givenChipOfAnotherMaker_whenGlobalRowTapped_thenSheetOpensOnThatMakerWithTheChipChosen() {
        setPage { ProcessorSettingsPage(SandboxMode.showing(OTHER_CHIP)) }

        processorRow().performClick()

        assertSheetShows(OTHER_CHIP)
    }

    @Test
    fun givenOpenSheet_whenAnotherChipIsTappedTwice_thenItAppliesOnceAndTheSheetCloses() {
        setPage { ProcessorAppPage(onChoose = ::noteChoice) }
        processorRow().performClick()
        maker(OTHER_CHIP).performClick()
        composeRule.waitForIdle()

        composeRule.mainClock.autoAdvance = false
        chipRow(OTHER_CHIP).performClick()
        chipRow(OTHER_CHIP).performClick()
        composeRule.mainClock.autoAdvance = true

        assertSheetClosed()
        assertEquals(listOf<SandboxMode?>(SandboxMode.showing(OTHER_CHIP)), chosen)
    }

    @Test
    fun givenOpenSheet_whenTheChosenChipIsTapped_thenItOnlyCloses() {
        setPage { ProcessorAppPage(own = SandboxMode.showing(NEWER_CHIP), onChoose = ::noteChoice) }
        processorRow().performClick()

        chipRow(NEWER_CHIP).performClick()

        assertSheetClosed()
        assertEquals(emptyList(), chosen)
    }

    @Test
    fun givenOwnChipThatIsAlsoTheGlobalOne_whenItIsTapped_thenItApplies() {
        val mode = SandboxMode.showing(NEWER_CHIP)
        setPage { ProcessorAppPage(own = mode, global = mode, onChoose = ::noteChoice) }
        processorRow().performClick()

        chipRow(NEWER_CHIP).performClick()

        assertSheetClosed()
        assertEquals(listOf<SandboxMode?>(mode), chosen)
    }

    @Test
    fun givenItemOff_whenTheDefaultChipIsTapped_thenNoneWasChosenAndItApplies() {
        setPage { ProcessorAppPage(own = SandboxMode.OFF, onChoose = ::noteChoice) }
        processorRow().assert(hasText(string(R.string.jail_mode_off))).performClick()
        for (chip in Chip.entries.filter { it.maker == Chip.DEFAULT.maker }) chipRow(chip).assertIsNotSelected()

        chipRow(Chip.DEFAULT).performClick()

        assertSheetClosed()
        assertEquals(listOf<SandboxMode?>(SandboxMode.showing(Chip.DEFAULT)), chosen)
    }

    @Test
    fun givenOpenSheet_whenThePageIsRecreated_thenItStaysOpenOnTheSameMaker() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { BigBrotherTheme { ProcessorAppPage() } }
        processorRow().performClick()
        maker(OTHER_CHIP).performClick()

        restoration.emulateSavedInstanceStateRestore()

        maker(OTHER_CHIP).assertIsSelected()
        chipRow(OTHER_CHIP).assertIsNotSelected()
    }

    @Test
    fun givenExceedingChip_whenListed_thenItsRowsWarnAndCanBeChosen() {
        setPage { ProcessorAppPage(own = SandboxMode.showing(NEWER_CHIP), exceeding = setOf(NEWER_CHIP, OTHER_CHIP), onChoose = ::noteChoice) }
        val mayCrash = string(R.string.jail_processor_may_crash)
        processorRow().assert(hasText(string(NEWER_CHIP.title) + string(UiR.string.dot_separator) + mayCrash.replace(' ', '\u00A0'))).performClick()
        chipRow(NEWER_CHIP).assert(hasText(mayCrash)).assertIsSelected()
        chipRow(Chip.DEFAULT).assert(hasText(string(R.string.jail_processor_default)))
        maker(OTHER_CHIP).performClick()

        chipRow(OTHER_CHIP).assert(hasText(mayCrash)).performClick()

        assertEquals(listOf<SandboxMode?>(SandboxMode.showing(OTHER_CHIP)), chosen)
    }

    @Test
    fun givenItemOffAndDefaultChipExceeds_whenShown_thenItsRowDoesNotWarn() {
        setPage { ProcessorSettingsPage(SandboxMode.OFF, exceeding = Chip.entries.toSet()) }

        processorRow().assert(hasText(string(R.string.jail_mode_off)))
    }

    @Test
    fun givenChipOfItsOwn_whenSummarised_thenTheAppReadsAsCustomAndTheGlobalPresetStays() {
        val item = SandboxItem.CPU_INFO
        val strict = SandboxItem.entries.associateWith { it.default }
        val mode = SandboxMode.showing(OTHER_CHIP)
        var app: String? = null
        var followsOtherGlobal: String? = null
        var global: String? = null
        var customGlobal: String? = null
        composeRule.setContent {
            app = sandboxedAppSummary(sandboxed(mapOf(item to mode)), strict, report = null)?.text
            followsOtherGlobal = sandboxedAppSummary(sandboxed(mapOf(item to SandboxMode.ON)), strict + (item to mode), report = null)?.text
            global = globalSummary(strict + (item to mode))
            customGlobal = globalSummary(strict + (item to mode) + (SandboxItem.CONTACTS to SandboxMode.OFF))
        }
        composeRule.waitForIdle()

        val custom = composeRule.activity.getString(UiR.string.jail_items_custom, string(item.title))
        assertEquals(custom, app)
        assertEquals(custom, followsOtherGlobal)
        assertEquals(string(UiR.string.jail_preset_strict), global)
        assertEquals(composeRule.activity.getString(UiR.string.jail_items_off, string(SandboxItem.CONTACTS.title)), customGlobal)
    }

    private fun sandboxed(settings: Map<SandboxItem, SandboxMode>) = SandboxedApp(10187, "com.example.weather", enabled = true, created = 0, settings = settings, items = settings)

    private fun setPage(page: @Composable () -> Unit) = composeRule.setContent { BigBrotherTheme { page() } }

    private fun assertSheetShows(chip: Chip) {
        maker(chip).assertIsSelected()
        for (other in Chip.entries.filter { it.maker == chip.maker }) {
            chipRow(other).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assert(hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)))
                .assert(if (other == chip) SemanticsMatcher.expectValue(SemanticsProperties.Selected, true) else SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
        }
    }

    private fun assertSheetClosed() = composeRule.onNodeWithText(string(R.string.jail_processor_title)).assertDoesNotExist()

    private fun processorRow(): SemanticsNodeInteraction {
        val title = string(SandboxItem.CPU_INFO.title)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(title))
        return composeRule.onNodeWithText(title)
    }

    private fun maker(chip: Chip) = composeRule.onNode(hasText(string(chip.maker.title)) and isSelectable() and hasText(chip.year.toString()).not())

    private fun chipRow(chip: Chip) = composeRule.onNode(hasText(string(chip.title)) and isSelectable() and hasText(chip.year.toString())).performScrollTo()

    private fun string(id: Int): String = composeRule.activity.getString(id)
}
