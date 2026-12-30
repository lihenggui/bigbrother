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

@file:Suppress("ktlint:standard:filename")

package li.mercury.bigbrother.catalog

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.GUARDED_OPS
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** The app-ops service and the change notifications that prompt the guard to check again. */
@SuppressLint("PrivateApi")
internal object Framework : AppOpsSystem {
    /** How often to look again for a system service not registered yet. */
    private const val SERVICE_POLL_MS = 250L
    private const val SERVICE_WAIT_MS = 1500L

    /** The wait before the second attempt to reach the runtime permissions; it doubles from there. */
    private val RECONNECT_FIRST_NANOS = TimeUnit.MILLISECONDS.toNanos(250)

    /** How often every guarded uid is checked without being asked. */
    private const val CHECK_EVERY_MS = 60_000L

    /**
     * How long a check prompted by a reported change waits, and the least
     * time between two such checks: the system reports each op separately,
     * so changes come in bursts, and this program's own changes are
     * reported too.
     */
    private const val SETTLE_MS = 1000L

    private val changes = GuardChanges()

    private val opChanges = OpChanges()

    private lateinit var guard: AppOpsGuard
    private lateinit var service: Any

    private val getUidOps by lazy { appOpsServiceType.getMethod("getUidOps", INT, IntArray::class.java) }

    /**
     * Raw mode of an op for a uid's package, without evaluating foreground
     * state, or `null` when the framework exposes no raw check.
     */
    private val rawModeAsSet: ((Int, Int, String) -> Int)? by lazy {
        val withTag = appOpsServiceType.optionalMethod("checkOperationRaw", INT, INT, STRING, STRING)
        val withoutTag = appOpsServiceType.optionalMethod("checkOperationRaw", INT, INT, STRING)
        when {
            withTag != null -> { code, uid, pkg -> withTag.call(service, code, uid, pkg, null) as Int }
            withoutTag != null -> { code, uid, pkg -> withoutTag.call(service, code, uid, pkg) as Int }
            else -> null
        }
    }

    /**
     * The mode of an op for a uid's package as set, the uid's if it has one,
     * else the package's: not yet weighed against whether the app is in the
     * foreground, which a check does.
     */
    private val modeAsSet: (Int, Int, String) -> Int by lazy {
        rawModeAsSet ?: fallbackCheckOperation()
    }

    private fun fallbackCheckOperation(): (Int, Int, String) -> Int {
        // Before both, a check, which finds the mode while the app is where it is.
        val method = appOpsServiceType.getMethod("checkOperation", INT, INT, STRING)
        return { code, uid, pkg -> method.call(service, code, uid, pkg) as Int }
    }

    override val runtimeAppOpMapping: RuntimeAppOpMapping by lazy { detectRuntimeAppOpMapping() }

    /** The ops whose mode changes are reported, by switch op. */
    private val watchedCodes = mutableSetOf<Int>()
    private val setUidModeMethod by lazy { appOpsServiceType.getMethod("setUidMode", INT, INT, INT) }
    private val packageOps by lazy { Class.forName("android.app.AppOpsManager\$PackageOps").getMethod("getOps") }
    private val opEntry by lazy { Class.forName("android.app.AppOpsManager\$OpEntry") }
    private val entryOp by lazy { opEntry.getMethod("getOp") }
    private val entryMode by lazy { opEntry.getMethod("getMode") }
    private val appOpsManagerClass by lazy { Class.forName("android.app.AppOpsManager") }
    private val strOpToOp by lazy { appOpsManagerClass.getMethod("strOpToOp", STRING) }
    private val opToSwitch by lazy { appOpsManagerClass.optionalMethod("opToSwitch", INT) }
    private val opToDefault by lazy { appOpsManagerClass.optionalMethod("opToDefaultMode", INT) }
    private val opToPermission by lazy { appOpsManagerClass.optionalMethod("opToPermission", INT) }
    private val permissionToOpCode by lazy { appOpsManagerClass.optionalMethod("permissionToOpCode", STRING) }

