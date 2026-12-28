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

import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.VOLUME_ROOT

/** A folder an app opened files in. */
internal data class FolderSummary(
    /** The path below the storage volume, as shown: `DCIM/Camera`. */
    val label: String,
    /** Distinct files opened in it, not counting subfolders. */
    val files: Int,
)

/** What an app did with files and the media library in all. */
internal data class FilesSummary(
    /** The app opened a file or was answered by the media library. */
    val obtained: Boolean,
    /** Part of it went to the app's isolated storage. */
    val withheld: Boolean,
    /** The system refused all of it. */
    val refused: Boolean,
    /** The folder most of the opened files are in; null when the app opened none itself. */
    val mainFolder: FolderSummary?,
    /** Distinct paths it only listed, probed or watched, or was denied. */
    val lookedFor: Int,
    /** Some file was opened to be changed, which shows in the file browser only with every access listed. */
    val hasWrite: Boolean,
    val lastSeen: Long,
    val lastObtained: Long?,
    val lastWithheld: Long?,
)

/** Null without any file among [accesses]. */
internal fun filesSummary(accesses: List<Access>): FilesSummary? {
    val files = accesses.filter { it.isFile() }
    if (files.isEmpty()) return null
    val storage = files.filter { it.category == Category.STORAGE }
    val opened = storage.filter { !it.withheld && it.isSuccessfulOpen() }
    val giving = opened + files.filter { it.category == Category.PROVIDER && !it.withheld && it.allowed > 0 }
    val withheld = files.mapNotNull { access -> access.lastWithheld ?: access.lastSeen.takeIf { access.withheld } }
    return FilesSummary(
        obtained = giving.isNotEmpty(),
        withheld = withheld.isNotEmpty(),
        refused = files.none { it.allowed > 0 },
        mainFolder = mainFolder(opened),
        lookedFor = (storage.mapTo(HashSet()) { it.path } - opened.mapTo(HashSet()) { it.path }).size,
        hasWrite = opened.any { it.action == Action.WRITE || it.action == Action.READ_WRITE },
        lastSeen = files.maxOf { it.lastSeen },
        lastObtained = giving.maxOfOrNull { it.lastObtained ?: it.lastSeen },
        lastWithheld = withheld.maxOrNull(),
    )
}

/** The folder with the most of the [opened] files, or of several the one opened last. */
private fun mainFolder(opened: List<Access>): FolderSummary? {
    val (folder, files) = opened.groupBy { it.path.substringBeforeLast('/') }
        .mapValues { (_, files) -> files.distinctBy { it.path }.size to files.maxOf { it.lastSeen } }
        .maxWithOrNull(compareBy({ it.value.first }, { it.value.second })) ?: return null
    val label = VOLUME_ROOT.find(folder)?.let { folder.removePrefix(it.value).removePrefix("/") }?.ifEmpty { null } ?: folder
    return FolderSummary(label, files.first)
}
