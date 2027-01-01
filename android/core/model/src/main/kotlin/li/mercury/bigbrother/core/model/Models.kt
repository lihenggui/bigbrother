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

package li.mercury.bigbrother.core.model

/** What kind of information a recorded path exposes. Mirrors the daemon's categories. */
enum class Category(val id: String) {
    /** User files on shared storage. */
    STORAGE("storage"),

    /** Hardware and device identifiers. */
    DEVICE("device"),

    /** System-wide kernel information. */
    SYSTEM("system"),

    /** Another app's or the system's processes. */
    PROCESS("process"),

    /**
     * Collections queried through a system content provider, such as the
     * media library. Identified by content URI rather than file path.
     */
    PROVIDER("provider"),

    /**
     * Addresses on this device and the local network the app contacted.
     * Identified as `net://<address>:<port>`.
     */
    NETWORK("network"),

    /** Programs the app started. Identified as `exec:<command line>`. */
    COMMAND("command"),

    /**
     * Personal data kept by the system: contacts, messages, the call log,
     * the calendar. Identified by the collection's content URI.
     */
    PERSONAL("personal"),

    /**
     * What the app asked system services for: installed apps, the clipboard,
     * the location and so on. Identified as `binder:<interface>/<method>`.
     */
    SERVICE("service"),

    /**
     * Uses of sensitive permissions as the system itself recorded them:
     * camera, microphone, location and so on. Identified as `appop:<name>`.
     */
    PERMISSION("permission"),
    ;

    companion object {
        fun fromId(id: String): Category? = entries.firstOrNull { it.id == id }
    }
}

/** What an app did with a path, decoded from the daemon's mode bits. */
enum class Action {
    READ,
    WRITE,
    READ_WRITE,
    LIST,
    PROBE,
    WATCH,

    /** Listed entries of a content provider without opening them. */
    QUERY,

    /** Tried to reach a network address. */
    CONNECT,

    /** Started a program. */
    EXEC,

    /** Asked a system service for something; what it was given is not known. */
    CALL,

    ;

    companion object {
        private const val MODE_READ = 1
        private const val MODE_WRITE = 2
        private const val MODE_DIR = 4
        private const val MODE_PROBE = 8
        private const val MODE_WATCH = 16
        private const val MODE_VIA_PROVIDER = 32
        private const val MODE_QUERY = 64
        private const val MODE_CONNECT = 128
        private const val MODE_EXEC = 256
        private const val MODE_CALL = 512
        private const val MODE_ISOLATED = 1024

        /** Whether the system opened the file on the app's behalf. */
        fun isViaProvider(mode: Int): Boolean = mode and MODE_VIA_PROVIDER != 0

        /** Whether entries of a content provider were listed. */
        fun isQuery(mode: Int): Boolean = mode and MODE_QUERY != 0

        /**
         * Whether [modes], the modes of several accesses combined, hold
         * provider queries and nothing else, whichever process made them.
         */
        fun onlyQueries(modes: Int): Boolean = modes and MODE_ISOLATED.inv() == MODE_QUERY

        /** Whether one of the app's isolated processes did it, rather than the app itself. */
        fun isFromIsolated(mode: Int): Boolean = mode and MODE_ISOLATED != 0

        /** Whether [modes] includes any read bit. */
        fun hasRead(modes: Int): Boolean = modes and MODE_READ != 0

        /** Whether [modes] includes any write bit. */
        fun hasWrite(modes: Int): Boolean = modes and MODE_WRITE != 0

        /** Whether [modes] includes any storage operation other than a plain read open. */
        fun hasNonReadStorageBits(modes: Int): Boolean = modes and (MODE_WRITE or MODE_DIR or MODE_PROBE or MODE_WATCH) != 0

        /**
         * The single unambiguous action represented by [modes], ignoring process
         * isolation and provider-mediation flags, or null when [modes] combines
         * multiple operations (for example read + write or query + write in one burst).
         */
        fun singleActionOrNull(modes: Int): Action? = when (modes and (MODE_ISOLATED or MODE_VIA_PROVIDER).inv()) {
            MODE_EXEC -> EXEC
            MODE_CALL -> CALL
            MODE_CONNECT -> CONNECT
            MODE_QUERY -> QUERY
            MODE_PROBE -> PROBE
            MODE_WATCH -> WATCH
            MODE_DIR -> LIST
            MODE_WRITE -> WRITE
            MODE_READ -> READ
            else -> null
        }

        fun fromMode(mode: Int): Action = when {
            mode and MODE_EXEC != 0 -> EXEC
            mode and MODE_CALL != 0 -> CALL
            mode and MODE_CONNECT != 0 -> CONNECT
            mode and MODE_QUERY != 0 -> QUERY
            mode and MODE_PROBE != 0 -> PROBE
            mode and MODE_WATCH != 0 -> WATCH
            mode and MODE_DIR != 0 -> LIST
            mode and MODE_WRITE != 0 && mode and MODE_READ != 0 -> READ_WRITE
            mode and MODE_WRITE != 0 -> WRITE
            else -> READ
        }
    }
}

