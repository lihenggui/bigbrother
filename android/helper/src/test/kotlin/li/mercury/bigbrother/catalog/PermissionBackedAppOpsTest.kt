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

package li.mercury.bigbrother.catalog

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_REVOKED_COMPAT
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.FLAG_USER_SET
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.ACCESS_MEDIA_LOCATION
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.ACCESS_MEDIA_LOCATION_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.ALL_FILES_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.BACKGROUND
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.CLIPBOARD_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.COARSE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.CONTACTS
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.FINE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.PACKAGE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_EXTERNAL_STORAGE_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_AUDIO
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_AUDIO_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_IMAGES
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_IMAGES_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VIDEO
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VIDEO_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VISUAL_USER_SELECTED
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.UID
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.WRITE_EXTERNAL_STORAGE_OP_NAME
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression tests for Android 15–17 permission-backed `AppOpService` behavior,
 * where `getNonDefaultUidModes()` leaks stale persisted `appIdPolicy` modes
 * whenever the real permission-derived mode equals `opToDefaultMode`.
 */
class PermissionBackedAppOpsTest {
    @Test
    fun givenStalePersistedIgnoreAndDefaultSaved_whenDisablingSandbox_thenRestoresInOneWriteWithoutRetry() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.pmGrant(READ_MEDIA_VIDEO)
        android.pmGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        // Simulate upgrade state from Android 14–16: app was isolated before upgrade,
        // leaving stale ignore in persisted appIdPolicy and REVOKED_COMPAT set.
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        android.seedPersistedMode(READ_MEDIA_VIDEO_OP_NAME, MODE_IGNORED)
        android.seedPersistedMode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME, MODE_IGNORED)
        android.seedFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.seedFlag(READ_MEDIA_VIDEO, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.seedFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)

        val handler = AppOpsGuardHandler(android, supervised = true)
        val restore = listOf(
            "$READ_MEDIA_IMAGES_OP_NAME=default/0",
            "$READ_MEDIA_VIDEO_OP_NAME=default/0",
            "$READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME=default/0",
            "$ALL_FILES_OP_NAME=default",
            "$CLIPBOARD_OP_NAME=default",
        ).joinToString(",")
        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $restore")!!)

        assertEquals("restored $UID", android.printed.last())
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VIDEO_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertFalse(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
        assertFalse(android.hasFlag(READ_MEDIA_VIDEO, FLAG_REVOKED_COMPAT))
        assertFalse(android.hasFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT))
        // Exactly one restoration write per granted media op (no retry loop).
        assertEquals(1, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])
        assertEquals(1, android.effectiveChanges[READ_MEDIA_IMAGES_OP_NAME])
        assertEquals(1, android.blockedRuntimeUidModeWrites[READ_MEDIA_IMAGES_OP_NAME])
        assertEquals(1, android.helperWrites[READ_MEDIA_VIDEO_OP_NAME])
        assertEquals(1, android.helperWrites[READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME])
        // Raw getUidOps still leaks the stale persisted ignore even after successful restore.
        val imagesSwitch = android.resolve(READ_MEDIA_IMAGES_OP_NAME)!!.switchCode
        assertEquals(MODE_IGNORED, android.uidModes(UID, intArrayOf(imagesSwitch))[imagesSwitch])
    }

    @Test
    fun givenStalePersistedIgnoreAndEffectiveAllow_whenCapturingAndHolding_thenSavesDefaultAndActuallyEnforces() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        // Before Jail, the app actually has access even though getUidOps leaks stale ignore.
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        val imagesSwitch = android.resolve(READ_MEDIA_IMAGES_OP_NAME)!!.switchCode
        assertEquals(MODE_IGNORED, android.uidModes(UID, intArrayOf(imagesSwitch))[imagesSwitch])

        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=default/0", android.printed.last())
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_IMAGES_OP_NAME, 0))

        // Holding MUST write once instead of trusting stale ignore and falsely reporting held.
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertTrue(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
        assertEquals(1, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])
        assertEquals("unheld $UID -", android.printed.last { it.startsWith("unheld ") })

        // Steady-state verify writes nothing more.
        handler.checkAll()
        assertEquals(1, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])

        // After helper restart and a user regrant in Settings, verify must detect effective allow
        // despite stale persisted ignore and re-enforce in one write.
        val restarted = AppOpsGuardHandler(android, supervised = true)
        android.settingsGrant(READ_MEDIA_IMAGES)
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        restarted.handle(AppOpsGuardProtocol.parseCommand("verify $UID $READ_MEDIA_IMAGES_OP_NAME=1")!!)
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertTrue(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
        assertEquals(2, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])
    }

    @Test
    fun givenGenuineUserIgnoreAndDeniedOps_whenEnablingAndDisabling_thenPreservesUserIgnoreWithZeroWrites() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.userSetsMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        // READ_MEDIA_VIDEO stays denied.
        assertTrue(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))

        val handler = AppOpsGuardHandler(android, supervised = true)
        val targets = "$READ_MEDIA_IMAGES_OP_NAME=1,$READ_MEDIA_VIDEO_OP_NAME=1"
        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $targets")!!, transaction = true)
        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1/0,$READ_MEDIA_VIDEO_OP_NAME=1/1", android.printed.last())

        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $targets")!!, transaction = true)
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_IMAGES_OP_NAME, 0))
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_VIDEO_OP_NAME, 0))

        handler.handle(
            AppOpsGuardProtocol.parseCommand("restore $UID $READ_MEDIA_IMAGES_OP_NAME=1/0,$READ_MEDIA_VIDEO_OP_NAME=1/1")!!,
        )
        assertEquals("restored $UID", android.printed.last())
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertTrue(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_VIDEO_OP_NAME))
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_IMAGES_OP_NAME, 0))
        assertEquals(0, android.helperWrites.getOrDefault(READ_MEDIA_VIDEO_OP_NAME, 0))
    }

    @Test
    fun givenOmittedDeniedLegacyStorageOps_whenDisabling_thenSucceedsWithoutWritingDeniedRuntimeOps() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.pmGrant(READ_MEDIA_VIDEO)
        android.pmGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        android.seedPersistedMode(READ_EXTERNAL_STORAGE_OP_NAME, MODE_IGNORED)
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        android.seedFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.seedFlag(READ_MEDIA_VIDEO, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.seedFlag(READ_MEDIA_VISUAL_USER_SELECTED, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)

        val handler = AppOpsGuardHandler(android, supervised = true)
        // Mirrors daemon `saved_values_of`: omitted legacy storage ops arrive as bare `default`.
        val restore = listOf(
            "$READ_EXTERNAL_STORAGE_OP_NAME=default",
            "$WRITE_EXTERNAL_STORAGE_OP_NAME=default",
            "$ALL_FILES_OP_NAME=default",
            "$READ_MEDIA_IMAGES_OP_NAME=default/0",
            "$READ_MEDIA_VIDEO_OP_NAME=default/0",
            "$READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME=default/0",
            "$CLIPBOARD_OP_NAME=default",
        ).joinToString(",")
        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $restore")!!)

        assertEquals("restored $UID", android.printed.last())
        assertEquals(0, android.helperWrites.getOrDefault(READ_EXTERNAL_STORAGE_OP_NAME, 0))
        assertEquals(0, android.helperWrites.getOrDefault(WRITE_EXTERNAL_STORAGE_OP_NAME, 0))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VIDEO_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
    }

    @Test
    fun givenSuspendedAppOrPackageDenial_whenRestoringWithEnabledMapping_thenStillRestoresUidMode() {
        for (mode in listOf("suspended", "package")) {
            val android = FakeAndroid(permissionBackedRuntimeOps = true)
            android.pmGrant(READ_MEDIA_IMAGES)
            android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
            android.seedFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
            if (mode == "suspended") {
                android.suspendedOps += READ_MEDIA_IMAGES_OP_NAME
            } else {
                android.setPackageMode(PACKAGE, READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
            }

            val handler = AppOpsGuardHandler(android, supervised = true)
            handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $READ_MEDIA_IMAGES_OP_NAME=default/0")!!)

            assertEquals("restored $UID", android.printed.last(), mode)
            assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME), mode)
            assertFalse(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT), mode)
            assertEquals(1, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME], mode)
        }
    }

    @Test
    fun givenApi35MappingFlagVariations_whenReconcilingStaleIgnore_thenFollowsCapabilityPolicy() {
        // Flag disabled: legacy getUidOps behavior preserved.
        val disabled = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.DISABLED
            pmGrant(READ_MEDIA_IMAGES)
            seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        }
        val disabledHandler = AppOpsGuardHandler(disabled, supervised = true)
        disabledHandler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1/0", disabled.printed.last())

        // Flag unknown + positive raw corroboration: stale entry cleared cleanly.
        val unknownCorroborated = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.UNKNOWN
            pmGrant(READ_MEDIA_IMAGES)
            seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        }
        val corroboratedHandler = AppOpsGuardHandler(unknownCorroborated, supervised = true)
        corroboratedHandler.handle(
            AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!,
            transaction = true,
        )
        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=default/0", unknownCorroborated.printed.last())

        // Flag unknown + raw returns ignore (e.g. suspended): unresolved, fails safely without false success.
        val unknownConflict = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.UNKNOWN
            pmGrant(READ_MEDIA_IMAGES)
            seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
            suspendedOps += READ_MEDIA_IMAGES_OP_NAME
        }
        val conflictHandler = AppOpsGuardHandler(unknownConflict, supervised = true)
        assertFailsWith<IllegalStateException> {
            conflictHandler.handle(
                AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!,
                transaction = true,
            )
        }
    }

    @Test
    fun givenAmbiguousCoarseLocationStates_whenReadingUidMode_thenHandlesFullerFallbackConservatively() {
        // Case A: coarse directly denied, fine granted with REVOKED_COMPAT, background granted.
        // Public isGranted(COARSE) and grantedTo(UID) both report granted via fuller fallback,
        // but real coarse mode is MODE_IGNORED.
        val caseA = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            pmGrant(FINE)
            pmGrant(BACKGROUND)
            seedFlag(COARSE, FLAG_USER_SET, FLAG_USER_SET)
            seedFlag(FINE, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        }
        assertTrue(caseA.isGranted(UID, COARSE))
        assertTrue(COARSE in caseA.grantedTo(UID)!!)
        assertEquals(MODE_IGNORED, caseA.mode("android:coarse_location"))
        val readerA = UidModeReader(caseA, RuntimePermissionChanges(caseA))
        val coarseOp = caseA.resolve("android:coarse_location")!!
        assertTrue(coarseOp.switchCode in readerA.read(UID, listOf(coarseOp)).unresolved)

        // Case B: coarse directly granted with clear flags, fine granted with REVOKED_COMPAT,
        // background granted, stale ignore in appIdPolicy -> raw check corroborates MODE_ALLOWED.
        val caseB = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            pmGrant(COARSE)
            pmGrant(FINE)
            pmGrant(BACKGROUND)
            seedFlag(FINE, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
            seedPersistedMode("android:coarse_location", MODE_IGNORED)
        }
        assertTrue(caseB.isGranted(UID, COARSE))
        assertTrue(COARSE in caseB.grantedTo(UID)!!)
        assertEquals(MODE_ALLOWED, caseB.mode("android:coarse_location"))
        val readerB = UidModeReader(caseB, RuntimePermissionChanges(caseB))
        val resultB = readerB.read(UID, listOf(coarseOp))
        assertTrue(resultB.unresolved.isEmpty())
        assertEquals(null, resultB.modes[coarseOp.switchCode])

        // Without background access, neither possible coarse mode equals MODE_ALLOWED,
        // so getNonDefaultUidModes already wrote the exact non-default mode.
        val noBg = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            pmGrant(COARSE)
            pmGrant(FINE)
            seedFlag(FINE, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
            seedPersistedMode("android:coarse_location", MODE_IGNORED)
        }
        assertEquals(MODE_FOREGROUND, noBg.mode("android:coarse_location"))
        val readerNoBg = UidModeReader(noBg, RuntimePermissionChanges(noBg))
        val resultNoBg = readerNoBg.read(UID, listOf(coarseOp))
        assertTrue(resultNoBg.unresolved.isEmpty())
        assertEquals(MODE_FOREGROUND, resultNoBg.modes[coarseOp.switchCode])
    }

    @Test
    fun givenRestrictedPermissionWithBareDefaultRestore_whenDisabling_thenMakesNoFutileWrites() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_EXTERNAL_STORAGE_OP_NAME.let { FakeAndroid.READ_EXTERNAL_STORAGE })
        android.setApplyRestriction(FakeAndroid.READ_EXTERNAL_STORAGE, restricted = true)
        assertEquals(MODE_IGNORED, android.mode(READ_EXTERNAL_STORAGE_OP_NAME))

        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $READ_EXTERNAL_STORAGE_OP_NAME=default")!!)

        assertEquals("restored $UID", android.printed.last())
        assertEquals(0, android.helperWrites.getOrDefault(READ_EXTERNAL_STORAGE_OP_NAME, 0))
        assertFalse(android.hasFlag(FakeAndroid.READ_EXTERNAL_STORAGE, FLAG_REVOKED_COMPAT))
    }

    @Test
    fun givenPermissionServiceUnavailable_whenVerifyingAndCapturing_thenEnforcesOrdinaryOpsAndReportsUnknownUntilReconnected() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(CONTACTS)
        android.seedPersistedMode("android:read_contacts", MODE_IGNORED)
        android.permissionServiceAvailable = false

        val handler = AppOpsGuardHandler(android, supervised = true)
        // Capture must not fabricate bare default or stale 1/0 while permission service is away.
        assertFailsWith<IllegalStateException> {
            handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 android:read_contacts=1")!!, transaction = true)
        }

        // Verify with mixed ordinary + runtime ops enforces clipboard immediately,
        // does not trust stale contacts ignore, and reports unknown readback.
        assertFailsWith<IllegalStateException> {
            handler.handle(AppOpsGuardProtocol.parseCommand("verify $UID $CLIPBOARD_OP_NAME=1,android:read_contacts=1")!!)
        }
        assertEquals(MODE_IGNORED, android.mode(CLIPBOARD_OP_NAME))
        assertEquals(1, android.helperWrites[CLIPBOARD_OP_NAME])
        assertEquals(0, android.helperWrites.getOrDefault("android:read_contacts", 0))

        android.printed.clear()
        handler.checkAll()
        assertEquals(listOf("checking $UID", "unknown-readback $UID"), android.printed)

        // Once permissions reconnect, contacts is enforced in one write and verified cleanly.
        android.permissionServiceAvailable = true
        android.printed.clear()
        handler.checkAll()
        assertEquals(MODE_IGNORED, android.mode("android:read_contacts"))
        assertEquals(1, android.helperWrites["android:read_contacts"])
        assertEquals("unheld $UID -", android.printed.last { it.startsWith("unheld ") })
    }

    @Test
    fun givenUninitializedUidState_whenCapturingDeniedRuntimeOp_thenCapturesIgnoredInsteadOfDefault() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.uidStateInitialized = false
        assertEquals(null, android.uidModeListing(UID, intArrayOf(android.resolve(READ_MEDIA_IMAGES_OP_NAME)!!.switchCode)))

        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)

        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1/1", android.printed.last())
    }

    @Test
    fun givenSilentCompatFlagRefusal_whenRestoring_thenFailsReadbackAndKeepsRecoveryRetryable() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        android.seedFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.refuseCompatFlagChange = true

        val handler = AppOpsGuardHandler(android, supervised = true)
        assertFailsWith<IllegalStateException> {
            handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $READ_MEDIA_IMAGES_OP_NAME=default/0")!!)
        }
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertTrue(android.hasFlag(READ_MEDIA_IMAGES, FLAG_REVOKED_COMPAT))
    }

    @Test
    fun givenMixedLocationPermissionAndOpsRestore_whenRestoring_thenReturnsFinePermissionBeforeDependentOps() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(COARSE)
        android.pmGrant(BACKGROUND)
        // FINE was revoked by Jail (`location=coarse`), while an interrupted recovery also carries
        // location ops to restore alongside FINE.
        android.seedPersistedMode("android:fine_location", MODE_IGNORED)
        android.seedPersistedMode("android:coarse_location", MODE_IGNORED)
        android.seedFlag(COARSE, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)
        android.seedFlag(BACKGROUND, FLAG_REVOKED_COMPAT, FLAG_REVOKED_COMPAT)

        val journaled = mutableListOf<String>()
        val system = object : AppOpsSystem by android {
            override fun restoreItem(name: String, change: () -> Unit) {
                change()
                journaled += name
            }
        }
        val handler = AppOpsGuardHandler(system, supervised = true)
        val restore = "android:coarse_location=default/0,android:fine_location=default/0,$CLIPBOARD_OP_NAME=default,$FINE=granted+user_set"
        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $restore")!!)

        assertEquals("restored $UID", android.printed.last())
        assertTrue(android.isGranted(UID, FINE))
        assertEquals(MODE_ALLOWED, android.mode("android:fine_location"))
        assertEquals(MODE_ALLOWED, android.mode("android:coarse_location"))
        assertTrue(journaled.indexOf(FINE) < journaled.indexOf("android:fine_location"))
        assertTrue(journaled.indexOf(FINE) < journaled.indexOf("android:coarse_location"))
    }

    @Test
    fun givenEmptyRestoreWhileGuardHoldsTakenPermission_whenRestoring_thenRestoresTakenPermissionBaseline() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(FINE)
        android.pmGrant(COARSE)
        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $FINE=revoked")!!)
        assertFalse(android.isGranted(UID, FINE))

        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID")!!)

        assertEquals("restored $UID", android.printed.last())
        assertTrue(android.isGranted(UID, FINE))
        assertFalse(handler.isGuarded(UID))
    }

    @Test
    fun givenInterruptedTransactionWithStaleIgnore_whenRunningUndoAndCheckUndo_thenRestoresAndVerifiesWithZeroCheckWrites() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        val handler = AppOpsGuardHandler(android, supervised = true)

        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        val preimage = android.printed.last().removePrefix("captured $UID 1 ")
        assertEquals("$READ_MEDIA_IMAGES_OP_NAME=default/0", preimage)
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))

        handler.handle(AppOpsGuardProtocol.parseCommand("undo $UID $preimage")!!)
        assertEquals("restored $UID", android.printed.last())
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        val writesAfterUndo = android.helperWrites[READ_MEDIA_IMAGES_OP_NAME]

        handler.handle(AppOpsGuardProtocol.parseCommand("check-undo $UID $preimage")!!)
        assertEquals("restored $UID", android.printed.last())
        assertEquals(writesAfterUndo, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])
    }

    @Test
    fun givenSharedUidWithOneSiblingPackageDenied_whenCorroboratingUnderUnknownMapping_thenOtherSiblingCorroboratesDefault() {
        val sibling = "com.example.sibling"
        val android = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.UNKNOWN
            packages = listOf(PACKAGE, sibling)
            pmGrant(READ_MEDIA_IMAGES)
            seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
            setPackageMode(PACKAGE, READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        }

        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        assertEquals("captured $UID 1 $READ_MEDIA_IMAGES_OP_NAME=default/0", android.printed.last())
    }

    @Test
    fun givenPhotosModeTransitionsWithStaleIgnore_whenSwitchingModes_thenReleasesOnlyVisualMediaOps() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true)
        android.pmGrant(READ_MEDIA_IMAGES)
        android.pmGrant(READ_MEDIA_VIDEO)
        android.pmGrant(READ_MEDIA_AUDIO)
        android.pmGrant(ACCESS_MEDIA_LOCATION)
        android.pmGrant(READ_MEDIA_VISUAL_USER_SELECTED)
        android.seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
        android.seedPersistedMode(READ_MEDIA_VIDEO_OP_NAME, MODE_IGNORED)
        android.seedPersistedMode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME, MODE_IGNORED)

        val daemon = DaemonDouble(android)
        daemon.set("storage", "on")
        daemon.enable()
        daemon.check()
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_AUDIO_OP_NAME))
        assertEquals(1, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])

        daemon.set("storage", "photos")
        daemon.check()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_IMAGES_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VIDEO_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_VISUAL_USER_SELECTED_OP_NAME))
        assertEquals(MODE_IGNORED, android.mode(READ_MEDIA_AUDIO_OP_NAME))
        assertEquals(MODE_IGNORED, android.mode(ACCESS_MEDIA_LOCATION_OP_NAME))
        assertEquals(2, android.helperWrites[READ_MEDIA_IMAGES_OP_NAME])

        daemon.disable()
        assertEquals(MODE_ALLOWED, android.mode(READ_MEDIA_AUDIO_OP_NAME))
        assertEquals(MODE_ALLOWED, android.mode(ACCESS_MEDIA_LOCATION_OP_NAME))
    }

    @Test
    fun givenCoarseFineAndBackgroundGrantedWithStaleCoarseAndPackageDenial_whenDisabledAppliedOffOrUndone_thenAllThreeSucceed() {
        for (action in listOf("disable", "off", "undo")) {
            val android = FakeAndroid(permissionBackedRuntimeOps = true).apply {
                pmGrant(COARSE)
                pmGrant(FINE)
                pmGrant(BACKGROUND)
                seedPersistedMode("android:coarse_location", MODE_IGNORED)
                setPackageMode(PACKAGE, "android:coarse_location", MODE_IGNORED)
            }
            val daemon = DaemonDouble(android)
            when (action) {
                "disable" -> {
                    daemon.enable()
                    daemon.disable()
                }

                "off" -> {
                    daemon.enable()
                    daemon.set("location", "off")
                }

                "undo" -> {
                    val handler = AppOpsGuardHandler(android, supervised = true)
                    val targets = "android:coarse_location=1,android:fine_location=1,android:wifi_scan=1"
                    handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $targets")!!, transaction = true)
                    val preimage = android.printed.last().removePrefix("captured $UID 1 ")
                    handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $targets")!!, transaction = true)
                    handler.handle(AppOpsGuardProtocol.parseCommand("undo $UID $preimage")!!)
                    assertEquals("restored $UID", android.printed.last(), action)
                }
            }
            assertEquals(MODE_ALLOWED, android.mode("android:fine_location"), action)
            assertEquals(MODE_ALLOWED, android.mode("android:coarse_location"), action)
            assertFalse(android.hasFlag(FINE, FLAG_REVOKED_COMPAT), action)
            assertFalse(android.hasFlag(COARSE, FLAG_REVOKED_COMPAT), action)
            assertFalse(android.hasFlag(BACKGROUND, FLAG_REVOKED_COMPAT), action)
        }
    }

    @Test
    fun givenUnresolvedRuntimeOpAndRegrantedPermission_whenChecked_thenStillEnforcesPermissionBeforeReportingUnknown() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.UNKNOWN
            pmGrant(READ_MEDIA_IMAGES)
            seedPersistedMode(READ_MEDIA_IMAGES_OP_NAME, MODE_IGNORED)
            suspendedOps += READ_MEDIA_IMAGES_OP_NAME
        }
        val handler = AppOpsGuardHandler(android, supervised = true)
        assertFailsWith<IllegalStateException> {
            handler.handle(AppOpsGuardProtocol.parseCommand("verify $UID $READ_MEDIA_IMAGES_OP_NAME=1,$FINE=revoked")!!)
        }
        android.pmGrant(FINE)
        android.printed.clear()

        // First check observes regrant, reports reverted choice, and reports unknown-readback.
        handler.checkAll()
        val reverted = android.printed.single { it.startsWith("reverted $UID $FINE=") }
        assertEquals("unknown-readback $UID", android.printed.last())
        assertTrue(android.isGranted(UID, FINE))

        // Once the daemon persists the observed choice, the next check revokes FINE even while
        // the media op remains unresolved.
        handler.handle(AppOpsGuardProtocol.parseCommand(reverted.replaceFirst("reverted", "persisted"))!!)
        android.printed.clear()
        handler.checkAll()
        assertFalse(android.isGranted(UID, FINE))
        assertEquals(1, android.revocations[FINE])
        assertEquals("unknown-readback $UID", android.printed.last())
    }

    @Test
    fun givenUnknownMappingAndUninitializedUidState_whenCapturingDeniedRuntimeOp_thenFailsSafelyInsteadOfFabricatingDefault() {
        val android = FakeAndroid(permissionBackedRuntimeOps = true).apply {
            runtimeAppOpMappingOverride = RuntimeAppOpMapping.UNKNOWN
            uidStateInitialized = false
            rawReturnsDefaultWithoutUidState = true
        }
        val handler = AppOpsGuardHandler(android, supervised = true)
        assertFailsWith<IllegalStateException> {
            handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $READ_MEDIA_IMAGES_OP_NAME=1")!!, transaction = true)
        }
    }

    @Test
    fun givenLegacyAndroidWithApplyRestrictionOnGrantedStorage_whenRestoringBareDefault_thenPreservesLegacyAllowRestoration() {
        val android = FakeAndroid(permissionBackedRuntimeOps = false)
        android.pmGrant(FakeAndroid.READ_EXTERNAL_STORAGE)
        android.setApplyRestriction(FakeAndroid.READ_EXTERNAL_STORAGE, restricted = true)
        assertEquals(MODE_ALLOWED, android.mode(READ_EXTERNAL_STORAGE_OP_NAME))

        val handler = AppOpsGuardHandler(android, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("verify $UID $READ_EXTERNAL_STORAGE_OP_NAME=1")!!)
        assertEquals(MODE_IGNORED, android.mode(READ_EXTERNAL_STORAGE_OP_NAME))
        assertTrue(android.hasFlag(FakeAndroid.READ_EXTERNAL_STORAGE, FLAG_REVOKED_COMPAT))

        handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $READ_EXTERNAL_STORAGE_OP_NAME=default")!!)
        assertEquals("restored $UID", android.printed.last())
        assertEquals(MODE_ALLOWED, android.mode(READ_EXTERNAL_STORAGE_OP_NAME))
        assertFalse(android.hasFlag(FakeAndroid.READ_EXTERNAL_STORAGE, FLAG_REVOKED_COMPAT))
    }
}
