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

import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardCounts
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.model.clipboardUse
import li.mercury.bigbrother.core.model.sensorUse
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.dataCategoryOf
import li.mercury.bigbrother.core.ui.topicTier
import li.mercury.bigbrother.core.ui.topicTitle

/**
 * Every record of one kind: of one topic, or of one path for records without
 * one. The app itself, its isolated processes and the system's permission
 * records can each tell of the same kind.
 */
class TopicGroup(
    val topic: String,
    val accesses: List<Access>,
    val category: DataCategory,
) {
    /** What the daemon saw, or else what the system's permission records say, which tell of the same uses again. */
    val observed: List<Access> = accesses.filterNot { it.fromPermissions }.ifEmpty { accesses }

    /** Known from the system's permission records alone. */
    val fromPermissions: Boolean get() = observed.all { it.fromPermissions }

    /** Done only by the app's isolated processes. */
    val fromIsolated: Boolean get() = accesses.all { it.fromIsolated }

    /** What gave the app something, if anything did; writing to the clipboard does not. */
    private val giving: List<Access> = accesses.filter { !it.withheld && it.allowed > 0 && clipboardUse(it.path) != ClipboardUse.WRITE }

    /**
     * How often it was obtained, refused and withheld. What was obtained at
     * first and withheld since counts as obtained: how many times of each
     * is not known.
     */
    internal val tally: AccessTally = AccessCounter().apply {
        for (access in accesses) {
            if (clipboardUse(access.path) == ClipboardUse.WRITE) continue
            add(access.category, access.allowed.toLong(), access.denied.toLong(), access.withheld)
        }
    }.tally()

    /** Which way the clipboard was used, leaving out what was withheld; null for other kinds. */
    val clipboard: ClipboardCounts? = ClipboardCounter().apply {
        for (access in accesses) {
            if (!access.withheld) add(access.category, access.path, access.allowed.toLong(), access.denied.toLong())
        }
    }.counts()

    val obtained: Boolean = tally.obtained > 0L
    val withheld: Boolean = accesses.any { it.withheld || it.lastWithheld != null }

    /** The app only put something on the clipboard, or cleared it. */
    val onlyWritten: Boolean = !obtained && !withheld && tally.refused == 0L && (clipboard?.written ?: 0L) > 0L

    val lastSeen: Long = accesses.maxOf { it.lastSeen }

    /** When the app last got something; null if it did not. */
    val lastObtained: Long? = if (obtained) giving.maxOfOrNull { it.lastObtained ?: it.lastSeen } else null

    val lastWithheld: Long? = accesses.mapNotNull { access -> access.lastWithheld ?: access.lastSeen.takeIf { access.withheld } }.maxOrNull()

    /** The app obtained it at first and has been isolated from it since. */
    val withheldSince: Boolean = lastObtained != null && lastWithheld != null && lastWithheld > lastObtained

    /** Some record was withheld for only a part of the range, which part is not told by its counts. */
    private val partlyWithheld: Boolean = accesses.any { it.lastWithheld != null }

    /**
     * When the app got something, a day or hour of several records counted
     * once. Not known once it was withheld for part of the range.
     */
    val obtainedOn: Occasions
        get() = if (partlyWithheld) Occasions.NONE else named(giving).fold(Occasions.NONE) { on, access -> on + access.allowedOn }

    /** When any record it names was allowed. */
    val allowedOn: Occasions get() = named(accesses).fold(Occasions.NONE) { on, access -> on + access.allowedOn }

    /** When any record it names was refused. */
    val deniedOn: Occasions get() = named(accesses).fold(Occasions.NONE) { on, access -> on + access.deniedOn }

    /**
     * The records its summary names, when it names some: the sensors turned
     * on, or the apps asked about. How often is told of these alone, so that
     * a sensor is not said to be used on a day the app only reached the
     * sensor service.
     */
    private fun named(among: List<Access>): List<Access> {
        val sensors = among.filter { sensorUse(it.path) != null }
        return when {
            sensors.isNotEmpty() -> sensors
            appsAsked(this) > 0 -> among.filter { recordDetail(it.path) is RecordDetail.App }
            else -> among
        }
    }

    /** Each record with its counts. */
    val records: List<SubjectCount> get() = accesses.map { SubjectCount(it.path, it.allowed.toLong(), it.denied.toLong()) }
}

internal val Access.fromPermissions: Boolean get() = category == Category.PERMISSION

/** Records without a topic are of system files and the like, which describe the device. */
internal val TopicGroup.tier: Tier get() = topicTier(topic)

/** Every record that is not a file, by kind, in the order of their categories. */
internal fun groupByTopic(accesses: List<Access>): List<TopicGroup> = accesses
    .filterNot { it.isFile() }
    .groupBy { it.topic ?: it.path }
    .map { (topic, group) -> topicGroup(topic, group) }
    .sortedBy { it.category }

/** The records of one [topic]; null if [accesses] has none. */
internal fun groupOf(topic: String, accesses: List<Access>): TopicGroup? = accesses
    .filter { !it.isFile() && (it.topic ?: it.path) == topic }
    .takeIf { it.isNotEmpty() }
    ?.let { topicGroup(topic, it) }

private fun topicGroup(topic: String, accesses: List<Access>): TopicGroup {
    val first = accesses.first()
    return TopicGroup(topic, accesses, dataCategoryOf(first.topic, first.category))
}

/** The topic of looking for root, among other ways by the apps that need it. */
internal const val ROOT_CHECK = "root_check"

/** The topic of asking about apps that are not installed. */
internal const val APP_PROBE = "app_probe"

/**
 * How many other apps a group's records asked the system about, or 0 when
 * that is not what they are. An app that looks up installed apps may go
 * through hundreds, so they are counted, not listed. Counted only when every
 * record names one; a call that lists them all would make the count too low.
 */
internal fun appsAsked(group: TopicGroup): Int {
    val titled = topicTitle(group.topic) != null
    val details = recordDetails(group.accesses.map { it.path }, titled)
    val apps = details.count { it is RecordDetail.App }
    return when {
        // Every root app looked for is in it; other records there, such
        // as commands run, are listed separately.
        group.topic == ROOT_CHECK || group.topic == APP_PROBE -> apps

        titled && group.accesses.all { recordDetail(it.path) is RecordDetail.App } -> apps

        else -> 0
    }
}