    private val activityManagerClass by lazy { Class.forName("android.app.ActivityManager") }
    private val activityManager by lazy { activityManagerClass.getMethod("getService").invoke(null)!! }
    private val uidProcessState by lazy { Class.forName("android.app.IActivityManager").getMethod("getUidProcessState", INT, STRING) }
    private val nonexistentProcessState by lazy { activityManagerClass.getField("PROCESS_STATE_NONEXISTENT").getInt(null) }
    private val userManagerType by lazy { Class.forName("android.os.IUserManager") }
    private val userManager by lazy { serviceInterface("user", userManagerType) }
    private val users by lazy {
        userManagerType.optionalMethod("getUsers", BOOLEAN, BOOLEAN, BOOLEAN)
            ?: userManagerType.getMethod("getUsers", BOOLEAN)
    }
    private val userId by lazy { Class.forName("android.content.pm.UserInfo").getField("id") }

    override lateinit var ops: List<GuardedOp>
        private set

    /**
     * The runtime permissions, if they can be reached. The package manager
     * starts well after the app-ops service: a program started as the
     * system boots finds them later ([checkLoop]).
     */
    override val permissions: Permissions? get() = permissionService.get()

    private var permissionsSought = false

    private val permissionService = Reconnecting(RECONNECT_FIRST_NANOS, TimeUnit.MILLISECONDS.toNanos(CHECK_EVERY_MS)) {
        // Only the first attempt waits: the later ones are made during checks and commands.
        connectPermissions(if (permissionsSought) 0 else SERVICE_WAIT_MS).also { permissionsSought = true }
    }

    /** Why they cannot be, if they cannot. */
    @Volatile
    override var permissionsMissing = ""
        private set

    /** Reached when first needed: by then the system has started. */
    private val specialAccess by lazy { SpecialAccess(packageManager()) }

    fun attach(guard: AppOpsGuard, appOps: Any) {
        this.guard = guard
        service = appOps
        ops = resolve(GUARDED_OPS)
    }

    fun connectAppOps(waitMs: Long): Any? {
        val binder = systemService("appops", waitMs) ?: return null
        binder.linkToDeath({ exitProcess(1) }, 0)
        return Class.forName("com.android.internal.app.IAppOpsService\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)!!
    }

    fun guardingChanged() = changes.signal()

    /**
     * The system service [name], or `null` if it does not register in time. The
     * daemon starts this program while the system is still booting, before
     * the services are registered, so it waits [waitMs] for them rather
     * than fail.
     */
    fun systemService(name: String, waitMs: Long = SERVICE_WAIT_MS): IBinder? {
        val getService = Class.forName("android.os.ServiceManager")
            .getMethod("checkService", String::class.java)
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        var binder = getService.invoke(null, name) as IBinder?
        while (binder == null) {
            if (System.nanoTime() - until >= 0L) return null
            Thread.sleep(SERVICE_POLL_MS)
            binder = getService.invoke(null, name) as IBinder?
        }
        return binder
    }

    fun serviceInterface(name: String, type: Class<*>, waitMs: Long = SERVICE_WAIT_MS): Any {
        val binder = systemService(name, waitMs) ?: throw ServiceUnavailable()
        return Class.forName("${type.name}\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)!!
    }

    fun packageManager(): Any = serviceInterface("package", packageManagerType)

    fun userIds(includeIncomplete: Boolean): List<Int> {
        val exclude = !includeIncomplete
        // Android 17 took the partial and pre-created filters out of this call.
        val rows = if (users.parameterCount == 1) {
            users.call(userManager, exclude)
        } else {
            users.call(userManager, exclude, exclude, exclude)
        }
        return (rows as List<*>).map { userId.getInt(it) }
    }

    /**
     * Reach the runtime permissions, waiting [waitMs] for their services,
     * and have their changes reported. Until that works, ops are still
     * held and a command that names a permission fails; it is tried again
     * when they are next asked for.
     */
    private fun connectPermissions(waitMs: Long): Permissions? {
        try {
            val permissionManager = systemService("permissionmgr", waitMs) ?: error("no permission service")
            val packageManager = systemService("package", waitMs) ?: error("no package service")
            val connected = Permissions(
                Class.forName("android.permission.IPermissionManager\$Stub")
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, permissionManager)!!,
                Class.forName("android.content.pm.IPackageManager\$Stub")
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, packageManager)!!,
            )
            permissionsMissing = ""
            try {
                connected.watch(Notice(::changed))
            } catch (e: Throwable) {
                System.err.println("not watching permission changes, checking every minute only: ${describe(e)}")
            }
            return connected
        } catch (e: Throwable) {
            val reason = describe(e)
            // Asked again at every check: said once per reason.
            if (reason != permissionsMissing) System.err.println("runtime permissions cannot be reached: $reason")
            permissionsMissing = reason
            return null
        }
    }

