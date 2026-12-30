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

import li.mercury.bigbrother.core.model.SandboxMode.SelectedContacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ContactPoliciesTest {
    @Test fun givenSharedProtocolCases_whenParsing_thenOnlyCanonicalGrantsAreReturned() {
        for (case in protocolCases("contact-selection.txt", setOf("line", "bad"), setOf("canonical"))) {
            val expected = if (case.type == "line") case.get("canonical") ?: case.line else null
            assertEquals(expected, SelectedContacts.parse(case.line)?.id)
        }
    }

    private val token = "a".repeat(32)
    private val rule = "10100 $token selected:"
    private var now = 5000L
    private var alive = true
    private var changes = 0
    private val policies = ContactPolicies({ now }, { changes++ })
    private val owner = Any()
    private fun publish(text: String = rule) = policies.exchange("apply", text, now, owner) { alive }

    @Test fun givenActiveRules_whenAnotherOwnerChecksAvailability_thenTheRulesAndExpiryStayIntact() {
        assertEquals("10100", publish())
        now += 1000
        assertEquals("-", policies.exchange("check", "", now, Any()) { true })
        assertNotNull(policies.active(10100))
        assertEquals(1, changes)
        now = 5000L + CONTACT_LEASE_MS
        assertNull(policies.active(10100))
    }

    @Test fun givenAnOwnerChange_whenALateDeathCallbackArrives_thenOnlyTheCurrentOwnerCanReleaseTheView() {
        publish()
        val replacement = Any()
        policies.exchange("apply", rule, now, replacement) { true }
        policies.end(owner)
        assertNotNull(policies.active(10100))
        policies.end(replacement)
        policies.end(replacement)
        assertNull(policies.active(10100))
        assertEquals(3, changes)
    }

    @Test fun givenTwoRenewals_whenTheHelperDiesOrTimeRunsOut_thenTheOriginalBehaviorReturnsWithoutNewDiskReads() {
        assertEquals("10100", publish())
        assertNull(policies.active(10101))
        assertNotNull(policies.active(10100))
        now += 10000
        publish()
        assertEquals(1, changes)
        alive = false
        assertNull(policies.active(10100))
        alive = true
        now += 30000
        assertNull(policies.active(10100))
        assertEquals("-", policies.exchange("check", rule, now, owner) { true })
        assertEquals("10100", publish())
        assertEquals(2, changes)
        publish("")
        assertNull(policies.active(10100))
        assertEquals(3, changes)
    }

    @Test fun givenAProjectionFailure_whenRenewing_thenOnlyTheFailedRuleStaysOutUntilReplaced() {
        val both = rule + "\n" + rule.replace("10100", "10101")
        publish(both)
        val failed = assertNotNull(policies.active(10100))
        policies.failed(10100, failed)
        assertNull(policies.active(10100))
        assertNotNull(policies.leased(10100))
        assertEquals("10101", publish(both))
        assertEquals("10100", publish(rule.replace(token, "b".repeat(32))))
        policies.failed(10100, failed)
        assertNotNull(policies.active(10100))
    }

    @Test fun givenInvalidOrLateInput_whenUpdating_thenNoPartialRulesArePublished() {
        publish()
        for (bad in listOf("invalid", rule + "\n" + rule, rule.replace("10100", "110100"), rule + "garbage")) {
            assertFailsWith<IllegalArgumentException> { publish(bad) }
        }
        assertFailsWith<IllegalArgumentException> { policies.exchange("apply", "", 0L, owner) { true } }
        assertNotNull(policies.active(10100))
        assertEquals(1, changes)
    }
}
