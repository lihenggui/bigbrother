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

package li.mercury.bigbrother.feature.jail.impl

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.report
import li.mercury.bigbrother.core.ui.StatusLine
import li.mercury.bigbrother.core.ui.sandboxedAppSummary
import li.mercury.bigbrother.core.ui.title
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import li.mercury.bigbrother.core.ui.R as UiR

@RunWith(RobolectricTestRunner::class)
class SandboxedAppSummaryTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun givenSeveralThingsToTell_whenSummarised_thenTheMostSeriousIsTold() {
        val process = SandboxItem.ROOT_STATE to setOf(SandboxPart.DEVICE_STATE)
        val hook = SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK)
        val appOps = SandboxItem.CONTACTS to setOf(SandboxPart.APP_OPS)
        val mounts = SandboxItem.STORAGE to setOf(SandboxPart.MOUNTS)

        val summaries = summarise(
            app(process),
            app(process, hook),
            app(process, hook, appOps, checking = true),
            app(process, hook, appOps, mounts, checking = true),
        )

        val expected = listOf(
            StatusLine(string(UiR.string.jail_not_in_effect_until_app_restart)),
            StatusLine(string(UiR.string.jail_not_in_effect_until_restart)),
            StatusLine(string(UiR.string.jail_checking_app_ops)),
            StatusLine(string(UiR.string.jail_items_not_in_effect, string(SandboxItem.STORAGE.title)), problem = true),
        )
        assertEquals(expected, summaries)
    }

    @Test
    fun givenPartsToldOnce_whenSummarised_thenOnlyWhatIsWrongWithTheAppIsTold() {
        val hook = SandboxItem.DEBUG_STATE to setOf(SandboxPart.USB_STATE_HOOK)
        val appOps = SandboxItem.CONTACTS to setOf(SandboxPart.APP_OPS)
        val mounts = SandboxItem.STORAGE to setOf(SandboxPart.MOUNTS)

        val summaries = summarise(
            app(hook, appOps, checking = true),
            app(hook, appOps, mounts),
            covered = SandboxItem.entries.associateWith { setOf(SandboxPart.USB_STATE_HOOK, SandboxPart.APP_OPS) },
        )

        assertEquals(listOf(null, StatusLine(string(UiR.string.jail_items_not_in_effect, string(SandboxItem.STORAGE.title)), problem = true)), summaries)
    }

    private fun summarise(vararg apps: SandboxedApp, covered: Map<SandboxItem, Set<SandboxPart>> = emptyMap()): List<StatusLine?> {
        var summaries = emptyList<StatusLine?>()
        composeRule.setContent { summaries = apps.map { sandboxedAppSummary(it, global = emptyMap(), it.report(SystemHooks(it.hookHealth, HookScope.SELECTED), covered)) } }
        composeRule.waitForIdle()
        return summaries
    }

    /** An app whose items in [unmet] are on and lack those parts, under an older hook. */
    private fun app(vararg unmet: Pair<SandboxItem, Set<SandboxPart>>, checking: Boolean = false) = SandboxedApp(
        uid = 10156,
        packageName = "com.example.notes",
        enabled = true,
        created = 0,
        settings = emptyMap(),
        items = unmet.associate { (item, _) -> item to SandboxMode.ON },
        unmet = unmet.toMap(),
        hookHealth = mapOf(SandboxPart.ANDROID_ID_HOOK to SandboxHookState.WORKING, SandboxPart.USB_STATE_HOOK to SandboxHookState.NOT_LOADED),
        appOpsChecking = checking,
    )

    private fun string(id: Int, vararg args: Any) = composeRule.activity.getString(id, *args)
}