/** One app's activity in the selected time range. */
data class AppSummary(
    val uid: Int,
    /** Empty for isolated processes, which have no package of their own. */
    val packageName: String,
    /** Distinct paths touched, per category. */
    val counts: Map<Category, Int>,
    val lastSeen: Long,
    /**
     * Files on shared storage it opened successfully: what it actually read,
     * as opposed to looked for or was refused.
     */
    val filesRead: Int = 0,
    /** Files on shared storage it found without opening them. */
    val filesFound: Int = 0,
    /**
     * Top-level shared-storage folders of the files it read (of everything it
     * touched, if it read none), most-touched first; a short list.
     */
    val folders: List<String> = emptyList(),
    /** How many top-level folders it touched in total. */
    val folderCount: Int = 0,
    /** Kinds of information it went after besides user files, as topic ids. */
    val topics: List<String> = emptyList(),
    /** Those of [topics] it obtained at least once, rather than was refused or did not find. */
    val obtained: List<String> = emptyList(),
    /**
     * Those of [topics] it asked for while isolated from them, which gave it
     * nothing, and did not obtain at another time.
     */
    val withheld: List<String> = emptyList(),
    /** Files it opened in its isolated storage; not in [filesRead], [filesFound] or [folders]. */
    val filesWithheld: Int = 0,
    /** Collections, as of the media library, whose contents it was given. */
    val collectionsRead: Int = counts[Category.PROVIDER] ?: 0,
    /** Collections that were empty for it, being isolated. */
    val collectionsWithheld: Int = 0,
) {
    /** Android user the app runs as. */
    val userId: Int get() = userIdOf(uid)

    /**
     * An isolated process the daemon could not trace to its app: one it did
     * trace is recorded under the app's own uid.
     */
    val isUnattributedIsolated: Boolean
        get() = isUnattributedIsolated(uid, packageName)

    fun count(category: Category): Int = counts[category] ?: 0
}

/** Isolated processes, with or without an app zygote, have app ids from here up. */
private const val FIRST_ISOLATED_APP_ID = 90_000

private fun isUnattributedIsolated(uid: Int, packageName: String): Boolean = packageName.isEmpty() && appIdOf(uid) >= FIRST_ISOLATED_APP_ID

/** One path an app touched, aggregated over the selected time range. */
data class Access(
    val category: Category,
    val path: String,
    val action: Action,
    /**
     * True when a system content provider opened the file for the app, as
     * opposed to the app opening it directly.
     */
    val viaProvider: Boolean,
    /** For queries: the most entries a single query returned. */
    val items: Int,
    /** Times the system allowed it. */
    val allowed: Int,
    /** Times the system refused it. */
    val denied: Int,
    val lastSeen: Long,
    /**
     * For everything but user files: an id naming what the record reveals
     * (e.g. "mac_address"). Null for user files and provider URIs.
     */
    val topic: String? = null,
    /**
     * Done by one of the app's isolated processes (a sandboxed renderer or
     * the like) rather than by the app itself.
     */
    val fromIsolated: Boolean = false,
    /** When the system allowed it. */
    val allowedOn: Occasions = Occasions.NONE,
    /** When the system refused it. */
    val deniedOn: Occasions = Occasions.NONE,
    /** The app was isolated from this every time, so it got nothing. */
    val withheld: Boolean = false,
    /** When it was last allowed and the app got it, if not at [lastSeen]. */
    val lastObtained: Long? = null,
    /** When the app last got nothing for being isolated from this, if it got something before that. */
    val lastWithheld: Long? = null,
)

