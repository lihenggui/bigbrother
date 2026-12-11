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

package li.mercury.bigbrother.core.ui

import androidx.annotation.StringRes

/** A readable name for a content URI's collection, if it is a well-known one. */
@StringRes
fun collectionLabel(uri: String): Int? {
    val authority = uri.substringAfter("://").substringBefore('/')
    val path = uri.substringAfter("://").substringAfter('/', "")
    return when {
        authority == "media" && "/images" in "/$path" -> R.string.collection_images
        authority == "media" && "/video" in "/$path" -> R.string.collection_videos
        authority == "media" && "/audio" in "/$path" -> R.string.collection_audio
        authority == "media" && "/downloads" in "/$path" -> R.string.collection_downloads
        authority == "media" -> R.string.collection_files
        "externalstorage" in authority -> R.string.collection_documents
        "downloads" in authority -> R.string.collection_downloads
        else -> null
    }
}
