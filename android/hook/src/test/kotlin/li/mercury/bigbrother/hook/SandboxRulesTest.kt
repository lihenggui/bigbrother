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

package li.mercury.bigbrother.hook

import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxRulesTest {
    @Test
    fun givenAndroid12Signature_whenLocated_thenCallingUidAndTargetSettingFound() {
        val types = listOf(
            "int",
            "com.android.server.pm.SettingBase",
            "com.android.server.pm.PackageSetting",
            "int",
        )
        assertEquals(FilterArguments(callingUid = 0, target = 2, userId = 3), locateFilterArguments(HookSignature("boolean", types)))
    }

    @Test
    fun givenAndroid13Signature_whenLocated_thenCallingUidAndTargetStateFound() {
        val types = listOf(
            "com.android.server.pm.snapshot.PackageDataSnapshot",
            "int",
            "java.lang.Object",
            "com.android.server.pm.pkg.PackageStateInternal",
            "int",
        )
        assertEquals(FilterArguments(callingUid = 1, target = 3, userId = 4), locateFilterArguments(HookSignature("boolean", types)))
    }

    @Test
    fun givenCallingSettingDeclaredAsPackage_whenLocated_thenLastPackageIsTarget() {
        val types = listOf(
            "int",
            "com.android.server.pm.PackageSetting",
            "com.android.server.pm.PackageSetting",
            "int",
        )
        assertEquals(FilterArguments(callingUid = 0, target = 2, userId = 3), locateFilterArguments(HookSignature("boolean", types)))
    }

    @Test
    fun givenLeadingIntegerOrWrongReturnType_whenLocatingFilterArguments_thenRejectsSignature() {
        val known = listOf("com.android.server.pm.snapshot.PackageDataSnapshot", "int", "java.lang.Object", "com.android.server.pm.pkg.PackageStateInternal", "int")
        assertNull(locateFilterArguments(HookSignature("boolean", listOf("int") + known)))
        assertNull(locateFilterArguments(HookSignature("int", known)))
    }

    @Test
    fun givenUnknownSettingsOverloads_whenValidatingSignatures_thenRejectsThem() {
        val call = HookSignature("android.os.Bundle", listOf("android.content.AttributionSource", "java.lang.String", "java.lang.String", "java.lang.String", "android.os.Bundle"))
        val query = HookSignature("android.database.Cursor", listOf("android.content.AttributionSource", "android.net.Uri", "java.lang.String[]", "android.os.Bundle", "android.os.ICancellationSignal"))
        assertTrue(isSettingsCall(call))
        assertTrue(isSettingsQuery(query))
        assertFalse(isSettingsCall(call.copy(returns = "java.lang.Object")))
        assertFalse(isSettingsCall(call.copy(parameters = call.parameters + "int")))
        assertFalse(isSettingsQuery(query.copy(parameters = listOf("android.net.Uri") + query.parameters)))
    }

    @Test
    fun givenDifferentUserLists_whenTargetsShareAnAppId_thenOnlyExactNamesPassThrough() {
        val entries = parseSandboxList(
            """
            10205 00000000000000aa
            visible 10205 com.example.one+com.example.two
            1010205 00000000000000bb
            visible 1010205 com.example.three
            """.trimIndent(),
        )
        fun hidden(uid: Int, name: String) = hideFromSandboxed(uid, 10_150, false, entries.getValue(uid).visiblePackages) { name }
        assertFalse(hidden(10_205, "com.example.one"))
        assertFalse(hidden(10_205, "com.example.two"))
        assertTrue(hidden(10_205, "com.example.one.extra"))
        assertTrue(hidden(10_205, "com.example.ONE"))
        assertTrue(hidden(1_010_205, "com.example.one"))
        assertFalse(hidden(1_010_205, "com.example.three"))
    }

    @Test
    fun givenUnavailableTargetName_whenFiltering_thenTheExistingRestrictionStillApplies() {
        assertTrue(hideFromSandboxed(10_205, 10_150, false, setOf("com.example.one")) { null })
    }

    @Test
    fun givenSystemOrOwnPackageOrNoExceptions_whenFiltering_thenPackageNameIsNeverRead() {
        val exceptions = setOf("com.example.one")
        assertFalse(hideFromSandboxed(10_205, 10_150, true, exceptions) { error("system") })
        assertFalse(hideFromSandboxed(10_205, 10_205, false, exceptions) { error("self") })
        assertTrue(hideFromSandboxed(10_205, 10_150, false, emptySet()) { error("no exceptions") })
    }

    @Test
    fun givenSandboxedCaller_whenTargetIsAnotherApp_thenHidden() {
        assertTrue(hideFromSandboxed(callingUid = 10_205, targetAppId = 10_150, targetIsSystem = false, emptySet()) { "com.example.other" })
        assertTrue(hideFromSandboxed(callingUid = 1_010_205, targetAppId = 10_150, targetIsSystem = false, emptySet()) { "com.example.other" })
    }

    @Test
    fun givenSandboxedCaller_whenTargetCameWithTheSystem_thenVisibleWhateverItsAppId() {
        // The WebView, the media provider: system packages with app ids of their own.
        assertFalse(hideFromSandboxed(callingUid = 10_205, targetAppId = 10_150, targetIsSystem = true, emptySet()) { "com.example.system" })
    }

    @Test
    fun givenSettingsUri_whenParsed_thenRecognisesTablesAndRows() {
        assertEquals(SettingsQuery.Table(SettingsTable.SECURE), parseSettingsQuery(listOf("secure")))
        assertEquals(SettingsQuery.Row(SettingsTable.SECURE, "android_id"), parseSettingsQuery(listOf("secure", "android_id")))
        assertEquals(SettingsQuery.Row(SettingsTable.GLOBAL, "device_name"), parseSettingsQuery(listOf("global", "device_name")))
        assertEquals(SettingsQuery.Row(SettingsTable.SYSTEM, "bluetooth_name"), parseSettingsQuery(listOf("system", "bluetooth_name")))
        assertNull(parseSettingsQuery(listOf("other", "android_id")))
        assertNull(parseSettingsQuery(listOf("secure", "android_id", "x")))
        assertNull(parseSettingsQuery(emptyList()))
    }

    @Test
    fun givenAuthority_whenItIsTheSettingsProviders_thenRecognisedWithOrWithoutUser() {
        assertTrue(isSettingsAuthority("settings"))
        assertTrue(isSettingsAuthority("0@settings"))
        assertTrue(isSettingsAuthority("10@settings"))
        assertFalse(isSettingsAuthority("media"))
        assertFalse(isSettingsAuthority("settings@evil"))
        assertFalse(isSettingsAuthority(null))
    }

    @Test
    fun givenSandboxedCaller_whenTargetIsSystemOrItself_thenVisible() {
        assertFalse(hideFromSandboxed(callingUid = 10_205, targetAppId = 1_000, targetIsSystem = true, emptySet()) { "com.example.system" })
        assertFalse(hideFromSandboxed(callingUid = 10_205, targetAppId = 9_999, targetIsSystem = false, emptySet()) { "com.example.other" })
        assertFalse(hideFromSandboxed(callingUid = 10_205, targetAppId = 10_205, targetIsSystem = false, emptySet()) { "com.example.other" })
        // Another user's instance of the same app shares the app id.
        assertFalse(hideFromSandboxed(callingUid = 1_010_205, targetAppId = 10_205, targetIsSystem = false, emptySet()) { "com.example.other" })
    }

    @Test
    fun givenSettingsKeys_whenEvaluated_thenAppliesPerItemPolicy() {
        assertEquals(
            SettingsAction.Replace("0123456789abcdef"),
            settingsKeyAction(SettingsTable.SECURE, "android_id", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.MaskIfPresent("0123456789abcdef"),
            settingsKeyAction(SettingsTable.SYSTEM, "android_id", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.Pass,
            settingsKeyAction(SettingsTable.GLOBAL, "android_id", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.MaskIfPresent("Pixel"),
            settingsKeyAction(SettingsTable.GLOBAL, "device_name", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.MaskIfPresent("Pixel"),
            settingsKeyAction(SettingsTable.SECURE, "bluetooth_name", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.Hide,
            settingsKeyAction(SettingsTable.SECURE, "ad_aaid", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.Hide,
            settingsKeyAction(SettingsTable.GLOBAL, "virtualsim_account_rule_123", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.Hide,
            settingsKeyAction(SettingsTable.SECURE, "miui_home_hide_app_list", SettingsPolicy(hidesApps = true), neutralName = "Pixel"),
        )
        assertEquals(
            SettingsAction.Pass,
            settingsKeyAction(SettingsTable.SECURE, "miui_home_hide_app_list", SettingsPolicy("0123456789abcdef"), neutralName = "Pixel"),
        )
        assertEquals("Android", neutralDeviceName("  "))
        assertEquals("Pixel 9", neutralDeviceName(" Pixel 9 "))
        assertEquals(HookState.WORKING, combinedHealth(HookState.WORKING, HookState.WORKING))
        assertEquals(HookState.DEGRADED, combinedHealth(HookState.WORKING, HookState.DEGRADED))
        assertEquals(HookState.INCOMPATIBLE, combinedHealth(HookState.WORKING, HookState.INCOMPATIBLE))
        assertEquals(HookState.INCOMPATIBLE, combinedHealth(HookState.INCOMPATIBLE, HookState.WORKING))
    }

    @Test
    fun givenIsolatedStorage_whenAGrantIsWeighed_thenOnlyTheGrantsOfTheMomentCount() {
        val read = 0x1
        val readWrite = 0x3
        // Kept from before, persisted only: nothing.
        assertEquals(STRENGTH_NONE, strengthOfTheMoment(read, ownedModeFlags = 0, globalModeFlags = 0))
        // Picked by the user just now, through an activity, or until restart.
        assertEquals(STRENGTH_OWNED, strengthOfTheMoment(read, ownedModeFlags = read, globalModeFlags = 0))
        assertEquals(STRENGTH_GLOBAL, strengthOfTheMoment(read, ownedModeFlags = read, globalModeFlags = read))
        // Asked to write as well, with only reading granted.
        assertEquals(STRENGTH_NONE, strengthOfTheMoment(readWrite, ownedModeFlags = read, globalModeFlags = 0))
        // The persistable flag in the request is not a mode of its own.
        assertEquals(STRENGTH_OWNED, strengthOfTheMoment(read or 0x40, ownedModeFlags = read, globalModeFlags = 0))
    }

    @Test
    fun givenEveryListOfTheCases_whenParsed_thenTheAppsTheDaemonListed() {
        val cases = protocolCases("sandbox-list.txt", types = setOf("line", "read", "bad"), keys = setOf("app", "audio"))
        for (case in cases.ofType("line") + cases.ofType("read") + cases.ofType("bad")) {
            val apps = case.all("app").associate { app ->
                val parts = app.split('/')
                val selfOps = parts.firstOrNull { it.startsWith("self_ops=") }?.substringAfter('=')?.split('+')?.toSet().orEmpty()
                parts[0].toInt() to SandboxedUid(
                    parts[1],
                    ownAndroidId = "device_ids" in parts,
                    hidesApps = "installed_apps" in parts,
                    isolatesStorage = "storage" in parts,
                    hidesDebugging = "debug_state" in parts,
                    hidesAccessibility = "accessibility_state" in parts,
                    clipboard = if ("clipboard" in parts) {
                        val uid = parts[0].toInt()
                        val key = parts.firstOrNull { it.startsWith("ask=") }?.let { ClipboardKey(uid, it.substringAfter('=')) }
                        ClipboardPolicy(uid, null, key)
                    } else {
                        ClipboardPolicy(parts[0].toInt(), null, null, pasteOnly = true).takeIf { "android:read_clipboard" in selfOps }
                    },
                    // A permission has dots and an app op a colon, an item neither.
                    visiblePackages = parts.firstOrNull { it.startsWith("visible=") }?.substringAfter('=')?.split('+')?.toSet().orEmpty(),
                    withheldPermissions = parts.drop(2).filter { '=' !in it && ('.' in it || ':' in it) }.toSet(),
                    selfOps = selfOps,
                    sharedFolders = parts.firstOrNull { it.startsWith("folders=") }?.substringAfter('=')?.split('+')
                        ?.map { URLDecoder.decode(it, "UTF-8") }?.toSet().orEmpty(),
                )
            }
            assertEquals(apps, parseSandboxList(case.line), case.line)
            val audio = case.get("audio")?.split('/')?.let { it[0] to it[1] }
            assertEquals(audio, parseAudioHeader(case.line), case.line)
        }
    }

    @Test
    fun givenSharedFolders_whenADocumentIsPlaced_thenOnlyThoseInThemCount() {
        val folders = setOf("DCIM", "Documents/Notes")
        val isIn = { path: String -> isInFolders(folders, path.split(' ')) }
        assertTrue(isIn("tree primary:DCIM"))
        assertTrue(isIn("tree primary:dcim/Camera/"))
        assertTrue(isIn("document primary:Documents/Notes/a.txt"))
        assertTrue(isIn("tree primary:Documents/Notes document primary:Documents/Notes/a.txt"))
        assertFalse(isIn("tree primary:"))
        assertFalse(isIn("tree primary:Documents"))
        assertFalse(isIn("tree primary:DCIM2"))
        assertFalse(isIn("document primary:DCIM/../Documents/tax.txt"))
        assertFalse(isIn("tree 1234-ABCD:DCIM"))
        assertFalse(isIn("root primary:DCIM"))
        assertFalse(isIn("tree"))
        assertFalse(isInFolders(emptySet(), listOf("tree", "primary:DCIM")))
    }

    @Test
    fun givenEveryStatusOfTheCases_whenWritten_thenTheTextTheDaemonReads() {
        val cases = protocolCases(
            "sandbox-status.txt",
            types = setOf("line", "read"),
            keys = setOf(
                "android_id",
                "app_list",
                "visible_apps",
                "uri_grants",
                "clipboard",
                "choice",
                "ad_id",
                "permissions",
                "legacy_access",
                "api",
                "list",
                "audio_answers",
                "projection",
                "groups",
                "kept_answers",
                "self_ops",
                "usb_state",
                "accessibility",
                "app_names",
                "kept",
                "boot",
                "ack",
                "now",
            ),
        )
        for (case in cases.ofType("line")) {
            val text = sandboxStatusText(
                HookPart.entries.associateWith { writtenState(case.line, it.key) },
                api = case.get("api")!!.toInt(),
                listReadable = case.get("list") == "1",
                audioAnswers = "audio_answers=1" in case.line.lineSequence(),
                kept = case.get("kept")?.split(';')?.map(::keptAnswer).orEmpty(),
                bootId = case.get("boot")!!,
            )
            val decisions = ClipboardConsent { 1L }
            case.get("choice")?.let { raw ->
                val policies = mutableMapOf<Int, SandboxedUid>()
                val choices = mutableMapOf<ClipboardDecisionKey, ClipboardChoice>()
                for (entry in raw.split(';')) {
                    val (uid, op, action, deadline) = entry.split(' ')
                    val key = ClipboardKey(uid.toInt(), "a".repeat(32))
                    policies[key.uid] = SandboxedUid("id", clipboard = ClipboardPolicy(key.uid, null, key))
                    val operation = ClipboardOperation.entries.single { it.wire == op }
                    choices[ClipboardDecisionKey(key, operation)] = ClipboardChoice(action == "allow", deadline.toLong())
                }
                val snapshot = SandboxList.Snapshot(policies, readable = true)
                decisions.replace(snapshot, choices)
            }
            assertEquals(case.line, text + decisions.choiceStatus())
        }
    }

    private fun keptAnswer(line: String): KeptAnswer {
        val (uid, permission, pid, start) = line.split(' ')
        return KeptAnswer(uid.toInt(), permission, pid.toInt(), start.toLong())
    }

    private fun writtenState(text: String, key: String): HookState = HookState.entries.single { "${key}_health=${it.id}" in text.lineSequence() }

    @Test
    fun givenAPartNotWorking_whenItsEffectIsTold_thenThePartsThatNeedItDoNotWorkEither() {
        val working = HookPart.entries.associateWith { HookState.WORKING }
        val listless = working.mapValues { (part, _) -> if (part == HookPart.KEPT_ANSWERS) HookState.WORKING else HookState.DEGRADED }

        fun changed(part: HookPart, state: HookState) = effectiveStates(working + (part to state), listReady = true).filterValues { it != HookState.WORKING }

        assertEquals(working, effectiveStates(working, listReady = true))
        assertEquals(listless, effectiveStates(working, listReady = false))
        for (part in HookPart.entries) {
            val affected = when (part) {
                HookPart.ANDROID_ID -> setOf(
                    part,
                    HookPart.APP_LIST,
                    HookPart.VISIBLE_APPS,
                    HookPart.APP_NAMES,
                    HookPart.USB_STATE,
                    HookPart.ACCESSIBILITY,
                )

                HookPart.APP_LIST -> setOf(part, HookPart.VISIBLE_APPS, HookPart.APP_NAMES)

                else -> setOf(part)
            }
            for (state in listOf(HookState.DEGRADED, HookState.INCOMPATIBLE)) {
                assertEquals(affected.associateWith { state }, changed(part, state), part.name)
            }
        }
    }

    @Test
    fun givenNativePermissionChecks_whenMatched_thenOnlyThePermissionPidAndUidShape() {
        assertTrue(isNativePermissionCheck(HookSignature("boolean", listOf("java.lang.String", "int", "int"))))
        assertFalse(isNativePermissionCheck(HookSignature("int", listOf("java.lang.String", "int", "int"))))
        assertFalse(isNativePermissionCheck(HookSignature("boolean", listOf("java.lang.String", "int"))))
    }

    @Test
    fun givenOpChecks_whenLocated_thenKnowsWhomTheyAreAboutAndRejectsOtherShapes() {
        fun check(returns: String, vararg parameters: String) = locateOpCheck(HookSignature(returns, parameters.asList()))

        val noted = "android.app.SyncNotedAppOp"
        val string = "java.lang.String"
        assertEquals(OpCheck(bySource = false, notes = false), check("int", "int", "int", string))
        assertEquals(OpCheck(bySource = false, notes = true), check(noted, "int", "int", string, string, "boolean", string, "boolean"))
        for (source in listOf("android.content.AttributionSource", "android.content.AttributionSourceState")) {
            assertEquals(OpCheck(bySource = true, notes = true), check(noted, "int", source, "boolean", string, "boolean", "boolean"))
        }
        assertNull(check("void", "int", "int", string))
        assertNull(check("int", "int", string, "int"))
        assertNull(check("int", string, "int", string))
        assertNull(check("int", "int", "int"))
    }

    @Test
    fun givenBroadcastDeliveries_whenLocated_thenKnowsTheProcessAndIntentOfEachRelease() {
        val string = "java.lang.String"
        val process = "com.android.server.am.ProcessRecord"
        val delivery = listOf(process, "android.content.IIntentReceiver", "android.content.Intent", "int", string, "android.os.Bundle", "boolean", "boolean")
        fun locate(parameters: List<String>, returns: String = "void") = locateBroadcastDelivery(HookSignature(returns, parameters))

        // Android 12, 13, and the older queue of 14.
        assertEquals(DeliveryArguments(process = 0, intent = 2), locate(delivery + "int"))
        assertEquals(DeliveryArguments(process = 0, intent = 2), locate(delivery + listOf("int", "int", "int")))
        assertEquals(DeliveryArguments(process = 1, intent = 3), locate(listOf("com.android.server.am.BroadcastRecord") + delivery + listOf("boolean", "int")))
        assertNull(locate(delivery, returns = "boolean"))
        assertNull(locate(delivery.drop(1)))
        assertNull(locate(delivery.map { if (it == process) "java.lang.Object" else it }))

        val manifest = listOf("android.content.Intent", "android.content.pm.ActivityInfo", "android.content.res.CompatibilityInfo", "int", string, "android.os.Bundle")
        assertTrue(isManifestDelivery(HookSignature("void", manifest + listOf("boolean", "int", "int"))))
        assertFalse(isManifestDelivery(HookSignature("void", manifest.drop(1))))
        assertTrue(isReceiverIntent(HookSignature("android.content.Intent", listOf("java.lang.Object"))))
        assertFalse(isReceiverIntent(HookSignature("android.content.Intent", listOf("java.lang.Object", "int"))))
    }

    @Test
    fun givenGroupComputations_whenMatched_thenOnlyTheShapeOfAndroid12To16() {
        assertTrue(isGroupsComputation(HookSignature("int[]", listOf("int", "int", "int[]", "boolean"))))
        assertFalse(isGroupsComputation(HookSignature("int[]", listOf("int", "int", "int[]"))))
        assertFalse(isGroupsComputation(HookSignature("int[]", listOf("int", "int[]", "int", "boolean"))))
    }

    @Test
    fun givenProjectionPermissionChecks_whenMatched_thenOnlyTheUidAndPackageShape() {
        assertTrue(isProjectionPermissionCheck(HookSignature("boolean", listOf("int", "java.lang.String"))))
        assertFalse(isProjectionPermissionCheck(HookSignature("boolean", listOf("java.lang.String", "int"))))
        assertFalse(isProjectionPermissionCheck(HookSignature("int", listOf("int", "java.lang.String"))))
    }

    @Test
    fun givenKnownPermissionChecks_whenLocatingArguments_thenFindsSubjectAndPermission() {
        assertEquals(PermissionArguments(1, 0, 2), locatePackagePermission(HookSignature("int", listOf("java.lang.String", "java.lang.String", "int"))))
        assertEquals(PermissionArguments(1, 0, 3), locatePackagePermission(HookSignature("int", listOf("java.lang.String", "java.lang.String", "int", "int"))))
        assertEquals(PermissionArguments(1, 0, 3), locatePackagePermission(HookSignature("int", listOf("java.lang.String", "java.lang.String", "java.lang.String", "int"))))
        assertEquals(PermissionArguments(1, 0), locateUidPermission(HookSignature("int", listOf("int", "java.lang.String", "int"))))
    }

    @Test
    fun givenVendorBindOverload_whenValidatingSignatures_thenAcceptsBothOverloads() {
        val android16 = listOf(
            "android.app.IApplicationThread", "android.os.IBinder", "android.content.Intent", "java.lang.String", "android.app.IServiceConnection",
            "long", "java.lang.String", "boolean", "int", "java.lang.String", "android.app.IApplicationThread",
            "java.lang.String", "int",
        )
        assertTrue(isIdentifierBind(HookSignature("int", android16)))
        assertTrue(isIdentifierBind(HookSignature("int", android16 + "long")))
        assertFalse(isIdentifierBind(HookSignature("int", android16 + "long" + "long")))
        assertFalse(isIdentifierBind(HookSignature("int", android16 + "int")))
    }

    @Test
    fun givenUnknownIdentifierOverloads_whenValidatingSignatures_thenRejectsThem() {
        val provider = HookSignature("android.app.ContentProviderHolder", listOf("android.app.IApplicationThread", "java.lang.String", "java.lang.String", "int", "boolean"))
        val bind = HookSignature("int", listOf("android.app.IApplicationThread", "android.os.IBinder", "android.content.Intent", "java.lang.String", "android.app.IServiceConnection", "int", "java.lang.String", "java.lang.String", "int"))
        assertTrue(isIdentifierProvider(provider))
        assertTrue(isIdentifierBind(bind))
        assertFalse(isIdentifierProvider(provider.copy(returns = "int")))
        assertFalse(isIdentifierBind(bind.copy(parameters = bind.parameters + "android.content.Intent")))
        assertNull(locateUidPermission(HookSignature("int", listOf("int", "int", "java.lang.String", "int"))))
        assertNull(locatePackagePermission(HookSignature("boolean", listOf("java.lang.String", "java.lang.String", "int"))))
    }

    @Test
    fun givenTheWaysToAnIdService_whenBound_thenEachIsFound() {
        // Play services, by its action and by its class.
        assertEquals(IdServiceKind.PLAY_SERVICES, idServiceBound("com.google.android.gms", null, "com.google.android.gms.ads.identifier.service.START"))
        assertEquals(
            IdServiceKind.PLAY_SERVICES,
            idServiceBound("com.google.android.gms", "com.google.android.gms.ads.identifier.service.AdvertisingIdService", null),
        )
        // AdServices and Huawei in whichever package serves them.
        assertEquals(IdServiceKind.OTHER, idServiceBound("com.google.android.adservices.api", null, "android.adservices.ADID_SERVICE"))
        assertEquals(IdServiceKind.OTHER, idServiceBound("com.android.adservices.api", "com.android.adservices.adid.AdIdService", null))
        assertEquals(IdServiceKind.OTHER, idServiceBound("com.huawei.hwid", null, "com.uodis.opendevice.OPENIDS_SERVICE"))
        assertEquals(IdServiceKind.OTHER, idServiceBound("com.samsung.android.deviceidservice", "com.samsung.android.deviceidservice.DeviceIdService", null))
        assertEquals(IdServiceKind.OTHER, idServiceBound("com.android.creator", null, "android.service.action.msa"))
    }

    @Test
    fun givenAnotherServiceOfTheSamePackages_whenBound_thenItIsNotAnIdService() {
        assertNull(idServiceBound("com.google.android.gms", "com.google.android.gms.chimera.GmsBoundBrokerService", "com.google.android.gms.measurement.START"))
        assertNull(idServiceBound("com.huawei.hwid", null, "com.huawei.push.action.MESSAGING_EVENT"))
        assertNull(idServiceBound("com.example", null, null))
        // An action that names an identifier service only in its package.
        assertNull(idServiceBound("com.example", null, "android.service.action.msa"))
    }

    @Test
    fun givenThePackagesTargets_whenAsked_thenPlayServicesGivesTheIdUnaskedBeforeAndroid13() {
        assertTrue(playServicesGivesIdUnasked(listOf(32)))
        assertTrue(playServicesGivesIdUnasked(listOf(35, 30)))
        assertFalse(playServicesGivesIdUnasked(listOf(33, 36)))
        assertFalse(playServicesGivesIdUnasked(emptyList()))
    }

    @Test
    fun givenAProviderName_whenAsked_thenTheIdProvidersAreKnownWithOrWithoutTheUser() {
        assertTrue(isIdProvider("com.vivo.vms.IdProvider"))
        assertTrue(isIdProvider("0@com.meizu.flyme.openidsdk"))
        assertTrue(isIdProvider("com.miui.idprovider"))
        assertFalse(isIdProvider("settings"))
        assertFalse(isIdProvider("com.example.provider"))
    }
}
