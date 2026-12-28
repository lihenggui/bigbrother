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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.TimelineGranularity

private const val HOUR_SECONDS = 3600L
private const val MAX_MODE_BITS = 0xFFFFL
private const val MAX_SUBJECTS = 64

/** Matches `bbd`'s `MAX_VALID_TS` (9999-12-31T23:59:59Z) so Instant and ms conversions never overflow. */
private const val MAX_VALID_TS = 253_402_300_799L

private val timelineJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

@Serializable
private data class RawAppTimelinePage(
    val since: Long,
    val until: Long,
    val entries: List<RawTimelineEntry>,
    @SerialName("next_cursor") val nextCursor: String? = null,
    @SerialName("stale_cursor") val staleCursor: Boolean = false,
    val activity: List<RawActivityBucket>? = null,
)

@Serializable
private data class RawTimelineEntry(
    val id: String,
    val granularity: String,
    @SerialName("hour_ts") val hourStart: Long? = null,
    @SerialName("first_ts") val firstSeen: Long,
    @SerialName("last_ts") val lastSeen: Long,
    @SerialName("cat") val categoryId: String,
    val topic: String? = null,
    val paths: Long,
    @SerialName("files_read") val filesRead: Long,
    @SerialName("ok") val allowed: Long,
    @SerialName("fail") val denied: Long,
    val modes: Long,
    val items: Long? = null,
    val folder: String? = null,
    val folders: List<String> = emptyList(),
    @SerialName("folder_count") val folderCount: Int = 0,
    @SerialName("sample_path") val samplePath: String? = null,
    val subjects: List<RawSubjectCount> = emptyList(),
    @SerialName("subjects_truncated") val subjectsTruncated: Boolean = false,
    val withheld: Boolean = false,
)

@Serializable
private data class RawActivityBucket(
    @SerialName("hour_ts") val hourStart: Long,
    @SerialName("ok") val allowed: Long,
    @SerialName("fail") val denied: Long,
)

@Serializable
private data class RawSubjectCount(
    val path: String,
    @SerialName("ok") val allowed: Long,
    @SerialName("fail") val denied: Long,
)

internal fun parseAppTimelinePage(
    raw: String,
    expectedLimit: Int? = null,
    expectActivity: Boolean? = null,
): BbdAppTimelinePage {
    val decoded = timelineJson.decodeFromString<RawAppTimelinePage>(raw)
    if (decoded.since < 0L || decoded.until <= decoded.since || decoded.until > MAX_VALID_TS) {
        throw SerializationException("invalid timeline bounds")
    }
    val nextCursor = decoded.nextCursor?.ifEmpty { throw SerializationException("empty next_cursor") }
    validatePageEnvelope(decoded.entries.size, nextCursor, decoded.staleCursor, expectedLimit)
    val validatedActivity = validateActivity(decoded.activity, decoded.since, decoded.until, expectActivity)
    val entries = validateEntries(decoded.entries, decoded.since, decoded.until, validatedActivity)
    return BbdAppTimelinePage(
        since = decoded.since,
        until = decoded.until,
        entries = entries,
        nextCursor = nextCursor,
        staleCursor = decoded.staleCursor,
        activity = validatedActivity,
    )
}

private fun validatePageEnvelope(
    rawEntryCount: Int,
    nextCursor: String?,
    staleCursor: Boolean,
    expectedLimit: Int?,
) {
    if (staleCursor && (rawEntryCount != 0 || nextCursor != null)) {
        throw SerializationException("stale cursor page must be empty without next_cursor")
    }
    if (rawEntryCount == 0 && nextCursor != null) {
        throw SerializationException("empty page must not carry next_cursor")
    }
    if (expectedLimit != null && rawEntryCount > expectedLimit) {
        throw SerializationException("entries exceed requested limit")
    }
}

private fun validateActivity(
    rawActivity: List<RawActivityBucket>?,
    since: Long,
    until: Long,
    expectActivity: Boolean?,
): List<BbdTimelineActivityBucket>? {
    if (rawActivity == null) {
        if (expectActivity == true) throw SerializationException("requested activity missing")
        return null
    }
    if (expectActivity == false) throw SerializationException("unexpected activity array")
    val minHour = (since / HOUR_SECONDS) * HOUR_SECONDS
    val maxHour = ((until - 1L) / HOUR_SECONDS) * HOUR_SECONDS
    var prevHour = -1L
    return rawActivity.map { bucket ->
        if (bucket.hourStart < 0L || bucket.allowed < 0L || bucket.denied < 0L) {
            throw SerializationException("negative activity value")
        }
        if (bucket.hourStart % HOUR_SECONDS != 0L) throw SerializationException("unaligned activity hour")
        if (bucket.hourStart < minHour || bucket.hourStart > maxHour) throw SerializationException("activity bucket out of range")
        if (bucket.hourStart <= prevHour) throw SerializationException("duplicate or unsorted activity bucket")
        if (bucket.allowed == 0L && bucket.denied == 0L) throw SerializationException("empty activity bucket")
        prevHour = bucket.hourStart
        BbdTimelineActivityBucket(bucket.hourStart, bucket.allowed, bucket.denied)
    }
}

