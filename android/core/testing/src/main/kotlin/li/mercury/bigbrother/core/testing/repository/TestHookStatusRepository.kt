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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScopes

class TestHookStatusRepository : HookStatusRepository {
    val framework = MutableStateFlow(HookScopes())
    var reads = 0
        private set
    var checks = 0
        private set
    var ready: Boolean? = null
    override val scopes = framework.onStart { reads++ }

    var replacesOldHooks = false
        private set
    override fun replaceOldHooks() {
        replacesOldHooks = true
    }

    /** The packages of each request, in order. A request waits for [answer]. */
    val requests = mutableListOf<Set<String>>()
    var answer = CompletableDeferred<Boolean>()
    override suspend fun requestScopes(packages: Set<String>): Boolean {
        requests += packages
        return answer.await()
    }

    var launcher: String? = null
    override suspend fun launcherActivity(manager: HookManager): String? = launcher

    override suspend fun checkContacts(): Boolean {
        checks++
        return ready ?: throw RecordsException.CommandFailed()
    }
}
