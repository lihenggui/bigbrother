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

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Binder
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** What `bindServiceLocked` returns for a service not found; `bindService` then returns false. */
private const val NOT_BOUND = 0

/**
 * The releases the packages of a uid target, as system_server sees
 * them. `IPackageManager.getApplicationInfo(String, flags, userId)`
 * takes its flags as a `long` from Android 13 and an `int` before.
 */
internal class TargetSdks(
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
internal class IdServiceHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
    private val targets: TargetSdks,
) : SandboxHook.FailSafeHooker(health, "identifier services") {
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
internal class IdProviderHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
) : SandboxHook.FailSafeHooker(health, "identifier providers") {
    override fun replacement(chain: XposedInterface.Chain): Any? {
        val name = chain.getArg(2) as String? ?: return null
        if (!isIdProvider(name) || !list.withholdsAdIdFrom(Binder.getCallingUid())) return null
        return NULL_ANSWER
    }
}
