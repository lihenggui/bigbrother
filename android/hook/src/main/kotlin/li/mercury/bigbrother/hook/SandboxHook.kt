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

package li.mercury.bigbrother.hook

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The identity part of the app sandbox, installed in system_server.
 *
 * Two things an app learns about the device are answered by system_server on
 * the app's behalf, so they can be changed there for sandboxed apps alone,
 * by the calling uid that binder reports and an app cannot forge:
 *
 * - `Settings.Secure.ANDROID_ID`, served by the settings provider, which runs
 *   in system_server. A sandboxed app gets the id the daemon chose for it.
 * - Which installed packages are visible, decided by the package manager's
 *   `shouldFilterApplication`. A sandboxed app sees the system's packages and
 *   its own, plus exceptions that Android allows it to see.
 * - Which files the app was granted through the system, decided by
 *   `UriPermission.getStrength` as a provider asks whether the app holds a
 *   grant. The providers that open such files run outside the sandbox and
 *   reach the real ones; an app whose storage is isolated is held to the
 *   grants of the moment, made as the user picks a file, and not to those
 *   it kept from before.
 * - Whether the app holds the advertising ID permission, which Google Play
 *   services asks the permission manager before it gives the ID. An app
 *   with an Android ID of its own is said not to, and gets an ID of zeros.
 * - Whether USB debugging is on, which some settings and the broadcast of the
 *   USB port's state show to any app. A sandboxed app gets the answers it would
 *   get with debugging off.
 * - Which services and providers the app reaches. One with an Android ID
 *   of its own finds none of those that give advertising and device
 *   identifiers, as on a device without them: Android's own advertising
 *   ID, the vendors' (OAID), and Play services' for an app it gives the ID
 *   to without asking for the permission.
 *
 * The daemon lists the sandboxed uids in [LIST_PATH] and reads [STATUS_PATH]
 * to learn which hooks attached. Nothing else is shared with it.
 *
 * Any failure here is a failure of system_server, which reboots the device;
 * a repeated one is a boot loop. Hence the start guard, and every hooker
 * falls back to the original method whenever its own work throws.
 */
internal class SandboxHook(private val module: XposedInterface) {
    private val listErrorLogged = AtomicBoolean(false)
    private val worker = HookThreads.singleThreadExecutor("BigBrother sandbox")
    private val file = File(LIST_PATH)
    private val list = SandboxList(file, ::onListError, HookInstallations(File(BOOT_ID_PATH))::replace)
    private val watcher = SandboxListWatcher(file.toPath(), list, worker, ::onListReloaded, ::onWatchLost)
    private val consent = ClipboardConsent(android.os.SystemClock::elapsedRealtime)
    private val decisions = ClipboardPersistence(consent, ClipboardStore(File(GUARD_DIR))) {
        log(Log.ERROR, "could not save or load clipboard choices")
    }
    private val healthOf = HookPart.entries.associateWithTo(EnumMap(HookPart::class.java)) { part ->
        Health(
            when (part) {
                HookPart.PERMISSIONS -> ::onPermissionsDegraded
                HookPart.SELF_OPS -> ::onSelfOpsDegraded
                HookPart.USB_STATE -> ::onUsbStateDegraded
                else -> ::onDegraded
            },
        )
    }
    private val kept = KeptAnswers()
    private lateinit var audioserver: Audioserver
    private val audio = AudioAnswers(onSettled = { worker.execute(::writeStatus) }, forgetNow = { audioserver.forget() })

    // What audioserver was last told to take answers about; accessed only by the worker.
    private val audioSync = AudioSyncTracker()

    // Accessed only by the worker, including status writes prompted by hook failures.
    private var waitingForInitialLoad = true

