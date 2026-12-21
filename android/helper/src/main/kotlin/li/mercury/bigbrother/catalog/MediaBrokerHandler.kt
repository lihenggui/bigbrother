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

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_REVOKED_COMPAT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import java.io.Closeable

/**
 * Authorizes `LIST` and `OPEN` requests for `storage=photos` sandboxes.
 *
 * Each `mediafs` instance is scoped to one UID and its primary package. Images
 * or videos are exposed only when that package belongs to the UID, holds the
 * full runtime grant without `FLAG_REVOKED_COMPAT`, and has raw AppOp mode
 * `MODE_ALLOWED`. Partial Android 14+ grants expose nothing here.
 */
internal class MediaBrokerHandler<FD : Closeable>(
    private val system: MediaAccessSystem<FD>,
) {
    fun allowedKinds(uid: Int, packageName: String): Set<MediaKind> {
        val packages = system.packagesForUid(uid) ?: return emptySet()
        if (packageName !in packages) return emptySet()
        return MediaKind.entries.filterTo(mutableSetOf()) { kind ->
            hasFullGrant(uid, packageName, kind)
        }
    }

    fun listMedia(request: MediaRequest.ListMedia, onEntry: (MediaEntry) -> Unit) {
        val kinds = allowedKinds(request.uid, request.packageName)
        if (kinds.isEmpty()) return
        system.listVisualMedia(userOf(request.uid), kinds, onEntry)
    }

    fun openMedia(request: MediaRequest.OpenMedia): FD? {
        val packages = system.packagesForUid(request.uid) ?: return null
        if (request.packageName !in packages) return null
        if (!hasFullGrant(request.uid, request.packageName, request.kind)) return null
        return system.openRedactedMedia(userOf(request.uid), request.uid, request.kind, request.id)
    }

    private fun hasFullGrant(uid: Int, packageName: String, kind: MediaKind): Boolean {
        if (!system.isPermissionGranted(uid, kind.permission)) return false
        val flags = system.permissionFlags(packageName, kind.permission, uid) ?: return false
        if (flags and FLAG_REVOKED_COMPAT != 0) return false
        val opMode = system.rawOpMode(kind.opName, uid, packageName) ?: return false
        return opMode == MODE_ALLOWED
    }
}
