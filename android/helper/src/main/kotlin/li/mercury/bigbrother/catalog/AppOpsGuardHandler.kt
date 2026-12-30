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

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.Command
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_DEFAULT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.OpState
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.PermissionState
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.Targets
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.Values
import li.mercury.bigbrother.catalog.Taking.HoldResult
import java.util.concurrent.ConcurrentHashMap

/**
 * Carries out [AppOpsGuard]'s commands and checks on what [system] reports
 * and changes. The caller serializes access to each app's state.
 */
internal class AppOpsGuardHandler(
    private val system: AppOpsSystem,
    private val supervised: Boolean = false,
    private val now: () -> Long = System::nanoTime,
) {
    /** The guarded uids. */
    private val guarded = ConcurrentHashMap<Int, GuardState>()

    private data class Prepared(val targets: Targets, val values: Values)

    private val prepared = ConcurrentHashMap<Int, Prepared>()

    /** The unheld ops last printed for each guarded uid. */
    private val reported = ConcurrentHashMap<Int, List<String>>()

    /** What [holdAtOnce] may set again for each guarded uid. */
    private val atOnce = ConcurrentHashMap<Int, HeldAtOnce>()

    private val ops get() = system.ops

    private val runtimePermissions = RuntimePermissionChanges(system)

    private val modeReader = UidModeReader(system, runtimePermissions)

    /** The permissions a check reports unheld for a uid the system grants them ([watch]). */
    @Volatile
    private var watched: Set<String> = emptySet()

    /** What takes [name] from an app and gives it back. */
    private fun taking(name: String): Taking = if (AppOpsGuardProtocol.isSpecialAccess(name)) system.specialAccess() else runtimePermissions

    private fun beforeSet(uid: Int, targets: Targets): GuardState {
        val guard = guarded[uid]
        // A uid taken over with verify already has recovery values at the daemon.
        check(guard == null || guard.saved != null) { "already guarded, with nothing saved" }
        return GuardState(
            saved = guard?.saved ?: AppOpsGuardProtocol.savedModes(states(uid)),
            targets = targets,
            tookPermissions = statesBefore(uid, targets.permissions, guard?.tookPermissions.orEmpty()),
            savedGrants = guard?.savedGrants ?: grantModes(uid),
            chosen = guard?.chosen.orEmpty(),
            held = guard?.held.orEmpty() intersect targets.permissions,
            reported = guard?.reported.orEmpty(),
            retries = guard?.retriesFor(targets) ?: GuardRetries(),
        )
    }

    fun handle(command: Command, transaction: Boolean = false) {
        if (transaction && (command is Command.Set || command is Command.Apply || command is Command.Restore)) {
            val before = checkNotNull(prepared[command.uid]) { "missing transaction preimage" }
            if (before.values != captureValues(command.uid, before.targets)) {
                // Permission policy can land a UID mode change after capture.
                prepared.remove(command.uid)
                system.emit(AppOpsGuardProtocol.staleLine(command.uid))
                return
            }
        }
        when (command) {
            is Command.Capture -> handleCapture(command, transaction)

            is Command.Set -> handleSet(command)

            is Command.Apply -> handleApply(command, transaction)

            is Command.Restore -> handleRestore(command)

            is Command.Verify -> handleVerify(command)

            is Command.Undo -> handleUndo(command)

            is Command.Persisted -> {
                val guard = guarded[command.uid]
                if (guard?.reported?.get(command.permission) == command.state) {
                    guarded[command.uid] = guard.copy(persisted = guard.persisted + (command.permission to command.state))
                }
            }

            // Answered apart from the commands: see AppOpsGuard.
            is Command.Kind -> error("not a command on what the uid is held to")
        }
    }

    private fun captureValues(uid: Int, targets: Targets): Values {
        // Changing a precise-location grant can also make Android update its location switches.
        val location = FINE_LOCATION in targets.permissions
        val related = ops.filter { it.name in targets.ops || (location && it.name in LOCATION_OPS) }
        val modes = modeReader.readStrict(uid, related)
        val requireRuntimeGrants = system.runtimeAppOpMapping != RuntimeAppOpMapping.DISABLED
        val grants = related.mapNotNull { op ->
            if (!requireRuntimeGrants) {
                return@mapNotNull runtimePermissions.grantMode(op, uid)?.let { op.name to it }
            }
            when (runtimePermissions.classifyRuntime(op.permission)) {
                RuntimePermissionChanges.RuntimeLookup.NotRuntime -> null

                RuntimePermissionChanges.RuntimeLookup.Unavailable -> error("runtime permission grants are unavailable")

                is RuntimePermissionChanges.RuntimeLookup.Runtime -> {
                    val mode = runtimePermissions.grantMode(op, uid)
                        ?: error("runtime permission grants are unavailable")
                    op.name to mode
                }
            }
        }.toMap()
        return Values(
            related.map { it.name to modes[it.switchCode] },
            statesBefore(uid, targets.permissions, emptyMap()).toList(),
            grants,
        )
    }

    private fun handleCapture(command: Command.Capture, transaction: Boolean) {
        val uid = command.uid
        val values = if (transaction) {
            captureValues(uid, command.targets).also { prepared[uid] = Prepared(command.targets, it) }
        } else {
            beforeSet(uid, command.targets).savedValues()
        }
        system.emit(AppOpsGuardProtocol.capturedLine(uid, command.request, values))
    }

    private fun handleUndo(command: Command.Undo) {
        val uid = command.uid
        // Stop the failed policy before restoring, even if readback fails.
        guarded.remove(uid)
        reported.remove(uid)
        val modes = orderOpsForRestore(command.values.ops).mapNotNull { (name, mode) ->
            val op = resolveOp(name) ?: return@mapNotNull null
            op to mode
        }.distinctBy { (op, _) -> op.switchCode }
        if (command.mayWrite) {
            for ((name, state) in command.values.permissions) {
                system.restoreItem(name) { taking(name).putBack(uid, name, state) }
            }
            for ((op, mode) in modes) {
                system.restoreItem(op.name) {
                    check(setBack(op, uid, mode, null, emptySet(), exactPreimage = true)) { "app op recovery incomplete" }
                }
            }
        }
        // Restoring a grant can trigger a permission-policy sync. Check
        // the full preimage after the last write before acknowledging.
        for ((name, state) in command.values.permissions) {
            check(taking(name).state(uid, name) == state) { "permission recovery readback changed" }
        }
        for ((op, mode) in modes) {
            check(readMode(op, uid) == (mode ?: op.defaultMode ?: MODE_DEFAULT)) { "app op recovery readback changed" }
        }
        forget(uid)
        system.emit(AppOpsGuardProtocol.restoredLine(uid))
    }

    private fun handleSet(command: Command.Set) {
        val uid = command.uid
        val chosen = takeChosen(uid)
        val targets = command.targets
        val captured = prepared[uid]?.values
        val guard = if (captured == null) {
            beforeSet(uid, targets)
        } else {
            GuardState(
                saved = captured.ops,
                targets = targets,
                tookPermissions = captured.permissions.mapNotNull { (name, state) -> state?.let { name to it } }.toMap(),
                savedGrants = captured.grants,
            )
        }
        // Recorded first: a failure below leaves the uid guarded until it
        // is given back.
        guarded[uid] = guard
        holdOps(uid, initial = true, requireAccepted = true)
        // Reported first, as the check does: holding can fail.
        reportChosen(uid, chosen)
        val unheld = holdPermissions(uid, observeChoices = false)
        val opsResult = holdOps(uid)
        check(!opsResult.unresolved) { "runtime app op modes cannot be verified" }
        reportUnheld(uid, opsResult.unheld + unheld, always = true)
        system.emit(AppOpsGuardProtocol.savedLine(uid, guard.savedValues()))
    }

    private fun handleApply(command: Command.Apply, transaction: Boolean) {
        val uid = command.uid
        val chosen = takeChosen(uid)
        val guard = guarded[uid] ?: if (transaction) GuardState(null, Targets.NONE) else error("not guarded")
        // Permissions taken only below are still as the user has them.
        val restored = giveBack(uid, guard, command.resets)
        val targets = command.targets
        // Found before they are taken; one held already was taken
        // by this program, and is as it left it.
        val found = statesBefore(uid, targets.permissions - guard.targets.permissions, emptyMap())
        val givenBack = command.resets.permissions.map { it.first }.toSet()
        guarded[uid] = guard.copy(
            targets = targets,
            tookPermissions = guard.tookPermissions - givenBack + found,
            chosen = guard.chosen - givenBack - found.keys,
            held = guard.held - givenBack,
            reported = guard.reported - givenBack,
            retries = guard.retriesFor(targets),
        )
        holdOps(uid, initial = true, requireAccepted = restored == 0)
        // Reported first, as the check does: holding can fail.
        reportChosen(uid, chosen)
        val unheld = holdPermissions(uid, observeChoices = false)
        val opsResult = holdOps(uid)
        check(!opsResult.unresolved) { "runtime app op modes cannot be verified" }
        reportUnheld(uid, opsResult.unheld + unheld, always = true)
        system.emit(AppOpsGuardProtocol.appliedLine(uid, found.toList()))
    }

    private fun handleRestore(command: Command.Restore) {
        val uid = command.uid
        takeChosen(uid)
        val guard = guarded[uid]
        // Nothing saved: every guarded op goes back to its attainable default,
        // and any permission baseline still owned by this guard stays protected.
        val values = if (command.values.isEmpty()) {
            Values(ops.map { it.name to null }, guard?.tookPermissions?.toList().orEmpty())
        } else {
            command.values
        }
        // Still guarded if it fails: the daemon then keeps the app
        // sandboxed, and its ops must stay as they are held.
        giveBack(uid, guard, values)
        forget(uid)
        system.emit(AppOpsGuardProtocol.restoredLine(uid))
    }

    /**
     * Give [values] back to [uid] and return how many of the ops this
     * device knows. An op whose permission returns too is set after it, as
     * its mode follows the grant.
     */
    private fun giveBack(uid: Int, guard: GuardState?, values: Values): Int {
        val returning = values.permissions.map { it.first }.toSet()
        val (dependentOps, independentOps) = partitionDependentOps(values.ops, returning)
        val held = guard.heldPermissions()
        val setBefore = restoreOps(uid, independentOps, values.grants, AppOpsGuardProtocol.heldWhileSettingBack(held, values))
        for ((permission, state) in values.permissions) {
            system.restoreItem(permission) { taking(permission).putBack(uid, permission, guard?.toGiveBack(permission, state) ?: state) }
        }
        return setBefore + restoreOps(uid, dependentOps, values.grants, held - returning)
    }

    private fun partitionDependentOps(
        items: List<Pair<String, Int?>>,
        returning: Set<String>,
    ): Pair<List<Pair<String, Int?>>, List<Pair<String, Int?>>> {
        if (returning.isEmpty()) return emptyList<Pair<String, Int?>>() to items
        return items.partition { (name, _) ->
            resolveOp(name)?.let { dependsOnReturningPermission(it, returning) } == true
        }
    }

    private fun dependsOnReturningPermission(op: GuardedOp, returning: Set<String>): Boolean {
        val permission = op.permission ?: return false
        return permission in returning || (permission == COARSE_LOCATION && FINE_LOCATION in returning)
    }

    /**
     * Restore `ACCESS_FINE_LOCATION` ops before `ACCESS_COARSE_LOCATION` ops:
     * while fine location is still `REVOKED_COMPAT`, coarse readback hits
     * Android's fuller-permission ambiguity.
     */
    private fun orderOpsForRestore(items: List<Pair<String, Int?>>): List<Pair<String, Int?>> {
        val hasFine = items.any { (name, _) -> resolveOp(name)?.permission == FINE_LOCATION }
        if (!hasFine) return items
        val (coarse, other) = items.partition { (name, _) -> resolveOp(name)?.permission == COARSE_LOCATION }
        return other + coarse
    }

    private fun resolveOp(name: String): GuardedOp? = ops.find { it.name == name } ?: system.resolve(name)

    /** Set [items] back and return how many of them this device knows. */
    private fun restoreOps(
        uid: Int,
        items: List<Pair<String, Int?>>,
        grants: Map<String, Int>,
        held: Set<String>,
    ): Int = orderOpsForRestore(items).count { (name, mode) ->
        val op = resolveOp(name)
        if (op == null) {
            system.warn("restore $uid: app op unavailable")
        } else {
            system.restoreItem(name) { check(setBack(op, uid, mode, grants[name], held)) { "app op restore incomplete" } }
        }
        op != null
    }

    private fun handleVerify(command: Command.Verify) {
        val uid = command.uid
        prepared.remove(uid)
        val guard = guarded[uid]
        // A uid new here was held by the program before this one:
        // the daemon holds it to a permission only once a command
        // has taken it. Found no longer fixed, the user changed it
        // while neither was there to see; but not one the daemon
        // last heard was unheld, which that program may have left
        // half taken.
        guarded[uid] = guard?.copy(targets = command.targets, retries = guard.retriesFor(command.targets))
            ?: GuardState(null, command.targets, held = command.targets.permissions - command.targets.unheld)
        reportUnheld(uid, verify(uid), always = true)
        system.emit(AppOpsGuardProtocol.verifiedLine(uid))
    }

    /**
     * Look at [names] for every uid held from now on: permissions, and app
     * ops whose mode lets an app past a question. The system server hook
     * answers an app in the sandbox that it does not hold them; where it is
     * not in place, the system gives them to the apps it granted them, and
     * they are not kept from the app.
     */
    fun watch(names: Set<String>) {
        watched = names
        system.watchOps(names.filter(::isOp))
    }

    /** Whether [uid] is guarded. */
    fun isGuarded(uid: Int): Boolean = guarded.containsKey(uid)

    fun hasGuarded(): Boolean = guarded.values.any { it.targets.ops.isNotEmpty() || it.targets.permissions.isNotEmpty() }

    fun needsOwner(uid: Int): Boolean = guarded.containsKey(uid) || prepared.containsKey(uid)

    /** Stop guarding [uid], forgetting all about it: it is another installation's now, or given back. */
    fun forget(uid: Int) {
        prepared.remove(uid)
        guarded.remove(uid)
        reported.remove(uid)
        atOnce.remove(uid)
    }

    /** Whether [holdAtOnce] has anything to do for a change of the op [code] of [uid]. */
    fun holdsAtOnce(uid: Int, code: Int): Boolean = atOnce[uid]?.ops.orEmpty().any { it.switchCode == code }

    /**
     * Set the op of [change] again without waiting for the check that
     * follows a reported change ([checkAll]): until then the app has the
     * data. Ops only, and none whose change can end the app's processes:
     * a grant is still being written when its op is reported, and the
     * user's choice is read once it is complete. An op the system ignores
     * gives the app nothing and is left to the check, as is what one mode
     * does not tell.
     */
    fun holdAtOnce(change: OpChange) {
        val uid = change.uid
        val mode = guarded[uid]?.targets?.ops ?: return
        if (prepared.containsKey(uid)) return
        val held = atOnce[uid] ?: return
        val op = held.ops.firstOrNull { it.switchCode == change.code && it.name in mode } ?: return
        // The check waits for this one. Announced as a check is, a call that
        // does not return has the daemon start the helper again.
        if (supervised) system.emit("checking $uid")
        try {
            val current = system.rawOperationMode(op.code, uid, change.packageName) ?: return
            if (current == mode.getValue(op.name) || current == MODE_IGNORED) return
            // An update can have removed the last request for it since the check.
            if (runtimePermissions.isUnrequestedAppOp(op, uid) == true || !held.mayWrite(op.switchCode, now())) return
            if (setUidMode(op, uid, mode.getValue(op.name))) system.emit(AppOpsGuardProtocol.revertedLine(uid, op.name))
        } finally {
            if (supervised) system.emit("checked $uid")
        }
    }

    /**
     * Check every guarded uid, as after a reported change and every minute,
     * printing what is found changed, and what is unheld if that changed.
     */
    fun checkAll(withAppLock: (Int, () -> Unit) -> Unit = { _, check -> check() }) {
        for (uid in guarded.keys) withAppLock(uid) { check(uid) }
    }

    private fun check(uid: Int) {
        val guard = guarded[uid] ?: return
        if (prepared.containsKey(uid) || (guard.targets.ops.isEmpty() && guard.targets.permissions.isEmpty())) return
        if (supervised) system.emit("checking $uid")
        try {
            reportUnheld(uid, verify(uid), always = supervised)
        } catch (e: Throwable) {
            reported.remove(uid)
            if (supervised) system.emit("unknown-readback $uid")
            system.warn("checking $uid: ${system.describe(e)}")
        }
    }

    /**
     * Find the permissions held revoked for [uid] that the user changed
     * since the last check, and keep the state each was found in as the
     * one to give back, as the check does ([verify]). The system reports
     * the change, but the check waits for the burst of changes to settle,
     * and a command that comes first would otherwise give the permission
     * back, or take it again, as if the user had not chosen. Returns
     * their names.
     */
    private fun takeChosen(uid: Int): Set<String> {
        val guard = guarded[uid] ?: return emptySet()
        val found = guard.targets.permissions.mapNotNull { permission ->
            try {
                guard.findChoice(permission, taking(permission).state(uid, permission))
                    ?.let { permission to kept(guard.tookPermissions[permission], it) }
            } catch (e: Throwable) {
                system.warn("looking at $permission for $uid: ${system.describe(e)}")
                null
            }
        }.toMap()
        if (found.isNotEmpty()) guarded[uid] = guard.copy(tookPermissions = guard.tookPermissions + found, chosen = guard.chosen + found.keys)
        return found.keys
    }

    /**
     * What to keep of a permission found changed by the user ([found]),
     * [kept] being what was kept before: a special access given again to
     * one service was not taken from the others that had it.
     */
    private fun kept(kept: PermissionState?, found: PermissionState): PermissionState = if (found.granted) AppOpsGuardProtocol.regrantedToKeep(kept, found) else found

    /**
     * Report each of [chosen] that [uid] is still held to, and is to be
     * taken back once more, with the state it was found in, as the check
     * does: the daemon keeps that state to give back.
     */
    private fun reportChosen(uid: Int, chosen: Set<String>) {
        val guard = guarded[uid] ?: return
        for (permission in chosen intersect guard.targets.permissions) {
            guard.tookPermissions[permission]?.let { reportFound(uid, permission, it) }
        }
    }

    /**
     * Print [found] as the state to give [permission] back as, unless it was
     * the last one printed for it: a permission the system will not take
     * back is found granted again at every check, and each report has the
     * daemon write it down.
     */
    private fun reportFound(uid: Int, permission: String, found: PermissionState) {
        val guard = guarded[uid] ?: return
        if (guard.reported[permission] == found) return
        guarded[uid] = guard.copy(reported = guard.reported + (permission to found))
        system.emit(AppOpsGuardProtocol.revertedLine(uid, permission, found))
    }

    /**
     * The states of [names] for [uid] as they are now, or as [known] has
     * them; none for a permission no package of the uid requests.
     */
    private fun statesBefore(uid: Int, names: Set<String>, known: Map<String, PermissionState>): Map<String, PermissionState> = names.mapNotNull { name ->
        (known[name] ?: taking(name).state(uid, name))?.let { name to it }
    }.toMap()

    /**
     * Set [op] back for [uid] to [saved], or to the mode the system gives
     * it for its permission now if the grant is no longer [grantThen]
     * ([AppOpsGuardProtocol.modeToRestore]), unless the permission is among
     * those this program [held]; whether it was set. When [exactPreimage] is
     * `false` and a runtime op has neither a saved mode nor a saved grant
     * (bare `default`), restore the mode attainable under its current grant
     * and restriction state instead of forcing the framework default.
     */
    private fun setBack(
        op: GuardedOp,
        uid: Int,
        saved: Int?,
        grantThen: Int?,
        held: Set<String>,
        exactPreimage: Boolean = false,
    ): Boolean {
        val compared = grantThen != null && AppOpsGuardProtocol.comparesGrant(op.permission, held)
        val bareRuntimeDefault = !exactPreimage &&
            system.runtimeAppOpMapping != RuntimeAppOpMapping.DISABLED &&
            saved == null &&
            grantThen == null &&
            AppOpsGuardProtocol.comparesGrant(op.permission, held)
        val destructive = op.name in DESTRUCTIVE_OPS
        // Setting an op's default mode removes the uid mode.
        val default = op.defaultMode ?: MODE_DEFAULT
        var unrequested: Boolean? = null
        var unavailable = false
        val restored = AppOpsGuardProtocol.restoreUidMode(
            desiredMode = {
                if (destructive || (saved != null && saved != default)) {
                    unrequested = runtimePermissions.isUnrequestedAppOp(op, uid)
                }
                // Android drops a non-default mode if an update removed the
                // last request for its app-op permission.
                if (unrequested == true) {
                    default
                } else if (bareRuntimeDefault) {
                    val attainable = runtimePermissions.attainableDefaultMode(op, uid)
                    if (attainable != null) {
                        attainable
                    } else if (readMode(op, uid) == default) {
                        default
                    } else {
                        unavailable = true
                        default
                    }
                } else {
                    val grantNow = if (compared) runtimePermissions.grantMode(op, uid) else null
                    AppOpsGuardProtocol.modeToRestore(saved, grantThen, grantNow) ?: default
                }
            },
            writeMode = { mode ->
                if (unavailable) {
                    false
                } else if (destructive && unrequested == null) {
                    val unheld = reported[uid].orEmpty()
                    if (op.name !in unheld) reportUnheld(uid, unheld + op.name, always = false)
                    false
                } else {
                    (!destructive || system.canChangeAllFilesAccess(uid)) && setUidMode(op, uid, mode)
                }
            },
            readMode = {
                val actual = if (unavailable) -1 else readMode(op, uid) ?: default
                if (system.runtimeAppOpMapping != RuntimeAppOpMapping.DISABLED &&
                    actual != MODE_IGNORED &&
                    runtimePermissions.hasCoarseRevokedCompat(op, uid)
                ) {
                    MODE_IGNORED
                } else {
                    actual
                }
            },
        )
        // The marks can need restoring even if the mode was already right.
        val grantNow = if (restored && compared) runtimePermissions.grantMode(op, uid) else null
        if (grantThen != null && grantNow != null && grantNow != grantThen) runtimePermissions.unmarkRevoked(op, uid, saved, grantThen)
        return restored && !unavailable
    }

    /** The permissions this program holds revoked for a guarded uid, or took and has not given back. */
    private fun GuardState?.heldPermissions(): Set<String> = if (this == null) emptySet() else targets.permissions + tookPermissions.keys

    /** The mode the system gives each guarded op of a runtime permission for its grant to [uid]. */
    private fun grantModes(uid: Int): Map<String, Int> = ops.mapNotNull { op -> runtimePermissions.grantMode(op, uid)?.let { op.name to it } }.toMap()

    /**
     * Set what [uid] is held to again where it no longer is. Returns what
     * still is not after that: the ops the system did not keep at their
     * mode, the permissions it did not keep revoked, and the [watched]
     * ones it grants the uid.
     */
    private class HoldOpsResult(val unheld: List<String>, val unresolved: Boolean = false)

    private fun verify(uid: Int): List<String> {
        system.requireOwner(uid)
        val opsResult = holdOps(uid)
        // Enforce independent permissions (and observe/persist user choices)
        // even when a runtime op's readback is unresolved.
        val unheldPermissions = holdPermissions(uid, observeChoices = true)
        check(!opsResult.unresolved) { "runtime app op modes cannot be verified" }
        return opsResult.unheld + unheldPermissions + grantedWatched(uid)
    }

    /**
     * The [watched] permissions the system grants [uid], and the watched
     * ops it allows it. Its grants and modes, not its checks: the hook
     * answers those, and what it answers says nothing of what the app is
     * given when the hook stops. Throws if they cannot be read, which makes
     * the whole check unknown, as when an op cannot.
     */
    private fun grantedWatched(uid: Int): List<String> {
        val watched = watched
        if (watched.isEmpty()) return emptyList()
        val (ops, permissionNames) = watched.partition(::isOp)
        val granted = mutableSetOf<String>()
        if (permissionNames.isNotEmpty()) {
            val permissions = system.permissions ?: error("runtime permissions cannot be reached: ${system.permissionsMissing}")
            granted += permissions.grantedTo(uid) ?: error("a package of $uid cannot be read")
        }
        if (ops.isNotEmpty()) granted += system.allowedTo(uid, ops) ?: error("a package of $uid cannot be read")
        return watched.filter { it in granted }
    }

    /** An op's name has a colon (`android:project_media`), a permission's none. */
    private fun isOp(name: String): Boolean = ':' in name

    private fun holdOps(uid: Int, initial: Boolean = false, requireAccepted: Boolean = false): HoldOpsResult {
        val guard = guarded.getValue(uid)
        val unheld = mutableListOf<String>()
        val holdingOps = ops.filter { op ->
            if (op.name !in guard.targets.ops) return@filter false
            // Check again after a package update, which can change requests.
            when (runtimePermissions.isUnrequestedAppOp(op, uid)) {
                true -> false

                null if op.name in DESTRUCTIVE_OPS -> {
                    unheld += op.name
                    false
                }

                else -> true
            }
        }
        atOnce.getOrPut(uid, ::HeldAtOnce).ops = holdingOps.filter { it.name !in DESTRUCTIVE_OPS }
        val holding = holdingOps.groupBy { it.switchCode }
        if (holding.isEmpty()) return HoldOpsResult(unheld)
        val read = modeReader.read(uid, holdingOps)
        var attempted = false
        var accepted = false
        // Aliases share the switch's mode and any retry budget.
        for ((switch, aliases) in holding) {
            if (switch in read.unresolved) continue
            val op = aliases.first()
            val destructive = op.name in DESTRUCTIVE_OPS
            val mode = guard.targets.ops.getValue(op.name)
            val current = read.modes[switch] ?: op.defaultMode
            if (keeps(op, uid, current, mode) || (attempted && readMode(op, uid) == mode)) {
                if (destructive) guard.retries.observedHeld(op.name)
                accepted = true
            } else if (!destructive ||
                (!guard.retries.suspended(op.name) && system.canChangeAllFilesAccess(uid) && guard.retries.mayWrite(op.name, now()))
            ) {
                attempted = true
                if (setUidMode(op, uid, mode)) {
                    accepted = true
                    if (!initial) system.emit(AppOpsGuardProtocol.revertedLine(uid, op.name))
                }
            }
        }
        if (initial) {
            check(read.unresolved.isEmpty()) { "runtime app op modes cannot be verified" }
            check(!requireAccepted || !attempted || accepted) { "the system took none of the modes" }
            return HoldOpsResult(unheld)
        }
        val readback = if (attempted) modeReader.read(uid, holdingOps) else read
        if (readback.unresolved.isNotEmpty()) return HoldOpsResult(unheld, unresolved = true)
        for ((switch, aliases) in holding) {
            val op = aliases.first()
            val actual = readback.modes[switch] ?: op.defaultMode
            for (alias in aliases) {
                if (guard.retries.suspended(op.name) || !keeps(op, uid, actual, guard.targets.ops.getValue(alias.name))) unheld += alias.name
            }
        }
        return HoldOpsResult(unheld)
    }

    /**
     * Whether [current] keeps from [uid] what [mode] would. The system
     * ignores the op of a denied permission, and up to Android 14 sets it
     * back whenever it is held to the foreground instead.
     */
    private fun keeps(op: GuardedOp, uid: Int, current: Int?, mode: Int): Boolean = current == mode ||
        (mode == MODE_FOREGROUND && current == MODE_IGNORED && runtimePermissions.grantMode(op, uid) == MODE_IGNORED)

    private fun holdPermissions(uid: Int, observeChoices: Boolean): List<String> = guarded.getValue(uid).targets.permissions.filter { permission ->
        try {
            val guard = guarded.getValue(uid)
            val access = taking(permission)
            var chosen: PermissionState? = null
            if (observeChoices) {
                // Changed by the user while held: their choice since it was
                // taken, which is what to give back from now on. Kept and
                // reported before it is taken again: holding it can revoke
                // it and then fail on its flags.
                val current = access.state(uid, permission)
                chosen = guard.findChoice(permission, current)
                    ?.let { kept(guard.tookPermissions[permission], it) }
                if (supervised && chosen == null && permission !in guard.held && current != null) {
                    chosen = current
                }
                if (chosen != null) {
                    guarded[uid] = guard.copy(tookPermissions = guard.tookPermissions + (permission to chosen), chosen = guard.chosen + permission)
                    reportFound(uid, permission, chosen)
                    if (supervised && guard.persisted[permission] != chosen) return@filter true
                }
            }
            val result = holdKnown(uid, permission, access)
            if (observeChoices && result == HoldResult.CHANGED && chosen == null) system.emit(AppOpsGuardProtocol.revertedLine(uid, permission))
            result == HoldResult.SUSPENDED
        } catch (e: Throwable) {
            if (supervised && observeChoices) throw e
            system.warn("holding $permission for $uid: ${system.describe(e)}")
            true
        }
    }

    /** Print [unheld] for [uid]: [always], or if it changed since last printed. */
    private fun reportUnheld(uid: Int, unheld: List<String>, always: Boolean) {
        if (!always && reported[uid] == unheld) return
        reported[uid] = unheld
        system.emit(AppOpsGuardProtocol.unheldLine(uid, unheld))
    }

    /** The guarded ops' uid modes for [uid], as the service reports them. */
    private fun states(uid: Int): List<OpState> {
        val modes = modeReader.readStrict(uid, ops)
        return ops.map { OpState(it.name, modes[it.switchCode], it.defaultMode) }
    }

    private fun readMode(op: GuardedOp, uid: Int): Int? = modeReader.readMode(uid, op)

    /** Whether the mode was set; a failure is reported and the rest carries on. */
    private fun setUidMode(op: GuardedOp, uid: Int, mode: Int): Boolean = try {
        system.requireOwner(uid)
        system.setUidMode(op.code, uid, mode)
        true
    } catch (e: Throwable) {
        system.warn("setting ${op.name} for $uid: ${system.describe(e)}")
        false
    }

    /**
     * [Taking.hold], and note whether [uid] has [permission] held: from then on,
     * the permission found no longer fixed was changed by the user. One
     * the system would not hold says nothing of the user.
     */
    private fun holdKnown(uid: Int, permission: String, access: Taking): HoldResult {
        val guard = guarded.getValue(uid)
        if (guard.retries.suspended(permission)) return HoldResult.SUSPENDED
        val result = try {
            access.hold(uid, permission) { guard.retries.mayWrite(permission, now()) }
        } catch (e: Throwable) {
            guarded[uid] = guard.copy(held = guard.held - permission)
            throw e
        }
        if (result != HoldResult.SUSPENDED) {
            guard.retries.observedHeld(permission)
            if (permission !in guard.held) guarded[uid] = guard.copy(held = guard.held + permission)
        } else if (!AppOpsGuardProtocol.isSpecialAccess(permission) && access.state(uid, permission)?.granted == true) {
            guard.retries.noteSuspendedGrant(permission)
        }
        return result
    }

    private companion object {
        const val COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"
        const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
        val LOCATION_OPS = setOf("android:coarse_location", "android:fine_location", "android:wifi_scan")
        val DESTRUCTIVE_OPS = setOf(
            // StorageManagerService can end this app ID's processes across users.
            "android:manage_external_storage",
        )
    }
}