    fun install(classLoader: ClassLoader) {
        audioserver = Audioserver(
            classLoader,
            currentGeneration = kept::generation,
            onPurged = { throughGeneration ->
                if (kept.purged("audioserver", throughGeneration)) worker.execute(::writeStatus)
            },
        )
        if (!StartGuard(File(GUARD_DIR)).allowStart()) {
            log(Log.WARN, "start guard tripped in system_server; sandbox hooks not installed")
            worker.execute {
                healthOf.values.forEach { it.degrade() }
                waitingForInitialLoad = false
                writeStatus()
            }
            return
        }
        for (part in HookPart.entries) attach(part, classLoader)
        worker.execute {
            try {
                HookThreads.thread("BigBrother sandbox events", onUncaught = { onWatchLost() }) { watcher.watch() }.start()
            } catch (_: Throwable) {
                onWatchLost()
            }
        }
    }

    private fun onWatchLost() {
        consent.cancelActive()
        if (waitingForInitialLoad) {
            val previous = list.snapshot
            list.reload()
            waitingForInitialLoad = false
            if (list.snapshot.readable) onListReloaded(previous)
        }
        onListError()
        writeStatus()
    }

    private fun onChoice() {
        worker.execute {
            decisions.save()
            writeStatus()
        }
    }

    private fun onListReloaded(previous: SandboxList.Snapshot) {
        waitingForInitialLoad = false
        val snapshot = list.snapshot
        if (snapshot.readable) decisions.reload(snapshot) else consent.cancelActive()
        val revision = snapshot.revision
        if (healthOf.getValue(HookPart.PERMISSIONS).active && (revision != permissionRevision || (revision != "none" && !previous.readable))) {
            forgetPermissionAnswers()
            permissionRevision = revision
            if (audioSync.needsSync(snapshot.audioState, snapshot.withheldByUid, audioserver.needsDumpPurge)) {
                audio.forget()
            }
        }
        if (snapshot.selfOpsByUid != previous.selfOpsByUid && healthOf.getValue(HookPart.SELF_OPS).active) forgetOpAnswers()
        if (snapshot.debuggingHiddenFrom != previous.debuggingHiddenFrom && healthOf.getValue(HookPart.USB_STATE).active) forgetUsbState()
        writeStatus()
    }

    private var permissionRevision = "none"

    /** Partially installed hooks keep passing through if an attachment fails. */
    private fun attach(part: HookPart, classLoader: ClassLoader) {
        val health = healthOf.getValue(part)
        try {
            if (hook(part, health, classLoader)) return
            log(Log.WARN, "sandbox ${part.label} hook is not in place")
        } catch (_: Throwable) {
            log(Log.ERROR, "could not install the sandbox ${part.label} hook")
        }
        health.markIncompatible()
    }

    /** Hooks what [part] works through; whether all of it was found. */
    private fun hook(part: HookPart, health: Health, classLoader: ClassLoader): Boolean = when (part) {
        HookPart.ANDROID_ID -> hookAndroidId(health)

        HookPart.APP_LIST -> hookAppList(health, classLoader)

        // Read by the app list hook, which marks what it finds missing.
        HookPart.VISIBLE_APPS -> true

        HookPart.URI_GRANTS -> hookUriGrants(health, classLoader)

        HookPart.CLIPBOARD -> ClipboardHook(health, list, consent, ::onChoice) { watcher.current }.install(module, classLoader)

        HookPart.AD_ID -> hookAdId(health, classLoader)

        HookPart.PERMISSIONS -> hookPermissions(health, classLoader)

        HookPart.LEGACY_ACCESS -> hookLegacyAccess(health, classLoader)

        HookPart.PROJECTION -> hookProjection(health, classLoader)

        HookPart.GROUPS -> hookGroups(health, classLoader)

        HookPart.KEPT_ANSWERS -> hookKeptAnswers(health, classLoader)

        HookPart.SELF_OPS -> hookSelfOps(health, classLoader)

        HookPart.USB_STATE -> hookUsbState(health, classLoader)
    }

