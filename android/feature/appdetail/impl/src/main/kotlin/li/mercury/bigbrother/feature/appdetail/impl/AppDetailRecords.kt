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

import androidx.annotation.StringRes
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.ClipboardProbes
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.sandboxItemOf
import li.mercury.bigbrother.core.ui.R as UiR

/** The parts of the page, by how what the app asked for ended. */
internal enum class Section(@StringRes val title: Int) {
    OBTAINED(R.string.section_obtained),
    WITHHELD(R.string.section_withheld),
    NOT_OBTAINED(UiR.string.not_obtained),
    OTHER(R.string.section_other),
}

/** Kinds of data that are told together, in one row that opens to them. */
internal enum class KindsGroup(@StringRes val title: Int, val category: DataCategory) {
    TRACKING(UiR.string.kinds_tracking, DataCategory.DEVICE_IDS),
    DEVICE(UiR.string.kinds_device, DataCategory.DEVICE_PROFILE),
}

/** One kind of data an app asked for. */
internal sealed interface RecordKind {
    val key: String
    val category: DataCategory
    val obtained: Boolean
    val withheld: Boolean

    /** The isolation item that keeps it from an app. */
    val sandboxItem: SandboxItem?

    data class Files(val summary: FilesSummary) : RecordKind {
        override val key: String get() = "files"
        override val category: DataCategory get() = DataCategory.FILES
        override val obtained: Boolean get() = summary.obtained
        override val withheld: Boolean get() = summary.withheld
        override val sandboxItem: SandboxItem get() = SandboxItem.STORAGE
    }

    data class Topic(val group: TopicGroup) : RecordKind {
        override val key: String get() = group.topic
        override val category: DataCategory get() = group.category
        override val obtained: Boolean get() = group.obtained
        override val withheld: Boolean get() = group.withheld
        override val sandboxItem: SandboxItem? get() = sandboxItemOf(group.topic)
    }
}

/** Whether [app], though isolated, is let have this kind of data. */
internal fun RecordKind.leftOpenTo(app: SandboxedApp): Boolean = sandboxItem?.let { !app.modeOf(it).isOn } == true

/** One row of the page, in order. */
internal sealed interface Item {
    val key: String

    data class Header(@StringRes val title: Int) : Item {
        override val key: String get() = "header:$title"
    }

    /** A [kind] in a [section], or in the open [group] of [Section.OTHER]. */
    data class Kind(val section: Section, val kind: RecordKind, val index: Int, val count: Int, val group: KindsGroup? = null) : Item {
        override val key: String get() = "kind:$section:${kind.key}"
    }

    data class Group(val group: KindsGroup, val kinds: List<RecordKind>, val expanded: Boolean, val index: Int, val count: Int) : Item {
        override val key: String get() = "group:$group"
    }

    /** Standalone clipboard metadata probe summary when the app has no other clipboard record. */
    data class ClipboardProbe(val probes: ClipboardProbes, val index: Int, val count: Int) : Item {
        override val key: String get() = "clipboard-probes"
    }

    /** Leads to the page of every record. */
    data object AllRecords : Item {
        override val key: String get() = "all-records"
    }

    data class Info(val label: Int, val value: String, val index: Int, val count: Int) : Item {
        override val key: String get() = "info:$label"
    }

    data object Launch : Item {
        override val key: String get() = "launch"
    }
}

