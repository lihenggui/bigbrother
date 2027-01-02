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

package li.mercury.bigbrother.core.data.bbd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.ScreenSessionKind

@Serializable
private data class RawBbdAppSummary(
    val uid: Int,
    @SerialName("pkg") val packageName: String,
    @SerialName("last_ts") val lastSeen: Long,
    @SerialName("files_read") val filesRead: Int,
    @SerialName("files_found") val filesFound: Int = 0,
    val folders: List<String> = emptyList(),
    @SerialName("folder_count") val folderCount: Int = 0,
    val topics: List<String> = emptyList(),
    val obtained: List<String>? = null,
    val withheld: List<String> = emptyList(),
    @SerialName("files_withheld") val filesWithheld: Int = 0,
    @SerialName("collections_read") val collectionsRead: Int? = null,
    @SerialName("collections_withheld") val collectionsWithheld: Int = 0,
)

@Serializable
private data class RawBbdAccess(
    val mode: Int,
    val path: String,
    val items: Int = 0,
    @SerialName("ok") val allowed: Int,
    @SerialName("fail") val denied: Int,
    @SerialName("last_ts") val lastSeen: Long,
    val topic: String? = null,
    @SerialName("ok_days") val okDays: Long = 0L,
    @SerialName("ok_hours") val okHours: Long = 0L,
    @SerialName("fail_days") val failDays: Long = 0L,
    @SerialName("fail_hours") val failHours: Long = 0L,
    val withheld: Boolean = false,
    @SerialName("obtained_ts") val lastObtained: Long? = null,
    @SerialName("withheld_ts") val lastWithheld: Long? = null,
)

@Serializable
private data class RawBbdPathMatch(
    val uid: Int,
    @SerialName("pkg") val packageName: String,
)

@Serializable
private data class RawBbdAccessPeriod(
    val mode: Int,
    @SerialName("ok") val allowed: Int,
    @SerialName("fail") val denied: Int,
    @SerialName("ts") val time: Long,
    @SerialName("path") val subject: String? = null,
    val withheld: Boolean = false,
)

@Serializable
private data class RawBbdSensorSession(
    val sensor: String = "",
    @SerialName("high_rate") val highRate: Boolean = false,
    @SerialName("period_ns") val periodNs: Long? = null,
    @SerialName("rate_hz") val rateHz: Double? = null,
    @SerialName("start_ts") val start: Long,
    @SerialName("end_ts") val end: Long? = null,
)

@Serializable
private data class RawBbdScreenSession(
    @SerialName("start_ts") val start: Long,
    @SerialName("end_ts") val end: Long? = null,
)

@Serializable
private data class RawBbdClipboardProbes(
    @SerialName("has_clip") val hasClip: Long = 0L,
    @SerialName("has_text") val hasText: Long = 0L,
    val description: Long = 0L,
    @SerialName("last_ts") val lastSeen: Long? = null,
)

@Serializable
private data class RawBbdTimelinePage(
    val entries: List<JsonObject>,
    @SerialName("next_before") val nextBefore: Long? = null,
)

@Serializable
private data class RawBbdTimelineEntry(
    @SerialName("hour_ts") val hourStart: Long,
    val uid: Int,
    @SerialName("pkg") val packageName: String,
    val topic: String? = null,
    val paths: Int,
    @SerialName("files_read") val filesRead: Int,
    @SerialName("ok") val allowed: Int,
    @SerialName("fail") val denied: Int,
    val modes: Int,
    val items: Int = 0,
    val folder: String? = null,
    @SerialName("first_ts") val firstSeen: Long,
    @SerialName("last_ts") val lastSeen: Long,
    val subjects: List<RawBbdSubjectCount> = emptyList(),
    val withheld: Boolean = false,
)

@Serializable
private data class RawBbdSubjectCount(
    val path: String,
    @SerialName("ok") val allowed: Long,
    @SerialName("fail") val denied: Long,
)

@Serializable
private data class RawBbdRecorderStatus(
    @SerialName("daemon_running") val daemonRunning: Boolean,
    val meta: Map<String, JsonElement> = emptyMap(),
    @SerialName("recording_pause") val recordingPause: String? = null,
)

internal fun parseBbdAppSummaries(raw: String): List<BbdAppSummary> = parseJsonArray(raw).map { element ->
    val obj = element.requireObject()
    val decoded = bbdJson.decodeFromJsonElement<RawBbdAppSummary>(obj)
    val counts = Category.entries.associateWith { (obj[it.id] as? JsonPrimitive)?.intOrNull ?: 0 }
    BbdAppSummary(
        uid = decoded.uid,
        packageName = decoded.packageName,
        counts = counts,
        lastSeen = decoded.lastSeen,
        filesRead = decoded.filesRead,
        filesFound = decoded.filesFound,
        folders = decoded.folders,
        folderCount = decoded.folderCount,
        topics = decoded.topics,
        // A module older than the app, until it is updated, does not tell what
        // was obtained: everything it went after is ranked as if it was.
        obtained = decoded.obtained ?: decoded.topics,
        withheld = decoded.withheld,
        filesWithheld = decoded.filesWithheld,
        collectionsRead = decoded.collectionsRead ?: counts.getValue(Category.PROVIDER),
        collectionsWithheld = decoded.collectionsWithheld,
    )
}

