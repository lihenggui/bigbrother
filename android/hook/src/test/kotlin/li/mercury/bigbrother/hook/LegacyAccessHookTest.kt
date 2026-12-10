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

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LegacyAccessHookTest {
    private val directory = Files.createTempDirectory("legacy").toFile()
    private val file = File(directory, "big_brother_sandbox")

    // PackageManager.PERMISSION_GRANTED and DENIED, AppOpsManager.MODE_IGNORED.
    private val granted = 0
    private val denied = -1
    private val ignored = 1

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun list(): SandboxList {
        val temporary = File(directory, "big_brother_sandbox.tmp")
        temporary.writeText(
            "1010205 0000000000000001\nitems 1010205 device_ids\nwithhold 1010205 $READ_PRIVILEGED_PHONE_STATE\n" +
                "10206 0000000000000002\nitems 10206 none\nwithhold 10206 android.permission.DUMP\n",
        )
        check(temporary.renameTo(file))
        return SandboxList(file, {}, { _, _ -> }).apply { reload() }
    }

    private fun ask(hooker: LegacyAccessHooker, uid: Int): Pair<Any?, Int> {
        val chain = TestHookChain(listOf("com.example.ids", "getImei", null, 4242, uid)) { granted }
        return hooker.intercept(chain) to chain.originalCalls
    }

    @Test
    fun givenAnAppWithTheDeviceIdentifiersKept_whenTelephonyAsks_thenItIsRefusedBothWithoutTheSystemAsked() {
        val list = list()
        // The identifiers refused, and the number as an app op not allowed,
        // which telephony gives as no number rather than an exception.
        val identifiers = checkNotNull(LegacyAccessChecks.refusal("checkDeviceIdentifierAccess"))
        val number = checkNotNull(LegacyAccessChecks.refusal("checkPhoneNumberAccess"))
        assertEquals(denied to 0, ask(LegacyAccessHooker(SandboxHook.Health {}, list, identifiers), 1_010_205))
        assertEquals(ignored to 0, ask(LegacyAccessHooker(SandboxHook.Health {}, list, number), 1_010_205))
    }

    @Test
    fun givenAnAppWithTheDeviceIdentifiersKept_whenThePhoneAsksIfItHoldsReadPhoneNumbers_thenOnlyThePhoneIsRefused() {
        val snapshot = list().snapshot
        val numbers = "android.permission.READ_PHONE_NUMBERS"
        val phone = 1001
        assertTrue(refusesNumberToPhone(snapshot, numbers, 1_010_205, phone))
        // The app itself, the system, another permission, another app.
        assertFalse(refusesNumberToPhone(snapshot, numbers, 1_010_205, 1_010_205))
        assertFalse(refusesNumberToPhone(snapshot, numbers, 1_010_205, 1000))
        assertFalse(refusesNumberToPhone(snapshot, "android.permission.READ_SMS", 1_010_205, phone))
        assertFalse(refusesNumberToPhone(snapshot, numbers, 10_206, phone))
    }

    @Test
    fun givenAnotherAppOrUser_whenTelephonyAsks_thenTheSystemAnswers() {
        val hooker = LegacyAccessHooker(SandboxHook.Health {}, list(), denied)
        for (uid in listOf(10_205, 10_206, 10_207)) {
            assertEquals(granted to 1, ask(hooker, uid))
        }
    }

    @Test
    fun givenLegacyAccessChecks_whenMatched_thenOnlyThePackageMessageFeaturePidAndUidShape() {
        val strings = listOf("java.lang.String", "java.lang.String", "java.lang.String")
        assertTrue(isLegacyAccessCheck(HookSignature("int", strings + listOf("int", "int"))))
        assertFalse(isLegacyAccessCheck(HookSignature("boolean", strings + listOf("int", "int"))))
        assertFalse(isLegacyAccessCheck(HookSignature("int", strings.drop(1) + listOf("int", "int"))))
    }
}
