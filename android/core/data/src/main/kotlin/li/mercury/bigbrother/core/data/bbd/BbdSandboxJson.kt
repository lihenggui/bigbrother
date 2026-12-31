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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart

@Serializable
private data class RawSandboxGlobal(
    val items: JsonObject,
    val auto: Boolean,
)

@Serializable
private data class RawSandboxAuto(
    val auto: Boolean,
)

@Serializable
private data class RawSandboxReleaseAll(
    val failed: List<JsonElement>,
)

@Serializable
private data class RawSandboxHookStatus(
    @SerialName("android_id") val androidId: Boolean,
    @SerialName("app_list") val appList: Boolean,
    @SerialName("uri_grants") val uriGrants: Boolean,
    @SerialName("ad_id") val adId: Boolean,
    val permissions: Boolean,
    @SerialName("legacy_access") val legacyAccess: Boolean = false,
    val projection: Boolean = false,
    val groups: Boolean = false,
    @SerialName("kept_answers") val keptAnswers: Boolean = false,
    val health: JsonObject = JsonObject(emptyMap()),
)

@Serializable
private data class RawSandboxStatus(
    val gate: Boolean,
    @SerialName("appops") val appOps: Boolean,
    val hook: RawSandboxHookStatus,
    @SerialName("new_apps_pending") val newAppsPending: Int,
    @SerialName("new_apps_failed") val newAppsFailed: Int = 0,
    @SerialName("new_apps_held") val newAppsHeld: Boolean,
    val network: Boolean,
    @SerialName("net_record") val netRecord: Boolean,
    @SerialName("dns_names") val dnsNames: Boolean,
    val traffic: Boolean,
    @SerialName("exceeding_chips") val exceedingChips: List<String> = emptyList(),
)

@Serializable
private data class RawSandboxAppsList(
    val apps: List<RawSandboxedApp>,
    @SerialName("hook_health") val hookHealth: JsonObject = JsonObject(emptyMap()),
)

@Serializable
private data class RawClipboardChoice(
    val allowed: Boolean,
    @SerialName("until_ms") val untilMs: Long,
)

@Serializable
private data class RawSandboxedApp(
    val uid: Int,
    @SerialName("package") val packageName: String,
    val enabled: Boolean,
    val created: Long,
    val settings: JsonObject,
    val items: JsonObject,
    val unmet: JsonObject = JsonObject(emptyMap()),
    @SerialName("appops_checking") val appOpsChecking: Boolean = false,
    @SerialName("network_rules") val networkRules: Int,
    @SerialName("name_rules_not_in_effect") val nameRulesNotInEffect: Int = 0,
    @SerialName("recording_since") val recordingSince: Long? = null,
    @SerialName("install_id") val installId: String = "",
    @SerialName("clipboard_choice") val clipboardChoice: RawClipboardChoice? = null,
    @SerialName("clipboard_write_choice") val clipboardWriteChoice: RawClipboardChoice? = null,
    @SerialName("auto_isolated_at") val autoIsolatedAt: Long? = null,
    val folders: List<String> = emptyList(),
)

@Serializable
private data class RawSandboxRecent(
    val items: JsonObject,
)

@Serializable
private data class RawSandboxRecentApps(
    val apps: List<RawSandboxRecentApp>,
)

@Serializable
private data class RawSandboxRecentApp(
    val uid: Int,
    val items: JsonObject,
)

@Serializable
internal data class SandboxImportHeader(
    val uid: Int,
    @SerialName("package") val packageName: String,
    @SerialName("install_id") val installId: String,
    val name: String,
    val size: Long? = null,
)

internal fun parseBbdSandboxGlobal(raw: String): BbdSandboxGlobal {
    val decoded = bbdJson.decodeFromString<RawSandboxGlobal>(raw)
    return BbdSandboxGlobal(items = decoded.items.toModes(), auto = decoded.auto)
}

internal fun parseBbdSandboxAuto(raw: String): Boolean = bbdJson.decodeFromString<RawSandboxAuto>(raw).auto

internal fun parseBbdSandboxReleaseResult(raw: String): BbdSandboxReleaseResult = BbdSandboxReleaseResult(failedCount = bbdJson.decodeFromString<RawSandboxReleaseAll>(raw).failed.size)