    @SuppressLint("PrivateApi")
    private fun hookAndroidId(health: Health): Boolean {
        val transport = Class.forName("android.content.ContentProvider\$Transport")
        val methods = HiddenApiBypass.getDeclaredMethods(transport).filterIsInstance<Method>()
        val calls = methods.targets("call", ::isSettingsCall) ?: return false
        val queries = methods.targets("query", ::isSettingsQuery) ?: return false
        for (method in calls) hookProtective(method, SettingsCallHooker(health, list))
        for (method in queries) hookProtective(method, SettingsQueryHooker(health, list))
        return true
    }

    private fun hookAppList(health: Health, classLoader: ClassLoader): Boolean {
        val methods = FILTER_CLASSES.flatMap { className ->
            val filter = try {
                Class.forName(className, false, classLoader)
            } catch (_: ClassNotFoundException) {
                return@flatMap emptyList()
            }
            filter.declaredMethods.filter { it.name == "shouldFilterApplication" && !Modifier.isAbstract(it.modifiers) }
        }
        if (methods.isEmpty()) return false
        val visibleApps = healthOf.getValue(HookPart.VISIBLE_APPS)
        val modulePackage = runCatching { module.moduleApplicationInfo.packageName }.getOrNull()
        val hooks = methods.map { method ->
            if (Modifier.isStatic(method.modifiers)) return false
            val arguments = locateFilterArguments(method.signature()) ?: return false
            val access = AppVisibilityTarget.resolve(method.parameterTypes[arguments.target], visibleApps) ?: return false
            val interactions = AppInteractions.resolve(method.declaringClass)
            method to AppListHooker(health, list, arguments, access, modulePackage, interactions)
        }
        for ((method, hooker) in hooks) hookProtective(method, hooker)
        return true
    }

