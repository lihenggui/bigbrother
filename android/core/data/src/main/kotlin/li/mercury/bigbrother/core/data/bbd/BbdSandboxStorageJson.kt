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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import li.mercury.bigbrother.core.data.root.daemonCommandFailure
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.SandboxFileKind

@Serializable
private data class RawSandboxStorageSummary(
    val apps: List<RawSandboxAppStorage>,
    @SerialName("locked_users") val lockedUsers: Set<Int> = emptySet(),
)

@Serializable
private data class RawSandboxAppStorage(
    val uid: Int,
    @SerialName("package") val packageName: String,
    @SerialName("install_id") val installId: String = "",
    val enabled: Boolean,
    @SerialName("file_count") val fileCount: Int,
    @SerialName("total_bytes") val totalBytes: Long,
    val truncated: Boolean = false,
    val omitted: Int = 0,
)

@Serializable
private data class RawSandboxStorageListing(
    @SerialName("can_import") val canImport: Boolean = false,
    val uid: Int,
    @SerialName("package") val packageName: String,
    @SerialName("install_id") val installId: String = "",
    val enabled: Boolean,
    @SerialName("total_bytes") val totalBytes: Long,
    val truncated: Boolean = false,
    val omitted: Int = 0,
    val files: List<RawSandboxFile>,
)

@Serializable
private data class RawSandboxFile(
    val path: String,
    val size: Long,
    @SerialName("modified_ts") val modifiedTs: Long,
    val kind: String = "",
)

@Serializable
private data class RawSandboxExportResult(
    val exported: Int,
    val removed: Int,
    val kept: Int,
    val skipped: Int,
    @SerialName("total_bytes") val totalBytes: Long,
    val truncated: Boolean = false,
    @SerialName("exported_paths") val exportedPaths: List<String> = emptyList(),
    @SerialName("partial_error") val partialError: String = "",
)

@Serializable
private data class RawSandboxClearResult(
    val deleted: Int,
    @SerialName("freed_bytes") val freedBytes: Long,
    val truncated: Boolean = false,
    @SerialName("partial_error") val partialError: String = "",
)

internal fun parseBbdSandboxStorageSummary(raw: String): BbdSandboxStorageSummary {
    val decoded = bbdJson.decodeFromString<RawSandboxStorageSummary>(raw)
    return BbdSandboxStorageSummary(
        apps = decoded.apps.map { app ->
            BbdSandboxAppStorage(
                uid = app.uid,
                packageName = app.packageName,
                installId = app.installId,
                enabled = app.enabled,
                fileCount = app.fileCount,
                totalBytes = app.totalBytes,
                truncated = app.truncated,
                omitted = app.omitted,
            )
        },
        lockedUsers = decoded.lockedUsers,
    )
}

internal fun parseBbdSandboxStorageListing(raw: String): BbdSandboxStorageListing {
    val decoded = bbdJson.decodeFromString<RawSandboxStorageListing>(raw)
    return BbdSandboxStorageListing(
        canImport = decoded.canImport,
        uid = decoded.uid,
        packageName = decoded.packageName,
        installId = decoded.installId,
        enabled = decoded.enabled,
        totalBytes = decoded.totalBytes,
        truncated = decoded.truncated,
        omitted = decoded.omitted,
        files = decoded.files.map { file ->
            BbdSandboxFile(
                path = file.path,
                size = file.size,
                modifiedTs = file.modifiedTs,
                kind = SandboxFileKind.fromId(file.kind),
            )
        },
    )
}

internal fun parseBbdSandboxExportResult(raw: String): BbdSandboxExportResult {
    val decoded = bbdJson.decodeFromString<RawSandboxExportResult>(raw)
    return BbdSandboxExportResult(
        exported = decoded.exported,
        removed = decoded.removed,
        kept = decoded.kept,
        skipped = decoded.skipped,
        totalBytes = decoded.totalBytes,
        truncated = decoded.truncated,
        exportedPaths = decoded.exportedPaths,
        partialFailure = decoded.partialError.takeIf { it.isNotBlank() }?.let { daemonCommandFailure(it).toLoadFailure() },
    )
}

internal fun parseBbdSandboxClearResult(raw: String): BbdSandboxClearResult {
    val decoded = bbdJson.decodeFromString<RawSandboxClearResult>(raw)
    return BbdSandboxClearResult(
        deleted = decoded.deleted,
        freedBytes = decoded.freedBytes,
        truncated = decoded.truncated,
        partialFailure = decoded.partialError.takeIf { it.isNotBlank() }?.let { daemonCommandFailure(it).toLoadFailure() },
    )
}
