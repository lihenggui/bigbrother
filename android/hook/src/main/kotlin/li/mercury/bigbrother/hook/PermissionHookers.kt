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

import android.content.pm.PackageManager
import android.os.Binder
import io.github.libxposed.api.XposedInterface

/**
 * Says that a package does not hold a permission its uid's items
 * withhold ([SandboxedUid.withheldPermissions]). Named class, not a
 * lambda: see `ProviderHook.RecordingHooker`.
 */
internal class PackagePermissionHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
    private val arguments: PermissionArguments,
    private val uidCache: PackageUidCache,
) : SandboxHook.FailSafeHooker(health, "permissions") {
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

/** As [PackagePermissionHooker], for a check by uid. */
internal class UidPermissionHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
    private val arguments: PermissionArguments,
) : SandboxHook.FailSafeHooker(health, "permissions") {
    override fun replacement(chain: XposedInterface.Chain): Any? {
        val snapshot = list.snapshot
        val permission = chain.getArg(arguments.permission) as String? ?: return null
        val uid = chain.getArg(arguments.subject) as Int
        if (refusesNumberToPhone(snapshot, permission, uid, Binder.getCallingUid())) return PackageManager.PERMISSION_DENIED
        if (permission !in snapshot.withheld) return null
        return if (snapshot.withholds(uid, permission)) PackageManager.PERMISSION_DENIED else null
    }
}
