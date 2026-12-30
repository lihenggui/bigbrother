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

import android.content.Intent
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class UsbStateHookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val list by lazy {
        val file = temporary.newFile().apply { writeText("10205 00000000000000aa\nitems 10205 debug_state\n10206 00000000000000bb\n") }
        SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
    }

    private fun usbState(vararg functions: String) = Intent("android.hardware.usb.action.USB_STATE").apply {
        putExtra("connected", true)
        for (function in functions) putExtra(function, true)
    }

    private fun Intent.functions(): Set<String> = extras!!.keySet() - "connected"

    private val rule by lazy { UsbStateRule(list) }

    private fun withoutDebugging(intent: Intent): Intent = checkNotNull(rule.shown(intent, 10_205))

    @Test
    fun givenDebuggingOn_whenTakenOutOfTheUsbState_thenItReadsAsWithDebuggingOff() {
        assertEquals(setOf("mtp"), withoutDebugging(usbState("adb")).functions())
        assertEquals(setOf("mtp"), withoutDebugging(usbState("mtp", "adb")).functions())
        assertEquals(setOf("rndis"), withoutDebugging(usbState("rndis", "adb")).functions())
        assertTrue(withoutDebugging(usbState("adb")).getBooleanExtra("connected", false))
    }

    @Test
    fun givenNothingOfDebugging_whenLookedAt_thenTheIntentDoesNotTell() {
        assertTrue(rule.concerns(usbState("adb")))
        assertFalse(rule.concerns(usbState("mtp")))
        assertFalse(rule.concerns(Intent("com.example.OTHER").putExtra("adb", true)))
        assertFalse(rule.concerns(Intent()))
    }

    @Test
    fun givenTheSystemsIntent_whenAnswered_thenOnlyTheAppItIsHiddenFromGetsACopy() {
        val sticky = usbState("adb")
        val health = SandboxHook.Health {}
        fun answer(uid: Int) = BroadcastAnswerHooker(health, rule) { uid }.intercept(TestHookChain { sticky })

        assertEquals(setOf("mtp"), (answer(10_205) as Intent).functions())
        assertSame(sticky, answer(10_206))
        assertSame(sticky, answer(1_000))
        assertEquals(setOf("adb"), sticky.functions())
    }

    @Test
    fun givenADelivery_whenItIsForTheApp_thenOnlyTheIntentIsReplaced() {
        val sent = usbState("adb")
        fun chain() = TestHookChain(listOf("process", "receiver", sent, 7)) { "sent as it was" }
        fun deliver(chain: TestHookChain, uid: Int?) = BroadcastDeliveryHooker(SandboxHook.Health {}, rule, intentAt = 2) { uid }.intercept(chain)

        val hidden = chain()
        hidden.substituted = { arguments ->
            assertEquals(listOf("process", "receiver", 7), listOf(arguments[0], arguments[1], arguments[3]))
            assertEquals(setOf("mtp"), (arguments[2] as Intent).functions())
            "sent without debugging"
        }
        assertEquals("sent without debugging", deliver(hidden, 10_205))
        assertEquals("sent as it was", deliver(chain(), 10_206))
        // The receiver is not in an app's process.
        assertEquals("sent as it was", deliver(chain(), null))
        assertEquals(setOf("adb"), sent.functions())
    }

    @Test
    fun givenABrokenLookup_whenDelivered_thenTheBroadcastGoesOutOnceAndTheHookStops() {
        val health = SandboxHook.Health {}
        val sent = usbState("adb")
        val answered = TestHookChain { sent }
        assertSame(sent, BroadcastAnswerHooker(health, rule) { error("no uid") }.intercept(answered))
        assertEquals(1, answered.originalCalls)
        assertFalse(health.active)

        val broken = SandboxHook.Health {}
        val delivered = TestHookChain(listOf(sent)) { null }
        BroadcastDeliveryHooker(broken, rule, intentAt = 0) { error("no uid") }.intercept(delivered)
        assertEquals(1, delivered.originalCalls)
        assertEquals(HookState.DEGRADED, broken.state)
    }

    @Test
    fun givenTheSystemRefuses_whenRegistered_thenTheAppGetsTheRefusal() {
        val health = SandboxHook.Health {}
        val refused = TestHookChain { throw SecurityException("denied") }
        assertFailsWith<SecurityException> { BroadcastAnswerHooker(health, rule) { 10_205 }.intercept(refused) }
        assertTrue(health.active)
    }
}
