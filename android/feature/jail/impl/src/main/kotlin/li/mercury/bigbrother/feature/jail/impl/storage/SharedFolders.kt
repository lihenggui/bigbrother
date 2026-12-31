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

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.feature.jail.impl.LinkRow
import li.mercury.bigbrother.feature.jail.impl.R

/** What the rows of an app's shared folders do; [onAdd] is null where no folder can be picked for the app. */
internal class SharedFolderActions(
    val onAdd: (() -> Unit)? = null,
    val onRemove: (String) -> Unit = {},
)

/**
 * Adds folders with the system picker, which shows the storage of the user
 * this app runs as: [ownUser] is whether the isolated app is of that user.
 */
@Composable
internal fun sharedFolderActions(
    ownUser: Boolean,
    onShare: (String?) -> Unit,
    onPickerOff: () -> Unit,
    onRemove: (String) -> Unit,
): SharedFolderActions {
    val picker = rememberLauncherForActivityResult(OpenLocalTree) { tree -> tree?.let { onShare(sharedFolderOf(it)) } }
    return remember(ownUser, picker, onPickerOff, onRemove) {
        val pick = {
            try {
                picker.launch(null)
            } catch (_: ActivityNotFoundException) {
                onPickerOff()
            }
        }
        SharedFolderActions(onAdd = pick.takeIf { ownUser }, onRemove = onRemove)
    }
}

/** Only what is on the device can be shared, not the folders of a cloud service. */
private object OpenLocalTree : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** The folder the picker returned, from the top of the internal storage; null if it is somewhere else. */
internal fun sharedFolderOf(tree: Uri): String? {
    if (tree.authority != "com.android.externalstorage.documents" || !DocumentsContract.isTreeUri(tree)) return null
    val (root, path) = DocumentsContract.getTreeDocumentId(tree).split(':', limit = 2).takeIf { it.size == 2 } ?: return null
    val folder = when (root) {
        "primary" -> path

        // Some devices list the documents folder as a place of its own.
        "home" -> if (path.isEmpty()) "Documents" else "Documents/$path"

        else -> return null
    }
    return folder.ifEmpty { null }
}

/** The folders of the device's storage an app with isolated storage reads and writes. */
internal fun LazyListScope.sharedFoldersSection(app: SandboxedApp, actions: SharedFolderActions) {
    if (!app.modeOf(SandboxItem.STORAGE).isOn) return
    val folders = app.sharedFolders
    val count = folders.size + if (actions.onAdd != null) 1 else 0
    if (count == 0) return
    item(key = "folders_header", contentType = "section") {
        SectionHeader(stringResource(R.string.jail_folders_title), Modifier.animatedRow(this, MaterialTheme.motionScheme))
    }
    folders.forEachIndexed { index, folder ->
        item(key = "folder:$folder", contentType = "folder") {
            SharedFolderRow(folder, index, count, { actions.onRemove(folder) }, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
    }
    actions.onAdd?.let { onAdd ->
        item(key = "folder_add", contentType = "folder-add") {
            LinkRow(
                title = stringResource(R.string.jail_folders_add),
                supporting = stringResource(R.string.jail_folders_add_detail),
                onClick = onAdd,
                index = count - 1,
                count = count,
                leading = { ShapedIcon(Icons.Filled.Add) },
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SharedFolderRow(folder: String, index: Int, count: Int, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { ShapedIcon(Icons.Outlined.FolderShared) },
        trailingContent = {
            IconButton(onClick = onRemove) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.jail_folders_remove, folder))
            }
        },
        verticalAlignment = Alignment.CenterVertically,
    ) { Text(folder, modifier = Modifier.rawTextSemantics(folder)) }
}
