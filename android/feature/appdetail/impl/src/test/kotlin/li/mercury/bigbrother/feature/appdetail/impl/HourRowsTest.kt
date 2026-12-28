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

import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardCounts
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.model.TimelineGranularity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HourRowsTest {
    private fun items(vararg entries: AppTimelineEntry) = HourRows("hour").apply { add(entries.toList()) }.items()

    private fun row(vararg entries: AppTimelineEntry): TimelineRow = assertIs<AppTimelineItem.Entry>(items(*entries).single()).row

    @Test
    fun givenOneKindFromSeveralSourcesAndBursts_whenArranged_thenOneRowWithItsSpan() {
        val row = row(
            entry("location", time = 500, allowed = 2),
            entry("location", time = 400, category = Category.PERMISSION, allowed = 2),
            entry("location", time = 100, allowed = 3),
        )

        assertEquals("hour:topic:location", row.id)
        assertEquals(100L to 500L, row.firstSeen to row.lastSeen)
        assertEquals(AccessTally(obtained = 5), row.tally)
    }

    @Test
    fun givenKindsOfEveryTier_whenArranged_thenPersonalFirstAndDeviceFactsInOneLastRow() {
        val items = items(
            entry("battery", 900),
            entry("android_id", 800),
            entry("root_check", 700),
            entry("location", 600),
            entry("contacts", 500, category = Category.PERSONAL),
            entry(null, 400, path = "/proc/stat", category = Category.SYSTEM),
        )

        assertEquals(listOf("location", "contacts", "android_id"), items.filterIsInstance<AppTimelineItem.Entry>().map { (it.row.kind as TimelineKind.Topic).topic })
        val facts = assertIs<AppTimelineItem.DeviceFacts>(items.last())
        assertEquals(listOf("root_check", "battery", "/proc/stat"), facts.rows.map { (it.kind as TimelineKind.Topic).topic })
        assertEquals(3 to 4, facts.index to facts.count)
    }

    @Test
    fun givenWithheldAndObtainedInOneHour_whenArranged_thenBothCounted() {
        val row = row(entry("contacts", 200, category = Category.PERSONAL, allowed = 3).copy(withheld = true), entry("contacts", 100, category = Category.PERSONAL))

        assertEquals(AccessTally(obtained = 1, withheld = 3), row.tally)
    }

    @Test
    fun givenWithheldClipboardReads_whenArranged_thenTheyAreNotAmongItsReads() {
        val read = listOf(SubjectCount("binder:android.content.IClipboard/getPrimaryClip", 2, 0))

        assertNull(row(entry("clipboard", 100, allowed = 2).copy(subjects = read, withheld = true)).clipboard)
        assertEquals(2, row(entry("clipboard", 100, allowed = 2).copy(subjects = read)).clipboard?.read)
    }

    @Test
    fun givenClipboardWrittenNextToWithheldReads_whenArranged_thenBothTold() {
        val read = entry("clipboard", 100, allowed = 2).copy(subjects = listOf(SubjectCount("binder:android.content.IClipboard/getPrimaryClip", 2, 0)), withheld = true)
        val written = entry("clipboard", 110).copy(subjects = listOf(SubjectCount("binder:android.content.IClipboard/setPrimaryClip", 1, 0)))
        val row = row(written, read)

        assertEquals(ClipboardCounts(written = 1), row.clipboard)
        assertEquals(2, row.tally.withheld)
    }

    @Test
    fun givenLookupsOfAppsVisibleAndNot_whenArranged_thenOnlyTheVisibleOnesNamed() {
        fun lookup(app: String) = SubjectCount("binder:android.content.pm.IPackageManager/getPackageInfo#$app", 1, 0)
        val visible = entry("app_probe", 100).copy(subjects = listOf(lookup("com.friend")))
        val hidden = entry("app_probe", 110).copy(subjects = listOf(lookup("com.stranger")), withheld = true)

        assertEquals(listOf("com.friend"), row(hidden, visible).namedApps())
    }

    @Test
    fun givenOneFileInTwoEntries_whenArranged_thenCountedOnce() {
        val files = row(files(200, opened = listOf("DCIM/a.jpg", "DCIM/b.jpg")), files(100, opened = listOf("DCIM/a.jpg"))).files!!

        assertEquals(FileTotal(2), files.openedTotal)
        assertEquals("$ROOT/DCIM", files.location)
        assertEquals(listOf("DCIM"), files.folders)
    }

    @Test
    fun givenEntryThatNamesOnlySomeOfItsFiles_whenArranged_thenTotalIsTheLeastOnceThereIsAnother() {
        val many = files(200, opened = listOf("DCIM/a.jpg")).copy(paths = 40, filesRead = 40, subjectsTruncated = true)
        val files = row(many, files(100, opened = listOf("DCIM/b.jpg"))).files!!

        assertEquals(FileTotal(40), row(many).files?.openedTotal)
        assertEquals(FileTotal(40, exact = false), files.openedTotal)
        assertNull(files.location)
    }

    @Test
    fun givenFileLookedForThenOpened_whenArranged_thenOnlyOpened() {
        val files = row(files(200, opened = listOf("DCIM/a.jpg")), files(100, looked = listOf("DCIM/a.jpg", "DCIM/b.jpg"))).files!!

        assertEquals(FileTotal(1) to FileTotal(1), files.openedTotal to files.lookedForTotal)
        assertEquals(listOf("$ROOT/DCIM/b.jpg"), files.lookedFor.map { it.path })
        assertTrue(files.needsAllAccess)
    }

    @Test
    fun givenFilesOnlyLookedFor_whenArranged_thenAmongDeviceFacts() {
        val facts = assertIs<AppTimelineItem.DeviceFacts>(items(files(100, looked = listOf("DCIM"))).single())

        assertEquals(TimelineKind.Files, facts.rows.single().kind)
    }

    @Test
    fun givenFilesOpenedInIsolatedStorage_whenArranged_thenApartFromThoseObtained() {
        val files = row(files(200, opened = listOf("DCIM/a.jpg")).copy(withheld = true), files(100, opened = listOf("Download/b.pdf"))).files!!

        assertEquals(listOf("$ROOT/DCIM/a.jpg"), files.withheld.map { it.path })
        assertEquals(listOf("$ROOT/Download/b.pdf"), files.opened.map { it.path })
    }

    private fun files(time: Long, opened: List<String> = emptyList(), looked: List<String> = emptyList()): AppTimelineEntry {
        val paths = (opened + looked).map { "$ROOT/$it" }
        val folders = (opened + looked).map { it.substringBefore('/') }.distinct()
        return entry(null, time, paths.first(), Category.STORAGE, allowed = paths.size.toLong()).copy(
            paths = paths.size.toLong(),
            filesRead = opened.size.toLong(),
            modes = if (opened.isEmpty()) MODE_PROBE else MODE_READ,
            folder = folders.first(),
            folders = folders,
            folderCount = folders.size,
            subjects = paths.map { SubjectCount(it, 1, 0) },
        )
    }

    private fun entry(topic: String?, time: Long, path: String? = null, category: Category = Category.SERVICE, allowed: Long = 1) = AppTimelineEntry(
        id = "$topic:$time:$category",
        granularity = TimelineGranularity.BURST,
        hourStart = null,
        firstSeen = time,
        lastSeen = time,
        category = category,
        topic = topic,
        paths = 1L,
        filesRead = 0L,
        allowed = allowed,
        denied = 0L,
        modes = 512,
        items = null,
        folder = null,
        samplePath = path,
    )

    private companion object {
        const val ROOT = "/storage/emulated/0"
        const val MODE_READ = 1
        const val MODE_PROBE = 8
    }
}
