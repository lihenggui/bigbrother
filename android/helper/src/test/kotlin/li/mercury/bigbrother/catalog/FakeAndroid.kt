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

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_APPLY_RESTRICTION
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_APP_OP_BLOCKED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_REVOKED_COMPAT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_USER_FIXED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_USER_SET
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_DEFAULT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.PermissionState
import li.mercury.bigbrother.catalog.Taking.HoldResult

/**
 * One app, as Android keeps its runtime permissions and the uid modes of
 * their app ops, for [AppOpsGuardHandler] to work on, and as the user changes
 * them, through the settings or through `pm`:
 *
 * - In legacy mode ([permissionBackedRuntimeOps] = `false`), the permission
 *   policy syncs uid modes into [modes] (`PermissionPolicyService`), and
 *   `setUidMode` writes to [modes] directly.
 * - In permission-backed mode ([permissionBackedRuntimeOps] = `true`,
 *   modeling Android 15–17 `AppOpService`), runtime-permission op modes are
 *   derived from permission flags (`isPermissionGranted` and neither
 *   `REVOKED_COMPAT` nor `APPLY_RESTRICTION`), `setUidMode` still updates
 *   `REVOKED_COMPAT` via `updatePermissionRevokedCompat` but blocks writing
 *   to persisted [modes], and `getNonDefaultUidModes` skips deleting stale
 *   persisted entries when the derived mode equals `opToDefaultMode`.
 * - Setting an op's default mode removes its uid mode; ops switched
 *   together share one.
 * - The settings take a permission marked `REVOKED_COMPAT` for one not
 *   granted: allowing it grants it, clears the mark and allows its op;
 *   denying it changes only its flags (`KotlinUtils` of the permission
 *   controller). `pm` grants and revokes, and changes no flag.
 * - A uid mode on the op of all files access, a permission that is not a
 *   runtime one, is dropped as soon as it is set unless the app requests
 *   the permission, as Android 16 does. Every change of it counts in
 *   [allFilesChanges]: the system ends the app's processes on each.
 * - An app uninstalled loses its grants, flags and uid modes.
 */
