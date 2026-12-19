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

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_APP_OP_BLOCKED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.RuntimePermissionChanges.RuntimeLookup

/**
 * Reads uid app-op modes while compensating for Android 15+'s permission-backed
 * `AppOpService.getNonDefaultUidModes` bug: when a runtime permission's derived
 * mode equals the op's framework default, `getUidOps` skips overwriting and can
 * leak a stale persisted mode from `appIdPolicy`.
 *
 * Non-runtime ops and older Android releases pass through unchanged.
 */
internal class UidModeReader(
    private val system: AppOpsSystem,
    private val runtimePermissions: RuntimePermissionChanges,
) {
    class ReadResult(val modes: Map<Int, Int>, val unresolved: Set<Int>)

    private sealed interface Derivation {
        data object Uninstalled : Derivation

        data object Unavailable : Derivation

        data class Exact(val mode: Int) : Derivation

        /** Coarse location could be `MODE_ALLOWED` or `MODE_IGNORED` under fuller fallback. */
        data object AmbiguousDefaultOrIgnored : Derivation

        /** Coarse location without background access is `MODE_IGNORED` or `MODE_FOREGROUND`. */
        data object AmbiguousNonDefault : Derivation
    }

    /** Per-read observation cache so each switch read sees a consistent batch without stale cross-write reuse. */
    private inner class Session(private val uid: Int) {
        private var packagesLoaded = false
        private var packages: List<String>? = null
        private val granted = mutableMapOf<String, Boolean>()
        private val flags = mutableMapOf<String, Int>()
        private val rawModes = mutableMapOf<Int, Boolean>()

        fun packagesOrNull(): List<String>? {
            if (!packagesLoaded) {
                packagesLoaded = true
                packages = runCatching { system.permissions?.packagesOrNull(uid) }.getOrNull()
            }
            return packages
        }

        fun isGranted(permission: String): Boolean {
            val connected = checkNotNull(system.permissions)
            return granted.getOrPut(permission) { connected.isGranted(uid, permission) }
        }

        fun flags(pkg: String, permission: String): Int {
            val connected = checkNotNull(system.permissions)
            return flags.getOrPut(permission) { connected.flags(pkg, permission, uid) }
        }

        fun corroboratesDefault(switchCode: Int, defaultMode: Int): Boolean = rawModes.getOrPut(switchCode) {
            val pkgs = packagesOrNull().orEmpty()
            pkgs.any { pkg -> system.rawOperationMode(switchCode, uid, pkg) == defaultMode }
        }
    }

    fun read(uid: Int, ops: List<GuardedOp>): ReadResult {
        if (ops.isEmpty()) return ReadResult(emptyMap(), emptySet())
        val bySwitch = ops.groupBy { it.switchCode }
        val switches = bySwitch.keys.toIntArray()
        val mapping = system.runtimeAppOpMapping
        if (mapping == RuntimeAppOpMapping.DISABLED) {
            return ReadResult(system.uidModes(uid, switches), emptySet())
        }
        val listing = system.uidModeListing(uid, switches)

        val resolved = listing.orEmpty().toMutableMap()
        val unresolved = mutableSetOf<Int>()
        val session = Session(uid)
        for ((switchCode, group) in bySwitch) {
            val canonical = group.firstOrNull { it.permission != null } ?: continue
            reconcileSwitch(uid, switchCode, canonical, mapping, listing, resolved, unresolved, session, allowRetry = true)
        }
        return ReadResult(resolved, unresolved)
    }

    fun readStrict(uid: Int, ops: List<GuardedOp>): Map<Int, Int> {
        val result = read(uid, ops)
        check(result.unresolved.isEmpty()) { "runtime app op modes cannot be verified" }
        return result.modes
    }

    fun readMode(uid: Int, op: GuardedOp): Int? = readStrict(uid, listOf(op))[op.switchCode] ?: op.defaultMode

    private fun reconcileSwitch(
        uid: Int,
        switchCode: Int,
        op: GuardedOp,
        mapping: RuntimeAppOpMapping,
        listing: Map<Int, Int>?,
        resolved: MutableMap<Int, Int>,
        unresolved: MutableSet<Int>,
        session: Session,
        allowRetry: Boolean,
    ) {
        val listed = resolved[switchCode]
        val runtime = when (val lookup = runtimePermissions.classifyRuntime(op.permission)) {
            RuntimeLookup.NotRuntime -> return

            RuntimeLookup.Unavailable -> {
                if (listing == null || listed != null) unresolved += switchCode
                return
            }

            is RuntimeLookup.Runtime -> lookup
        }
        val defaultMode = op.defaultMode
        if (defaultMode == null) {
            if (listing == null || listed != null) unresolved += switchCode
            return
        }
        // Under AOSP getNonDefaultUidModes, any non-default derived mode is put into the map,
        // so omission from a non-null listing already proves the mode equals defaultMode.
        if (listing != null && listed == null) return

        when (val derivation = deriveMode(session, op.permission!!, runtime.background)) {
            Derivation.Uninstalled -> Unit

            Derivation.Unavailable -> unresolved += switchCode

            Derivation.AmbiguousDefaultOrIgnored -> if (session.corroboratesDefault(switchCode, defaultMode)) {
                resolved.remove(switchCode)
            } else {
                unresolved += switchCode
            }

            Derivation.AmbiguousNonDefault -> if (listing == null || listed !in COARSE_NON_DEFAULT_MODES) {
                unresolved += switchCode
            }

            is Derivation.Exact -> applyExact(
                uid,
                switchCode,
                op,
                mapping,
                listing,
                listed,
                defaultMode,
                derivation.mode,
                resolved,
                unresolved,
                session,
                allowRetry,
            )
        }
    }

    private fun applyExact(
        uid: Int,
        switchCode: Int,
        op: GuardedOp,
        mapping: RuntimeAppOpMapping,
        listing: Map<Int, Int>?,
        listed: Int?,
        defaultMode: Int,
        derived: Int,
        resolved: MutableMap<Int, Int>,
        unresolved: MutableSet<Int>,
        session: Session,
        allowRetry: Boolean,
    ) {
        if (listing == null) {
            if (derived == defaultMode) return
            if (mapping == RuntimeAppOpMapping.ENABLED) {
                resolved[switchCode] = derived
            } else {
                // With unknown mapping and a null listing, checkOperationRaw can also return
                // default when AppOpsService has no UidState yet; never fabricate default.
                unresolved += switchCode
            }
            return
        }
        if (derived == defaultMode) {
            if (mapping == RuntimeAppOpMapping.ENABLED || session.corroboratesDefault(switchCode, defaultMode)) {
                resolved.remove(switchCode)
            } else {
                unresolved += switchCode
            }
            return
        }
        if (derived == listed) return
        // Contradictory non-default modes can happen if permission flags changed mid-read.
        if (allowRetry) {
            val freshListing = system.uidModeListing(uid, intArrayOf(switchCode))
            val freshResolved = freshListing.orEmpty().toMutableMap()
            val freshUnresolved = mutableSetOf<Int>()
            reconcileSwitch(uid, switchCode, op, mapping, freshListing, freshResolved, freshUnresolved, Session(uid), allowRetry = false)
            if (freshUnresolved.isEmpty()) {
                val mode = freshResolved[switchCode]
                if (mode == null) resolved.remove(switchCode) else resolved[switchCode] = mode
                return
            }
        }
        unresolved += switchCode
    }

    private fun deriveMode(session: Session, permission: String, background: String?): Derivation {
        if (system.permissions == null) return Derivation.Unavailable
        val pkgs = session.packagesOrNull() ?: return Derivation.Unavailable
        val pkg = pkgs.firstOrNull() ?: return Derivation.Uninstalled
        return try {
            val bgGranted = background == null || isAppOpGranted(session, pkg, background)
            if (permission == COARSE_LOCATION) {
                deriveCoarseLocationMode(session, pkg, bgGranted)
            } else {
                val fgGranted = isAppOpGranted(session, pkg, permission)
                Derivation.Exact(
                    when {
                        !fgGranted -> MODE_IGNORED
                        bgGranted -> MODE_ALLOWED
                        else -> MODE_FOREGROUND
                    },
                )
            }
        } catch (e: Throwable) {
            system.warn("deriving mode of $permission: ${system.describe(e)}")
            Derivation.Unavailable
        }
    }

    /**
     * `checkUidPermission(ACCESS_COARSE_LOCATION)` applies Android's fuller-permission
     * fallback from `ACCESS_FINE_LOCATION`, while `AppOpService` evaluates direct
     * coarse flags before falling back to fine. Distinguish exact cases from the
     * single ambiguous state where fine is granted but app-op blocked and coarse
     * flags are clear.
     */
    private fun deriveCoarseLocationMode(session: Session, pkg: String, bgGranted: Boolean): Derivation {
        val fineGranted = session.isGranted(FINE_LOCATION)
        val fineAppOpGranted = fineGranted && (session.flags(pkg, FINE_LOCATION) and FLAG_APP_OP_BLOCKED) == 0
        if (fineAppOpGranted) {
            return Derivation.Exact(if (bgGranted) MODE_ALLOWED else MODE_FOREGROUND)
        }
        val coarseObserved = session.isGranted(COARSE_LOCATION)
        val coarseFlagsClear = coarseObserved && (session.flags(pkg, COARSE_LOCATION) and FLAG_APP_OP_BLOCKED) == 0
        if (!coarseFlagsClear) return Derivation.Exact(MODE_IGNORED)
        if (!fineGranted) {
            return Derivation.Exact(if (bgGranted) MODE_ALLOWED else MODE_FOREGROUND)
        }
        return if (bgGranted) Derivation.AmbiguousDefaultOrIgnored else Derivation.AmbiguousNonDefault
    }

    private fun isAppOpGranted(session: Session, pkg: String, permission: String): Boolean = session.isGranted(permission) && (session.flags(pkg, permission) and FLAG_APP_OP_BLOCKED) == 0

    private companion object {
        const val COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"
        const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
        val COARSE_NON_DEFAULT_MODES = setOf(MODE_IGNORED, MODE_FOREGROUND)
    }
}
