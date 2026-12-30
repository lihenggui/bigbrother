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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.title
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import li.mercury.bigbrother.core.ui.R as UiR

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ItemGroupsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenAppWithoutPermissions_whenPageOpened_thenListsWhatNeedsNoneAndFoldsTheRest() {
        composeRule.setContent { AppPage() }

        for (item in listOf(SandboxItem.STORAGE, SandboxItem.CLIPBOARD, SandboxItem.DEVICE_IDS, SandboxItem.CPU_INFO)) scrollTo(string(item.title))
        foldedButton()
        composeRule.onNodeWithText(string(SandboxItem.CONTACTS.title)).assertDoesNotExist()
        composeRule.onNodeWithText(string(SandboxItemGroup.SENSORS.title)).assertDoesNotExist()
    }

    @Test
    fun givenFoldedItemsShown_whenThePageIsRecreated_thenTheyStayUntilFoldedAgain() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { AppPage() }
        foldedButton().performClick()
        for (item in foldedItems(emptySet(), emptySet(), emptyMap())) scrollTo(string(item.title))

        restoration.emulateSavedInstanceStateRestore()

        scrollTo(string(R.string.jail_fewer_items)).performClick()
        foldedButton()
        composeRule.onNodeWithText(string(SandboxItem.CONTACTS.title)).assertDoesNotExist()
    }

    @Test
    fun givenPageOpened_whenNothingTapped_thenAdvancedOptionsAreClosed() {
        composeRule.setContent { AppPage() }

        advancedRow()
            .assert(hasStateDescription(string(R.string.jail_choices_hidden)))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithText(string(SandboxItem.ROOT_STATE.title)).assertDoesNotExist()
    }

    @Test
    fun givenOpenedAdvancedOptions_whenThePageIsRecreated_thenTheyStayOpen() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { AppPage() }
        advancedRow().performClick()
        for (item in SandboxItemGroup.ADVANCED.items) scrollTo(string(item.title))

        restoration.emulateSavedInstanceStateRestore()

        advancedRow().assert(hasStateDescription(string(R.string.jail_choices_shown)))
        scrollTo(string(SandboxItem.ROOT_STATE.title))
    }

    @Test
    fun givenOpenedAdvancedOptions_whenAFailedLoadIsRetried_thenTheyStayOpen() {
        val failure = mutableStateOf<LoadFailure?>(null)
        composeRule.setContent { AppPage(failure = failure.value) }
        advancedRow().performClick()

        failure.value = LoadFailure.NoRoot
        composeRule.onNodeWithText(string(SandboxItemGroup.ADVANCED.title)).assertDoesNotExist()
        failure.value = null

        advancedRow().assert(hasStateDescription(string(R.string.jail_choices_shown)))
    }

    @Test
    fun givenAdvancedItemPartlyInEffect_whenTheirRowIsOpened_thenOnlyTheItemSaysSo() {
        composeRule.setContent { AppPage(unmet = mapOf(SandboxItem.DEBUG_STATE to setOf(SandboxPart.DEBUG_PORTS))) }
        val partly = string(SandboxItem.DEBUG_STATE.partlyInEffect())
        advancedRow().assert(hasText(partly))

        advancedRow().performClick()

        advancedRow().assert(hasText(partly).not())
        scrollTo(partly)
    }

    @Test
    fun givenAdvancedItemNotInEffect_whenTheirRowIsOpened_thenOnlyTheItemSaysSo() {
        composeRule.setContent { AppPage(unmet = mapOf(SandboxItem.ROOT_STATE to setOf(SandboxPart.MOUNTS))) }
        val summary = notInEffect(SandboxItem.ROOT_STATE)
        advancedRow().assert(hasText(summary))

        advancedRow().performClick()

        composeRule.onNodeWithText(summary).assertDoesNotExist()
        scrollTo(string(R.string.jail_gate_missing))
    }

    @Test
    fun givenAppOpsStillChecked_whenAdvancedOptionsAreClosed_thenTheirRowReportsNoProblem() {
        composeRule.setContent {
            AppPage(unmet = mapOf(SandboxItem.DEBUG_STATE to setOf(SandboxPart.APP_OPS)), appOpsChecking = true)
        }

        advancedRow().assert(hasText(string(SandboxItem.DEBUG_STATE.title), substring = true).not())
    }

    @Test
    fun givenAdvancedItemInitiallyExpanded_whenPageOpened_thenAdvancedOptionsAreOpen() {
        composeRule.setContent { AppPage(expanded = SandboxItem.ROOT_STATE) }

        advancedRow().assert(hasStateDescription(string(R.string.jail_choices_shown)))
        scrollTo(string(R.string.jail_item_root_state_on_detail))
    }

    @Test
    fun givenAdvancedItemNotInEffect_whenGlobalSettingsShown_thenTheClosedRowSaysSo() {
        // Without the gate nothing is mounted, which hiding the root state needs.
        composeRule.setContent {
            SettingsPage(
                SandboxStatus(
                    gate = false,
                    appOps = true,
                    androidIdHook = true,
                    appListHook = true,
                    uriGrantsHook = true,
                    adIdHook = true,
                    permissionsHook = true,
                ),
            )
        }

        advancedRow().assert(hasText(string(SandboxItem.ROOT_STATE.title), substring = true))
    }

    @Test
    fun givenGlobalSettings_whenAdvancedOptionsTapped_thenTheyOpenAndCloseAgain() {
        composeRule.setContent { SettingsPage() }
        advancedRow().assert(hasStateDescription(string(R.string.jail_choices_hidden))).performClick()
        scrollTo(string(SandboxItem.ROOT_STATE.title))

        advancedRow().performClick()
        composeRule.onNodeWithText(string(SandboxItem.ROOT_STATE.title)).assertDoesNotExist()
    }

    private fun advancedRow(): SemanticsNodeInteraction = scrollTo(string(SandboxItemGroup.ADVANCED.title))

    private fun foldedButton(): SemanticsNodeInteraction {
        val count = foldedItems(emptySet(), emptySet(), emptyMap()).size
        return scrollTo(composeRule.activity.resources.getQuantityString(R.plurals.jail_more_items, count, count))
    }

    private fun scrollTo(text: String): SemanticsNodeInteraction {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        return composeRule.onNodeWithText(text)
    }

    private fun string(id: Int): String = composeRule.activity.getString(id)

    private fun notInEffect(item: SandboxItem): String = composeRule.activity.getString(UiR.string.jail_items_not_in_effect, string(item.title))

    @Composable
    private fun SettingsPage(status: SandboxStatus? = null) {
        BigBrotherTheme {
            JailSettingsScreen(
                state = JailSettingsUiState(global = SandboxItem.entries.associateWith { it.default }, status = status),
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

    @Composable
    private fun AppPage(
        unmet: Map<SandboxItem, Set<SandboxPart>> = emptyMap(),
        expanded: SandboxItem? = null,
        appOpsChecking: Boolean = false,
        failure: LoadFailure? = null,
    ) {
        BigBrotherTheme {
            JailAppScreen(
                state = JailAppUiState(
                    packageName = "com.example.weather",
                    app = SandboxedApp(
                        uid = 10187,
                        packageName = "com.example.weather",
                        enabled = true,
                        created = 0,
                        settings = emptyMap(),
                        items = SandboxItem.entries.associateWith { it.default },
                        unmet = unmet,
                        appOpsChecking = appOpsChecking,
                    ),
                    requested = emptySet(),
                    loading = false,
                    failure = failure,
                ),
                showBack = true,
                onBack = {},
                onRefresh = {},
                onOpenRecords = { _, _ -> },
                onRelease = {},
                onSetOn = { _, _ -> },
                onChoose = { _, _ -> },
                onReset = {},
                onErrorDismiss = {},
                onSetRecording = {},
                onOpenNetwork = { _, _ -> },
                groups = rememberItemGroupsState(expanded),
            )
        }
    }
}