    fun packagesOf(uid: Int): List<String> {
        val connected = permissions ?: error("runtime permissions cannot be reached: $permissionsMissing")
        return connected.packagesOf(uid)
    }

    override fun requireOwner(uid: Int) = guard.requireOwner(uid)

    override fun restoreItem(name: String, change: () -> Unit) = guard.restoreItem(name, change)

    override fun specialAccess(): Taking = specialAccess

    override fun resolve(name: String): GuardedOp? = resolve(listOf(name)).firstOrNull()

    override fun uidModes(uid: Int, switchCodes: IntArray): Map<Int, Int> = uidModes(service, uid, switchCodes)

    override fun uidModeListing(uid: Int, switchCodes: IntArray): Map<Int, Int>? = uidModeListing(service, uid, switchCodes)

    override fun rawOperationMode(code: Int, uid: Int, packageName: String): Int? = rawModeAsSet?.let { check ->
        runCatching { check(code, uid, packageName) }.getOrNull()
    }

    override fun allowedTo(uid: Int, names: Collection<String>): Set<String>? {
        val connected = permissions ?: error("runtime permissions cannot be reached: $permissionsMissing")
        val packages = connected.packagesOrNull(uid) ?: return null
        // Allowed in the foreground only is allowed whenever the app is there.
        return resolve(names.toList()).filter { op -> packages.any { modeAsSet(op.code, uid, it) in setOf(MODE_ALLOWED, MODE_FOREGROUND) } }.mapTo(mutableSetOf()) { it.name }
    }

    override fun watchOps(names: Collection<String>) = watchCodes(resolve(names.toList()).map { it.switchCode })

    fun uidModes(appOps: Any, uid: Int, switchCodes: IntArray): Map<Int, Int> = uidModeListing(appOps, uid, switchCodes).orEmpty()

    fun uidModeListing(appOps: Any, uid: Int, switchCodes: IntArray): Map<Int, Int>? {
        // Only ops with a uid mode of their own are listed, under their
        // switch op; `null` if there are none or the uid state is absent.
        val packages = getUidOps.call(appOps, uid, switchCodes) as List<*>? ?: return null
        val modes = mutableMapOf<Int, Int>()
        for (pkg in packages) {
            pkg ?: continue
            for (entry in packageOps.invoke(pkg) as List<*>? ?: continue) {
                entry ?: continue
                modes[entryOp.invoke(entry) as Int] = entryMode.invoke(entry) as Int
            }
        }
        return modes
    }

    override fun setUidMode(code: Int, uid: Int, mode: Int) {
        setUidModeMethod.call(service, code, uid, mode)
    }

    override fun canChangeAllFilesAccess(uid: Int): Boolean = runCatching {
        val user = userOf(uid)
        // The running-user list leaves out stopping profiles whose processes may still be alive.
        val profiles = userIds(includeIncomplete = true)
        user in profiles && profiles.all { other ->
            other == user || uidProcessState.call(activityManager, uidInUser(uid, other), "root") == nonexistentProcessState
        }
    }.getOrDefault(false)

    override fun emit(line: String) = guard.emit(line)

    override fun warn(message: String) = System.err.println(message)

    override fun describe(e: Throwable): String = describeFailure(e)

    private fun resolve(names: List<String>): List<GuardedOp> {
        // A missing lookup method must fail recovery; unknown op names may be skipped.
        val toCode = strOpToOp
        return names.mapNotNull { name ->
            // A name this Android version doesn't know is left out.
            val code = try {
                toCode.invoke(null, name) as Int
            } catch (e: InvocationTargetException) {
                if (e.targetException is IllegalArgumentException) return@mapNotNull null
                throw e.targetException ?: e
            }
            // The service keeps uid modes under the op that switches a group
            // of ops together, and reports them under it.
            val switchCode = opToSwitch?.invokeOrNull(code) as Int? ?: code
            // Several ops can name one permission: the system sets by its
            // grant only the op the permission maps back to.
            val declaredBy = opToPermission?.invokeOrNull(switchCode) as String?
            val permission = declaredBy?.takeIf { permissionToOpCode?.invokeOrNull(it) == switchCode }
            GuardedOp(name, code, switchCode, opToDefault?.invokeOrNull(switchCode) as Int?, permission, declaredBy)
        }
    }