private fun validateEntries(
    rawEntries: List<RawTimelineEntry>,
    since: Long,
    until: Long,
    activity: List<BbdTimelineActivityBucket>?,
): List<BbdAppTimelineEntry> {
    val entries = ArrayList<BbdAppTimelineEntry>(rawEntries.size)
    val seenIds = HashSet<String>(rawEntries.size)
    var prevLastSeen = Long.MAX_VALUE
    for (raw in rawEntries) {
        val entry = raw.toValidatedEntry(since, until) ?: continue
        if (!seenIds.add(entry.id)) throw SerializationException("duplicate entry id")
        if (entry.lastSeen > prevLastSeen) throw SerializationException("entries not ordered newest-first")
        prevLastSeen = entry.lastSeen
        entries.add(entry)
    }
    if (activity != null) reconcileActivityWithPage(entries, activity)
    return entries
}

private fun reconcileActivityWithPage(
    entries: List<BbdAppTimelineEntry>,
    activity: List<BbdTimelineActivityBucket>,
) {
    val byHour = activity.associateBy { it.hourStart }
    val usedOk = HashMap<Long, Long>()
    val usedFail = HashMap<Long, Long>()
    for (entry in entries) {
        val hour = entry.hourStart ?: ((entry.firstSeen / HOUR_SECONDS) * HOUR_SECONDS)
        val bucket = byHour[hour] ?: throw SerializationException("activity missing bucket for entry hour")
        val prevOk = usedOk[hour] ?: 0L
        val prevFail = usedFail[hour] ?: 0L
        if (entry.allowed > bucket.allowed - prevOk || entry.denied > bucket.denied - prevFail) {
            throw SerializationException("activity bucket smaller than page entries")
        }
        usedOk[hour] = prevOk + entry.allowed
        usedFail[hour] = prevFail + entry.denied
    }
}

private fun RawTimelineEntry.toValidatedEntry(since: Long, until: Long): BbdAppTimelineEntry? {
    val category = Category.fromId(categoryId) ?: return null
    val entryId = id.ifEmpty { throw SerializationException("empty entry id") }
    val gran = when (granularity) {
        "burst" -> TimelineGranularity.BURST
        "hour" -> TimelineGranularity.HOUR
        else -> throw SerializationException("unknown granularity")
    }
    validateEntryTiming(gran, hourStart, firstSeen, lastSeen, since, until)
    validateEntryCounts(category, paths, filesRead, allowed, denied)
    if (modes !in 0L..MAX_MODE_BITS) throw SerializationException("invalid mode bitmask")
    if (items != null && items <= 0L) throw SerializationException("non-positive items")
    val validatedFolders = validateEntryFolders(category, folders, folderCount)
    val validatedSubjects = subjects.map { sub ->
        if (sub.allowed < 0L || sub.denied < 0L) throw SerializationException("negative subject count")
        BbdSubjectCount(sub.path, sub.allowed, sub.denied)
    }
    validateEntrySubjects(validatedSubjects, subjectsTruncated, paths, allowed, denied)
    val resolvedFolder = folder?.ifEmpty { null } ?: validatedFolders.firstOrNull()
    val resolvedFolderCount = when {
        folderCount > 0 -> folderCount
        validatedFolders.isNotEmpty() -> validatedFolders.size
        resolvedFolder != null -> 1
        else -> 0
    }
    return BbdAppTimelineEntry(
        id = entryId,
        granularity = gran,
        hourStart = hourStart,
        firstSeen = firstSeen,
        lastSeen = lastSeen,
        category = category,
        topic = topic?.ifEmpty { null },
        paths = paths,
        filesRead = filesRead,
        allowed = allowed,
        denied = denied,
        modes = modes.toInt(),
        items = items,
        folder = resolvedFolder,
        folders = validatedFolders.ifEmpty { listOfNotNull(resolvedFolder) },
        folderCount = resolvedFolderCount,
        samplePath = samplePath?.ifEmpty { null },
        subjects = validatedSubjects,
        subjectsTruncated = subjectsTruncated,
        withheld = withheld,
    )
}

