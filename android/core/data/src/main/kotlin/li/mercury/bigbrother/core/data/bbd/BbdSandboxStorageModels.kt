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

package li.mercury.bigbrother.core.data.bbd

import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxAppStorage
import li.mercury.bigbrother.core.model.SandboxClearResult
import li.mercury.bigbrother.core.model.SandboxExportResult
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxStorageListing
import li.mercury.bigbrother.core.model.SandboxStorageSummary

internal data class BbdSandboxAppStorage(
    val uid: Int,
    val packageName: String,
    val installId: String,
    val enabled: Boolean,
    val fileCount: Int,
    val totalBytes: Long,
    val truncated: Boolean,
    val omitted: Int,
)

internal fun BbdSandboxAppStorage.asExternalModel(): SandboxAppStorage = SandboxAppStorage(
    uid = uid,
    packageName = packageName,
    enabled = enabled,
    fileCount = fileCount,
    totalBytes = totalBytes,
    truncated = truncated,
    omitted = omitted,
    installId = installId,
)

internal data class BbdSandboxStorageSummary(
    val apps: List<BbdSandboxAppStorage>,
    val lockedUsers: Set<Int>,
)

internal fun BbdSandboxStorageSummary.asExternalModel(): SandboxStorageSummary = SandboxStorageSummary(
    apps = apps.map { it.asExternalModel() },
    lockedUsers = lockedUsers,
)

internal data class BbdSandboxFile(
    val path: String,
    val size: Long,
    val modifiedTs: Long,
    val kind: SandboxFileKind,
)

internal fun BbdSandboxFile.asExternalModel(): SandboxFile = SandboxFile(
    path = path,
    size = size,
    modifiedTs = modifiedTs,
    kind = kind,
)

internal data class BbdSandboxStorageListing(
    val uid: Int,
    val packageName: String,
    val installId: String,
    val enabled: Boolean,
    val totalBytes: Long,
    val truncated: Boolean,
    val omitted: Int,
    val files: List<BbdSandboxFile>,
)

internal fun BbdSandboxStorageListing.asExternalModel(): SandboxStorageListing = SandboxStorageListing(
    uid = uid,
    packageName = packageName,
    enabled = enabled,
    totalBytes = totalBytes,
    truncated = truncated,
    omitted = omitted,
    files = files.map { it.asExternalModel() },
    installId = installId,
)

internal data class BbdSandboxExportResult(
    val exported: Int,
    val removed: Int,
    val kept: Int,
    val skipped: Int,
    val totalBytes: Long,
    val truncated: Boolean,
    val exportedPaths: List<String>,
    val partialFailure: LoadFailure? = null,
)

internal fun BbdSandboxExportResult.asExternalModel(): SandboxExportResult = SandboxExportResult(
    exported = exported,
    removed = removed,
    kept = kept,
    skipped = skipped,
    totalBytes = totalBytes,
    truncated = truncated,
    exportedPaths = exportedPaths,
    partialFailure = partialFailure,
)

internal data class BbdSandboxClearResult(
    val deleted: Int,
    val freedBytes: Long,
    val truncated: Boolean,
    val partialFailure: LoadFailure? = null,
)

internal fun BbdSandboxClearResult.asExternalModel(): SandboxClearResult = SandboxClearResult(
    deleted = deleted,
    freedBytes = freedBytes,
    truncated = truncated,
    partialFailure = partialFailure,
)