internal class FakeAndroid(
    wifiScanSharesCoarseLocation: Boolean = true,
    val permissionBackedRuntimeOps: Boolean = false,
) : AppOpsSystem,
    RuntimePermissions {
    /** What the helper printed, in order. */
    val printed = mutableListOf<String>()

    var installed = true
        private set

    /** The next change of a permission's flags is refused, without an error, as Android 15 does. */
    var refuseNextFlagChange = false

    /**
     * The permission policy's sync of the ops after a uid mode is set from
     * outside lands only after the next one is: worked out from the flags
     * as they were, it sets the modes from before over the newer one, as a
     * slow Android 13 does until the policy settles ([settle]).
     */
    var syncsLate = false

    /** The sync worked out and not landed yet, while [syncsLate]. */
    private var lateSync: Map<Int, Int>? = null

    /** The helper's revocations are refused, without an error, as for a permission fixed by policy. */
    var refuseToRevoke = false

    /** Whether the app requests all files access. */
    var requestsAllFiles = false
        set(value) {
            field = value
            if (!value) store(ALL_FILES_OP, MODE_DEFAULT)
        }

    /** Override reported mapping capability (e.g. API 35 flag disabled or unknown). */
    var runtimeAppOpMappingOverride: RuntimeAppOpMapping? = null

    override val runtimeAppOpMapping: RuntimeAppOpMapping
        get() = runtimeAppOpMappingOverride ?: if (permissionBackedRuntimeOps) RuntimeAppOpMapping.ENABLED else RuntimeAppOpMapping.DISABLED

    /** Whether `AppOpsService.getUidStateLocked(uid, false)` finds an initialized state. */
    var uidStateInitialized = true

    /** Model Android 15 returning framework default from `checkOperationRaw` when UidState is absent. */
    var rawReturnsDefaultWithoutUidState = false

    /** Packages sharing [UID]. */
    var packages: List<String> = listOf(PACKAGE)

    /** Simulate `updatePermissionRevokedCompat` silently failing to update `REVOKED_COMPAT`. */
    var refuseCompatFlagChange = false

    /** Ops restricted via app suspension or system restriction (affecting `rawOperationMode`). */
    val suspendedOps = mutableSetOf<String>()

    /** Independent package-level app op overrides `(packageName, switchCode) -> mode`. */
    val packageModes = mutableMapOf<Pair<String, Int>, Int>()

    /** Runtime op writes blocked by inner `AppOpService.setUidMode`. */
    val blockedRuntimeUidModeWrites = mutableMapOf<String, Int>()

    var permissionServiceAvailable = true
    var packageInfoAvailable = true

    /**
     * The permissions the system server hook answers the app it does not
     * hold: its checks deny them, while the permission manager keeps them
     * granted and the package info shows them so.
     */
    val hookWithholds = mutableSetOf<String>()

    /** A running copy with the same app ID, or `null` when the check fails. */
    var otherProfileRunning: Boolean? = false

    /**
     * Called with the switch op whenever its mode changed, before whoever
     * changed it goes on: a helper that answers here gets between the steps
     * of a grant.
     */
    var onModeChanged: (Int) -> Unit = {}

    val helperWrites = mutableMapOf<String, Int>()
    val effectiveChanges = mutableMapOf<String, Int>()
    val revocations = mutableMapOf<String, Int>()
    val resetOpsAfterWrite = mutableMapOf<String, Int>()
    val regrantAfterRevoke = mutableSetOf<String>()
    private val pendingOpResets = mutableMapOf<String, Int>()
    private val enabledServices = mutableMapOf<String, Set<String>>()

    val allFilesChanges get() = effectiveChanges.getOrDefault(ALL_FILES_OP_NAME, 0)

    private val granted = mutableMapOf<String, Boolean>()
    private val permissionFlags = mutableMapOf<String, Int>()
    private val modes = mutableMapOf<Int, Int>()

    override val ops = listOf(
        GuardedOp("android:coarse_location", COARSE_LOCATION_OP, COARSE_LOCATION_OP, MODE_ALLOWED, COARSE),
        GuardedOp("android:fine_location", FINE_LOCATION_OP, FINE_LOCATION_OP, MODE_ALLOWED, FINE),
        GuardedOp("android:read_contacts", READ_CONTACTS_OP, READ_CONTACTS_OP, MODE_ALLOWED, CONTACTS),
        GuardedOp("android:read_calendar", READ_CALENDAR_OP, READ_CALENDAR_OP, MODE_ALLOWED, CALENDAR),
        GuardedOp(
            "android:wifi_scan",
            WIFI_SCAN_OP,
            if (wifiScanSharesCoarseLocation) COARSE_LOCATION_OP else WIFI_SCAN_OP,
            MODE_ALLOWED,
            COARSE.takeIf { wifiScanSharesCoarseLocation },
        ),
        GuardedOp(CLIPBOARD_OP_NAME, 29, 29, MODE_ALLOWED, permission = null),
        GuardedOp(ACCOUNTS_OP_NAME, 62, 62, MODE_ALLOWED, permission = null),
        GuardedOp("android:camera", CAMERA_OP, CAMERA_OP, MODE_ALLOWED, CAMERA),
        GuardedOp(READ_EXTERNAL_STORAGE_OP_NAME, READ_EXTERNAL_STORAGE_OP, READ_EXTERNAL_STORAGE_OP, MODE_ALLOWED, READ_EXTERNAL_STORAGE),
        GuardedOp(WRITE_EXTERNAL_STORAGE_OP_NAME, WRITE_EXTERNAL_STORAGE_OP, WRITE_EXTERNAL_STORAGE_OP, MODE_ALLOWED, WRITE_EXTERNAL_STORAGE),
        GuardedOp(READ_MEDIA_IMAGES_OP_NAME, READ_MEDIA_IMAGES_OP, READ_MEDIA_IMAGES_OP, MODE_ALLOWED, READ_MEDIA_IMAGES),
        GuardedOp(READ_MEDIA_VIDEO_OP_NAME, READ_MEDIA_VIDEO_OP, READ_MEDIA_VIDEO_OP, MODE_ALLOWED, READ_MEDIA_VIDEO),
        GuardedOp(READ_MEDIA_AUDIO_OP_NAME, READ_MEDIA_AUDIO_OP, READ_MEDIA_AUDIO_OP, MODE_ALLOWED, READ_MEDIA_AUDIO),
        GuardedOp(ACCESS_MEDIA_LOCATION_OP_NAME, ACCESS_MEDIA_LOCATION_OP, ACCESS_MEDIA_LOCATION_OP, MODE_ALLOWED, ACCESS_MEDIA_LOCATION),
        GuardedOp(
            READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME,
            READ_MEDIA_VISUAL_USER_SELECTED_OP,
            READ_MEDIA_VISUAL_USER_SELECTED_OP,
            MODE_ALLOWED,
            READ_MEDIA_VISUAL_USER_SELECTED,
        ),
        GuardedOp(ALL_FILES_OP_NAME, ALL_FILES_OP, ALL_FILES_OP, MODE_DEFAULT, ALL_FILES),
        // As on Android 13 and 14, which do not map usage access back to its op.
        GuardedOp(USAGE_OP_NAME, USAGE_OP, USAGE_OP, MODE_DEFAULT, permission = null, declaredBy = USAGE),
    )

    init {
        install()
    }

    override fun resolve(name: String): GuardedOp? = ops.find { it.name == name }

    // One installation throughout, and nothing to recover from.
    override fun requireOwner(uid: Int) = Unit

    override fun restoreItem(name: String, change: () -> Unit) = change()

    override fun specialAccess(): Taking = object : Taking {
        override fun state(uid: Int, name: String): PermissionState? = enabledServices[name]?.let(PermissionState::ofServices)

        override fun hold(uid: Int, name: String, mayChange: () -> Boolean): HoldResult {
            val enabled = enabledServices[name].orEmpty()
            if (enabled.isEmpty()) return HoldResult.HELD
            if (!mayChange()) return HoldResult.SUSPENDED
            setServices(name, emptySet(), helper = true)
            if (name in regrantAfterRevoke) setServices(name, enabled)
            check(enabledServices[name].orEmpty().isEmpty())
            return HoldResult.CHANGED
        }

        override fun putBack(uid: Int, name: String, state: PermissionState?) {
            if (state != null && state.services != enabledServices[name]) setServices(name, state.services, helper = true)
        }
    }

    fun setServices(name: String, services: Set<String>, helper: Boolean = false) {
        if (helper) helperWrites.countChange(name)
        if (enabledServices.put(name, services).orEmpty() != services) effectiveChanges.countChange(name)
    }

    var uidModesUnavailable = false

    override fun uidModes(uid: Int, switchCodes: IntArray): Map<Int, Int> = uidModeListing(uid, switchCodes).orEmpty()

    override fun uidModeListing(uid: Int, switchCodes: IntArray): Map<Int, Int>? {
        check(!uidModesUnavailable)
        if (!installed || !uidStateInitialized) return null
        if (!permissionBackedRuntimeOps) {
            val filtered = modes.filterKeys { it in switchCodes }
            return filtered.takeIf { it.isNotEmpty() }
        }
        // Mirror Android 15–17 AppOpService.getNonDefaultUidModes: start with
        // persisted AppIdAppOpPolicy modes, then overwrite runtime ops ONLY
        // when the derived mode differs from opToDefaultMode (missing delete).
        val combined = modes.toMutableMap()
        for ((switch, _) in PERMISSION_OF_SWITCH) {
            val defaultMode = ops.first { it.switchCode == switch }.defaultMode!!
            val derived = derivedRuntimeMode(switch)
            if (derived != defaultMode) combined[switch] = derived
        }
        val filtered = combined.filterKeys { it in switchCodes }
        return filtered.takeIf { it.isNotEmpty() }
    }

    override fun rawOperationMode(code: Int, uid: Int, packageName: String): Int? {
        if (!installed || packageName !in packages) return null
        val op = ops.firstOrNull { it.code == code || it.switchCode == code } ?: return null
        if (op.name in suspendedOps) return MODE_IGNORED
        val defaultMode = op.defaultMode ?: MODE_DEFAULT
        if (!uidStateInitialized && rawReturnsDefaultWithoutUidState) return defaultMode
        val uidMode = mode(op.name)
        if (uidMode != defaultMode) return uidMode
        return packageModes[packageName to op.switchCode] ?: defaultMode
    }

    fun services(name: String): Set<String> = enabledServices[name].orEmpty()

    /** Seed a stale entry in persisted `appIdPolicy` (e.g. left over from an earlier Android version). */
    fun seedPersistedMode(op: String, mode: Int) {
        val known = ops.first { it.name == op }
        if (mode == known.defaultMode) modes.remove(known.switchCode) else modes[known.switchCode] = mode
    }

    /** Set an independent package-level app op mode for [pkg]. */
    fun setPackageMode(pkg: String, op: String, mode: Int) {
        val known = ops.first { it.name == op }
        if (mode == known.defaultMode) packageModes.remove(pkg to known.switchCode) else packageModes[pkg to known.switchCode] = mode
    }

    /** Mark [permission] with `FLAG_PERMISSION_APPLY_RESTRICTION` (or clear it). */
    fun setApplyRestriction(permission: String, restricted: Boolean) {
        changeFlags(permission, FLAG_APPLY_RESTRICTION, if (restricted) FLAG_APPLY_RESTRICTION else 0)
        if (!permissionBackedRuntimeOps) syncOps()
    }

    /** Mark [permission] with a raw API flag directly (for setting up pre-existing state). */
    fun seedFlag(permission: String, mask: Int, values: Int) {
        val before = flags(PACKAGE, permission, UID)
        permissionFlags[permission] = (before and mask.inv()) or (values and mask)
        if (!permissionBackedRuntimeOps) syncOps()
    }

    override fun setUidMode(code: Int, uid: Int, mode: Int) {
        val op = ops.first { it.code == code }
        uidStateInitialized = true
        helperWrites.countChange(op.name)
        setModeFromOutside(op.switchCode, mode)
        resetOpsAfterWrite[op.name]?.let { pendingOpResets[op.name] = it }
    }

    override fun canChangeAllFilesAccess(uid: Int): Boolean = otherProfileRunning == false

    /** Land the external manager's changes after the helper's readback. */
    fun settleExternalChanges() {
        pendingOpResets.forEach(::userSetsMode)
        pendingOpResets.clear()
    }

    override val permissions: RuntimePermissions? get() = if (permissionServiceAvailable) this else null

    override val permissionsMissing = ""

    override fun emit(line: String) {
        printed += line
    }

    override fun warn(message: String) = Unit

    override fun describe(e: Throwable): String = e.toString()

    override fun packagesOrNull(uid: Int): List<String>? = when {
        !installed -> emptyList()
        !packageInfoAvailable -> null
        else -> packages
    }

    override fun requesting(uid: Int, permission: String): RuntimePermissions.Requests {
        val requested = permission in REQUESTED || (permission == ALL_FILES && requestsAllFiles)
        val names = if (installed && packageInfoAvailable && requested) packages else emptyList()
        return RuntimePermissions.Requests(names, complete = !installed || packageInfoAvailable)
    }

    private fun isDirectlyGranted(permission: String): Boolean = installed && granted[permission] == true && permission !in hookWithholds

    override fun isGranted(uid: Int, permission: String): Boolean {
        if (isDirectlyGranted(permission)) return true
        // PermissionService.isPermissionGranted applies FULLER_PERMISSIONS fallback.
        if (permissionBackedRuntimeOps && permission == COARSE && isDirectlyGranted(FINE)) return true
        return false
    }

    /** The ops whose mode, the uid's or a package's, allows the app. */
    val allowedOps = mutableSetOf<String>()

    override fun allowedTo(uid: Int, names: Collection<String>): Set<String>? = when {
        !installed -> emptySet()
        !packageInfoAvailable -> null
        else -> names.filterTo(mutableSetOf()) { it in allowedOps }
    }

    override fun grantedTo(uid: Int): Set<String>? = when {
        !installed -> emptySet()

        !packageInfoAvailable -> null

        else -> {
            val result = granted.filterValues { it }.keys.toMutableSet()
            if (permissionBackedRuntimeOps && FINE in result && (COARSE in granted || COARSE in permissionFlags)) {
                result += COARSE
            }
            result
        }
    }

    override fun flags(pkg: String, permission: String, uid: Int): Int = permissionFlags[permission] ?: 0

    override fun setFlags(pkg: String, permission: String, uid: Int, mask: Int, values: Int) {
        helperWrites.countChange(permission)
        if (refuseNextFlagChange) {
            refuseNextFlagChange = false
            return
        }
        changeFlags(permission, mask, values)
        syncOps()
    }

    override fun grant(pkg: String, permission: String, uid: Int) {
        helperWrites.countChange(permission)
        pmGrant(permission)
    }

    override fun revoke(pkg: String, permission: String, uid: Int) {
        helperWrites.countChange(permission)
        if (refuseToRevoke) return
        if (isGranted(uid, permission)) revocations.countChange(permission)
        pmRevoke(permission)
        if (permission in regrantAfterRevoke) pmGrant(permission)
    }

    override fun runtime(permission: String): RuntimePermissions.Runtime? = if (permission in RUNTIME) RuntimePermissions.Runtime(BACKGROUND_OF[permission]) else null

    /** Older Android versions can apply the permission policy after `pm grant` returns. */
    fun pmGrant(permission: String, deferPolicy: Boolean = false) {
        changeGrant(permission, true)
        if (deferPolicy) lateSync = synced() else syncOps()
    }

    /** `pm revoke`: as [pmGrant]. */
    fun pmRevoke(permission: String) {
        changeGrant(permission, false)
        syncOps()
    }

    /** Allowed in the settings, as the permission controller grants it. */
    fun settingsGrant(permission: String) {
        if (!isGrantedToTheSettings(permission)) {
            changeGrant(permission, true)
            allowOp(permission)
            changeFlags(permission, FLAG_REVOKED_COMPAT, 0)
        }
        // The user's choice, which the app may ask to change.
        changeFlags(permission, FLAG_USER_FIXED or FLAG_USER_SET, FLAG_USER_SET)
        syncOps()
    }

    /** Denied in the settings, as the permission controller revokes it: only one it takes for granted. */
    fun settingsRevoke(permission: String) {
        if (isGrantedToTheSettings(permission)) {
            changeGrant(permission, false)
            if (permission == BACKGROUND) {
                for (foreground in FOREGROUND_OF_BACKGROUND) if (isGrantedToTheSettings(foreground)) setOpFromTheSettings(foreground, MODE_FOREGROUND)
            } else {
                setOpFromTheSettings(permission, MODE_IGNORED)
            }
        }
        changeFlags(permission, FLAG_USER_FIXED or FLAG_USER_SET, FLAG_USER_SET)
        syncOps()
    }

    /** The op set to [mode] by the user (`appops set --uid`). */
    fun userSetsMode(op: String, mode: Int) = setModeFromOutside(ops.first { it.name == op }.switchCode, mode)

    fun uninstall() {
        installed = false
        granted.clear()
        permissionFlags.clear()
        modes.clear()
    }

    fun install() {
        installed = true
        syncOps()
    }

    fun isGranted(permission: String) = isGranted(UID, permission)

    fun hasFlag(permission: String, flag: Int) = flags(PACKAGE, permission, UID) and flag != 0

    /** The mode that applies to [op]: its effective uid mode, or its default. */
    fun mode(op: String): Int {
        val known = ops.first { it.name == op }
        if (permissionBackedRuntimeOps && known.switchCode in PERMISSION_OF_SWITCH) {
            return if (installed) derivedRuntimeMode(known.switchCode) else known.defaultMode!!
        }
        return modes[known.switchCode] ?: known.defaultMode!!
    }

    private fun isDirectAppOpGranted(permission: String): Boolean = isDirectlyGranted(permission) && (flags(PACKAGE, permission, UID) and FLAG_APP_OP_BLOCKED) == 0

    /** Mirrors Android 15–17 `AppOpService.getUidModeFromPermissionState`. */
    private fun derivedRuntimeMode(switch: Int): Int {
        val permission = PERMISSION_OF_SWITCH.getValue(switch)
        return derivedModeForPermission(permission)
    }

    private fun derivedModeForPermission(permission: String): Int {
        val background = BACKGROUND_OF[permission]
        val mode = when {
            !isDirectAppOpGranted(permission) -> MODE_IGNORED
            background == null || isDirectAppOpGranted(background) -> MODE_ALLOWED
            else -> MODE_FOREGROUND
        }
        if (mode == MODE_IGNORED && permission == COARSE) {
            return derivedModeForPermission(FINE)
        }
        return mode
    }

    /** What the settings show: granted, and not marked `REVOKED_COMPAT`. */
    private fun isGrantedToTheSettings(permission: String) = isDirectlyGranted(permission) && !hasFlag(permission, FLAG_REVOKED_COMPAT)

    /** `allowAppOp` of the permission controller. */
    private fun allowOp(permission: String) {
        if (permission == BACKGROUND) {
            for (foreground in FOREGROUND_OF_BACKGROUND) if (isGrantedToTheSettings(foreground)) setOpFromTheSettings(foreground, MODE_ALLOWED)
            return
        }
        val background = BACKGROUND_OF[permission]
        val mode = when {
            background == null -> MODE_ALLOWED
            background in REQUESTED && isGrantedToTheSettings(background) -> MODE_ALLOWED
            else -> MODE_FOREGROUND
        }
        setOpFromTheSettings(permission, mode)
    }

    /** Only if it is another, as the permission controller does. */
    private fun setOpFromTheSettings(permission: String, mode: Int) {
        val switch = SWITCH_OF.getValue(permission)
        val current = if (permissionBackedRuntimeOps) derivedRuntimeMode(switch) else (modes[switch] ?: MODE_ALLOWED)
        if (current != mode) setModeFromOutside(switch, mode)
    }

    /** `AppOpsService.setUidMode` called from outside the permission policy. */
    private fun setModeFromOutside(switch: Int, mode: Int) {
        if (switch == ALL_FILES_OP) {
            store(switch, mode)
            if (!requestsAllFiles) store(switch, MODE_DEFAULT)
            return
        }
        if (permissionBackedRuntimeOps && switch in PERMISSION_OF_SWITCH) {
            val before = derivedRuntimeMode(switch)
            if (!refuseCompatFlagChange) updateRevokedCompat(switch, mode)
            val after = derivedRuntimeMode(switch)
            if (before != after) {
                ops.filter { it.switchCode == switch }.forEach { effectiveChanges.countChange(it.name) }
            }
            // Inner AppOpService.setUidMode blocks runtime op writes to appIdPolicy.
            val affected = ops.first { it.switchCode == switch }
            if ((modes[switch] ?: affected.defaultMode) != mode) {
                blockedRuntimeUidModeWrites.countChange(affected.name)
            }
            return
        }
        updateRevokedCompat(switch, mode)
        store(switch, mode)
        if (!syncsLate) return syncOps()
        val landing = lateSync
        lateSync = synced()
        landing?.let(::apply)
    }

    /** The policy's syncs worked out before now land, and it settles. */
    fun settle() {
        lateSync?.let(::apply)
        lateSync = null
        syncOps()
    }

    /** `AppOpsService.updatePermissionRevokedCompat`. */
    private fun updateRevokedCompat(switch: Int, mode: Int) {
        val permission = PERMISSION_OF_SWITCH[switch] ?: return
        if (!isGranted(UID, permission)) return
        val background = BACKGROUND_OF[permission]
        if (background == null) {
            changeFlags(permission, FLAG_REVOKED_COMPAT, if (mode != MODE_ALLOWED) FLAG_REVOKED_COMPAT else 0)
            return
        }
        if (isGranted(UID, background)) changeFlags(background, FLAG_REVOKED_COMPAT, if (mode != MODE_ALLOWED) FLAG_REVOKED_COMPAT else 0)
        changeFlags(permission, FLAG_REVOKED_COMPAT, if (mode != MODE_ALLOWED && mode != MODE_FOREGROUND) FLAG_REVOKED_COMPAT else 0)
    }

    /** The permission policy's sync of every permission's op. */
    private fun syncOps() {
        if (installed && !permissionBackedRuntimeOps) apply(synced())
    }

    /** The mode the policy gives each permission's op now. */
    private fun synced(): Map<Int, Int> = PERMISSION_OF_SWITCH.mapValues { (_, permission) ->
        val background = BACKGROUND_OF[permission]
        when {
            !isGrantedToTheSettings(permission) -> MODE_IGNORED
            background == null || isGrantedToTheSettings(background) -> MODE_ALLOWED
            else -> MODE_FOREGROUND
        }
    }

    private fun apply(modes: Map<Int, Int>) {
        if (installed) for ((switch, mode) in modes) store(switch, mode)
    }

    private fun store(switch: Int, mode: Int) {
        val affected = ops.filter { it.switchCode == switch }
        val default = affected.first().defaultMode
        val before = modes[switch] ?: default
        if (mode == default) modes.remove(switch) else modes[switch] = mode
        if (before != mode) {
            affected.forEach { effectiveChanges.countChange(it.name) }
            onModeChanged(switch)
        }
    }

    /** Report the ops whose mode follows from what [change] changes of a permission. */
    private fun reportingDerivedModes(change: () -> Unit) {
        if (!permissionBackedRuntimeOps) return change()
        val before = PERMISSION_OF_SWITCH.keys.associateWith(::derivedRuntimeMode)
        change()
        val changed = before.filter { (switch, mode) -> derivedRuntimeMode(switch) != mode }.keys
        changed.forEach { onModeChanged(it) }
    }

    private fun changeFlags(permission: String, mask: Int, values: Int) {
        val before = flags(PACKAGE, permission, UID)
        val after = (before and mask.inv()) or (values and mask)
        if (before != after) effectiveChanges.countChange(permission)
        reportingDerivedModes { permissionFlags[permission] = after }
    }

    private fun changeGrant(permission: String, value: Boolean) {
        if ((granted[permission] == true) != value) effectiveChanges.countChange(permission)
        reportingDerivedModes { granted[permission] = value }
    }

    private fun MutableMap<String, Int>.countChange(name: String) {
        this[name] = getOrDefault(name, 0) + 1
    }

    companion object {
        const val PACKAGE = "com.example.app"
        const val UID = 10123

        const val CONTACTS = "android.permission.READ_CONTACTS"
        const val CALENDAR = "android.permission.READ_CALENDAR"
        const val FINE = "android.permission.ACCESS_FINE_LOCATION"
        const val COARSE = "android.permission.ACCESS_COARSE_LOCATION"
        const val BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION"
        const val CLIPBOARD_OP_NAME = "android:read_clipboard"
        const val ACCOUNTS_OP_NAME = "android:get_accounts"
        const val CAMERA = "android.permission.CAMERA"
        const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
        const val READ_EXTERNAL_STORAGE_OP_NAME = "android:read_external_storage"
        const val WRITE_EXTERNAL_STORAGE = "android.permission.WRITE_EXTERNAL_STORAGE"
        const val WRITE_EXTERNAL_STORAGE_OP_NAME = "android:write_external_storage"
        const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
        const val READ_MEDIA_IMAGES_OP_NAME = "android:read_media_images"
        const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
        const val READ_MEDIA_VIDEO_OP_NAME = "android:read_media_video"
        const val READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
        const val READ_MEDIA_AUDIO_OP_NAME = "android:read_media_audio"
        const val ACCESS_MEDIA_LOCATION = "android.permission.ACCESS_MEDIA_LOCATION"
        const val ACCESS_MEDIA_LOCATION_OP_NAME = "android:access_media_location"
        const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        const val READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME = "android:read_media_visual_user_selected"

        /** Not a runtime permission: the app has it if it requests it and the user allows it. */
        const val ALL_FILES = "android.permission.MANAGE_EXTERNAL_STORAGE"
        const val ALL_FILES_OP_NAME = "android:manage_external_storage"

        /** Usage access: not a runtime permission, and not requested by the app. */
        const val USAGE = "android.permission.PACKAGE_USAGE_STATS"
        const val USAGE_OP_NAME = "android:get_usage_stats"

        // Not one the app requests.
        private const val BACKGROUND_CAMERA = "android.permission.BACKGROUND_CAMERA"

        private val REQUESTED = setOf(
            CONTACTS,
            CALENDAR,
            FINE,
            COARSE,
            BACKGROUND,
            CAMERA,
            READ_EXTERNAL_STORAGE,
            WRITE_EXTERNAL_STORAGE,
            READ_MEDIA_IMAGES,
            READ_MEDIA_VIDEO,
            READ_MEDIA_AUDIO,
            ACCESS_MEDIA_LOCATION,
            READ_MEDIA_VISUAL_USER_SELECTED,
        )
        private val RUNTIME = REQUESTED + BACKGROUND_CAMERA
        private val BACKGROUND_OF = mapOf(FINE to BACKGROUND, COARSE to BACKGROUND, CAMERA to BACKGROUND_CAMERA)
        private val FOREGROUND_OF_BACKGROUND = listOf(FINE, COARSE)

        private const val COARSE_LOCATION_OP = 0
        private const val FINE_LOCATION_OP = 1
        private const val READ_CONTACTS_OP = 4
        private const val READ_CALENDAR_OP = 8
        private const val WIFI_SCAN_OP = 10
        private const val CAMERA_OP = 26
        private const val ALL_FILES_OP = 92
        private const val USAGE_OP = 43
        private const val READ_EXTERNAL_STORAGE_OP = 59
        private const val WRITE_EXTERNAL_STORAGE_OP = 60
        private const val READ_MEDIA_IMAGES_OP = 123
        private const val READ_MEDIA_VIDEO_OP = 124
        private const val READ_MEDIA_AUDIO_OP = 125
        private const val ACCESS_MEDIA_LOCATION_OP = 90
        private const val READ_MEDIA_VISUAL_USER_SELECTED_OP = 127

        /** The permission each switch op stands for (`AppOpsManager.opToPermission`). */
        private val PERMISSION_OF_SWITCH = mapOf(
            COARSE_LOCATION_OP to COARSE,
            FINE_LOCATION_OP to FINE,
            READ_CONTACTS_OP to CONTACTS,
            READ_CALENDAR_OP to CALENDAR,
            CAMERA_OP to CAMERA,
            READ_EXTERNAL_STORAGE_OP to READ_EXTERNAL_STORAGE,
            WRITE_EXTERNAL_STORAGE_OP to WRITE_EXTERNAL_STORAGE,
            READ_MEDIA_IMAGES_OP to READ_MEDIA_IMAGES,
            READ_MEDIA_VIDEO_OP to READ_MEDIA_VIDEO,
            READ_MEDIA_AUDIO_OP to READ_MEDIA_AUDIO,
            ACCESS_MEDIA_LOCATION_OP to ACCESS_MEDIA_LOCATION,
            READ_MEDIA_VISUAL_USER_SELECTED_OP to READ_MEDIA_VISUAL_USER_SELECTED,
        )
        private val SWITCH_OF = PERMISSION_OF_SWITCH.entries.associate { (switch, permission) -> permission to switch }
    }
}
