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

package li.mercury.bigbrother.core.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.model.HookScopes

/** Each visible screen owns its refreshes. Slow manager calls never delay the rest of the screen. */
class ScopeMonitor(source: Flow<HookScopes>) {
    private val requests = MutableStateFlow(0L)

    // Retain the visible list across a long visit to the manager. The first
    // read on return replaces it, including when the framework disconnected.
    private var last: HookScopes? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    val scopes: Flow<HookScopes?> = requests.flatMapLatest { request ->
        if (request == 0L) emptyFlow() else source
    }.onEach { last = it }.onStart<HookScopes?> { emit(last) }

    fun refresh() = requests.update { it + 1 }
    fun pause() {
        requests.value = 0L
    }
}