internal fun parseBbdAccesses(raw: String): List<BbdAccess> = parseJsonArray(raw).mapNotNull { it.requireObject().toBbdAccess() }

internal fun parseBbdPathMatches(raw: String): List<BbdPathMatch> = parseJsonArray(raw).mapNotNull { element ->
    val obj = element.requireObject()
    val access = obj.toBbdAccess() ?: return@mapNotNull null
    val meta = bbdJson.decodeFromJsonElement<RawBbdPathMatch>(obj)
    BbdPathMatch(uid = meta.uid, packageName = meta.packageName, access = access)
}

/** Skip a category this build does not know before reading the rest of the row. */
private fun JsonObject.toBbdAccess(): BbdAccess? {
    val category = Category.fromId(requireString("cat")) ?: return null
    val decoded = bbdJson.decodeFromJsonElement<RawBbdAccess>(this)
    return BbdAccess(
        category = category,
        mode = decoded.mode,
        path = decoded.path,
        items = decoded.items,
        allowed = decoded.allowed,
        denied = decoded.denied,
        lastSeen = decoded.lastSeen,
        topic = decoded.topic?.ifEmpty { null },
        // Absent from a module older than the app until it is updated.
        allowedOn = Occasions(days = decoded.okDays, hours = decoded.okHours),
        deniedOn = Occasions(days = decoded.failDays, hours = decoded.failHours),
        withheld = decoded.withheld,
        lastObtained = decoded.lastObtained,
        lastWithheld = decoded.lastWithheld,
    )
}

internal fun parseBbdAccessPeriods(raw: String): List<BbdAccessPeriod> = bbdJson.decodeFromString<List<RawBbdAccessPeriod>>(raw).map { decoded ->
    BbdAccessPeriod(
        mode = decoded.mode,
        allowed = decoded.allowed,
        denied = decoded.denied,
        time = decoded.time,
        subject = decoded.subject?.ifEmpty { null },
        withheld = decoded.withheld,
    )
}

internal fun parseBbdSensorSessions(raw: String): List<BbdSensorSession> = bbdJson.decodeFromString<List<RawBbdSensorSession>>(raw).map { decoded ->
    BbdSensorSession(
        sensor = decoded.sensor,
        highRate = decoded.highRate,
        periodNs = decoded.periodNs,
        rateHz = decoded.rateHz,
        start = decoded.start,
        end = decoded.end,
    )
}

/** Skip a kind this build does not know. */
internal fun parseBbdScreenSessions(raw: String): List<BbdScreenSession> = parseJsonArray(raw).mapNotNull { element ->
    val obj = element.requireObject()
    val kind = ScreenSessionKind.fromId(obj.requireString("kind")) ?: return@mapNotNull null
    val decoded = bbdJson.decodeFromJsonElement<RawBbdScreenSession>(obj)
    BbdScreenSession(kind = kind, start = decoded.start, end = decoded.end)
}

internal fun parseBbdClipboardProbes(raw: String): BbdClipboardProbes {
    val decoded = bbdJson.decodeFromString<RawBbdClipboardProbes>(raw)
    return BbdClipboardProbes(
        hasClip = decoded.hasClip,
        hasText = decoded.hasText,
        description = decoded.description,
        lastSeen = decoded.lastSeen,
    )
}

internal fun parseBbdTimelinePage(raw: String): BbdTimelinePage {
    val decoded = bbdJson.decodeFromString<RawBbdTimelinePage>(raw)
    return BbdTimelinePage(
        entries = decoded.entries.mapNotNull { it.toBbdTimelineEntry() },
        nextBefore = decoded.nextBefore,
    )
}

private fun JsonObject.toBbdTimelineEntry(): BbdTimelineEntry? {
    val category = Category.fromId(requireString("cat")) ?: return null
    val decoded = bbdJson.decodeFromJsonElement<RawBbdTimelineEntry>(this)
    return BbdTimelineEntry(
        hourStart = decoded.hourStart,
        uid = decoded.uid,
        packageName = decoded.packageName,
        category = category,
        topic = decoded.topic?.ifEmpty { null },
        paths = decoded.paths,
        filesRead = decoded.filesRead,
        allowed = decoded.allowed,
        denied = decoded.denied,
        modes = decoded.modes,
        items = decoded.items,
        folder = decoded.folder?.ifEmpty { null },
        firstSeen = decoded.firstSeen,
        lastSeen = decoded.lastSeen,
        subjects = decoded.subjects.map { BbdSubjectCount(path = it.path, allowed = it.allowed, denied = it.denied) },
        withheld = decoded.withheld,
    )
}

internal fun parseBbdRecorderStatus(raw: String): BbdRecorderStatus {
    val decoded = bbdJson.decodeFromString<RawBbdRecorderStatus>(raw)
    return BbdRecorderStatus(
        daemonRunning = decoded.daemonRunning,
        coverage = decoded.meta.entries
            .filter { it.key.startsWith(COVERAGE_PREFIX) }
            .associate { it.key.removePrefix(COVERAGE_PREFIX) to ((it.value as? JsonPrimitive)?.longOrNull ?: 0L) },
        recordingPause = decoded.recordingPause?.ifEmpty { null },
    )
}

private const val COVERAGE_PREFIX = "coverage_"