    /**
     * Ask the service to report changes to the guarded ops. Its callback
     * interface is internal, so a plain [Binder] stands in for an
     * implementation of it: every call it receives is taken as "something
     * changed", whatever its arguments. If the service will not take it, the
     * checks every minute remain.
     */
    fun watchModes() = watchCodes(ops.map { it.switchCode })

    private fun watchCodes(codes: List<Int>) {
        try {
            val callback = BinderCallback("com.android.internal.app.IAppOpsCallback")
            val opChanged = callback.code("opChanged")
            val startWatching = appOpsServiceType
                .getMethod("startWatchingMode", Int::class.javaPrimitiveType, String::class.java, callback.type)
            // One callback per op: the service files a callback under the op
            // it was first registered for.
            for (code in codes.distinct()) {
                if (!synchronized(watchedCodes) { watchedCodes.add(code) }) continue
                val notice = callback.read { transaction, data ->
                    changed()
                    if (transaction == opChanged) opChanged(data)
                }
                startWatching.invoke(service, code, null, notice)
            }
        } catch (e: Throwable) {
            System.err.println("not watching mode changes, checking every minute only: ${describe(e)}")
        }
    }

    /**
     * Check every guarded uid after a reported change, and every minute.
     * While the runtime permissions are not reached, also wake to look
     * for them when the next attempt is due, and check as soon as they
     * are: what a check reports as unheld without them is held with them.
     */
    fun checkLoop() {
        val every = TimeUnit.MILLISECONDS.toNanos(CHECK_EVERY_MS)
        var checkAt = System.nanoTime() + every
        while (true) {
            try {
                if (changes.awaitGuarded(guard::hasGuarded)) checkAt = System.nanoTime() + every
                val untilCheck = maxOf(0, checkAt - System.nanoTime())
                val wait = minOf(untilCheck, permissionService.retryInNanos() ?: untilCheck)
                if (changes.awaitChange(wait)) {
                    if (!guard.hasGuarded()) continue
                    Thread.sleep(SETTLE_MS)
                    changes.clear()
                } else if (guard.hasGuarded() && System.nanoTime() - checkAt < 0 && permissions == null) {
                    continue
                }
                if (guard.hasGuarded()) guard.checkAll()
                checkAt = System.nanoTime() + every
            } catch (_: InterruptedException) {
                return
            } catch (e: Throwable) {
                System.err.println("checking app ops: ${describeFailure(e)}")
                checkAt = System.nanoTime()
                try {
                    Thread.sleep(SETTLE_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** Pass a held op on to [holdLoop]: the system waits for no answer here. */
    private fun opChanged(data: Parcel) {
        val code = data.readInt()
        val uid = data.readInt()
        // Without a package, as for a change to every uid, the check that follows finds it.
        val packageName = data.readString() ?: return
        if (guard.holdsAtOnce(uid, code)) opChanges.offer(OpChange(uid, code, packageName))
    }

    /** Set held ops again as soon as they are reported changed; [checkLoop] checks what is left a second later. */
    fun holdLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        while (true) {
            val change = opChanges.take()
            try {
                guard.holdAtOnce(change)
            } catch (e: Throwable) {
                System.err.println("holding a changed app op: ${describeFailure(e)}")
            }
        }
    }

    /** A guarded app's permissions or modes may have changed. */
    private fun changed() {
        if (guard.hasGuarded()) changes.signal()
    }

    private fun detectRuntimeAppOpMapping(): RuntimeAppOpMapping {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < 35) return RuntimeAppOpMapping.DISABLED
        if (sdk >= 36) return RuntimeAppOpMapping.ENABLED
        for (className in RUNTIME_APP_OP_FLAG_CLASSES) {
            val enabled = runCatching {
                Class.forName(className)
                    .getMethod("runtimePermissionAppopsMappingEnabled")
                    .invoke(null) as? Boolean
            }.getOrNull()
            if (enabled != null) {
                return if (enabled) RuntimeAppOpMapping.ENABLED else RuntimeAppOpMapping.DISABLED
            }
        }
        return RuntimeAppOpMapping.UNKNOWN
    }

    private val RUNTIME_APP_OP_FLAG_CLASSES = listOf(
        "com.android.internal.hidden_from_bootclasspath.android.permission.flags.Flags",
        "android.permission.flags.Flags",
    )
}