    @SuppressLint("PrivateApi")
    private fun hookUriGrants(health: Health, classLoader: ClassLoader): Boolean {
        val grant = Class.forName(URI_PERMISSION_CLASS, false, classLoader)
        val method = grant.declaredMethods.asList().targets("getStrength") { it.matches("int", "int") }?.singleOrNull() ?: return false
        val callers = Class.forName(URI_GRANTS_CLASS, false, classLoader).declaredMethods.asList()
            .targets("checkUriPermissionLocked") { it.matches("boolean", GRANT_URI_CLASS, "int", "int") } ?: return false
        val field = { name: String ->
            grant.getDeclaredField(name).apply {
                check(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
                isAccessible = true
            }
        }
        val hooker = UriGrantHooker(
            health,
            list,
            targetUid = field("targetUid"),
            ownedModeFlags = field("ownedModeFlags"),
            globalModeFlags = field("globalModeFlags"),
        )
        hookProtective(method, hooker)
        return deoptimize(callers)
    }

    @SuppressLint("PrivateApi")
    private fun hookAdId(health: Health, classLoader: ClassLoader): Boolean {
        val binds = Class.forName(ACTIVE_SERVICES_CLASS, false, classLoader)
            .declaredMethods.asList().targets("bindServiceLocked", ::isIdentifierBind) ?: return false
        val providers = Class.forName(PROVIDER_HELPER_CLASS, false, classLoader)
            .declaredMethods.asList().targets("getContentProvider", ::isIdentifierProvider) ?: return false
        val packages = PackageManagerMethods.find() ?: return false
        val applicationInfo = packageLookup(packages.type, "getApplicationInfo", "android.content.pm.ApplicationInfo") ?: return false
        val packagesForUid = packages.type.getMethod("getPackagesForUid", Int::class.javaPrimitiveType)
        if (packagesForUid.returnType != Array<String>::class.java) return false
        val targets = TargetSdks(packages.getter, packagesForUid, applicationInfo)
        for (method in binds) hookProtective(method, IdServiceHooker(health, list, targets))
        for (method in providers) hookProtective(method, IdProviderHooker(health, list))
        return true
    }

    /**
     * The permission manager's checks, by package and by uid, through which
     * an app is said not to hold a permission its items withhold.
     */
    @SuppressLint("PrivateApi")
    private fun hookPermissions(health: Health, classLoader: ClassLoader): Boolean {
        val service = Class.forName(PERMISSION_MANAGER_CLASS, false, classLoader)
        val byPackage = service.declaredMethods.asList().targets("checkPermission") { locatePackagePermission(it) != null } ?: return false
        val byUid = service.declaredMethods.asList().targets("checkUidPermission") { locateUidPermission(it) != null } ?: return false
        val packages = PackageManagerMethods.find() ?: return false
        val packageUid = packageLookup(packages.type, "getPackageUid", "int") ?: return false
        val uidCache = PackageUidCache(
            resolveUid = { packageName, userId ->
                val identity = Binder.clearCallingIdentity()
                try {
                    val flags: Any = if (packageUid.parameterTypes[1] == Long::class.javaPrimitiveType) 0L else 0
                    packageUid.invoke(packages.manager(), packageName, flags, userId) as Int
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            },
        )
        for (method in byPackage) {
            val args = checkNotNull(locatePackagePermission(method.signature()))
            hookProtective(method, PackagePermissionHooker(health, list, args, uidCache))
        }
        for (method in byUid) {
            val args = checkNotNull(locateUidPermission(method.signature()))
            hookProtective(method, UidPermissionHooker(health, list, args))
        }
        return true
    }

    private fun hookLegacyAccess(health: Health, classLoader: ClassLoader): Boolean {
        val legacy = LegacyAccessChecks.find(classLoader) ?: return false
        for ((method, refusal) in legacy) hookProtective(method, LegacyAccessHooker(health, list, refusal))
        return true
    }

    private fun hookProjection(health: Health, classLoader: ClassLoader): Boolean {
        val checks = ProjectionChecks.find(classLoader) ?: return false
        for (method in checks) hookProtective(method, ProjectionPermissionHooker(health, list))
        return true
    }

    private fun hookGroups(health: Health, classLoader: ClassLoader): Boolean {
        val computations = GroupsComputation.find(classLoader) ?: return false
        val holdsPermission = permissionCheck() ?: return false
        // Read at the first start: the system reads its configuration after the hook is attached.
        val hooker = GroupsHooker(
            health,
            list,
            groups = { PermissionGroups.load(classLoader) },
            holdsPermission,
        )
        for (method in computations) hookProtective(method, hooker)
        return true
    }

    /** Whether a uid holds a permission, asked as the system. */
    private fun permissionCheck(): ((Int, String) -> Boolean)? {
        val packages = PackageManagerMethods.find() ?: return null
        val checkUidPermission = packages.type.getMethod("checkUidPermission", String::class.java, Int::class.javaPrimitiveType)
        if (checkUidPermission.returnType != Int::class.javaPrimitiveType) return null
        return { uid, permission ->
            val identity = Binder.clearCallingIdentity()
            try {
                checkUidPermission.invoke(packages.getter.invoke(null), permission, uid) == PackageManager.PERMISSION_GRANTED
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun hookSelfOps(health: Health, classLoader: ClassLoader): Boolean {
        val checks = OpChecks.find(classLoader) ?: return false
        val holdsPermission = permissionCheck() ?: return false
        hookProtective(checks.transact, SelfOpHooker(health, list, checks, holdsPermission))
        return true
    }

    private fun hookUsbState(health: Health, classLoader: ClassLoader): Boolean {
        val targets = UsbStateTargets.find(classLoader) ?: return false
        for ((method, hooker) in targets.hookers(health, list)) hookProtective(method, hooker)
        return deoptimize(targets.callers)
    }

    private fun hookKeptAnswers(health: Health, classLoader: ClassLoader): Boolean {
        val checks = NativePermissionChecks.find(classLoader) ?: return false
        val hooker = KeptAnswerHooker(health, kept) { worker.execute(::writeStatus) }
        for (method in checks) hookProtective(method, hooker)
        return true
    }

    /**
     * Makes [callers] call the hooked method. The system may have compiled a
     * short method into its callers, which then bypass the hook.
     */
    private fun deoptimize(callers: List<Method>): Boolean {
        if (callers.all(module::deoptimize)) return true
        log(Log.WARN, "could not deoptimize the callers of a hooked method")
        return false
    }

    private fun hookProtective(method: Method, hooker: XposedInterface.Hooker) {
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(hooker)
    }

    /** `IPackageManager` and `AppGlobals.getPackageManager`, which gives system_server's. */
    private class PackageManagerMethods(val type: Class<*>, val getter: Method) {
        @Volatile
        private var cached: Any? = null

        fun manager(): Any? = cached ?: getter.invoke(null)?.also { cached = it }

        companion object {
            @SuppressLint("PrivateApi")
            fun find(): PackageManagerMethods? {
                val type = Class.forName("android.content.pm.IPackageManager")
                val getter = Class.forName("android.app.AppGlobals").getMethod("getPackageManager")
                if (getter.returnType != type || !Modifier.isStatic(getter.modifiers)) return null
                return PackageManagerMethods(type, getter)
            }
        }
    }

    private fun packageLookup(type: Class<*>, name: String, returns: String): Method? = type.methods.firstOrNull { method ->
        if (method.name != name) return@firstOrNull false
        val signature = method.signature()
        signature.matches(returns, "java.lang.String", "long", "int") || signature.matches(returns, "java.lang.String", "int", "int")
    }

    /** A recognized overload cannot establish coverage of a different one. */
    private fun List<Method>.targets(name: String, supported: (HookSignature) -> Boolean): List<Method>? = filter { it.name == name && !Modifier.isStatic(it.modifiers) }.takeIf { methods ->
        methods.isNotEmpty() && methods.all { supported(it.signature()) }
    }

    /**
     * Has every process forget the answers to permission checks it keeps
     * (`PermissionManager`'s caches, keyed by the package information), as
     * the system does when a permission changes. Google Play services would
     * otherwise go on with the answer it got before the app was isolated or
     * released.
     */
    @SuppressLint("PrivateApi")
    private fun forgetPermissionAnswers() {
        try {
            HiddenApiBypass.invoke(Class.forName("android.content.pm.PackageManager"), null, "invalidatePackageInfoCache")
        } catch (_: Throwable) {
            healthOf.getValue(HookPart.PERMISSIONS).degrade("could not have the permission answers forgotten")
        }
    }

    private fun forgetOpAnswers() {
        try {
            OpChecks.forgetAnswers()
        } catch (_: Throwable) {
            log(Log.ERROR, "could not have the app-op answers forgotten")
        }
    }

    private fun forgetUsbState() {
        try {
            forgetUsbStateAnswers()
        } catch (_: Throwable) {
            log(Log.ERROR, "could not clear the cached USB state")
        }
    }

    private fun onListError() {
        if (listErrorLogged.compareAndSet(false, true)) {
            log(Log.ERROR, "could not read the sandbox list")
        }
    }

    /** Written by the worker by rename, so the daemon never reads half a file. */
    private fun writeStatus() {
        if (waitingForInitialLoad) return
        try {
            val status = File(STATUS_PATH)
            val temporary = File("$STATUS_PATH.tmp")
            val bootId = File(BOOT_ID_PATH).readText().trim()
            val snapshot = list.snapshot
            val ready = snapshot.readable && watcher.current
            val parts = sandboxStatusText(
                effectiveStates(healthOf.mapValues { it.value.state }, ready),
                api = Build.VERSION.SDK_INT,
                listReadable = ready,
                audioAnswers = audio.current,
                kept = kept.current,
                bootId = bootId,
            )
            val choices = if (ready && healthOf.getValue(HookPart.CLIPBOARD).active) consent.choiceStatus() else ""
            temporary.writeText(parts + choices + "revision=${snapshot.revision}\npid=${android.os.Process.myPid()}\n")
            if (!temporary.renameTo(status)) error("rename failed")
        } catch (_: Throwable) {
            log(Log.ERROR, "could not write the sandbox status")
        }
    }

    private fun onPermissionsDegraded(message: String) {
        onDegraded(message)
        // From now on every check passes through, but the answers withheld
        // until now stay in other processes' caches.
        worker.execute {
            forgetPermissionAnswers()
            audio.forget()
        }
    }

    private fun onSelfOpsDegraded(message: String) {
        onDegraded(message)
        worker.execute(::forgetOpAnswers)
    }

    private fun onUsbStateDegraded(message: String) {
        onDegraded(message)
        worker.execute(::forgetUsbState)
    }

    private fun onDegraded(message: String) {
        // Even the error path on a Binder thread must leave status I/O to the worker.
        worker.execute {
            log(Log.ERROR, message)
            writeStatus()
        }
    }

    private fun log(priority: Int, message: String) {
        // Diagnostics must not cause an uncaught exception in system_server.
        runCatching { module.log(priority, TAG, message) }
    }

    internal class Health(private val onDegraded: (String) -> Unit) {
        private val current = AtomicReference(HookState.WORKING)
        val state: HookState get() = current.get()
        val active: Boolean get() = state == HookState.WORKING

        fun markIncompatible() {
            current.set(HookState.INCOMPATIBLE)
        }

        fun degrade(message: String? = null) {
            if (current.compareAndSet(HookState.WORKING, HookState.DEGRADED) && message != null) {
                // A failed diagnostic must never keep a hook from calling the original method.
                runCatching { onDegraded(message) }
            }
        }
    }

    /**
     * Checks whether Android already granted [callingUid] implicit visibility
     * to [targetUid] (e.g. a share, chooser or callback initiated by the user).
     * Missing or failing methods fall back to false so hiding stays intact.
     */
    internal class AppInteractions(
        private val implicitlyQueryable: Method?,
        private val retainedImplicitlyQueryable: Method?,
    ) {
        fun interacted(filter: Any?, callingUid: Int, targetUid: Int): Boolean {
            if (filter == null) return false
            if (check(implicitlyQueryable, filter, callingUid, targetUid)) return true
            return check(retainedImplicitlyQueryable, filter, callingUid, targetUid)
        }

        private fun check(method: Method?, filter: Any, callingUid: Int, targetUid: Int): Boolean {
            method ?: return false
            return runCatching { method.invoke(filter, callingUid, targetUid) == true }.getOrDefault(false)
        }

        companion object {
            val NONE = AppInteractions(null, null)

            fun resolve(type: Class<*>): AppInteractions = AppInteractions(
                findPredicate(type, "isImplicitlyQueryable"),
                findPredicate(type, "isRetainedImplicitlyQueryable"),
            )

            private fun findPredicate(type: Class<*>, name: String): Method? = generateSequence(type) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { method ->
                    method.name == name &&
                        !Modifier.isStatic(method.modifiers) &&
                        method.returnType == java.lang.Boolean.TYPE &&
                        method.parameterTypes.contentEquals(arrayOf(Integer.TYPE, Integer.TYPE))
                }
                ?.apply { isAccessible = true }
        }
    }

    /**
     * Reports another installed app as filtered when a sandboxed app asks
     * about it. Named class, not a lambda: see `ProviderHook.RecordingHooker`.
     */
    internal class AppListHooker(
        health: Health,
        private val list: SandboxList,
        private val arguments: FilterArguments,
        private val access: AppVisibilityTarget,
        private val modulePackage: String? = null,
        private val interactions: AppInteractions = AppInteractions.NONE,
    ) : FailSafeHooker(health, "app list") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val callingUid = chain.getArg(arguments.callingUid) as Int
            val exceptions = list.visibleExceptions(callingUid) ?: return null
            val target = chain.getArg(arguments.target) ?: return null
            val userId = chain.getArg(arguments.userId) as Int
            // An exception or implicit user interaction only removes our restriction. Android still decides visibility.
            val hidden = access.hidden(callingUid, target, exceptions, userId, modulePackage) { caller, targetUid ->
                interactions.interacted(chain.thisObject, caller, targetUid)
            }
            return if (hidden) true else null
        }
    }

    /**
     * Answers how strong a grant to a file is, for an app whose storage is
     * isolated, from the grants of the moment alone. Named class, not a
     * lambda: see `ProviderHook.RecordingHooker`.
     */
    private class UriGrantHooker(
        health: Health,
        private val list: SandboxList,
        private val targetUid: Field,
        private val ownedModeFlags: Field,
        private val globalModeFlags: Field,
    ) : FailSafeHooker(health, "file grants") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val grant = chain.thisObject ?: return null
            if (!list.isolatesStorageOf(targetUid.getInt(grant))) return null
            return strengthOfTheMoment(
                chain.getArg(0) as Int,
                ownedModeFlags.getInt(grant),
                globalModeFlags.getInt(grant),
            )
        }
    }

    /**
     * Says that a package does not hold a permission its uid's items
     * withhold ([SandboxedUid.withheldPermissions]). Named class, not a
     * lambda: see `ProviderHook.RecordingHooker`.
     */
    private class PackagePermissionHooker(
        health: Health,
        private val list: SandboxList,
        private val arguments: PermissionArguments,
        private val uidCache: PackageUidCache,
    ) : FailSafeHooker(health, "permissions") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val snapshot = list.snapshot
            val permission = chain.getArg(arguments.permission) as String? ?: return null
            if (permission !in snapshot.withheld) return null
            val packageName = chain.getArg(arguments.subject) as String? ?: return null
            val userId = chain.getArg(arguments.user) as Int
            val uid = uidCache.lookup(snapshot.revision, packageName, userId)
            return if (uid >= 0 && snapshot.withholds(uid, permission)) PackageManager.PERMISSION_DENIED else null
        }
    }

    /**
     * The releases the packages of a uid target, as system_server sees
     * them. `IPackageManager.getApplicationInfo(String, flags, userId)`
     * takes its flags as a `long` from Android 13 and an `int` before.
     */
    private class TargetSdks(
        private val packageManager: Method,
        private val packagesForUid: Method,
        private val applicationInfo: Method,
    ) {
        private val flags: Any = if (applicationInfo.parameterTypes[1] == Long::class.javaPrimitiveType) 0L else 0

        fun of(uid: Int): List<Int> {
            val identity = Binder.clearCallingIdentity()
            try {
                val manager = packageManager.invoke(null)
                val packages = packagesForUid.invoke(manager, uid) as Array<*>? ?: return emptyList()
                return packages.mapNotNull { name ->
                    (applicationInfo.invoke(manager, name, flags, uid / PER_USER_RANGE) as ApplicationInfo?)?.targetSdkVersion
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    /**
     * Has a bind of an identifier service by an app with an Android ID of
     * its own fail as if there were no such service: `bindService` returns
     * false, which the identifier SDKs take for a device without it. Not
     * an error of the system's, which would throw in the app. Named class,
     * not a lambda: see `ProviderHook.RecordingHooker`.
     */
    private class IdServiceHooker(
        health: Health,
        private val list: SandboxList,
        private val targets: TargetSdks,
    ) : FailSafeHooker(health, "identifier services") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val intent = chain.getArg(2) as Intent? ?: return null
            val component = intent.component
            val kind = idServiceBound(component?.packageName ?: intent.`package`, component?.className, intent.action) ?: return null
            // The app's own: the activity manager reads it the same way.
            val uid = Binder.getCallingUid()
            if (!list.withholdsAdIdFrom(uid)) return null
            if (kind == IdServiceKind.PLAY_SERVICES && !playServicesGivesIdUnasked(targets.of(uid))) return null
            return NOT_BOUND
        }
    }

    /**
     * Gives an app with an Android ID of its own no provider of a device
     * identifier, as if there were none: what it asks of it returns
     * nothing. Named class, not a lambda: see
     * `ProviderHook.RecordingHooker`.
     */
    private class IdProviderHooker(
        health: Health,
        private val list: SandboxList,
    ) : FailSafeHooker(health, "identifier providers") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val name = chain.getArg(2) as String? ?: return null
            if (!isIdProvider(name) || !list.withholdsAdIdFrom(Binder.getCallingUid())) return null
            return NULL_ANSWER
        }
    }

    /** As [PackagePermissionHooker], for a check by uid. */
    private class UidPermissionHooker(
        health: Health,
        private val list: SandboxList,
        private val arguments: PermissionArguments,
    ) : FailSafeHooker(health, "permissions") {
        override fun replacement(chain: XposedInterface.Chain): Any? {
            val snapshot = list.snapshot
            val permission = chain.getArg(arguments.permission) as String? ?: return null
            val uid = chain.getArg(arguments.subject) as Int
            if (refusesNumberToPhone(snapshot, permission, uid, Binder.getCallingUid())) return PackageManager.PERMISSION_DENIED
            if (permission !in snapshot.withheld) return null
            return if (snapshot.withholds(uid, permission)) PackageManager.PERMISSION_DENIED else null
        }
    }

    /**
     * Runs the original method unless [replacement] returns a value to
     * answer with instead. If [replacement] throws, the original runs as if
     * the hook were not there, and the first such failure is logged; the
     * original method's own exceptions pass through untouched.
     */
    internal abstract class FailSafeHooker(
        private val health: Health,
        private val name: String,
    ) : XposedInterface.Hooker {

        /**
         * The value to return in place of the original call, or null to let
         * it run; [NULL_ANSWER] to return null.
         */
        abstract fun replacement(chain: XposedInterface.Chain): Any?

        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!health.active) return chain.proceed()
            val replaced = try {
                replacement(chain)
            } catch (_: Throwable) {
                health.degrade("sandbox $name hook failed; passing calls through")
                null
            }
            return when {
                replaced === NULL_ANSWER -> null
                replaced != null -> replaced
                else -> chain.proceed()
            }
        }
    }

    private companion object {
        const val TAG = "BigBrother"

        const val LIST_PATH = "/data/system/big_brother_sandbox"
        const val STATUS_PATH = "/data/system/big_brother_sandbox.status"

        /** A different value at every boot. */
        const val BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id"

        /** Start records for [StartGuard]; system_server has no app data directory. */
        const val GUARD_DIR = "/data/system/big_brother_hook"

        const val PERMISSION_MANAGER_CLASS = "com.android.server.pm.permission.PermissionManagerService"
        const val ACTIVE_SERVICES_CLASS = "com.android.server.am.ActiveServices"

        /** Android 12 and later. */
        const val PROVIDER_HELPER_CLASS = "com.android.server.am.ContentProviderHelper"

        /** What `bindServiceLocked` returns for a service not found; `bindService` then returns false. */
        const val NOT_BOUND = 0

        /** A [FailSafeHooker.replacement] that has the hooked method return null. */
        val NULL_ANSWER = Any()

        /** Android 11 and later. */
        const val URI_PERMISSION_CLASS = "com.android.server.uri.UriPermission"
        const val URI_GRANTS_CLASS = "com.android.server.uri.UriGrantsManagerService"
        const val GRANT_URI_CLASS = "com.android.server.uri.GrantUri"

        val FILTER_CLASSES = listOf(
            // Android 13 to 17.
            "com.android.server.pm.AppsFilterBase",
            "com.android.server.pm.AppsFilterImpl",
            "com.android.server.pm.AppsFilterSnapshotImpl",
            // Android 12 and 12L.
            "com.android.server.pm.AppsFilter",
        )
    }
}
