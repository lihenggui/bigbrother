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

import java.io.Closeable
import java.net.URLDecoder

internal enum class MediaKind(
    val code: Char,
    val permission: String,
    val opName: String,
) {
    IMAGES('I', "android.permission.READ_MEDIA_IMAGES", "android:read_media_images"),
    VIDEO('V', "android.permission.READ_MEDIA_VIDEO", "android:read_media_video"),
    ;

    companion object {
        fun fromCode(text: String): MediaKind? = when (text) {
            "I" -> IMAGES
            "V" -> VIDEO
            else -> null
        }
    }
}

internal data class MediaEntry(
    val kind: MediaKind,
    val id: Long,
    val size: Long,
    val mtimeSec: Long,
    val relativePath: String,
)

internal sealed interface MediaRequest {
    val uid: Int
    val packageName: String

    data class ListMedia(override val uid: Int, override val packageName: String) : MediaRequest

    data class OpenMedia(
        override val uid: Int,
        override val packageName: String,
        val kind: MediaKind,
        val id: Long,
    ) : MediaRequest

    /** The photo or video at [path] in a folder shared with the app, to read without its location. */
    data class OpenShared(override val uid: Int, override val packageName: String, val path: String) : MediaRequest

    /** Have the media library take up what is at [path] now, or that nothing is. */
    data class Scan(override val uid: Int, override val packageName: String, val path: String) : MediaRequest
}

internal interface MediaAccessSystem<FD : Closeable> {
    fun packagesForUid(uid: Int): List<String>?
    fun isPermissionGranted(uid: Int, permission: String): Boolean
    fun permissionFlags(packageName: String, permission: String, uid: Int): Int?
    fun rawOpMode(opName: String, uid: Int, packageName: String): Int?

    /**
     * Stream authorized visual media entries for [userId] without materializing the full
     * library in the helper's bounded heap. Throws if a cursor is truncated or fails mid-read.
     */
    fun listVisualMedia(userId: Int, kinds: Set<MediaKind>, onEntry: (MediaEntry) -> Unit)
    fun openRedactedMedia(userId: Int, uid: Int, kind: MediaKind, id: Long): FD?

    /** The file at [path] in the storage of [userId], read-only and without its location. */
    fun openRedactedFile(userId: Int, path: String): FD?
    fun scan(userId: Int, path: String)
}

internal object MediaBrokerProtocol {
    const val SOCKET_ENV = "BB_MEDIA_BROKER_SOCKET"

    /** Room for the longest path, with every byte of it written as `%XX`. */
    const val MAX_REQUEST_BYTES = 3 * 4096 + 512
    private const val FIRST_APPLICATION_UID = 10_000

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val EXCLUDED_ANDROID_DIRS = setOf("data", "obb", "media")

    fun parseRequest(line: String): MediaRequest? {
        if (line.isEmpty() || line.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) return null
        if ('\n' in line || '\r' in line || '\u0000' in line) return null
        val parts = line.split(' ')
        return when (parts.firstOrNull()) {
            "LIST" -> parseList(parts)
            "OPEN" -> parseOpen(parts)
            "SHARED" -> parseWithPath(parts, MediaRequest::OpenShared)
            "SCAN" -> parseWithPath(parts, MediaRequest::Scan)
            else -> null
        }
    }

    private fun parseList(parts: List<String>): MediaRequest.ListMedia? {
        if (parts.size != 3) return null
        val uid = parseAppUid(parts[1]) ?: return null
        val pkg = parsePackageName(parts[2]) ?: return null
        return MediaRequest.ListMedia(uid, pkg)
    }

    private fun parseOpen(parts: List<String>): MediaRequest.OpenMedia? {
        if (parts.size != 5) return null
        val uid = parseAppUid(parts[1]) ?: return null
        val pkg = parsePackageName(parts[2]) ?: return null
        val kind = MediaKind.fromCode(parts[3]) ?: return null
        val id = parts[4].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return MediaRequest.OpenMedia(uid, pkg, kind, id)
    }

    private fun parseWithPath(parts: List<String>, request: (Int, String, String) -> MediaRequest): MediaRequest? {
        if (parts.size != 4) return null
        val uid = parseAppUid(parts[1]) ?: return null
        val pkg = parsePackageName(parts[2]) ?: return null
        val path = try {
            validateRelativePath(URLDecoder.decode(parts[3], "UTF-8"))
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        return request(uid, pkg, path)
    }

    private fun parseAppUid(text: String): Int? {
        val uid = text.toIntOrNull() ?: return null
        return uid.takeIf { it >= FIRST_APPLICATION_UID && uidInUser(it, 0) >= FIRST_APPLICATION_UID }
    }

    private fun parsePackageName(text: String): String? = text.takeIf { it.length <= 256 && PACKAGE_NAME_REGEX.matches(it) }

    /**
     * Resolve a MediaStore row to a clean relative path under `/storage/emulated/<userId>/`,
     * rejecting traversal, control characters, and `Android/{data,obb,media}` subtrees.
     */
    fun normalizeRelativePath(
        data: String?,
        relativePath: String?,
        displayName: String?,
        userId: Int,
    ): String? {
        val prefix = "/storage/emulated/$userId/"
        val raw = when {
            data != null && data.startsWith(prefix) -> data.removePrefix(prefix)

            data != null && data.isNotEmpty() -> return null

            !displayName.isNullOrEmpty() -> {
                val rel = relativePath.orEmpty().trim('/')
                if (rel.isEmpty()) displayName else "$rel/$displayName"
            }

            else -> return null
        }
        return validateRelativePath(raw)
    }

    internal fun validateRelativePath(raw: String): String? {
        if (raw.isEmpty() || raw.startsWith('/') || raw.endsWith('/')) return null
        if (raw.any { it == '\u0000' || it == '\t' || it == '\n' || it == '\r' }) return null
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.size >= 2 && segments[0] == "Android" && segments[1] in EXCLUDED_ANDROID_DIRS) {
            return null
        }
        return segments.joinToString("/")
    }

    fun formatMediaLine(entry: MediaEntry): String? {
        val clean = validateRelativePath(entry.relativePath) ?: return null
        if (entry.id <= 0L || entry.size < 0L || entry.mtimeSec < 0L) return null
        return "MEDIA\t${entry.kind.code}\t${entry.id}\t${entry.size}\t${entry.mtimeSec}\t$clean"
    }
}
