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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MediaBrokerProtocolTest {
    @Test
    fun givenValidListRequest_whenParsed_thenReturnsListMedia() {
        assertEquals(
            MediaRequest.ListMedia(uid = 10214, packageName = "com.example.gallery"),
            MediaBrokerProtocol.parseRequest("LIST 10214 com.example.gallery"),
        )
    }

    @Test
    fun givenValidOpenRequest_whenParsed_thenReturnsOpenMedia() {
        assertEquals(
            MediaRequest.OpenMedia(uid = 110214, packageName = "com.example.chat", kind = MediaKind.VIDEO, id = 42L),
            MediaBrokerProtocol.parseRequest("OPEN 110214 com.example.chat V 42"),
        )
    }

    @Test
    fun givenSystemUidOrInvalidArgs_whenParsed_thenReturnsNull() {
        assertNull(MediaBrokerProtocol.parseRequest("LIST 1000 android"))
        assertNull(MediaBrokerProtocol.parseRequest("LIST 101000 com.example.system"))
        assertNull(MediaBrokerProtocol.parseRequest("LIST 10214 ../escape"))
        assertNull(MediaBrokerProtocol.parseRequest("OPEN 10214 com.example.app I 0"))
        assertNull(MediaBrokerProtocol.parseRequest("OPEN 10214 com.example.app X 5"))
        assertNull(MediaBrokerProtocol.parseRequest("OPEN 10214 com.example.app I -3"))
        assertNull(MediaBrokerProtocol.parseRequest("DELETE 10214 com.example.app"))
        assertNull(MediaBrokerProtocol.parseRequest("LIST 10214 com.example.app extra"))
        assertNull(MediaBrokerProtocol.parseRequest("LIST 10214 com.example.app\nOPEN 10214 com.example.app I 1"))
    }

    @Test
    fun givenPrimaryVolumePath_whenNormalized_thenReturnsRelativePath() {
        assertEquals(
            "DCIM/Camera/bb_test_photo.jpg",
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/DCIM/Camera/bb_test_photo.jpg",
                relativePath = "DCIM/Camera/",
                displayName = "bb_test_photo.jpg",
                userId = 0,
            ),
        )
        assertEquals(
            "Download/OPPO 互联/bb_test_video.mp4",
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/10/Download/OPPO 互联/bb_test_video.mp4",
                relativePath = "Download/OPPO 互联/",
                displayName = "bb_test_video.mp4",
                userId = 10,
            ),
        )
    }

    @Test
    fun givenMissingDataColumn_whenNormalized_thenFallsBackToRelativePathAndDisplayName() {
        assertEquals(
            "Pictures/vacation.png",
            MediaBrokerProtocol.normalizeRelativePath(
                data = null,
                relativePath = "Pictures/",
                displayName = "vacation.png",
                userId = 0,
            ),
        )
    }

    @Test
    fun givenUnsafeOrExcludedPaths_whenNormalized_thenReturnsNull() {
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/10/DCIM/other_user.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/Android/data/com.example.other/files/a.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/Android/obb/com.example.game/a.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/Android/media/com.example.chat/a.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/DCIM/../secret.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/emulated/0/DCIM/bad\tname.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
        assertNull(
            MediaBrokerProtocol.normalizeRelativePath(
                data = "/storage/1234-5678/DCIM/sd_photo.jpg",
                relativePath = null,
                displayName = null,
                userId = 0,
            ),
        )
    }

    @Test
    fun givenValidAndInvalidEntries_whenFormatted_thenFormatsOrRejects() {
        assertEquals(
            "MEDIA\tI\t7\t2048\t1700000000\tDCIM/Camera/a.jpg",
            MediaBrokerProtocol.formatMediaLine(MediaEntry(MediaKind.IMAGES, 7L, 2048L, 1700000000L, "DCIM/Camera/a.jpg")),
        )
        assertNull(
            MediaBrokerProtocol.formatMediaLine(MediaEntry(MediaKind.IMAGES, 7L, 2048L, 1700000000L, "DCIM/bad\nline.jpg")),
        )
        assertNull(
            MediaBrokerProtocol.formatMediaLine(MediaEntry(MediaKind.IMAGES, 0L, 2048L, 1700000000L, "DCIM/a.jpg")),
        )
    }

    @Test
    fun givenARequestWithAPath_whenParsed_thenThePathIsDecodedAndChecked() {
        val parse = { path: String -> MediaBrokerProtocol.parseRequest("SHARED 10234 com.example.notes $path") }
        assertEquals(
            MediaRequest.OpenShared(10234, "com.example.notes", "Documents/My Notes/a+b 100%.jpg"),
            parse("Documents/My%20Notes/a%2Bb%20100%25.jpg"),
        )
        assertEquals(
            MediaRequest.Scan(10234, "com.example.notes", "DCIM"),
            MediaBrokerProtocol.parseRequest("SCAN 10234 com.example.notes DCIM"),
        )
        assertNull(parse("DCIM/%2E%2E/a.jpg"))
        assertNull(parse("/data/a.jpg"))
        assertNull(parse("Android/data/com.example/a.jpg"))
        assertNull(parse("a%zz"))
        assertNull(parse("a b"))
    }
}
