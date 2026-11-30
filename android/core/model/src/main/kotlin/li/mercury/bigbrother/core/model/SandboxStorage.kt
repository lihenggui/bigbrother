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

package li.mercury.bigbrother.core.model

/** Broad file type reported by `bbd sandbox storage list`. */
enum class SandboxFileKind(val id: String) {
    IMAGE("image"),
    VIDEO("video"),
    AUDIO("audio"),
    DOCUMENT("document"),
    OTHER("other"),
    ;

    companion object {
        fun fromId(id: String): SandboxFileKind = entries.firstOrNull { it.id == id } ?: OTHER
    }
}

/** One user file stored inside an app's isolated storage directory. */
data class SandboxFile(
    val path: String,
    val size: Long,
    /** Last modification time, in seconds since the Unix epoch. */
    val modifiedTs: Long,
    val kind: SandboxFileKind,
) {
    val name: String get() = path.substringAfterLast('/')
    val folder: String get() = path.substringBeforeLast('/', "")
}

/** Per-app summary of files stored in isolated storage. */
data class SandboxAppStorage(
    val uid: Int,
    val packageName: String,
    val enabled: Boolean,
    val fileCount: Int,
    val totalBytes: Long,
    val truncated: Boolean = false,
    val omitted: Int = 0,
    val installId: String = "",
) {
    val userId: Int get() = userIdOf(uid)
    val hasContent: Boolean get() = fileCount > 0 || omitted > 0 || truncated
}

/** Summary of isolated storage across apps, plus Android users whose storage is locked. */
data class SandboxStorageSummary(
    val apps: List<SandboxAppStorage> = emptyList(),
    val lockedUsers: Set<Int> = emptySet(),
)

/** Detailed file listing for one app's isolated storage. */
data class SandboxStorageListing(
    val uid: Int,
    val packageName: String,
    val enabled: Boolean,
    val totalBytes: Long,
    val truncated: Boolean = false,
    val omitted: Int = 0,
    val files: List<SandboxFile> = emptyList(),
    val installId: String = "",
)

/** Result of exporting files from isolated storage to shared storage. */
data class SandboxExportResult(
    val exported: Int,
    val removed: Int,
    val kept: Int,
    val skipped: Int,
    val totalBytes: Long,
    val truncated: Boolean = false,
    val exportedPaths: List<String> = emptyList(),
    /** Non-null when an earlier batch succeeded before a later batch failed. */
    val partialFailure: LoadFailure? = null,
)

/** Result of deleting files from isolated storage. */
data class SandboxClearResult(
    val deleted: Int,
    val freedBytes: Long,
    val truncated: Boolean = false,
    /** Non-null when an earlier batch succeeded before a later batch failed. */
    val partialFailure: LoadFailure? = null,
)
