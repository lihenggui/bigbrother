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
 * Authorizes the requests of `mediafs`: `LIST` and `OPEN` for `storage=photos`
 * sandboxes, `SHARED` and `SCAN` for the folders the user shared with an app.
 *
 * Each `mediafs` instance is mounted once per UID, so shared-UID packages share
 * a single FUSE view. Images or videos are exposed when the requested package
 * belongs to the UID, the UID holds the full runtime grant, and any package in
 * that UID holds it without `FLAG_REVOKED_COMPAT` and with raw AppOp mode
 * `MODE_ALLOWED`. Partial Android 14+ grants expose nothing here.
 *
 * What is in a shared folder needs none of these permissions: `mediafs` asks
 * only for files in the folders it was started with.
 */
internal class MediaBrokerHandler<FD : Closeable>(
    private val system: MediaAccessSystem<FD>,
) {
    fun allowedKinds(uid: Int, packageName: String): Set<MediaKind> {
        val packages = system.packagesForUid(uid) ?: return emptySet()
        if (packageName !in packages) return emptySet()
        return MediaKind.entries.filterTo(mutableSetOf()) { kind ->
            hasFullGrant(uid, packages, kind)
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
        if (!hasFullGrant(request.uid, packages, request.kind)) return null
        return system.openRedactedMedia(userOf(request.uid), request.uid, request.kind, request.id)
    }

    fun openShared(request: MediaRequest.OpenShared): FD? {
        if (!isInstalled(request)) return null
        return system.openRedactedFile(userOf(request.uid), request.path)
    }

    fun scan(request: MediaRequest.Scan): Boolean {
        if (!isInstalled(request)) return false
        system.scan(userOf(request.uid), request.path)
        return true
    }

    private fun isInstalled(request: MediaRequest) = system.packagesForUid(request.uid)?.contains(request.packageName) == true

    private fun hasFullGrant(uid: Int, packages: List<String>, kind: MediaKind): Boolean {
        if (!system.isPermissionGranted(uid, kind.permission)) return false
        return packages.any { pkg ->
            val flags = system.permissionFlags(pkg, kind.permission, uid) ?: return@any false
            if (flags and FLAG_REVOKED_COMPAT != 0) return@any false
            system.rawOpMode(kind.opName, uid, pkg) == MODE_ALLOWED
        }
    }
}
