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
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import java.io.Closeable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaBrokerHandlerTest {
    private class FakeFd(val label: String) : Closeable {
        override fun close() = Unit
    }

    private class FakeMediaSystem : MediaAccessSystem<FakeFd> {
        val packagesByUid = mutableMapOf<Int, List<String>>()
        val grantedPermissions = mutableSetOf<Pair<Int, String>>()
        val permissionFlagsMap = mutableMapOf<Triple<Int, String, String>, Int>()
        val rawOpModes = mutableMapOf<Triple<Int, String, String>, Int>()
        val catalog = mutableListOf<MediaEntry>()
        val deniedOpenIds = mutableSetOf<Pair<MediaKind, Long>>()
        var listCalls = 0
        var openCalls = 0
        val scanned = mutableListOf<String>()

        fun grantFull(uid: Int, pkg: String, kind: MediaKind) {
            val current = packagesByUid[uid].orEmpty()
            if (pkg !in current) packagesByUid[uid] = current + pkg
            grantedPermissions += uid to kind.permission
            permissionFlagsMap[Triple(uid, pkg, kind.permission)] = 0
            rawOpModes[Triple(uid, pkg, kind.opName)] = MODE_ALLOWED
        }

        override fun packagesForUid(uid: Int): List<String>? = packagesByUid[uid]

        override fun isPermissionGranted(uid: Int, permission: String): Boolean = (uid to permission) in grantedPermissions

        override fun permissionFlags(packageName: String, permission: String, uid: Int): Int? = permissionFlagsMap[Triple(uid, packageName, permission)]

        override fun rawOpMode(opName: String, uid: Int, packageName: String): Int? = rawOpModes[Triple(uid, packageName, opName)]

        override fun listVisualMedia(userId: Int, kinds: Set<MediaKind>, onEntry: (MediaEntry) -> Unit) {
            listCalls++
            for (entry in catalog) {
                if (entry.kind in kinds) onEntry(entry)
            }
        }

        override fun openRedactedMedia(userId: Int, uid: Int, kind: MediaKind, id: Long): FakeFd? {
            openCalls++
            if ((kind to id) in deniedOpenIds) return null
            return FakeFd("$userId:$uid:${kind.code}:$id")
        }

        override fun openRedactedFile(userId: Int, path: String): FakeFd? = FakeFd("$userId:$path")

        override fun scan(userId: Int, path: String) {
            scanned += "$userId:$path"
        }
    }

    private val photo = MediaEntry(MediaKind.IMAGES, 1L, 2018L, 1700000001L, "DCIM/Camera/photo.jpg")
    private val video = MediaEntry(MediaKind.VIDEO, 2L, 91738L, 1700000002L, "Download/OPPO 互联/video.mp4")

    private fun collectList(handler: MediaBrokerHandler<FakeFd>, uid: Int, pkg: String): List<MediaEntry> {
        val out = mutableListOf<MediaEntry>()
        handler.listMedia(MediaRequest.ListMedia(uid, pkg), out::add)
        return out
    }

    @Test
    fun givenFullImagesAndVideoGrants_whenListingAndOpening_thenStreamsAndOpensBothKinds() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo, video)
            grantFull(10214, "com.example.gallery", MediaKind.IMAGES)
            grantFull(10214, "com.example.gallery", MediaKind.VIDEO)
        }
        val handler = MediaBrokerHandler(system)

        assertEquals(listOf(photo, video), collectList(handler, 10214, "com.example.gallery"))
        assertEquals("0:10214:I:1", handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.IMAGES, 1L))?.label)
        assertEquals("0:10214:V:2", handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.VIDEO, 2L))?.label)
        assertEquals(1, system.listCalls)
        assertEquals(2, system.openCalls)
    }

    @Test
    fun givenImagesOnlyGrant_whenListingAndOpening_thenExposesOnlyImagesAndDeniesVideo() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo, video)
            grantFull(10214, "com.example.gallery", MediaKind.IMAGES)
        }
        val handler = MediaBrokerHandler(system)

        assertEquals(listOf(photo), collectList(handler, 10214, "com.example.gallery"))
        assertNotNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.IMAGES, 1L)))
        assertNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.VIDEO, 2L)))
        assertEquals(1, system.openCalls)
    }

    @Test
    fun givenRevokedCompatFlag_whenListingOrOpening_thenExposesNothing() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo, video)
            grantFull(10214, "com.example.gallery", MediaKind.IMAGES)
            permissionFlagsMap[Triple(10214, "com.example.gallery", MediaKind.IMAGES.permission)] = FLAG_REVOKED_COMPAT
        }
        val handler = MediaBrokerHandler(system)

        assertTrue(collectList(handler, 10214, "com.example.gallery").isEmpty())
        assertNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.IMAGES, 1L)))
        assertEquals(0, system.listCalls)
        assertEquals(0, system.openCalls)
    }

    @Test
    fun givenIgnoredAppOp_whenListingOrOpening_thenExposesNothing() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo, video)
            grantFull(10214, "com.example.gallery", MediaKind.IMAGES)
            rawOpModes[Triple(10214, "com.example.gallery", MediaKind.IMAGES.opName)] = MODE_IGNORED
        }
        val handler = MediaBrokerHandler(system)

        assertTrue(collectList(handler, 10214, "com.example.gallery").isEmpty())
        assertNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.IMAGES, 1L)))
        assertEquals(0, system.listCalls)
        assertEquals(0, system.openCalls)
    }

    @Test
    fun givenMismatchedPackageForUid_whenListingOrOpening_thenDeniesAccess() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo)
            grantFull(10214, "com.example.real", MediaKind.IMAGES)
        }
        val handler = MediaBrokerHandler(system)

        assertTrue(collectList(handler, 10214, "com.example.impostor").isEmpty())
        assertNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.impostor", MediaKind.IMAGES, 1L)))
        assertEquals(0, system.listCalls)
        assertEquals(0, system.openCalls)
    }

    @Test
    fun givenSharedUidSiblingsWithDifferentOpModes_whenEvaluated_thenAuthorizesOrderIndependently() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo)
            grantFull(10214, "com.example.primary", MediaKind.IMAGES)
            packagesByUid[10214] = listOf("com.example.primary", "com.example.sibling")
            permissionFlagsMap[Triple(10214, "com.example.sibling", MediaKind.IMAGES.permission)] = 0
            rawOpModes[Triple(10214, "com.example.sibling", MediaKind.IMAGES.opName)] = MODE_IGNORED
        }
        val handler = MediaBrokerHandler(system)

        // Both siblings share one UID and one FUSE mount; access does not depend on which package was isolated first.
        assertEquals(listOf(photo), collectList(handler, 10214, "com.example.primary"))
        assertEquals(listOf(photo), collectList(handler, 10214, "com.example.sibling"))
        assertNotNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.sibling", MediaKind.IMAGES, 1L)))
        assertTrue(collectList(handler, 10214, "com.example.impostor").isEmpty())

        // Revoking the remaining sibling's op closes access for the whole UID.
        system.rawOpModes[Triple(10214, "com.example.primary", MediaKind.IMAGES.opName)] = MODE_IGNORED
        assertTrue(collectList(handler, 10214, "com.example.primary").isEmpty())
        assertTrue(collectList(handler, 10214, "com.example.sibling").isEmpty())
    }

    @Test
    fun givenMultiUserUid_whenOpening_thenPassesDerivedUserId() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo)
            grantFull(1010214, "com.example.work", MediaKind.IMAGES)
        }
        val handler = MediaBrokerHandler(system)

        assertEquals(
            "10:1010214:I:1",
            handler.openMedia(MediaRequest.OpenMedia(1010214, "com.example.work", MediaKind.IMAGES, 1L))?.label,
        )
    }

    @Test
    fun givenProviderDeniesUriOrRedaction_whenOpening_thenFailsClosed() {
        val system = FakeMediaSystem().apply {
            catalog += listOf(photo)
            grantFull(10214, "com.example.gallery", MediaKind.IMAGES)
            deniedOpenIds += MediaKind.IMAGES to 1L
        }
        val handler = MediaBrokerHandler(system)

        assertNull(handler.openMedia(MediaRequest.OpenMedia(10214, "com.example.gallery", MediaKind.IMAGES, 1L)))
        assertEquals(1, system.openCalls)
    }

    @Test
    fun givenAFileInASharedFolder_whenOpenedOrScanned_thenNeedsNoMediaPermissionButTheRightPackage() {
        val system = FakeMediaSystem()
        val handler = MediaBrokerHandler(system)
        system.packagesByUid[1010234] = listOf("com.example.notes")
        val path = "Documents/Notes/a.jpg"

        assertEquals("10:$path", handler.openShared(MediaRequest.OpenShared(1010234, "com.example.notes", path))?.label)
        assertTrue(handler.scan(MediaRequest.Scan(1010234, "com.example.notes", path)))
        assertEquals(listOf("10:$path"), system.scanned)

        assertNull(handler.openShared(MediaRequest.OpenShared(1010234, "com.example.other", path)))
        assertFalse(handler.scan(MediaRequest.Scan(10999, "com.example.notes", path)))
        assertEquals(1, system.scanned.size)
    }
}
