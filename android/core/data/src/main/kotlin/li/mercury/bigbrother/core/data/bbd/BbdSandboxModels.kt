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

import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp

internal data class BbdSandboxReleaseResult(val failedCount: Int)

internal data class BbdSandboxGlobal(
    val items: Map<SandboxItem, SandboxMode>,
    val auto: Boolean,
)

internal data class BbdSandboxedApp(
    val uid: Int,
    val packageName: String,
    val enabled: Boolean,
    val created: Long,
    val settings: Map<SandboxItem, SandboxMode>,
    val items: Map<SandboxItem, SandboxMode>,
    val unmet: Map<SandboxItem, Set<SandboxPart>>,
    val appOpsChecking: Boolean,
    val networkRules: Int,
    val recordingSince: Long?,
    val nameRulesNotInEffect: Int = 0,
    val hookHealth: Map<SandboxPart, SandboxHookState> = emptyMap(),
    val installId: String = "",
    val autoIsolatedAt: Long? = null,
    val clipboardDecision: ClipboardDecision? = null,
    val clipboardWriteDecision: ClipboardDecision? = null,
    val sharedFolders: List<String> = emptyList(),
)

internal fun BbdSandboxedApp.asExternalModel(): SandboxedApp = SandboxedApp(
    uid = uid,
    packageName = packageName,
    enabled = enabled,
    created = created,
    settings = settings,
    items = items,
    unmet = unmet,
    appOpsChecking = appOpsChecking,
    networkRules = networkRules,
    nameRulesNotInEffect = nameRulesNotInEffect,
    recordingSince = recordingSince,
    hookHealth = hookHealth,
    installId = installId,
    autoIsolatedAt = autoIsolatedAt,
    clipboardDecision = clipboardDecision,
    clipboardWriteDecision = clipboardWriteDecision,
    sharedFolders = sharedFolders,
)

internal data class BbdSandboxStatus(
    val gate: Boolean,
    val appOps: Boolean,
    val androidIdHook: Boolean,
    val appListHook: Boolean,
    val uriGrantsHook: Boolean,
    val adIdHook: Boolean,
    val permissionsHook: Boolean,
    val legacyAccessHook: Boolean = permissionsHook,
    val projectionHook: Boolean = permissionsHook,
    val groupsHook: Boolean = permissionsHook,
    val keptAnswersHook: Boolean = permissionsHook,
    val newAppsPending: Int,
    val newAppsHeld: Boolean,
    val network: Boolean,
    val netRecord: Boolean,
    val dnsNames: Boolean,
    val traffic: Boolean,
    val newAppsFailed: Int = 0,
    val hookHealth: Map<SandboxPart, SandboxHookState> = emptyMap(),
    val exceedingChips: Set<Chip> = emptySet(),
)

internal fun BbdSandboxStatus.asExternalModel(): SandboxStatus = SandboxStatus(
    gate = gate,
    appOps = appOps,
    androidIdHook = androidIdHook,
    appListHook = appListHook,
    uriGrantsHook = uriGrantsHook,
    adIdHook = adIdHook,
    permissionsHook = permissionsHook,
    legacyAccessHook = legacyAccessHook,
    projectionHook = projectionHook,
    groupsHook = groupsHook,
    keptAnswersHook = keptAnswersHook,
    newAppsPending = newAppsPending,
    newAppsFailed = newAppsFailed,
    newAppsHeld = newAppsHeld,
    network = network,
    netRecord = netRecord,
    dnsNames = dnsNames,
    traffic = traffic,
    hookHealth = hookHealth,
    exceedingChips = exceedingChips,
)
