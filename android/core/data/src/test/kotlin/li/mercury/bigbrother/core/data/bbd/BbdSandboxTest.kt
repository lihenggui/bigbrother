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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class BbdSandboxTest {
    @Test
    fun givenGlobalContactSelection_whenWrittenAndRead_thenTheListStaysOutOfLabels() = runTest {
        val id = "selected:1." + "a".repeat(32)
        val shell = TestBbdRootShell("""{"items":{"contacts":"$id"},"auto":false}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)
        val update = mapOf(SandboxItem.CONTACTS to requireNotNull(SandboxMode.SelectedContacts.parse(id)))
        assertEquals(update, source.setSandboxGlobal(update)?.items)
        assertEquals(update, source.getSandboxGlobal().items)
        assertContains(shell.lines.first(), "global contacts='$id'")
        assertEquals(listOf("bbd sandbox global", "bbd sandbox global"), shell.labels)
    }

    @Test
    fun givenSelectedContactRows_whenSettingAndReading_thenTheModeAndUnknownStatusRoundTrip() = runTest {
        val id = "selected:1." + "a".repeat(32)
        val base = parseJsonObject(bbdFixture("sandbox-apps"))
        val apps = base.getValue("apps").jsonArray
        val row = JsonObject(
            apps[0].jsonObject + mapOf(
                "items" to buildJsonObject {
                    put("contacts", id)
                    put("messages", id)
                },
                "unmet" to buildJsonObject {
                    putJsonArray("contacts") { add("contacts_unknown") }
                },
            ),
        )
        val list = JsonObject(base + ("apps" to JsonArray(listOf(row) + apps.drop(1))))
        val shell = TestBbdRootShell(list.toString())
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)
        val app = source.listSandboxApps().single()
        assertEquals(setOf(SandboxPart.CONTACTS_UNKNOWN), app.unmet[SandboxItem.CONTACTS])
        assertEquals(setOf(SandboxItem.CONTACTS), app.items.keys)
        assertEquals(id, app.items[SandboxItem.CONTACTS]?.id)
        source.setSandboxItems("com.example.caller", 0, app.items)
        assertContains(shell.lines.last(), "contacts='$id'")
        assertEquals("bbd sandbox set", shell.labels.last())
    }

    @Test
    fun givenListWithUnknownItemsAndModes_whenRead_thenKeepsSupportedValues() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sandbox-apps"))

        val app = RootShellBbdDataSource(shell, Dispatchers.Unconfined).listSandboxApps().single()

        assertEquals("com.example.notes", app.packageName)
        assertEquals(2, app.networkRules)
        assertEquals(1, app.nameRulesNotInEffect)
        assertEquals(true, app.appOpsChecking)
        assertEquals(mapOf(SandboxItem.CAMERA to SandboxMode.OFF), app.settings)
        assertEquals(
            mapOf(
                SandboxItem.CAMERA to SandboxMode.OFF,
                SandboxItem.NETWORK_RECORD to SandboxMode.ON,
                SandboxItem.STORAGE to SandboxMode.ON,
                SandboxItem.CPU_INFO to SandboxMode.ON,
            ),
            app.items,
        )
        assertEquals(
            mapOf(
                SandboxItem.CAMERA to setOf(SandboxPart.APP_OPS),
                SandboxItem.NETWORK_RECORD to setOf(SandboxPart.DNS_NAMES),
                SandboxItem.STORAGE to setOf(SandboxPart.MOUNTS, SandboxPart.MOUNT_SETUP_FAILED, SandboxPart.MOUNT_LAUNCH_REFUSED),
                SandboxItem.CPU_INFO to setOf(SandboxPart.MOUNTS, SandboxPart.MOUNT_TIMED_OUT),
            ),
            app.unmet,
        )
        assertNull(app.recordingSince)
        assertContains(shell.lines.single(), "sandbox list --json;")
    }

    @Test
    fun givenListWithClipboardReadAndWriteChoices_whenRead_thenParsesBothDecisions() = runTest {
        val base = parseJsonObject(bbdFixture("sandbox-apps"))
        val apps = base.getValue("apps").jsonArray
        val row = JsonObject(
            apps[0].jsonObject + mapOf(
                "clipboard_choice" to buildJsonObject {
                    put("allowed", true)
                    put("until_ms", 0L)
                },
                "clipboard_write_choice" to buildJsonObject {
                    put("allowed", false)
                    put("until_ms", 42_000L)
                },
            ),
        )
        val list = JsonObject(base + ("apps" to JsonArray(listOf(row) + apps.drop(1))))
        val shell = TestBbdRootShell(list.toString())
        val app = RootShellBbdDataSource(shell, Dispatchers.Unconfined).listSandboxApps().single().asExternalModel()
        assertEquals(ClipboardDecision(allowed = true, untilElapsedMillis = 0L), app.clipboardDecision)
        assertEquals(ClipboardDecision(allowed = false, untilElapsedMillis = 42_000L), app.clipboardWriteDecision)
    }

    @Test
    fun givenGlobalSettings_whenRead_thenReturnsModesAndAutoFlag() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sandbox-global"))

        val global = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getSandboxGlobal()

        assertEquals(BbdSandboxGlobal(mapOf(SandboxItem.CAMERA to SandboxMode.OFF), true), global)
        assertContains(shell.lines.single(), "sandbox global --json;")
    }

    @Test
    fun givenStatusWithHooks_whenRead_thenReturnsFeatureAndHookState() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sandbox-status"))

        val status = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getSandboxStatus()

        assertEquals(
            BbdSandboxStatus(
                gate = true,
                appOps = false,
                androidIdHook = true,
                appListHook = false,
                uriGrantsHook = true,
                adIdHook = false,
                permissionsHook = true,
                legacyAccessHook = true,
                projectionHook = true,
                groupsHook = true,
                keptAnswersHook = true,
                newAppsPending = 2,
                newAppsHeld = true,
                network = true,
                netRecord = true,
                dnsNames = false,
                traffic = true,
                newAppsFailed = 1,
                exceedingChips = setOf(Chip.SNAPDRAGON_8_ELITE),
            ),
            status,
        )
        assertContains(shell.lines.single(), "sandbox status --json;")
    }

    @Test
    fun givenPerHookHealth_whenStatusAndListAreRead_thenPreservesEachState() = runTest {
        val health = parseJsonObject(
            """{"android_id_hook":"working","app_list_hook":"incompatible","uri_grants_hook":"degraded","ad_id_hook":"not_loaded","permissions_hook":"working","legacy_access_hook":"incompatible","projection_hook":"not_loaded","groups_hook":"degraded","kept_answers_hook":"working","usb_state_hook":"incompatible","accessibility_hook":"working","app_names_hook":"degraded"}""",
        )
        val statusBase = parseJsonObject(bbdFixture("sandbox-status"))
        val statusJson = JsonObject(
            statusBase + ("hook" to JsonObject(statusBase.getValue("hook").jsonObject + ("health" to health))),
        )
        val listJson = JsonObject(parseJsonObject(bbdFixture("sandbox-apps")) + ("hook_health" to health))
        val status = RootShellBbdDataSource(TestBbdRootShell(statusJson.toString()), Dispatchers.Unconfined).getSandboxStatus()
        val app = RootShellBbdDataSource(TestBbdRootShell(listJson.toString()), Dispatchers.Unconfined).listSandboxApps().single()
        val expected = mapOf(
            SandboxPart.ANDROID_ID_HOOK to SandboxHookState.WORKING,
            SandboxPart.APP_LIST_HOOK to SandboxHookState.INCOMPATIBLE,
            SandboxPart.URI_GRANTS_HOOK to SandboxHookState.DEGRADED,
            SandboxPart.AD_ID_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING,
            SandboxPart.LEGACY_ACCESS_HOOK to SandboxHookState.INCOMPATIBLE,
            SandboxPart.PROJECTION_HOOK to SandboxHookState.NOT_LOADED,
            SandboxPart.GROUPS_HOOK to SandboxHookState.DEGRADED,
            SandboxPart.KEPT_ANSWERS_HOOK to SandboxHookState.WORKING,
            SandboxPart.USB_STATE_HOOK to SandboxHookState.INCOMPATIBLE,
            SandboxPart.ACCESSIBILITY_HOOK to SandboxHookState.WORKING,
            SandboxPart.APP_NAMES_HOOK to SandboxHookState.DEGRADED,
        )
        assertEquals(expected, status.asExternalModel().hookHealth)
        assertEquals(expected, app.asExternalModel().hookHealth)
    }

    @Test
    fun givenTheChipsOfTheDaemon_whenCompared_thenTheAppHasTheSame() {
        val daemon = Json.decodeFromString<Set<String>>(bbdFixture("chips"))

        assertEquals(daemon, Chip.entries.map { it.id }.toSet())
    }

    @Test
    fun givenRecentActivityWithUnknownItem_whenRead_thenKeepsKnownTimestamps() = runTest {
        val shell = TestBbdRootShell("""{"items":{"storage":1700000100,"camera":1700000200,"future_item":1700000300}}""")

        val recent = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getSandboxRecentActivity("com.example.notes", 10, hours = 1)

        assertEquals(mapOf(SandboxItem.STORAGE to 1_700_000_100L, SandboxItem.CAMERA to 1_700_000_200L), recent)
        assertContains(shell.lines.single(), "sandbox recent 'com.example.notes' --user 10 --hours 1 --json;")
    }

    @Test
    fun givenRecentActivityOfEveryApp_whenRead_thenKeyedByUid() = runTest {
        val shell = TestBbdRootShell("""{"apps":[{"uid":10156,"package":"com.example.notes","items":{"clipboard":1700000100}},{"uid":1010187,"package":"com.example.weather","items":{"location":1700000200,"future_item":1}}]}""")

        val recent = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getSandboxRecentActivities(hours = 168)

        assertEquals(mapOf(10156 to mapOf(SandboxItem.CLIPBOARD to 1_700_000_100L), 1_010_187 to mapOf(SandboxItem.LOCATION to 1_700_000_200L)), recent)
        assertContains(shell.lines.single(), "sandbox recent --hours 168 --json;")
    }

    @Test
    fun givenSandboxListWithAutoIsolatedTimestamp_whenRead_thenParsesOptionalTimestamp() = runTest {
        val base = parseJsonObject(bbdFixture("sandbox-apps"))
        val apps = base.getValue("apps").jsonArray
        val row = JsonObject(apps[0].jsonObject + ("auto_isolated_at" to JsonPrimitive(1_700_005_000L)))
        val listJson = JsonObject(base + ("apps" to JsonArray(listOf(row) + apps.drop(1))))

        val app = RootShellBbdDataSource(TestBbdRootShell(listJson.toString()), Dispatchers.Unconfined).listSandboxApps().single()

        assertEquals(1_700_005_000L, app.asExternalModel().autoIsolatedAt)
    }

    @Test
    fun givenSharedFolders_whenRead_thenKeptAsListed() = runTest {
        val base = parseJsonObject(bbdFixture("sandbox-apps"))
        val apps = base.getValue("apps").jsonArray
        val folders = JsonArray(listOf(JsonPrimitive("DCIM/Trips 2026"), JsonPrimitive("Documents/Notes")))
        val listJson = JsonObject(base + ("apps" to JsonArray(listOf(JsonObject(apps[0].jsonObject + ("folders" to folders))))))

        val shared = RootShellBbdDataSource(TestBbdRootShell(listJson.toString()), Dispatchers.Unconfined).listSandboxApps().single()
        val none = RootShellBbdDataSource(TestBbdRootShell(base.toString()), Dispatchers.Unconfined).listSandboxApps().single()

        assertEquals(listOf("DCIM/Trips 2026", "Documents/Notes"), shared.asExternalModel().sharedFolders)
        assertEquals(emptyList(), none.asExternalModel().sharedFolders)
    }

    @Test
    fun givenFolder_whenSharedAndNoLonger_thenQuotedFromTheTopOfTheStorageAndOutOfLabels() = runTest {
        val shell = TestBbdRootShell("")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        source.setSandboxFolder("com.example.caller", 10, "-Notes/it's", shared = true)
        source.setSandboxFolder("com.example.caller", 10, "-Notes/it's", shared = false)

        val folder = """'/sdcard/-Notes/it'\''s'"""
        assertEquals(
            listOf("share 'com.example.caller' $folder --user 10", "unshare 'com.example.caller' $folder --user 10"),
            shell.lines.map { it.substringAfter(" sandbox ").substringBefore(" --json;") },
        )
        assertEquals(listOf("bbd sandbox share", "bbd sandbox unshare"), shell.labels)
    }

    @Test
    fun givenVisibleApps_whenSetGloballyAndPerApp_thenOneQuotedModeIsReadBackAndNamesStayOutOfLabels() = runTest {
        val shell = TestBbdRootShell("""{"items":{"installed_apps":"allow:com.example.one+com.example.two","camera":"allow:com.example.one"},"auto":false}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)
        val mode = SandboxMode.Allow(setOf("com.example.two", "com.example.one"))
        val update = mapOf(SandboxItem.INSTALLED_APPS to mode)
        assertEquals(update, source.setSandboxGlobal(update)?.items)
        source.setSandboxItems("com.example.caller", 10, update)
        assertEquals(
            listOf("global installed_apps='${mode.id}'", "set 'com.example.caller' installed_apps='${mode.id}' --user 10"),
            shell.lines.map { it.substringAfter(" sandbox ").substringBefore(" --json;") },
        )
        assertEquals(listOf("bbd sandbox global", "bbd sandbox set"), shell.labels)
    }

    @Test
    fun givenSandboxMutations_whenRun_thenKeepsSubcommandsAndFlags() = runTest {
        val shell = TestBbdRootShell("")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)
        val pkg = "com.example.it's"

        source.enableSandbox(pkg, 10)
        source.disableSandbox(pkg, 10)
        source.setSandboxItems(
            pkg,
            10,
            mapOf(
                SandboxItem.CAMERA to null,
                SandboxItem.LOCATION to SandboxMode.COARSE,
                SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS,
            ),
        )
        source.setSandboxGlobal(mapOf(SandboxItem.CAMERA to SandboxMode.OFF, SandboxItem.STORAGE to SandboxMode.PHOTOS))
        source.setSandboxAuto(true)
        source.setSandboxAuto(false)

        val quoted = """'com.example.it'\''s'"""
        assertEquals(
            listOf(
                "enable $quoted --user 10",
                "disable $quoted --user 10",
                "set $quoted camera=global location=coarse storage=selected_photos --user 10",
                "global camera=off storage=photos",
                "auto on",
                "auto off",
            ),
            shell.lines.map { it.substringAfter(" sandbox ").substringBefore(" --json;") },
        )
        assertEquals(listOf("enable", "disable", "set", "global", "auto", "auto").map { "bbd sandbox $it" }, shell.labels)
    }

    @Test
    fun givenPartialRelease_whenDisabled_thenCountsFailedPackages() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sandbox-release-all"))

        assertEquals(BbdSandboxReleaseResult(1), RootShellBbdDataSource(shell, Dispatchers.Unconfined).disableAllSandboxes())
        assertContains(shell.lines.single(), "sandbox disable --all --json;")
    }

    @Test
    fun givenReleaseWithoutFailuresArray_whenDecoded_thenThrowsBadResponse() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sandbox-release-all-malformed"))

        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        assertFailsWith<RecordsException.BadResponse> { source.disableAllSandboxes() }
    }

    @Test
    fun givenModuleWithoutAutoCommand_whenAutoIsolateTurnedOn_thenModuleOutdated() = runTest {
        val shell = TestBbdRootShell("", error = "error: unrecognized subcommand 'auto'")

        assertFailsWith<RecordsException.ModuleOutdated> { RootShellBbdDataSource(shell, Dispatchers.Unconfined).setSandboxAuto(true) }
    }
}