/**
 * On which days and in which hours something happened: bit `i` of [days]
 * stands for the `i`-th 24 hours counted back from when the records were
 * read, bit `i` of [hours] for the `i`-th hour, and the highest bit of each
 * for everything older. How often an app does something is told by these,
 * not by how many calls it took, which depends on how the app is written.
 */
data class Occasions(val days: Long, val hours: Long) {
    /** Both together, an occasion of either counted once. */
    operator fun plus(other: Occasions) = Occasions(days or other.days, hours or other.hours)

    /** How many of the last [count] days it happened on. */
    fun daysIn(count: Int): Int = (days and lowBits(count)).countOneBits()

    /** How many of the last [count] hours it happened in. */
    fun hoursIn(count: Int): Int = (hours and lowBits(count)).countOneBits()

    companion object {
        val NONE = Occasions(0, 0)

        private fun lowBits(count: Int): Long = if (count >= Long.SIZE_BITS) -1L else (1L shl count) - 1
    }
}

/**
 * One entry in a path's history: an access, or several within the same
 * second, which are counted together.
 */
data class AccessPeriod(
    val action: Action,
    val viaProvider: Boolean,
    val allowed: Int,
    val denied: Int,
    /** When, as Unix time. */
    val time: Long,
    /** The record it is of, among those whose histories were read together. */
    val subject: String? = null,
    /** The app was isolated from this, so it got nothing. */
    val withheld: Boolean = false,
)

/**
 * One app's activity of one kind within one hour: a line of the timeline.
 * A kind is a [category] and, for everything but user files, a [topic].
 */
data class TimelineEntry(
    /** Start of the hour, as Unix time. */
    val hourStart: Long,
    val uid: Int,
    /** Empty for isolated processes, which have no package of their own. */
    val packageName: String,
    val category: Category,
    /** What the records mean (e.g. "mac_address"); null for user files and provider URIs. */
    val topic: String?,
    /** Distinct paths touched. */
    val paths: Int,
    /** Distinct user files opened successfully; 0 for other categories. */
    val filesRead: Int,
    val allowed: Int,
    val denied: Int,
    /** The daemon's mode bits of every access, combined. */
    val modes: Int,
    /** For provider queries: the most entries a single query returned. */
    val items: Int,
    /** For user files: the top-level folder most of them are in. */
    val folder: String?,
    val firstSeen: Long,
    val lastSeen: Long,
    /**
     * Each record of the entry, for the kinds whose records differ in what
     * they say (the clipboard read or written, which sensor). Empty for the
     * other kinds.
     */
    val subjects: List<SubjectCount> = emptyList(),
    /** The app was isolated from this every time, so it got nothing. */
    val withheld: Boolean = false,
) {
    /** Whether the daemon could not trace this isolated process to an app. */
    val isUnattributedIsolated: Boolean get() = isUnattributedIsolated(uid, packageName)

    /** Whether the only file accesses were listings, probes or watches: nothing was read. */
    val onlyLookedForFiles: Boolean get() = category == Category.STORAGE && filesRead == 0

    /** Whether everything recorded was done through a content provider query. */
    val isQuery: Boolean get() = Action.onlyQueries(modes)

    /** Whether files were opened through a content provider. */
    val viaProvider: Boolean get() = Action.isViaProvider(modes)
}

