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

package li.mercury.bigbrother.catalog

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.PermissionState
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.Targets
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.Values
import java.util.concurrent.TimeUnit

/**
 * What a guarded uid is held to, the modes saved for it when known with
 * the grants they were saved at, and the states of the permissions this
 * program took from it itself, of which those [chosen] were found
 * changed by the user since. [held] are the permissions it is known
 * to have held revoked and fixed, and not given back since. [reported]
 * has the state last reported for each permission found changed.
 */
internal data class GuardState(
    val saved: List<Pair<String, Int?>>?,
    val targets: Targets,
    val tookPermissions: Map<String, PermissionState> = emptyMap(),
    val savedGrants: Map<String, Int> = emptyMap(),
    val chosen: Set<String> = emptySet(),
    val held: Set<String> = emptySet(),
    val reported: Map<String, PermissionState> = emptyMap(),
    val persisted: Map<String, PermissionState> = emptyMap(),
    val retries: GuardRetries = GuardRetries(),
) {
    /** What to give [permission] back as, the daemon having sent [sent]. */
    fun toGiveBack(permission: String, sent: PermissionState?): PermissionState? {
        val local = tookPermissions[permission]
        val changedHere = permission in chosen
        // A replacement helper may only know the services granted since it started.
        if (changedHere && sent != null && local != null && AppOpsGuardProtocol.isSpecialAccess(permission)) {
            return PermissionState.ofServices(sent.services + local.services)
        }
        return AppOpsGuardProtocol.stateToGiveBack(sent, local, changedHere)
    }

    fun savedValues(): Values = Values(checkNotNull(saved), tookPermissions.toList(), savedGrants)

    fun retriesFor(next: Targets): GuardRetries = if (targets.ops == next.ops && targets.permissions == next.permissions) retries else GuardRetries()

    fun findChoice(permission: String, found: PermissionState?): PermissionState? {
        val runtime = !AppOpsGuardProtocol.isSpecialAccess(permission)
        if (runtime && found?.granted == true) retries.noteSuspendedGrant(permission)
        val wasHeld = runtime && (permission in held || retries.wasGrantedWhileSuspended(permission))
        return AppOpsGuardProtocol.chosenWhileHeld(found, wasHeld)
    }
}

/** Per-UID retry budget for destructive restrictions that can end processes or unbind services. */
internal class GuardRetries {
    private val attempts = mutableMapOf<String, ArrayDeque<Long>>()
    private val suspended = mutableMapOf<String, Boolean>()

    fun suspended(name: String): Boolean = name in suspended

    // After suspension only a revocation from a known grant can be
    // distinguished from an earlier partial hold by this helper.
    fun noteSuspendedGrant(name: String) {
        if (suspended(name)) suspended[name] = true
    }

    fun wasGrantedWhileSuspended(name: String): Boolean = suspended[name] == true

    fun observedHeld(name: String) {
        if (name !in attempts) attempts[name] = ArrayDeque()
    }

    fun mayWrite(name: String, now: Long): Boolean {
        if (suspended(name)) return false
        val previous = attempts[name]
        if (previous == null) {
            observedHeld(name)
            return true
        }
        while (previous.firstOrNull()?.let { now - it >= RETRY_WINDOW } == true) previous.removeFirst()
        // Allow brief policy syncs, but do not periodically resume writes
        // once they have been killing processes or unbinding services.
        if (previous.size == RETRY_LIMIT) {
            suspended[name] = false
            return false
        }
        previous.addLast(now)
        return true
    }

    private companion object {
        const val RETRY_LIMIT = 3
        val RETRY_WINDOW = TimeUnit.MINUTES.toNanos(10)
    }
}