private fun validateEntryTiming(
    granularity: TimelineGranularity,
    hourStart: Long?,
    firstSeen: Long,
    lastSeen: Long,
    since: Long,
    until: Long,
) {
    if (firstSeen < 0L || lastSeen < firstSeen) throw SerializationException("reversed timestamps")
    if (firstSeen < since || lastSeen >= until) throw SerializationException("entry outside timeline bounds")
    when (granularity) {
        TimelineGranularity.BURST -> {
            if (hourStart != null) throw SerializationException("burst entry must not have hour_ts")
            if (firstSeen / HOUR_SECONDS != lastSeen / HOUR_SECONDS) throw SerializationException("burst crosses hour boundary")
        }

        TimelineGranularity.HOUR -> {
            if (hourStart == null || hourStart < 0L) throw SerializationException("hour entry missing hour_ts")
            if (hourStart % HOUR_SECONDS != 0L) throw SerializationException("unaligned hour_ts")
            if (firstSeen < hourStart || lastSeen >= hourStart + HOUR_SECONDS) {
                throw SerializationException("hour entry timestamps outside hour_ts")
            }
        }
    }
}

private fun validateEntryCounts(
    category: Category,
    paths: Long,
    filesRead: Long,
    allowed: Long,
    denied: Long,
) {
    if (paths <= 0L || filesRead < 0L || allowed < 0L || denied < 0L) {
        throw SerializationException("invalid entry counts")
    }
    if (filesRead > paths) throw SerializationException("files_read exceeds paths")
    if (filesRead > allowed) throw SerializationException("files_read exceeds allowed observations")
    if (category != Category.STORAGE && filesRead != 0L) throw SerializationException("non-storage entry has files_read")
    if (allowed == 0L && denied == 0L) throw SerializationException("entry has zero observations")
    if (allowed < paths && paths - allowed > denied) {
        throw SerializationException("paths exceeds total observations")
    }
}

private fun validateEntryFolders(
    category: Category,
    folders: List<String>,
    folderCount: Int,
): List<String> {
    if (folderCount < 0) throw SerializationException("negative folder_count")
    if (category != Category.STORAGE && (folders.isNotEmpty() || folderCount > 0)) {
        throw SerializationException("non-storage entry has folders")
    }
    if (folders.any { it.isEmpty() }) throw SerializationException("empty folder name")
    if (folders.isNotEmpty() && folderCount > 0 && folderCount < folders.size) {
        throw SerializationException("folder_count smaller than folders list")
    }
    return folders
}

private fun validateEntrySubjects(
    subjects: List<BbdSubjectCount>,
    subjectsTruncated: Boolean,
    paths: Long,
    allowed: Long,
    denied: Long,
) {
    if (subjects.size > MAX_SUBJECTS) throw SerializationException("subjects exceed cap")
    if (subjects.size.toLong() > paths) throw SerializationException("subjects exceed paths")
    if (subjectsTruncated && (subjects.isEmpty() || paths <= subjects.size.toLong())) {
        throw SerializationException("invalid subjects_truncated flag")
    }
    if (subjects.isEmpty()) return

    val seenPaths = HashSet<String>(subjects.size)
    var sumAllowed = 0L
    var sumDenied = 0L
    for (sub in subjects) {
        if (!seenPaths.add(sub.path)) throw SerializationException("duplicate subject path")
        if (sub.allowed == 0L && sub.denied == 0L) throw SerializationException("subject has zero observations")
        if (sub.allowed > allowed - sumAllowed || sub.denied > denied - sumDenied) {
            throw SerializationException("subject counts exceed parent entry")
        }
        sumAllowed += sub.allowed
        sumDenied += sub.denied
    }
    if (subjectsTruncated) {
        val omitted = paths - subjects.size.toLong()
        val remainingAllowed = allowed - sumAllowed
        val remainingDenied = denied - sumDenied
        if (remainingAllowed < omitted && omitted - remainingAllowed > remainingDenied) {
            throw SerializationException("truncated subjects leave insufficient observations for omitted paths")
        }
    } else if (subjects.size.toLong() != paths || sumAllowed != allowed || sumDenied != denied) {
        throw SerializationException("non-truncated subjects do not match parent entry totals")
    }
}
