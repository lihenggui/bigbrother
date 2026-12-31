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

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.IOException
import java.lang.reflect.InvocationTargetException

private const val MEDIA_AUTHORITY = "media"
private const val GET_REDACTED_MEDIA_URI = "get_redacted_media_uri"
private const val SCAN_FILE = "scan_file"
private val FILES: Uri by lazy { MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) }

internal class IncompleteCursorException : IOException("media cursor ended before expected row count")

/**
 * Streams primary-volume MediaStore rows and opens read-only, location-redacted
 * file descriptors through `IContentProvider` for [MediaBrokerHandler].
 */
@SuppressLint("PrivateApi")
internal class FrameworkMediaClient(
    private val providerClient: FrameworkSettingsClient = FrameworkSettingsClient,
) : MediaAccessSystem<ParcelFileDescriptor> {
    private val mediaMethods by lazy { MediaProviderMethods() }
    private val cache = ProviderHolderCache(
        acquire = { userId ->
            val token = providerClient.newToken()
            val holder = checkNotNull(providerClient.acquire(MEDIA_AUTHORITY, userId, token)) { "no media provider" }
            token to holder
        },
        isAlive = { holder -> providerClient.binder(holder).isBinderAlive },
        release = { userId, token -> providerClient.release(MEDIA_AUTHORITY, userId, token) },
    )

    override fun packagesForUid(uid: Int): List<String>? = Framework.permissions?.packagesOrNull(uid)

    override fun isPermissionGranted(uid: Int, permission: String): Boolean {
        val perms = Framework.permissions ?: return false
        return try {
            perms.isGranted(uid, permission)
        } catch (_: Throwable) {
            // Fail closed if PermissionManager is temporarily unreachable.
            false
        }
    }

    override fun permissionFlags(packageName: String, permission: String, uid: Int): Int? {
        val perms = Framework.permissions ?: return null
        return try {
            perms.flags(packageName, permission, uid)
        } catch (_: Throwable) {
            // Fail closed if permission flags cannot be read.
            null
        }
    }

    override fun rawOpMode(opName: String, uid: Int, packageName: String): Int? {
        val op = Framework.resolve(opName) ?: return null
        return Framework.rawOperationMode(op.code, uid, packageName)
    }

    override fun listVisualMedia(userId: Int, kinds: Set<MediaKind>, onEntry: (MediaEntry) -> Unit) {
        for (kind in kinds) {
            var emitted = 0
            withProviderRetry(userId, canRetry = { emitted == 0 }) { holder ->
                queryKind(holder, userId, kind) { entry ->
                    emitted++
                    onEntry(entry)
                }
            }
        }
    }

    override fun openRedactedMedia(userId: Int, uid: Int, kind: MediaKind, id: Long): ParcelFileDescriptor? {
        val itemUri = ContentUris.withAppendedId(collectionUri(kind), id)
        return withProviderRetry(userId, canRetry = { true }) { holder ->
            val provider = providerClient.providerInterface(holder)
            val attribution = providerClient.callerAttribution()
            val allowed = mediaMethods.checkUriPermission.call(
                provider,
                attribution,
                itemUri,
                uid,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ) as Int
            if (allowed != PackageManager.PERMISSION_GRANTED) null else openRedacted(holder, itemUri)
        }
    }

    override fun openRedactedFile(userId: Int, path: String): ParcelFileDescriptor? {
        val absolute = "/storage/emulated/$userId/$path"
        return withProviderRetry(userId, canRetry = { true }) { holder ->
            val id = findFile(holder, absolute) ?: run {
                // Files made by path alone are not in the library until a scan.
                scanFile(holder, absolute)
                findFile(holder, absolute)
            }
            id?.let { openRedacted(holder, ContentUris.withAppendedId(FILES, it)) }
        }
    }

    override fun scan(userId: Int, path: String) {
        withProviderRetry(userId, canRetry = { true }) { holder -> scanFile(holder, "/storage/emulated/$userId/$path") }
    }

    private fun openRedacted(holder: Any, itemUri: Uri): ParcelFileDescriptor? {
        val extras = Bundle(1).apply { putParcelable("uri", itemUri) }
        val result = providerClient.callBundle(holder, MEDIA_AUTHORITY, GET_REDACTED_MEDIA_URI, null, extras)

        @Suppress("DEPRECATION")
        val redactedUri = result?.getParcelable<Uri>("uri") ?: return null
        val provider = providerClient.providerInterface(holder)
        return mediaMethods.openFile.call(provider, providerClient.callerAttribution(), redactedUri, "r", null) as ParcelFileDescriptor?
    }

    private fun scanFile(holder: Any, absolute: String) {
        providerClient.callBundle(holder, MEDIA_AUTHORITY, SCAN_FILE, absolute, Bundle())
    }

    /** The row of the file at [absolute], whatever the case of its name: the storage does not tell either. */
    private fun findFile(holder: Any, absolute: String): Long? = findFile(holder, "${MediaStore.MediaColumns.DATA}=?", absolute)
        ?: findFile(holder, "${MediaStore.MediaColumns.DATA}=? COLLATE NOCASE", absolute)

    private fun findFile(holder: Any, selection: String, absolute: String): Long? {
        val args = Bundle(4).apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(absolute))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        return providerClient.query(holder, FILES, arrayOf(MediaStore.MediaColumns._ID), args).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }

    fun releaseAll() = cache.releaseAll()

    private fun queryKind(holder: Any, userId: Int, kind: MediaKind, onEntry: (MediaEntry) -> Unit) {
        val columns = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val args = Bundle(1).apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.IS_PENDING}=0 AND ${MediaStore.MediaColumns.IS_TRASHED}=0",
            )
        }
        providerClient.query(holder, collectionUri(kind), columns, args).use { cursor ->
            val expected = cursor.count
            var visited = 0
            while (cursor.moveToNext()) {
                visited++
                val id = cursor.getLong(0)
                val size = cursor.getLong(4)
                val mtime = cursor.getLong(5)
                if (id <= 0L || size < 0L || mtime < 0L) continue
                val rel = MediaBrokerProtocol.normalizeRelativePath(
                    data = cursor.getString(1),
                    relativePath = cursor.getString(2),
                    displayName = cursor.getString(3),
                    userId = userId,
                ) ?: continue
                onEntry(MediaEntry(kind, id, size, mtime, rel))
            }
            // BulkCursorToCursorAdaptor swallows RemoteException in onMove() and returns false.
            if (visited < expected) throw IncompleteCursorException()
        }
    }

    private fun <T> withProviderRetry(userId: Int, canRetry: () -> Boolean, action: (Any) -> T): T {
        val first = cache.get(userId)
        try {
            return action(first)
        } catch (e: Throwable) {
            if (!isRecoverableProviderFailure(e)) throw e
            cache.invalidate(userId, first)
            if (!canRetry()) throw e
            val retry = cache.get(userId)
            return action(retry)
        }
    }

    private fun isRecoverableProviderFailure(error: Throwable): Boolean {
        if (error is IncompleteCursorException) return true
        var current: Throwable? = error
        while (current != null) {
            if (current is DeadObjectException) return true
            current = (current as? InvocationTargetException)?.targetException ?: current.cause
        }
        return false
    }

    private fun collectionUri(kind: MediaKind): Uri = when (kind) {
        MediaKind.IMAGES -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    private class MediaProviderMethods {
        private val providerType = Class.forName("android.content.IContentProvider")
        private val cancelType = Class.forName("android.os.ICancellationSignal")
        val checkUriPermission = providerType.getMethod(
            "checkUriPermission",
            AttributionSource::class.java,
            Uri::class.java,
            INT,
            INT,
        )
        val openFile = providerType.getMethod(
            "openFile",
            AttributionSource::class.java,
            Uri::class.java,
            STRING,
            cancelType,
        )
    }
}
