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

package li.mercury.bigbrother.core.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.bbd.BbdDataSource
import li.mercury.bigbrother.core.data.bbd.asExternalModel
import li.mercury.bigbrother.core.data.root.RootShell
import li.mercury.bigbrother.core.model.SandboxClearResult
import li.mercury.bigbrother.core.model.SandboxExportResult
import li.mercury.bigbrother.core.model.SandboxStorageListing
import li.mercury.bigbrother.core.model.SandboxStorageSummary
import li.mercury.bigbrother.core.model.userIdOf
import javax.inject.Inject
import javax.inject.Singleton

/** Notifies Android's MediaStore so exported files appear in gallery and file apps. */
internal interface MediaFileScanner {
    suspend fun scanExportRoots(userId: Int)
}

/**
 * Triggers recursive MediaStore indexing on the fixed `BigBrother` export roots
 * for [userId] without passing package names or exported filenames (which
 * `MediaScannerConnection` logs to logcat) and without relying on caller UID
 * profile resolution (which `scan_volume` uses in AOSP MediaProvider).
 */
@Singleton
internal class RootMediaFileScanner @Inject constructor(
    private val rootShell: RootShell,
) : MediaFileScanner {
    override suspend fun scanExportRoots(userId: Int) {
        val command = buildString {
            append("for d in Pictures DCIM Movies Music Download; do ")
            append("p=/storage/emulated/$userId/\$d/BigBrother; ")
            append("[ -d \"\$p\" ] && content call --user $userId --uri content://media --method scan_file --arg \"\$p\" >/dev/null 2>&1 || true; ")
            append("done")
        }
        try {
            rootShell.run(command, label = "media scan", bulk = true)
        } catch (_: RecordsException) {
            // Best-effort indexing: exported files are already safely in shared storage.
        }
    }
}

/** Inspect, export and delete files stored in apps' isolated sandbox directories. */
interface SandboxStorageRepository {
    /** Increments whenever an export or clear modifies isolated storage. */
    val revision: StateFlow<Long>

    suspend fun getSummary(userId: Int? = null): SandboxStorageSummary

    suspend fun listFiles(
        uid: Int,
        packageName: String,
        installId: String? = null,
    ): SandboxStorageListing

    /**
     * Exports [paths] (or all files when null) into shared storage for exact sandbox [uid]
     * (and [installId] when known). When [move] is true, verified unchanged sources are
     * removed from isolated storage.
     */
    suspend fun exportFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        move: Boolean,
        installId: String? = null,
    ): SandboxExportResult

    /** Deletes [paths] (or all user files when null) from exact sandbox [uid] (and [installId] when known). */
    suspend fun clearFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        installId: String? = null,
    ): SandboxClearResult
}

@Singleton
internal class RootSandboxStorageRepository @Inject constructor(
    private val bbd: BbdDataSource,
    private val mediaScanner: MediaFileScanner,
) : SandboxStorageRepository {
    private val _revision = MutableStateFlow(0L)
    override val revision: StateFlow<Long> = _revision.asStateFlow()

    override suspend fun getSummary(userId: Int?): SandboxStorageSummary = bbd.getSandboxStorageSummary(userId).asExternalModel()

    override suspend fun listFiles(
        uid: Int,
        packageName: String,
        installId: String?,
    ): SandboxStorageListing = bbd.listSandboxFiles(uid, packageName, installId).asExternalModel()

    override suspend fun exportFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        move: Boolean,
        installId: String?,
    ): SandboxExportResult {
        val result = bbd.exportSandboxFiles(uid, packageName, paths, move, installId).asExternalModel()
        if (result.exported > 0) {
            mediaScanner.scanExportRoots(userIdOf(uid))
        }
        if (result.removed > 0 || result.exported > 0) {
            _revision.value++
        }
        return result
    }

    override suspend fun clearFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        installId: String?,
    ): SandboxClearResult {
        val result = bbd.clearSandboxFiles(uid, packageName, paths, installId).asExternalModel()
        if (result.deleted > 0) {
            _revision.value++
        }
        return result
    }
}
