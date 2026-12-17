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
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.testing.data.sampleScopes
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ContactChoicesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val selection = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32)))

    @Test
    fun givenInheritedList_whenChoosingCustomizeOrPreview_thenNoWriteUntilSave() {
        val previews = mutableListOf<Boolean>()
        compose.setContent {
            ContactChoices(selection, ContactControls(global = false, inherited = true, onOpen = { previews.add(it) })) {
                error("Opening the picker must not write a setting")
            }
        }
        compose.onNodeWithText("Follows global settings").assertExists()
        compose.onNodeWithText("Customize for this app").performClick()
        compose.onNodeWithText("Preview").performClick()
        assertEquals(listOf(false, true), previews)
    }

    @Test
    fun givenGlobalList_whenChoosingEmpty_thenWaitForConfirmationBeforeClearing() {
        val writes = mutableListOf<SandboxMode?>()
        compose.setContent { ContactChoices(selection, ContactControls()) { writes.add(it) } }
        compose.onNodeWithText("Empty list").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(writes.isEmpty())
        compose.onNodeWithText("Empty list").performClick()
        compose.onNodeWithText("OK").performClick()
        assertEquals(listOf<SandboxMode?>(SandboxMode.ON), writes)
    }

    @Test
    fun givenMissingProvider_whenOpeningContacts_thenOnlyTheNewListIsUnavailable() {
        val writes = mutableListOf<SandboxMode?>()
        val status = HookStatusUiState(sampleScopes(contacts = HookScope.EXCLUDED), ContactCheck.MISSING)
        compose.setContent { ContactChoices(SandboxMode.OFF, ContactControls(status = status)) { writes.add(it) } }
        compose.onNodeWithText("Selected contacts only").assertIsNotEnabled()
        compose.onNodeWithText("In Vector or LSPosed, enable Contacts Storage for Big Brother, then restart the device.").assertExists()
        compose.onNodeWithText("Empty list").assertIsEnabled().performClick()
        assertEquals(listOf<SandboxMode?>(SandboxMode.ON), writes)
    }

    @Test
    fun givenExistingList_whenProviderUnavailable_thenKeepPreviewAndEmptyListAvailable() {
        val status = HookStatusUiState(sampleScopes(contacts = HookScope.SELECTED), ContactCheck.MISSING)
        val controls = ContactControls(status = status)
        compose.setContent { ContactChoices(selection, controls) {} }
        compose.onNodeWithText("Contacts Storage is selected. Restart the device to load the module.").assertExists()
        compose.onNodeWithText("Preview").assertIsEnabled()
        compose.onNodeWithText("Empty list").assertIsEnabled()
    }

    @Test
    fun givenContactPickerBelowQuota_whenDisplayed_thenShowsCallerSubtitleAndHidesFieldLimit() {
        val nearLimit = ContactGrant.MAX_ROWS * 4 / 5
        val state = ContactPickerUiState(
            open = true,
            contacts = emptyList(),
            selected = setOf(ContactGrant.forRow(1, 1, 1, 0, "name", "Ada")),
        )
        compose.setContent {
            ContactPickerDialog(
                state = state,
                query = rememberTextFieldState(),
                caller = "Weather",
                onClose = {},
                onToggle = {},
                onSelectedOnly = {},
                onPreview = {},
                onClear = {},
                onRemoveUnavailable = {},
                onRetry = {},
                onSave = {},
            )
        }
        compose.onNodeWithText("Choose contacts").assertExists()
        compose.onNodeWithText("Weather").assertExists()
        compose.onNodeWithText("Search contacts").assertExists()
        compose.onNodeWithText("Fields (1/${ContactGrant.MAX_ROWS})").assertDoesNotExist()
        assertTrue(state.selected.size < nearLimit)
    }
}
