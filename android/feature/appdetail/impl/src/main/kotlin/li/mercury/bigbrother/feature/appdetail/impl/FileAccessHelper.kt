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

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.FileAccessRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.ui.OpenFileResult
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.openFile

/**
 * Shared cancellation-safe handler for obtaining all-files access before opening
 * a recorded file path, used by both [AppFilesViewModel] and [AppRecordsViewModel].
 */
internal class FileAccessRequester(
    private val fileAccessRepository: FileAccessRepository,
    private val scope: CoroutineScope,
    private val onResult: (FileAccessResult?) -> Unit,
) {
    private var job: Job? = null

    fun ensureAccess(path: String) {
        if (!path.startsWith('/')) return
        job?.cancel()
        onResult(null)
        job = scope.launch {
            val result = try {
                fileAccessRepository.ensureAllFilesAccess()
                FileAccessResult.Granted(path)
            } catch (e: RecordsException) {
                FileAccessResult.Failed(e.toLoadFailure())
            }
            ensureActive()
            onResult(result)
        }
    }
}

/** Handles one-shot [FileAccessResult] events by opening the file or showing an error toast. */
@Composable
internal fun FileAccessResultEffect(
    result: FileAccessResult?,
    onConsume: (FileAccessResult) -> Unit,
) {
    val context = LocalContext.current
    val failureText = (result as? FileAccessResult.Failed)?.let { failureReason(it.failure) }
    val fileMissing = stringResource(R.string.open_file_missing)
    val noFileViewer = stringResource(R.string.open_file_no_viewer)
    LaunchedEffect(result) {
        val openResult = when (result) {
            is FileAccessResult.Granted -> openFile(context, result.path)
            is FileAccessResult.Failed -> null
            null -> return@LaunchedEffect
        }
        val message = when (openResult) {
            OpenFileResult.OPENED -> null
            OpenFileResult.MISSING -> fileMissing
            OpenFileResult.NO_VIEWER -> noFileViewer
            null -> failureText
        }
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        onConsume(result)
    }
}
