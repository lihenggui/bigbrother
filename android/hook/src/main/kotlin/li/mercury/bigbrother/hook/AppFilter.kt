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
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Tells which apps to leave out of an answer that names apps. It applies to the
 * callers for which [callers] is true. [leftOut] asks the package manager.
 */
internal class AppFilter(
    private val health: SandboxHook.Health,
    private val callers: (uid: Int) -> Boolean,
    private val leftOut: (packageName: String, uid: Int) -> Boolean,
) {
    /** Whether an answer to [uid] has to be gone through. */
    fun concerns(uid: Int): Boolean = health.active && callers(uid)

    /** If the lookup fails, the name stays and the hook is reported as failed. */
    fun leavesOut(packageName: String, uid: Int): Boolean {
        if (!concerns(uid)) return false
        return try {
            leftOut(packageName, uid)
        } catch (_: Throwable) {
            health.degrade("sandbox app filter failed; passing names through")
            false
        }
    }
}

/** The apps [hidden] from an isolated app, and those whose accessibility services are ([otherServices]). */
internal class AppFilters(val hidden: AppFilter, val otherServices: AppFilter) {
    /** Whether [uid] gets a setting answered with [action] without this app in it. */
    fun leavesOut(action: SettingsAction, packageName: String, uid: Int): Boolean = hidden.leavesOut(packageName, uid) ||
        (action == SettingsAction.NameOwnServices && otherServices.leavesOut(packageName, uid))

    companion object {
        /** If the package manager of this Android has no known method for a question, that hook part is incompatible. */
        fun find(classLoader: ClassLoader, list: SandboxList, healthOf: (HookPart) -> SandboxHook.Health): AppFilters {
            fun filter(part: HookPart, callers: (Int) -> Boolean, find: Packages.() -> ((String, Int) -> Boolean)?): AppFilter {
                val health = healthOf(part)
                val question = try {
                    Packages(classLoader).find()
                } catch (_: Throwable) {
                    null
                }
                if (question == null) health.markIncompatible()
                return AppFilter(health, callers, question ?: { _, _ -> false })
            }
            return AppFilters(
                hidden = filter(HookPart.APP_NAMES, list::hidesAppsFrom) { hides() },
                otherServices = filter(HookPart.ACCESSIBILITY, list::hidesAccessibilityFrom) { isOfAnother() },
            )
        }
    }
}

/** `PackageManagerInternal`, which the parts of system_server ask about packages. */
@SuppressLint("PrivateApi")
private class Packages(classLoader: ClassLoader) {
    private val type = Class.forName("android.content.pm.PackageManagerInternal", false, classLoader)
    private val services = Class.forName("com.android.server.LocalServices", false, classLoader)

    /** Not there yet while the hooks are installed. */
    private val instance by lazy { checkNotNull(HiddenApiBypass.invoke(services, null, "getService", type)) }

    /** Whether a package is hidden from a uid. The app list hook is part of the answer. */
    fun hides(): ((String, Int) -> Boolean)? {
        val checks = type.declaredMethods.filter { it.name == "filterAppAccess" }
        // Android 14 and later: a package that is not installed is hidden from nobody.
        val latest = checks.singleOrNull { it.signature().matches("boolean", "java.lang.String", "int", "int", "boolean") }
        val check = latest ?: checks.singleOrNull { it.signature().matches("boolean", "java.lang.String", "int", "int") } ?: return null
        return { packageName, uid ->
            val arguments = arrayOf<Any>(packageName, uid, uid / PER_USER_RANGE)
            check.invoke(instance, *if (latest == null) arguments else arguments + false) as Boolean
        }
    }

    /** Whether a package belongs to another app than the one with this uid. */
    fun isOfAnother(): ((String, Int) -> Boolean)? {
        val lookups = type.declaredMethods.filter { it.name == "getPackageUid" }
        val latest = lookups.singleOrNull { it.signature().matches("int", "java.lang.String", "long", "int") }
        // Android 12.
        val lookup = latest ?: lookups.singleOrNull { it.signature().matches("int", "java.lang.String", "int", "int") } ?: return null
        val flags: Any = if (latest == null) 0 else 0L
        return { packageName, uid -> lookup.invoke(instance, packageName, flags, uid / PER_USER_RANGE) != uid }
    }
}