/** One record and how often it happened: a subject as the daemon stores it, with its counts. */
data class SubjectCount(
    /** What was recorded, e.g. `binder:android.content.IClipboard/getPrimaryClip`. */
    val path: String,
    /** Times the system allowed it. */
    val allowed: Long,
    /** Times the system refused it. */
    val denied: Long,
)

/** A period of time: Unix times, [end] null while it goes on. */
interface TimeSpan {
    val start: Long
    val end: Long?
}

/**
 * One period in which an app had a sensor turned on: from when it turned
 * the sensor on until it turned it off, closed the connection or ended.
 */
data class SensorSession(
    /**
     * The sensor's type as the system names it, such as
     * `android.sensor.accelerometer`; empty if it could not be identified.
     */
    val sensor: String,
    /** Whether the app asked for 200 events a second or more. */
    val highRate: Boolean,
    /**
     * The time between events the app asked for, in nanoseconds; 0 for as
     * fast as the sensor goes. Null for sensors that report on change or
     * once, for which a rate means nothing.
     */
    val periodNs: Long?,
    /** The rate the app asked for; null when [periodNs] is null or 0. */
    val rateHz: Double?,
    /** Unix time. */
    override val start: Long,
    /** Unix time; null while the sensor is still on. */
    override val end: Long?,
) : TimeSpan

/** What an app did with the screen in a [ScreenSession]. */
enum class ScreenSessionKind(val id: String) {
    /** Had a screen capture running (MediaProjection). */
    CAPTURE("capture"),

    /**
     * Had a virtual display of its own. Unless the app also captures the
     * screen, it holds only what the app draws on it.
     */
    DISPLAY("display"),

    /** Read the screen or key presses through an accessibility service. */
    READING("reading"),

    /** Could start a screen capture without the system asking the user. A state, not activity. */
    GRANT("grant"),
    ;

    companion object {
        /** Null for a kind this build does not know. */
        fun fromId(id: String): ScreenSessionKind? = entries.firstOrNull { it.id == id }
    }
}

/** One period in which an app did something with the screen, or could. */
data class ScreenSession(
    val kind: ScreenSessionKind,
    /** Unix time. */
    override val start: Long,
    /** Unix time; null while it goes on. */
    override val end: Long?,
) : TimeSpan

/** Clipboard metadata checks aggregated separately from reads and writes. */
data class ClipboardProbes(
    val hasClip: Long = 0L,
    val hasText: Long = 0L,
    val description: Long = 0L,
    /** Unix time of the latest probe, or null when there were none. */
    val lastSeen: Long? = null,
) {
    val total: Long get() = hasClip + hasText + description
}

/** A page of the timeline, most recent first. */
data class TimelinePage(
    val entries: List<TimelineEntry>,
    /** Where the next, older, page starts; null when there is no more. */
    val nextBefore: Long?,
)

/** How a single-app timeline entry's timestamps and counts were derived. */
enum class TimelineGranularity {
    /** Coalesced from complete per-second observations within one hour. */
    BURST,

    /** Summarized from hourly aggregates (evicted events or dense-hour overflow). */
    HOUR,
}

/** Sparse hourly observation totals across a timeline's frozen range. */
data class TimelineActivityBucket(
    /** Start of the hour, as Unix time. */
    val hourStart: Long,
    val allowed: Long,
    val denied: Long,
)

/**
 * One chronological entry of a single app's activity, either a coalesced
 * per-second burst or an hourly summary.
 */
