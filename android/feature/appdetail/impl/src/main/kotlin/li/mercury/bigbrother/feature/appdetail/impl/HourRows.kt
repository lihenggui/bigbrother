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

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.compose.runtime.Immutable
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardCounts
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.dataCategoryOf
import li.mercury.bigbrother.core.ui.topicTier

/** What a row of the timeline is about: everything of one kind an app did in an hour is one row. */
internal sealed interface TimelineKind {
    val id: String

    data object Files : TimelineKind {
        override val id: String get() = "files"
    }

    data object Media : TimelineKind {
        override val id: String get() = "media"
    }

    /** One kind of data; [topic] is the path for records without a topic, and null when that is not known either. */
    data class Topic(val topic: String?, val category: DataCategory) : TimelineKind {
        override val id: String get() = "topic:${topic ?: category.name}"
    }
}

internal fun kindOf(entry: AppTimelineEntry): TimelineKind = when (entry.category) {
    Category.STORAGE -> TimelineKind.Files
    Category.PROVIDER -> TimelineKind.Media
    else -> TimelineKind.Topic(entry.topic ?: entry.samplePath, dataCategoryOf(entry.topic, entry.category))
}

/**
 * How many files there were: [count] of them, or if not [exact], at least
 * that many. An entry names a few of its files and counts the rest, so
 * whether those of two entries are the same is not always known.
 */
@Immutable
internal data class FileTotal(val count: Long = 0, val exact: Boolean = true) {
    val any: Boolean get() = count > 0L
}

/** The files of a row. */
@Immutable
internal data class TimelineFiles(
    val opened: List<SubjectCount> = emptyList(),
    /** Opened in the app's isolated storage. */
    val withheld: List<SubjectCount> = emptyList(),
    /** Listed, probed or watched without being opened, or refused. */
    val lookedFor: List<SubjectCount> = emptyList(),
    val openedTotal: FileTotal = FileTotal(),
    val withheldTotal: FileTotal = FileTotal(),
    val lookedForTotal: FileTotal = FileTotal(),
    /** Top-level folders, those of the most recent entries first. */
    val folders: List<String> = emptyList(),
    val folderCount: Int = 0,
    /** The folder that holds all of it, as its full path, if one does. */
    val location: String? = null,
    /** Whether some of it shows in the file browser only with every access listed. */
    val needsAllAccess: Boolean = false,
    val hasWrite: Boolean = false,
) {
    val named: Boolean get() = opened.isNotEmpty() || withheld.isNotEmpty() || lookedFor.isNotEmpty()
}

/** Everything of one [kind] an app did in an hour, whoever recorded it. */
@Immutable
internal data class TimelineRow(
    /** Unique in the timeline, and the same however many entries of the hour are loaded. */
    val id: String,
    val kind: TimelineKind,
    val firstSeen: Long,
    val lastSeen: Long,
    val tally: AccessTally,
    /** Which way the clipboard was used, leaving out what was withheld. */
    val clipboard: ClipboardCounts? = null,
    /** The records of a topic that say more than its name, each once, leaving out what was withheld. */
    val records: List<SubjectCount> = emptyList(),
    /** Media collections, as their URIs, leaving out what was withheld. */
    val collections: List<String> = emptyList(),
    val files: TimelineFiles? = null,
    /** Commands alone, which when refused did not run. */
    val onlyCommands: Boolean = false,
    /** A file or collection of the row, for the page it opens. */
    val samplePath: String? = null,
) {
    val tier: Tier
        get() = when (kind) {
            is TimelineKind.Topic -> kind.topic?.let(::topicTier) ?: Tier.DEVICE

            TimelineKind.Media -> Tier.PERSONAL

            // Finding out which files there are tells about the device, not what is in them.
            TimelineKind.Files -> if (onlyLookedForFiles) Tier.ENVIRONMENT else Tier.PERSONAL
        }

    private val onlyLookedForFiles: Boolean
        get() = files != null && !files.openedTotal.any && !files.withheldTotal.any && (tally.obtained > 0L || tally.withheld > 0L)
}

/** The rows of one hour, to which its entries are added as pages load, most recent first. */
internal class HourRows(private val hourKey: String) {
    private val builders = LinkedHashMap<String, RowBuilder>()

    fun add(entries: List<AppTimelineEntry>) {
        for (entry in entries) {
            val kind = kindOf(entry)
            builders.getOrPut(kind.id) { RowBuilder("$hourKey:${kind.id}", kind) }.add(entry)
        }
    }

    /**
     * Personal data first, then what tracks, most recent first in each: an
     * older page adds rows after those of the same tier. The device's
     * fingerprint and environment, which most apps ask for as they start,
     * are one row.
     */
    fun items(): List<AppTimelineItem> {
        val byTier = builders.values.map { it.build() }.groupBy { it.tier }
        val shown = byTier[Tier.PERSONAL].orEmpty() + byTier[Tier.TRACKING].orEmpty()
        val folded = byTier[Tier.ENVIRONMENT].orEmpty() + byTier[Tier.DEVICE].orEmpty()
        val count = shown.size + if (folded.isEmpty()) 0 else 1
        return buildList(count) {
            shown.forEachIndexed { index, row -> add(AppTimelineItem.Entry(row, index, count)) }
            if (folded.isNotEmpty()) add(AppTimelineItem.DeviceFacts("$hourKey:device", folded, count - 1, count))
        }
    }
}

