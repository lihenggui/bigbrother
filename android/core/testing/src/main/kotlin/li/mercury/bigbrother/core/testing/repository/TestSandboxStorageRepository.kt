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

package li.mercury.bigbrother.core.testing.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.SandboxStorageRepository
import li.mercury.bigbrother.core.model.ImportResult
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.PickedDocument
import li.mercury.bigbrother.core.model.SandboxAppStorage
import li.mercury.bigbrother.core.model.SandboxClearResult
import li.mercury.bigbrother.core.model.SandboxExportResult
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxStorageListing
import li.mercury.bigbrother.core.model.SandboxStorageSummary
import li.mercury.bigbrother.core.model.userIdOf

/** Test fake for [SandboxStorageRepository] keyed by exact sandbox UID and package. */
class TestSandboxStorageRepository : SandboxStorageRepository {
    var onImport: (suspend () -> Unit)? = null
    val imports = mutableListOf<Pair<String, String>>()
    override suspend fun inspect(uri: String): PickedDocument = PickedDocument(uri, "demo.txt", 4)
    override suspend fun importFile(uid: Int, packageName: String, installId: String, document: PickedDocument): ImportResult {
        imports.add(installId to document.name)
        onImport?.invoke()
        return ImportResult.COPIED
    }
    private val _revision = MutableStateFlow(0L)
    override val revision: StateFlow<Long> = _revision.asStateFlow()
    var summary: SandboxStorageSummary = SandboxStorageSummary()
    var summaryFailure: Throwable? = null
    var onGetSummary: (suspend () -> Unit)? = null

    val listings: MutableMap<Pair<Int, String>, SandboxStorageListing> = mutableMapOf()
    var listFailure: Throwable? = null
    var onListFiles: (suspend () -> Unit)? = null

    var exportFailure: Throwable? = null
    var exportOverride: ((Int, String, List<String>?, Boolean) -> SandboxExportResult)? = null

    var clearFailure: Throwable? = null
    var clearOverride: ((Int, String, List<String>?) -> SandboxClearResult)? = null

    val exportCalls: MutableList<ExportCall> = mutableListOf()
    val clearCalls: MutableList<ClearCall> = mutableListOf()

    data class ExportCall(
        val uid: Int,
        val packageName: String,
        val paths: List<String>?,
        val move: Boolean,
        val installId: String? = null,
    )

    data class ClearCall(
        val uid: Int,
        val packageName: String,
        val paths: List<String>?,
        val installId: String? = null,
    )

    fun setAppFiles(
        uid: Int,
        packageName: String,
        enabled: Boolean,
        files: List<SandboxFile>,
        truncated: Boolean = false,
        omitted: Int = 0,
        installId: String = "",
    ) {
        val totalBytes = files.sumOf { it.size }
        listings[uid to packageName] = SandboxStorageListing(
            canImport = enabled && installId.isNotEmpty(),
            uid = uid,
            packageName = packageName,
            enabled = enabled,
            totalBytes = totalBytes,
            truncated = truncated,
            omitted = omitted,
            files = files,
            installId = installId,
        )
        val appSummary = SandboxAppStorage(
            uid = uid,
            packageName = packageName,
            enabled = enabled,
            fileCount = files.size,
            totalBytes = totalBytes,
            truncated = truncated,
            omitted = omitted,
            installId = installId,
        )
        val others = summary.apps.filterNot { it.uid == uid && it.packageName == packageName }
        summary = summary.copy(apps = others + appSummary)
    }

    override suspend fun getSummary(userId: Int?): SandboxStorageSummary {
        onGetSummary?.invoke()
        summaryFailure?.let { throw it }
        if (userId == null) return summary
        return SandboxStorageSummary(
            apps = summary.apps.filter { it.userId == userId },
            lockedUsers = summary.lockedUsers.filterTo(mutableSetOf()) { it == userId },
        )
    }

    override suspend fun listFiles(
        uid: Int,
        packageName: String,
        installId: String?,
    ): SandboxStorageListing {
        onListFiles?.invoke()
        listFailure?.let { throw it }
        val listing = listings[uid to packageName] ?: return SandboxStorageListing(
            uid = uid,
            packageName = packageName,
            enabled = true,
            totalBytes = 0,
            files = emptyList(),
        )
        verifyInstallId(listing, installId)
        return listing
    }

    override suspend fun exportFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        move: Boolean,
        installId: String?,
    ): SandboxExportResult {
        exportCalls += ExportCall(uid, packageName, paths, move, installId)
        exportFailure?.let { throw it }
        val current = listings[uid to packageName]
        if (current != null) verifyInstallId(current, installId)
        exportOverride?.let { return it(uid, packageName, paths, move) }
        if (current == null) return SandboxExportResult(0, 0, 0, 0, 0)
        val selected = if (paths == null) current.files else current.files.filter { it.path in paths }
        val bytes = selected.sumOf { it.size }
        val userId = userIdOf(uid)
        val exportedPaths = selected.map { "/storage/emulated/$userId/Download/BigBrother/$packageName/${it.path}" }
        if (move) {
            val remaining = current.files - selected.toSet()
            setAppFiles(current.uid, packageName, current.enabled, remaining, current.truncated, current.omitted, current.installId)
        }
        if (selected.isNotEmpty()) _revision.update { it + 1 }
        return SandboxExportResult(
            exported = selected.size,
            removed = if (move) selected.size else 0,
            kept = 0,
            skipped = 0,
            totalBytes = bytes,
            truncated = current.truncated,
            exportedPaths = exportedPaths,
        )
    }

    override suspend fun clearFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        installId: String?,
    ): SandboxClearResult {
        clearCalls += ClearCall(uid, packageName, paths, installId)
        clearFailure?.let { throw it }
        val current = listings[uid to packageName]
        if (current != null) verifyInstallId(current, installId)
        clearOverride?.let { return it(uid, packageName, paths) }
        if (current == null) return SandboxClearResult(0, 0)
        val selected = if (paths == null) current.files else current.files.filter { it.path in paths }
        val remaining = current.files - selected.toSet()
        setAppFiles(
            current.uid,
            packageName,
            current.enabled,
            remaining,
            current.truncated,
            if (paths == null) 0 else current.omitted,
            current.installId,
        )
        if (selected.isNotEmpty()) _revision.update { it + 1 }
        return SandboxClearResult(
            deleted = selected.size,
            freedBytes = selected.sumOf { it.size },
            truncated = current.truncated,
        )
    }

    private fun verifyInstallId(listing: SandboxStorageListing, installId: String?) {
        if (!installId.isNullOrBlank() && listing.installId.isNotBlank() && listing.installId != installId) {
            throw RecordsException.CommandFailed(LoadFailure.Operation.COMMAND_FAILED)
        }
    }
}
