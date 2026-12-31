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

package li.mercury.bigbrother.feature.jail.impl.storage

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import li.mercury.bigbrother.core.designsystem.theme.BigBrotherTheme
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.feature.jail.impl.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w412dp-h915dp")
class SharedFoldersTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app = SandboxedApp(
        uid = 10156,
        packageName = "com.example.notes",
        enabled = true,
        created = 1_763_390_000L,
        settings = emptyMap(),
        items = SandboxItem.entries.associateWith { it.default },
        sharedFolders = listOf("DCIM/Camera", "Documents/Notes"),
    )

    private fun show(app: SandboxedApp, actions: SharedFolderActions) = composeRule.setContent {
        BigBrotherTheme { LazyColumn { sharedFoldersSection(app, actions) } }
    }

    private fun text(id: Int, vararg arguments: Any) = composeRule.activity.getString(id, *arguments)

    @Test
    fun givenFolderOfTheInternalStorage_whenPicked_thenNamedFromItsTop() {
        assertEquals("Documents/Notes", sharedFolderOf(tree("primary:Documents/Notes")))
        assertEquals("Trips: 2026", sharedFolderOf(tree("primary:Trips: 2026")))
        assertEquals("Documents", sharedFolderOf(tree("home:")))
        assertEquals("Documents/Notes", sharedFolderOf(tree("home:Notes")))
    }

    @Test
    fun givenFolderElsewhere_whenPicked_thenNotShared() {
        assertNull(sharedFolderOf(tree("primary:")))
        assertNull(sharedFolderOf(tree("1A2B-3C4D:Notes")))
        assertNull(sharedFolderOf(tree("primary:Notes", authority = "com.example.cloud.documents")))
        assertNull(sharedFolderOf(Uri.parse("content://com.android.externalstorage.documents/document/primary%3ANotes")))
    }

    @Test
    fun givenSharedFolders_whenOneIsRemovedOrAdded_thenTheActionsRun() {
        val removed = mutableListOf<String>()
        var added = 0
        show(app, SharedFolderActions(onAdd = { added++ }, onRemove = { removed += it }))

        composeRule.onNodeWithContentDescription(text(R.string.jail_folders_remove, "Documents/Notes")).performClick()
        composeRule.onNodeWithText(text(R.string.jail_folders_add)).performClick()

        assertEquals(listOf("Documents/Notes"), removed)
        assertEquals(1, added)
    }

    @Test
    fun givenAppOfAnotherUser_whenShown_thenItsFoldersCanOnlyBeRemoved() {
        show(app, SharedFolderActions())

        composeRule.onNodeWithText("DCIM/Camera").assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.jail_folders_add)).assertDoesNotExist()
    }

    @Test
    fun givenStorageNotIsolated_whenShown_thenThereIsNothingToShare() {
        show(app.copy(items = app.items + (SandboxItem.STORAGE to SandboxMode.OFF)), SharedFolderActions(onAdd = {}))

        composeRule.onNodeWithText(text(R.string.jail_folders_title)).assertDoesNotExist()
        composeRule.onNodeWithText("DCIM/Camera").assertDoesNotExist()
    }

    private fun tree(documentId: String, authority: String = "com.android.externalstorage.documents"): Uri = DocumentsContract.buildTreeDocumentUri(authority, documentId)
}
