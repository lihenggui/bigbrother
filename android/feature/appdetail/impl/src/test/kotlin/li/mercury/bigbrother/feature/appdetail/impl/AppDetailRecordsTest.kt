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
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardProbes
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.testing.data.testAccess
import li.mercury.bigbrother.core.ui.DataCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppDetailRecordsTest {
    @Test
    fun givenOneKindFromEverySource_whenSummarised_thenOneRow() {
        val rows = kinds(
            call("location"),
            call("location").copy(fromIsolated = true),
            call("location", category = Category.PERMISSION, path = "appop:android:fine_location"),
        )

        assertEquals(listOf(Section.OBTAINED to "location"), rows)
    }

    @Test
    fun givenKindsOfEveryOutcome_whenSummarised_thenEachInItsSectionFilesFirst() {
        val rows = kinds(
            call("location"),
            testAccess("/storage/emulated/0/DCIM/a.jpg"),
            call("clipboard", path = CLIPBOARD_READ).copy(withheld = true),
            call("installed_apps").copy(withheld = true),
            call("contacts", category = Category.PERSONAL, allowed = 0, denied = 2),
            call("android_id"),
            call("battery"),
        )

        assertEquals(
            listOf(
                Section.OBTAINED to "files",
                Section.OBTAINED to "location",
                Section.WITHHELD to "clipboard",
                Section.WITHHELD to "installed_apps",
                Section.NOT_OBTAINED to "contacts",
                Section.OTHER to "android_id",
                Section.OTHER to "battery",
            ),
            rows,
        )
    }

    @Test
    fun givenKindObtainedUntilIsolated_whenSummarised_thenInBothSectionsWithTheirTimes() {
        val access = call("location", lastSeen = 900).copy(lastObtained = 300, lastWithheld = 900, allowedOn = Occasions(1, 1))
        val group = groupOf("location", listOf(access))!!

        assertEquals(listOf(Section.OBTAINED to "location", Section.WITHHELD to "location"), kinds(access))
        assertEquals(300, group.lastObtained)
        assertEquals(900, group.lastWithheld)
        // On which of the days it was obtained is not known.
        assertEquals(Occasions.NONE, group.obtainedOn)
    }

    @Test
    fun givenTrackingKindObtainedUntilIsolated_whenSummarised_thenStillAmongTheOthers() {
        assertEquals(
            listOf(Section.WITHHELD to "android_id", Section.OTHER to "android_id"),
            kinds(call("android_id", lastSeen = 900).copy(lastObtained = 300, lastWithheld = 900)),
        )
    }

    @Test
    fun givenObtainedAgainAfterTheIsolation_whenSummarised_thenNotSaidToBeWithheldSince() {
        val asked = call("location", lastSeen = 600).copy(lastObtained = 300, lastWithheld = 600)
        val used = call("location", Category.PERMISSION, "appop:android:fine_location", lastSeen = 900)
        val group = groupOf("location", listOf(asked, used))!!

        assertTrue(groupOf("location", listOf(asked))!!.withheldSince)
        assertFalse(group.withheldSince)
        assertEquals(900, group.lastObtained)
        assertEquals(600, group.lastWithheld)
    }

    @Test
    fun givenRefusedBeforeTheIsolation_whenSummarised_thenOnlyWithheld() {
        val asked = call("location", lastSeen = 900).copy(lastObtained = 300, lastWithheld = 900)
        val refused = call("location", Category.PERMISSION, "appop:android:fine_location", lastSeen = 300, allowed = 0, denied = 1)

        assertEquals(listOf(Section.WITHHELD to "location"), kinds(asked, refused))
    }

    @Test
    fun givenRefusedSince_whenSummarised_thenTimeIsThatOfTheLastTimeObtained() {
        val used = call("camera", Category.PERMISSION, "appop:android:camera", lastSeen = 900, denied = 1).copy(lastObtained = 300)
        val group = groupOf("camera", listOf(used))!!

        assertEquals(listOf(Section.OBTAINED to "camera"), kinds(used))
        assertEquals(300, group.lastObtained)
        assertFalse(group.withheld)
    }

    @Test
    fun givenAskedForButRefusedByThePermission_whenSummarised_thenNotObtained() {
        val rows = kinds(call("location"), call("location", Category.PERMISSION, "appop:android:fine_location", allowed = 0, denied = 1))

        assertEquals(listOf(Section.NOT_OBTAINED to "location"), rows)
    }

    @Test
    fun givenClipboardOnlyWritten_whenSummarised_thenAmongTheOthersAndNotObtained() {
        val written = call("clipboard", path = CLIPBOARD_WRITE)

        assertEquals(listOf(Section.OTHER to "clipboard"), kinds(written))
        assertEquals(listOf(Section.OBTAINED to "clipboard"), kinds(written, call("clipboard", path = CLIPBOARD_READ)))
    }

    @Test
    fun givenFilesOnlyLookedFor_whenSummarised_thenAmongDeviceFactsUnlessAllRefused() {
        val looked = testAccess("/storage/emulated/0/DCIM", action = Action.LIST)

        assertEquals(listOf(Section.OTHER to "files"), kinds(looked))
        assertEquals(listOf(Section.NOT_OBTAINED to "files"), kinds(looked.copy(allowed = 0, denied = 1)))
        assertEquals(listOf(Section.WITHHELD to "files"), kinds(looked.copy(withheld = true)))
    }

    @Test
    fun givenAnyRecords_whenSummarised_thenNoKindIsLeftOut() {
        val topics = listOf("location", "contacts", "android_id", "battery", "root_check", "clipboard", "a topic of a later module")
        val outcomes = listOf<(Access) -> Access>({ it }, { it.copy(allowed = 0, denied = 1) }, { it.copy(withheld = true) }, { it.copy(lastObtained = 1) })
        for (outcome in outcomes) {
            val shown = kinds(*topics.map { outcome(call(it)) }.toTypedArray()).map { it.second }.toSet()
            assertEquals(topics.toSet(), shown)
        }
    }

    @Test
    fun givenClosedGroup_whenListed_thenItsKindsAreNotRows() {
        val records = summarizeAccesses(listOf(call("battery"), call("root_check")))

        val closed = records.items(emptySet())
        assertEquals(1, closed.count { it is Item.Group })
        assertTrue(closed.none { it is Item.Kind })
        val open = records.items(setOf(KindsGroup.DEVICE))
        assertEquals(listOf(1 to 3, 2 to 3), open.filterIsInstance<Item.Kind>().map { it.index to it.count })
        assertEquals(open.size, open.map { it.key }.distinct().size)
    }

    @Test
    fun givenCategory_whenFocused_thenItsFirstRowAndTheGroupToOpen() {
        val records = summarizeAccesses(listOf(call("location"), call("root_check")))

        val location = records.focusOn(DataCategory.LOCATION.name)!!
        assertNull(location.group)
        val environment = records.focusOn(DataCategory.ENVIRONMENT.name)!!
        assertEquals(KindsGroup.DEVICE, environment.group)
        assertTrue(records.items(setOf(KindsGroup.DEVICE)).any { it.key == environment.key })
        assertNull(records.focusOn(DataCategory.CALENDAR.name))
    }

    @Test
    fun givenIsolatedAppWithAnItemOff_whenAsked_thenOnlyItsKindsAreLeftOpen() {
        val items = SandboxItem.entries.associateWith { SandboxMode.ON } + (SandboxItem.CAMERA to SandboxMode.OFF)
        val app = SandboxedApp(10_100, "com.example.shop", true, 0, items, items)
        fun open(topic: String) = RecordKind.Topic(groupOf(topic, listOf(call(topic)))!!).leftOpenTo(app)

        assertTrue(open("camera"))
        assertFalse(open("location"))
        // No item keeps it from an app.
        assertFalse(open("battery"))
    }

    @Test
    fun givenClipboardProbesAlone_whenSummarised_thenShowsStandaloneOtherRowWithoutAllRecords() {
        val probes = ClipboardProbes(hasClip = 3, description = 4, lastSeen = 500)
        val records = summarizeAccesses(emptyList(), probes)

        assertFalse(records.empty)
        assertNull(records.clipboardProbeSection)
        val items = records.items(emptySet())
        assertEquals(listOf(Item.Header(Section.OTHER.title), Item.ClipboardProbe(probes, 0, 1)), items)
    }

    @Test
    fun givenClipboardProbesWithExistingClipboardRows_whenSummarised_thenAttachesOnceWithoutStandaloneRow() {
        val probes = ClipboardProbes(hasClip = 2, hasText = 1, lastSeen = 500)
        val readAndWithheld = call("clipboard", path = CLIPBOARD_READ, lastSeen = 900).copy(lastObtained = 300, lastWithheld = 900)
        val records = summarizeAccesses(listOf(readAndWithheld), probes)

        assertEquals(Section.OBTAINED, records.clipboardProbeSection)
        assertTrue(records.items(emptySet()).none { it is Item.ClipboardProbe })
    }

    /** The kinds in the order of the page, with every group open. */
    private fun kinds(vararg accesses: Access): List<Pair<Section, String>> = summarizeAccesses(accesses.toList())
        .items(KindsGroup.entries.toSet())
        .filterIsInstance<Item.Kind>()
        .map { it.section to it.kind.key }

    private fun call(
        topic: String,
        category: Category = Category.SERVICE,
        path: String = "binder:$topic",
        allowed: Int = 1,
        denied: Int = 0,
        lastSeen: Long = 100,
    ) = testAccess(path, Action.CALL, category, allowed, denied, lastSeen).copy(topic = topic)

    private companion object {
        const val CLIPBOARD_READ = "binder:android.content.IClipboard/getPrimaryClip"
        const val CLIPBOARD_WRITE = "binder:android.content.IClipboard/setPrimaryClip"
    }
}