data class AppTimelineEntry(
    /** Deterministic opaque identity from the daemon, unique across the timeline. */
    val id: String,
    val granularity: TimelineGranularity,
    /** Start of the summarization hour for [TimelineGranularity.HOUR] entries. */
    val hourStart: Long?,
    val firstSeen: Long,
    val lastSeen: Long,
    val category: Category,
    /** What the records mean (e.g. "clipboard"); null for user files and provider URIs. */
    val topic: String?,
    /** Distinct paths touched in this entry. */
    val paths: Long,
    /** Distinct user files opened successfully; 0 for other categories. */
    val filesRead: Long,
    val allowed: Long,
    val denied: Long,
    /** The daemon's mode bits of every access, combined (includes `MODE_ISOLATED`). */
    val modes: Int,
    /** Most entries a single provider query returned; null when not attributable. */
    val items: Long?,
    /** Primary top-level directory for user files, or null for files at the volume root. */
    val folder: String?,
    /** Up to 3 top-level shared-storage folders for user files, most-touched first. */
    val folders: List<String> = emptyList(),
    /** Total distinct top-level shared-storage folders touched by this entry. */
    val folderCount: Int = 0,
    /** Representative path for files, provider URIs and topicless records. */
    val samplePath: String?,
    /**
     * Bounded records of the entry: up to 64 sorted entries for clipboard and
     * sensors, or up to 12 preview items for detail-bearing topics and shared
     * storage (where opened files precede looked-for paths, so the first
     * `min(filesRead, subjects.size)` entries were opened). Check
     * [subjectsTruncated] before treating the list as exhaustive.
     */
    val subjects: List<SubjectCount> = emptyList(),
    /** True when the daemon truncated [subjects] to its per-entry cap. */
    val subjectsTruncated: Boolean = false,
    /** The app was isolated from this every time, so it got nothing. */
    val withheld: Boolean = false,
) {
    /** Done by one of the app's isolated processes rather than by the app itself. */
    val fromIsolated: Boolean get() = Action.isFromIsolated(modes)

    /** Whether the only file accesses were listings, probes or watches: nothing was read. */
    val onlyLookedForFiles: Boolean get() = category == Category.STORAGE && filesRead == 0L

    /** Whether everything recorded was done through a content provider query. */
    val isQuery: Boolean get() = Action.onlyQueries(modes)

    /** Whether files were opened through a content provider. */
    val viaProvider: Boolean get() = Action.isViaProvider(modes)
}

/** Half-open `[since, until)` time window in Unix seconds for scoping a timeline query. */
data class TimeWindow(
    val since: Long,
    val until: Long,
) {
    init {
        require(since >= 0L && until > since) { "Invalid time window: [$since, $until)" }
    }
}

/** A page of one app's chronological timeline, most recent first. */
data class AppTimelinePage(
    /** Inclusive start of the frozen range, as Unix time. */
    val since: Long,
    /** Exclusive end of the frozen range, as Unix time. */
    val until: Long,
    val entries: List<AppTimelineEntry>,
    /** Opaque continuation token for the next, older, page; null when there is no more. */
    val nextCursor: String?,
    /** True when a mid-hour cursor no longer matches its hour; callers should reload from page 1. */
    val staleCursor: Boolean = false,
    /** Sparse hourly counts across `[since, until)` when requested. */
    val activity: List<TimelineActivityBucket>? = null,
)

/** A path that matched a search, with the app that touched it. */
data class PathMatch(
    val uid: Int,
    val packageName: String,
    val access: Access,
)

/** Why a running daemon is not writing new records. */
enum class RecordingPause {
    /** Device free space dropped below the daemon's reserve. */
    LOW_STORAGE,

    /** The telemetry budget could not be reclaimed (e.g. a pinned WAL). */
    STORAGE_BUSY,
}

/** What the daemon is doing. */
data class RecorderStatus(
    /** Whether it is running and writing records. */
    val recording: Boolean,
    /**
     * Ids of the kinds of activity it cannot record on this device (e.g.
     * "network"). Nothing recorded of such a kind means nothing was looked
     * for, not that nothing happened.
     */
    val unavailable: List<String> = emptyList(),
    /** Why recording is currently paused while the daemon runs, if it is. */
    val pause: RecordingPause? = null,
)

/** Selectable time ranges. */
enum class TimeRange(val hours: Int) {
    HOUR(1),
    DAY(24),
    WEEK(24 * 7),

    /** No limit. */
    ALL(0),
    ;

    companion object {
        /** The range of [hours], or the default range for a value it does not know. */
        fun fromHours(hours: Int): TimeRange = entries.firstOrNull { it.hours == hours } ?: DAY
    }
}
