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

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.CacheDir
import li.mercury.bigbrother.core.common.di.FilesDir
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.IO
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.common.logging.LOG_DIR
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.bbd.BbdDataSource
import li.mercury.bigbrother.core.model.LoadFailure
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

/** What is needed to look into a problem, gathered for a bug report. */
interface DiagnosticsRepository {
    /**
     * A zip, in the cache directory under `exports/`, of the app's log, the
     * end of the daemon's log, the daemon's status, the state of the module's
     * files, and the versions of the app, the module and the system. The user
     * decides whether to share it.
     */
    suspend fun exportLogs(): File
}

internal class ZipDiagnosticsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @FilesDir private val filesDir: File,
    @CacheDir private val cacheDir: File,
    private val bbd: BbdDataSource,
    private val moduleRepository: ModuleRepository,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : DiagnosticsRepository {
    override suspend fun exportLogs(): File = withContext(ioDispatcher) {
        try {
            writeArchive()
        } catch (_: IOException) {
            throw RecordsException.CommandFailed(LoadFailure.Operation.LOG_EXPORT_FAILED)
        }
    }

    private suspend fun writeArchive(): File {
        // Read through root before anything is written: each is optional,
        // and a device without root still gets the app's own log.
        val diagnostics = bbd.getDiagnostics()
        val moduleDescription = try {
            moduleRepository.installedVersion()
        } catch (_: RecordsException) {
            "not installed or not readable"
        }
        val about = about(moduleDescription)
        val directory = File(cacheDir, EXPORT_DIR)
        // One export at a time: an earlier one has been shared, or not.
        directory.deleteRecursively()
        directory.mkdirs()
        val name = "big-brother-logs-${LocalDateTime.now().format(FILE_TIME)}.zip"
        val zip = File(directory, name)
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            out.add("about.txt", about)
            diagnostics.log?.let { out.add("daemon/bbd.log", it) }
            diagnostics.stats?.let { out.add("daemon/stats.json", it) }
            diagnostics.state?.let { out.add("daemon/state.txt", it) }
            File(filesDir, LOG_DIR).listFiles().orEmpty().sortedBy { it.name }.forEach { file ->
                out.putNextEntry(ZipEntry("app/${file.name}"))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        Timber.i("Logs exported: %d KB", zip.length() / 1024)
        return zip
    }

    private fun about(moduleDescription: String): String {
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        return buildString {
            appendLine("App: ${app.versionName} (${app.longVersionCode})")
            appendLine("Module: $moduleDescription")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Kernel: ${System.getProperty("os.version")}")
        }
    }

    private fun ZipOutputStream.add(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray())
        closeEntry()
    }

    private companion object {
        const val EXPORT_DIR = "exports"
        val FILE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
