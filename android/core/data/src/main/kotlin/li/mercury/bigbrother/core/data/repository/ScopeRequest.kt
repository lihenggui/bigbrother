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

import io.github.libxposed.service.XposedService
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import kotlin.time.Duration.Companion.minutes

/** The framework's notification can stay for an hour. The page does not wait that long. */
private val ANSWER_TIMEOUT = 2.minutes

/**
 * Sends [request] and waits until all of [packages] are approved. False if one is refused, the framework
 * disconnects or the user does not answer.
 *
 * Vector 2.2 asks about every package separately and answers once for each. Later versions answer once for the list.
 */
internal suspend fun awaitScopes(
    packages: Set<String>,
    disconnected: Flow<Any>,
    request: (XposedService.OnScopeEventListener) -> Unit,
): Boolean {
    // Null is a refusal. Answers come from Binder threads, possibly after the wait has ended.
    val answers = Channel<List<String>?>(Channel.UNLIMITED)
    try {
        request(object : XposedService.OnScopeEventListener {
            override fun onScopeRequestApproved(approved: List<String>) {
                answers.trySend(approved)
            }

            override fun onScopeRequestFailed(message: String) {
                answers.trySend(null)
            }
        })
    } catch (e: RuntimeException) {
        Timber.w(e, "Could not request module scopes")
        return false
    }
    val waiting = packages.toMutableSet()
    val last = withTimeoutOrNull(ANSWER_TIMEOUT) {
        merge(answers.receiveAsFlow(), disconnected.map { null }).first { approved ->
            approved?.let(waiting::removeAll)
            approved == null || waiting.isEmpty()
        }
    }
    return last != null
}