/** What an app did in the range shown, each kind of data once for each way it ended. */
internal class AppDetailRecords(
    private val sections: Map<Section, List<RecordKind>>,
    private val groups: Map<KindsGroup, List<RecordKind>>,
    val clipboardProbes: ClipboardProbes = ClipboardProbes(),
) {
    private val hasAccessRecords: Boolean get() = sections.isNotEmpty() || groups.isNotEmpty()

    /** The single section whose clipboard row includes [clipboardProbes], or null when standalone. */
    val clipboardProbeSection: Section? = if (clipboardProbes.total > 0L) {
        Section.entries.firstOrNull { section ->
            sections[section].orEmpty().any { it is RecordKind.Topic && it.group.topic == CLIPBOARD_TOPIC }
        }
    } else {
        null
    }

    private val standaloneClipboardProbes: Boolean get() = clipboardProbes.total > 0L && clipboardProbeSection == null

    val empty: Boolean get() = !hasAccessRecords && !standaloneClipboardProbes

    /** The rows, with those of the [expanded] groups. */
    fun items(expanded: Set<KindsGroup>): List<Item> = buildList {
        for (section in Section.entries) {
            val kinds = sections[section].orEmpty()
            val groups = if (section == Section.OTHER) groups else emptyMap()
            val probeRow = section == Section.OTHER && standaloneClipboardProbes
            val count = kinds.size + (if (probeRow) 1 else 0) + groups.entries.sumOf { (group, members) -> 1 + if (group in expanded) members.size else 0 }
            if (count == 0) continue
            add(Item.Header(section.title))
            var index = 0
            for (kind in kinds) add(Item.Kind(section, kind, index++, count))
            if (probeRow) add(Item.ClipboardProbe(clipboardProbes, index++, count))
            for ((group, members) in groups) {
                add(Item.Group(group, members, group in expanded, index++, count))
                if (group in expanded) for (kind in members) add(Item.Kind(section, kind, index++, count, group))
            }
        }
        if (hasAccessRecords) add(Item.AllRecords)
    }

    /** Where the kinds of the [category] named start, and the group to open for it; null when there are none. */
    fun focusOn(category: String): Focus? {
        val shown = Section.entries.firstNotNullOfOrNull { section ->
            sections[section]?.firstOrNull { it.category.name == category }?.let { Focus(Item.Kind(section, it, 0, 0).key, null) }
        }
        return shown ?: groups.firstNotNullOfOrNull { (group, kinds) ->
            kinds.firstOrNull { it.category.name == category }?.let { Focus(Item.Kind(Section.OTHER, it, 0, 0, group).key, group) }
        }
    }
}

/** The row to start the page at, by [Item.key], and the group it is in. */
internal data class Focus(val key: String, val group: KindsGroup?)

/** Arranges every one of [accesses] into rows, by how what the app asked for ended. */
internal fun summarizeAccesses(
    accesses: List<Access>,
    clipboardProbes: ClipboardProbes = ClipboardProbes(),
): AppDetailRecords {
    val sections = mutableMapOf<Section, MutableList<RecordKind>>()
    val groups = sortedMapOf<KindsGroup, MutableList<RecordKind>>()
    val kinds = listOfNotNull(filesSummary(accesses)?.let(RecordKind::Files)) + groupByTopic(accesses).map(RecordKind::Topic)
    for (kind in kinds) {
        if (kind.withheld) sections.getOrPut(Section.WITHHELD, ::mutableListOf) += kind
        if (kind.withheld && !kind.obtained) continue
        val group = groupOf(kind)
        if (group != null) {
            groups.getOrPut(group, ::mutableListOf) += kind
        } else {
            val section = when {
                kind.obtained -> Section.OBTAINED
                kind is RecordKind.Topic && kind.group.onlyWritten -> Section.OTHER
                else -> Section.NOT_OBTAINED
            }
            sections.getOrPut(section, ::mutableListOf) += kind
        }
    }
    return AppDetailRecords(sections, groups, clipboardProbes)
}

internal const val CLIPBOARD_TOPIC = "clipboard"

/** The group [kind] is told in, unless it is personal data, which has a row of its own. */
private fun groupOf(kind: RecordKind): KindsGroup? = when (kind) {
    // Finding out which files there are tells about the device, not what is in them.
    is RecordKind.Files -> if (!kind.obtained && !kind.summary.refused) KindsGroup.DEVICE else null

    is RecordKind.Topic -> when (kind.group.tier) {
        Tier.PERSONAL -> null
        Tier.TRACKING -> KindsGroup.TRACKING
        Tier.ENVIRONMENT, Tier.DEVICE -> KindsGroup.DEVICE
    }
}