internal fun parseBbdSandboxStatus(raw: String): BbdSandboxStatus {
    val decoded = bbdJson.decodeFromString<RawSandboxStatus>(raw)
    val hook = decoded.hook
    return BbdSandboxStatus(
        gate = decoded.gate,
        appOps = decoded.appOps,
        androidIdHook = hook.androidId,
        appListHook = hook.appList,
        uriGrantsHook = hook.uriGrants,
        adIdHook = hook.adId,
        permissionsHook = hook.permissions,
        legacyAccessHook = hook.legacyAccess,
        projectionHook = hook.projection,
        groupsHook = hook.groups,
        keptAnswersHook = hook.keptAnswers,
        newAppsPending = decoded.newAppsPending,
        newAppsFailed = decoded.newAppsFailed,
        newAppsHeld = decoded.newAppsHeld,
        network = decoded.network,
        netRecord = decoded.netRecord,
        dnsNames = decoded.dnsNames,
        traffic = decoded.traffic,
        hookHealth = hook.health.toHookHealth(),
        exceedingChips = decoded.exceedingChips.mapNotNullTo(mutableSetOf(), Chip::fromId),
    )
}

internal fun parseBbdSandboxedApps(raw: String): List<BbdSandboxedApp> {
    val listed = bbdJson.decodeFromString<RawSandboxAppsList>(raw)
    val hookHealth = listed.hookHealth.toHookHealth()
    return listed.apps.map { app ->
        BbdSandboxedApp(
            uid = app.uid,
            packageName = app.packageName,
            enabled = app.enabled,
            created = app.created,
            settings = app.settings.toModes(),
            items = app.items.toModes(),
            unmet = app.unmet.toParts(),
            appOpsChecking = app.appOpsChecking,
            hookHealth = hookHealth,
            networkRules = app.networkRules,
            nameRulesNotInEffect = app.nameRulesNotInEffect,
            recordingSince = app.recordingSince,
            installId = app.installId,
            clipboardDecision = app.clipboardChoice?.let { ClipboardDecision(it.allowed, it.untilMs) },
            clipboardWriteDecision = app.clipboardWriteChoice?.let { ClipboardDecision(it.allowed, it.untilMs) },
            autoIsolatedAt = app.autoIsolatedAt,
            sharedFolders = app.folders,
        )
    }
}

/** Latest access timestamps by sandbox item; unknown item ids are ignored. */
internal fun parseSandboxRecentActivity(raw: String): Map<SandboxItem, Long> = bbdJson.decodeFromString<RawSandboxRecent>(raw).items.toTimestamps()

/** [parseSandboxRecentActivity] of every isolated app that asked for anything, by uid. */
internal fun parseSandboxRecentActivities(raw: String): Map<Int, Map<SandboxItem, Long>> = bbdJson.decodeFromString<RawSandboxRecentApps>(raw).apps.associate { it.uid to it.items.toTimestamps() }

private fun JsonObject.toTimestamps(): Map<SandboxItem, Long> = entries.mapNotNull { (key, value) ->
    val item = SandboxItem.fromId(key) ?: return@mapNotNull null
    val ts = (value as? JsonPrimitive)?.longOrNull ?: throw SerializationException("expected timestamp for $key")
    item to ts
}.toMap()

private fun JsonObject.toHookHealth(): Map<SandboxPart, SandboxHookState> = entries.mapNotNull { (key, value) ->
    val part = SandboxPart.fromId(key) ?: return@mapNotNull null
    val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
    val state = SandboxHookState.fromId(id) ?: return@mapNotNull null
    part to state
}.toMap()

/** Items and the parts of each not in place; what this build doesn't know is left out. */
private fun JsonObject.toParts(): Map<SandboxItem, Set<SandboxPart>> = entries.mapNotNull { (key, value) ->
    val item = SandboxItem.fromId(key) ?: return@mapNotNull null
    val names = value.requireArray()
    item to names.mapNotNullTo(mutableSetOf()) { element ->
        val primitive = element as? JsonPrimitive ?: throw SerializationException("expected string in unmet[$key]")
        if (!primitive.isString) throw SerializationException("expected string in unmet[$key]")
        SandboxPart.fromId(primitive.content)
    }
}.toMap()

/** Items and modes by name; what this build doesn't know is left out. */
private fun JsonObject.toModes(): Map<SandboxItem, SandboxMode> = entries.mapNotNull { (key, value) ->
    val item = SandboxItem.fromId(key) ?: return@mapNotNull null
    val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
    val mode = SandboxMode.fromId(id) ?: return@mapNotNull null
    if (mode is SandboxMode.Allow && item != SandboxItem.INSTALLED_APPS) return@mapNotNull null
    if (mode is SandboxMode.SelectedContacts && item != SandboxItem.CONTACTS) return@mapNotNull null
    if (mode is SandboxMode.Processor && item != SandboxItem.CPU_INFO) return@mapNotNull null
    item to mode
}.toMap()