/** Sums up the entries of one kind in one hour. */
private class RowBuilder(private val id: String, private val kind: TimelineKind) {
    private var firstSeen = Long.MAX_VALUE
    private var lastSeen = Long.MIN_VALUE
    private val counter = AccessCounter()
    private val clipboard = ClipboardCounter()
    private val records = MergedSubjects()
    private val collections = LinkedHashSet<String>()
    private val files = if (kind == TimelineKind.Files) FilesBuilder() else null
    private var onlyCommands = true
    private var samplePath: String? = null
    private var sampleOpened = false
    private var built: TimelineRow? = null

    fun add(entry: AppTimelineEntry) {
        built = null
        firstSeen = minOf(firstSeen, entry.firstSeen)
        lastSeen = maxOf(lastSeen, entry.lastSeen)
        counter.add(entry.category, entry.allowed, entry.denied, entry.withheld)
        onlyCommands = onlyCommands && Action.singleActionOrNull(entry.modes) == Action.EXEC
        if (samplePath == null || (!sampleOpened && entry.filesRead > 0L)) {
            samplePath = entry.samplePath ?: samplePath
            sampleOpened = entry.filesRead > 0L
        }
        when (kind) {
            TimelineKind.Files -> files?.add(entry)

            TimelineKind.Media -> if (!entry.withheld) entry.samplePath?.let(collections::add)

            is TimelineKind.Topic -> if (!entry.withheld) {
                records.add(entry.subjects)
                for (record in entry.subjects) clipboard.add(entry.category, record.path, record.allowed, record.denied)
            }
        }
    }

    fun build(): TimelineRow = built ?: TimelineRow(
        id = id,
        kind = kind,
        firstSeen = firstSeen,
        lastSeen = lastSeen,
        tally = counter.tally(),
        clipboard = clipboard.counts(),
        records = records.list(),
        collections = collections.toList(),
        files = files?.build(),
        onlyCommands = onlyCommands,
        samplePath = samplePath,
    ).also { built = it }
}

private class FilesBuilder {
    private val opened = MergedSubjects()
    private val withheld = MergedSubjects()
    private val lookedFor = MergedSubjects()
    private val openedTotal = TotalBuilder()
    private val withheldTotal = TotalBuilder()
    private val lookedForTotal = TotalBuilder()
    private val folders = LinkedHashSet<String>()
    private var foldersInOneEntry = 0
    private val locations = HashSet<String?>()
    private var needsAllAccess = false
    private var hasWrite = false

    fun add(entry: AppTimelineEntry) {
        // The opened files are named before the others.
        val openedNamed = entry.filesRead.coerceAtMost(entry.subjects.size.toLong()).toInt()
        val openedFiles = entry.subjects.subList(0, openedNamed)
        if (entry.withheld) {
            withheld.add(openedFiles)
            withheldTotal.add(entry.filesRead, openedNamed)
        } else {
            opened.add(openedFiles)
            openedTotal.add(entry.filesRead, openedNamed)
            hasWrite = hasWrite || (entry.filesRead > 0L && Action.hasWrite(entry.modes))
        }
        lookedFor.add(entry.subjects.subList(openedNamed, entry.subjects.size))
        lookedForTotal.add(entry.paths - entry.filesRead, entry.subjects.size - openedNamed)
        val named = entry.folders.ifEmpty { listOfNotNull(entry.folder) }
        folders += named
        foldersInOneEntry = maxOf(foldersInOneEntry, entry.folderCount)
        locations += coveringFolder(entry)
        needsAllAccess = needsAllAccess || prefersAllFiles(entry)
    }

    fun build(): TimelineFiles {
        val openedFiles = opened.list()
        val withheldFiles = withheld.list()
        val others = lookedFor.list().filterNot { it.path in opened || it.path in withheld }
        return TimelineFiles(
            opened = openedFiles,
            withheld = withheldFiles,
            lookedFor = others,
            openedTotal = openedTotal.build(openedFiles.size),
            withheldTotal = withheldTotal.build(withheldFiles.size),
            lookedForTotal = lookedForTotal.build(others.size),
            folders = folders.toList(),
            folderCount = maxOf(foldersInOneEntry, folders.size),
            location = locations.singleOrNull(),
            needsAllAccess = needsAllAccess,
            hasWrite = hasWrite,
        )
    }
}

/** Counts the files of entries of which each names only some. */
private class TotalBuilder {
    private var entries = 0
    private var mostUnnamed = 0L

    fun add(total: Long, named: Int) {
        if (total <= 0L) return
        entries++
        // One that names all of its files is counted by their names, as another entry may have them too.
        if (total > named) mostUnnamed = maxOf(mostUnnamed, total)
    }

    /** [named]: how many different files the entries name together. */
    fun build(named: Int) = FileTotal(maxOf(mostUnnamed, named.toLong()), exact = mostUnnamed == 0L || entries == 1)
}

/** Records with their counts, each path once, in the order they came. */
private class MergedSubjects {
    private val byPath = LinkedHashMap<String, SubjectCount>()

    fun add(subjects: List<SubjectCount>) {
        for (subject in subjects) {
            byPath.merge(subject.path, subject) { a, b -> SubjectCount(a.path, a.allowed + b.allowed, a.denied + b.denied) }
        }
    }

    operator fun contains(path: String): Boolean = path in byPath

    fun list(): List<SubjectCount> = byPath.values.toList()
}
