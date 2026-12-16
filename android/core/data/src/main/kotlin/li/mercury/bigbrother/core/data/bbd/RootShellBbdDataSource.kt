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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.IO
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.RootShell
import li.mercury.bigbrother.core.data.root.bbd
import li.mercury.bigbrother.core.data.root.bbdFailure
import li.mercury.bigbrother.core.data.root.bbdStatsForDiagnostics
import li.mercury.bigbrother.core.data.root.daemonCommandFailure
import li.mercury.bigbrother.core.data.root.shellQuoted
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.BucketSize
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ImportResult
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.NetworkTarget
import li.mercury.bigbrother.core.model.PickedDocument
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.userIdOf
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject

internal class RootShellBbdDataSource @Inject constructor(
    private val rootShell: RootShell,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : BbdDataSource {
    override suspend fun getApps(range: TimeRange): List<BbdAppSummary> = decode {
        JSONArray(rootShell.bbd("apps", range.argument())).mapObjects(JSONObject::toBbdAppSummary)
    }

    override suspend fun getAccesses(uid: Int, category: Category?, range: TimeRange, limit: Int, offset: Int): List<BbdAccess> = decode {
        val args = buildString {
            append(" --uid $uid --limit $limit --offset $offset")
            if (category != null) append(" --cat ${category.id}")
            append(range.argument())
        }
        JSONArray(rootShell.bbd("files", args)).mapObjectsNotNull(JSONObject::toBbdAccess)
    }

    override suspend fun searchPaths(
        text: String,
        categories: Collection<Category>,
        uids: Collection<Int>,
        range: TimeRange,
        limit: Int,
    ): List<BbdPathMatch> = decode {
        // An empty UID filter would search every app.
        if (uids.isEmpty()) return@decode emptyList()
        // Attach the quoted value so text starting with "-" stays an option value.
        val args = buildString {
            append(" --contains=${text.shellQuoted()}")
            categories.forEach { append(" --cat ${it.id}") }
            uids.forEach { append(" --uid $it") }
            append(" --limit $limit")
            append(range.argument())
        }
        JSONArray(rootShell.bbd("files", args)).mapObjectsNotNull { row ->
            val access = row.toBbdAccess() ?: return@mapObjectsNotNull null
            BbdPathMatch(uid = row.getInt("uid"), packageName = row.getString("pkg"), access = access)
        }
    }

    override suspend fun getHistory(uid: Int, paths: List<String>, range: TimeRange, isolated: Boolean?): List<BbdAccessPeriod> = decode {
        val args = buildString {
            append(" --uid $uid")
            paths.forEach { append(" --path=${it.shellQuoted()}") }
            if (isolated != null) append(" --isolated $isolated")
            append(range.argument())
        }
        JSONArray(rootShell.bbd("history", args)).mapObjects(JSONObject::toBbdAccessPeriod)
    }

    override suspend fun getSensorSessions(uid: Int, range: TimeRange): List<BbdSensorSession> = decode {
        val args = " --uid $uid" + range.argument()
        JSONArray(rootShell.bbd("sensors", args)).mapObjects(JSONObject::toBbdSensorSession)
    }

    override suspend fun getScreenSessions(uid: Int, range: TimeRange): List<BbdScreenSession> = decode {
        val args = " --uid $uid" + range.argument()
        JSONArray(rootShell.bbd("screen", args)).mapObjectsNotNull(JSONObject::toBbdScreenSession)
    }

    override suspend fun getTimeline(range: TimeRange, before: Long?, limit: Int): BbdTimelinePage = decode {
        val args = buildString {
            append(" --limit $limit")
            if (before != null) append(" --before $before")
            append(range.argument())
        }
        JSONObject(rootShell.bbd("timeline", args)).toBbdTimelinePage()
    }

    override suspend fun getAppTimeline(
        uid: Int,
        range: TimeRange,
        cursor: String?,
        limit: Int,
        includeActivity: Boolean,
        window: TimeWindow?,
    ): BbdAppTimelinePage = decode {
        val args = buildString {
            append(" --uid $uid --limit $limit")
            when {
                cursor != null -> append(" --cursor=${cursor.shellQuoted()}")
                window != null -> append(" --since ${window.since} --until ${window.until}")
                else -> append(range.argument())
            }
            if (includeActivity) append(" --activity")
        }
        val raw = rootShell.bbd("app-timeline", args)
        val page = parseAppTimelinePage(raw, expectedLimit = limit, expectActivity = includeActivity)
        if (cursor == null && page.staleCursor) throw RecordsException.BadResponse()
        if (cursor != null && page.nextCursor == cursor) throw RecordsException.BadResponse()
        if (cursor == null && window != null && (page.since != window.since || page.until != window.until)) {
            throw RecordsException.BadResponse()
        }
        page
    }

    override suspend fun getRecorderStatus(): BbdRecorderStatus = decode {
        JSONObject(rootShell.bbd("stats", " --status-only")).toBbdRecorderStatus()
    }

    override suspend fun getDiagnostics(): BbdDiagnostics = withContext(ioDispatcher) {
        BbdDiagnostics(
            log = diagnosticOutput("daemon log") {
                rootShell.run("tail -n 5000 /data/adb/big_brother/bbd.log 2>&1", label = "daemon log").output
            },
            stats = diagnosticOutput("bbd stats") { rootShell.bbdStatsForDiagnostics() },
            state = diagnosticOutput("module state") { rootShell.run(MODULE_STATE, label = "module state").output },
        )
    }

    private suspend fun diagnosticOutput(label: String, read: suspend () -> String): String? = try {
        read()
    } catch (e: RecordsException) {
        Timber.w("Not exported, %s: %s", label, e.toLoadFailure())
        null
    }

    override suspend fun getNetworkActivity(
        packageName: String,
        userId: Int,
        since: Long,
        until: Long?,
        bucket: BucketSize,
        zone: ZoneId,
    ): BbdNetworkActivity = decode {
        val range = chartRange(since, until, bucket, zone)
        net("activity ${packageName.shellQuoted()} $range --user $userId").toBbdNetworkActivity()
    }

    override suspend fun getNetworkDestination(
        packageName: String,
        userId: Int,
        target: NetworkTarget,
        since: Long,
        bucket: BucketSize,
        zone: ZoneId,
    ): BbdDestinationDetail = decode {
        val range = chartRange(since, null, bucket, zone)
        net("destination ${packageName.shellQuoted()} ${target.id.shellQuoted()} $range --user $userId").toBbdDestinationDetail()
    }

    override suspend fun blockNetwork(packageName: String, userId: Int, target: NetworkTarget, manual: Boolean) {
        decode {
            val manualFlag = if (manual) " --manual" else ""
            net("block ${packageName.shellQuoted()} ${target.id.shellQuoted()}$manualFlag --user $userId")
        }
    }

    override suspend fun unblockNetwork(packageName: String, userId: Int, target: NetworkTarget) {
        decode { net("unblock ${packageName.shellQuoted()} ${target.id.shellQuoted()} --user $userId") }
    }

    override suspend fun clearNetwork(packageName: String, userId: Int): BbdNetworkClearResult = decode {
        val answer = net("clear ${packageName.shellQuoted()} --user $userId")
        BbdNetworkClearResult(deleted = answer.optInt("deleted"))
    }

    override suspend fun listSandboxApps(): List<BbdSandboxedApp> = decode {
        val listed = JSONObject(sandbox("list"))
        val hookHealth = listed.optJSONObject("hook_health").toHookHealth()
        listed.getJSONArray("apps").mapObjects { it.toBbdSandboxedApp(hookHealth) }
    }

    override suspend fun getSandboxGlobal(): BbdSandboxGlobal = decode {
        JSONObject(sandbox("global")).toBbdSandboxGlobal()
    }

    override suspend fun getSandboxStatus(): BbdSandboxStatus = decode {
        JSONObject(sandbox("status")).toBbdSandboxStatus()
    }

    override suspend fun getSandboxRecentActivity(packageName: String, userId: Int, hours: Int): Map<SandboxItem, Long> = decode {
        JSONObject(sandbox("recent ${packageName.shellQuoted()} --user $userId --hours $hours")).toSandboxRecentActivity()
    }

    override suspend fun enableSandbox(packageName: String, userId: Int) = sandboxChange("enable ${packageName.shellQuoted()} --user $userId")

    override suspend fun disableSandbox(
        packageName: String,
        userId: Int,
        uid: Int?,
        installId: String?,
    ) {
        val uidArg = uid?.let { " --uid $it" } ?: ""
        val installArg = installIdArg(installId)
        sandboxChange("disable ${packageName.shellQuoted()} --user $userId$uidArg$installArg")
    }

    override suspend fun disableAllSandboxes(): BbdSandboxReleaseResult = decode {
        val answer = JSONObject(sandbox("disable --all"))
        // The daemon names apps it could not release in time.
        BbdSandboxReleaseResult(failedCount = answer.getJSONArray("failed").length())
    }

    override suspend fun setSandboxItems(packageName: String, userId: Int, changes: Map<SandboxItem, SandboxMode?>) {
        sandboxChange("set ${packageName.shellQuoted()} ${changes.arguments()} --user $userId")
    }

    private fun Map<SandboxItem, SandboxMode?>.arguments() = entries.joinToString(" ") { (item, mode) ->
        val value = if (mode is SandboxMode.Allow || mode is SandboxMode.SelectedContacts) mode.id.shellQuoted() else mode?.id ?: "global"
        "${item.id}=$value"
    }

    override suspend fun setSandboxGlobal(changes: Map<SandboxItem, SandboxMode>): BbdSandboxGlobal? = withContext(ioDispatcher) {
        val reply = sandbox("global ${changes.arguments()}")
        try {
            JSONObject(reply).toBbdSandboxGlobal()
        } catch (_: JSONException) {
            // The command succeeded; the repository will read the settings again.
            null
        }
    }

    override suspend fun setSandboxAuto(on: Boolean): Boolean? = withContext(ioDispatcher) {
        val reply = sandbox("auto " + if (on) "on" else "off")
        try {
            JSONObject(reply).getBoolean("auto")
        } catch (_: JSONException) {
            // The command succeeded; the repository will read the settings again.
            null
        }
    }

    override suspend fun importSandboxFile(uid: Int, packageName: String, installId: String, document: PickedDocument, open: () -> java.io.InputStream): ImportResult = try {
        require(document.accepts(document.name) && installId.isNotBlank())
        val header = JSONObject().put("uid", uid).put("package", packageName)
            .put("install_id", installId).put("name", document.name).put("size", document.size).toString()
        val (bytes, response) = rootShell.importDocument(header.encodeToByteArray(), open)
        response.bbdFailure()?.let { throw it }
        when (response.output.trim()) {
            "copied $bytes" -> ImportResult.COPIED
            "exists" -> ImportResult.EXISTS
            "uncertain" -> ImportResult.UNCERTAIN
            else -> throw RecordsException.BadResponse()
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: RecordsException) {
        throw e
    } catch (_: Exception) {
        throw RecordsException.CommandFailed()
    }

    override suspend fun getSandboxStorageSummary(userId: Int?): BbdSandboxStorageSummary = decode {
        val userArg = userId?.let { " --user $it" } ?: ""
        JSONObject(
            rootShell.bbd("sandbox", " storage summary$userArg", json = true, bulk = true),
        ).toBbdSandboxStorageSummary()
    }

    override suspend fun listSandboxFiles(
        uid: Int,
        packageName: String,
        installId: String?,
    ): BbdSandboxStorageListing = decode {
        val userId = userIdOf(uid)
        val installArg = installIdArg(installId)
        JSONObject(
            rootShell.bbd(
                "sandbox",
                " storage list ${packageName.shellQuoted()} --user $userId --uid $uid$installArg",
                json = true,
                bulk = true,
            ),
        ).toBbdSandboxStorageListing()
    }

    override suspend fun exportSandboxFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        move: Boolean,
        installId: String?,
    ): BbdSandboxExportResult = decode {
        val userId = userIdOf(uid)
        val installArg = installIdArg(installId)
        val moveFlag = if (move) " --move" else ""
        if (paths == null) {
            return@decode JSONObject(
                rootShell.bbd(
                    "sandbox",
                    " storage export ${packageName.shellQuoted()} --user $userId --uid $uid$installArg --all$moveFlag",
                    json = true,
                    timeoutMs = null,
                    bulk = true,
                ),
            ).toBbdSandboxExportResult()
        }
        if (paths.isEmpty()) {
            return@decode BbdSandboxExportResult(0, 0, 0, 0, 0, false, emptyList())
        }
        exportSandboxPathBatches(packageName, userId, uid, installArg, moveFlag, paths)
    }

    private suspend fun exportSandboxPathBatches(
        packageName: String,
        userId: Int,
        uid: Int,
        installArg: String,
        moveFlag: String,
        paths: List<String>,
    ): BbdSandboxExportResult {
        var exported = 0
        var removed = 0
        var kept = 0
        var skipped = 0
        var totalBytes = 0L
        var truncated = false
        val exportedPaths = mutableListOf<String>()
        var completedBatches = 0
        for (chunk in chunkStoragePaths(paths)) {
            val part = try {
                val payload = JSONArray(chunk).toString()
                JSONObject(
                    rootShell.bbd(
                        "sandbox",
                        " storage export ${packageName.shellQuoted()} --user $userId --uid $uid$installArg --paths-json$moveFlag",
                        json = true,
                        stdin = payload,
                        timeoutMs = null,
                        bulk = true,
                    ),
                ).toBbdSandboxExportResult()
            } catch (e: RecordsException) {
                if (completedBatches == 0) throw e
                return BbdSandboxExportResult(
                    exported,
                    removed,
                    kept,
                    skipped,
                    totalBytes,
                    truncated,
                    exportedPaths,
                    partialFailure = e.toLoadFailure(),
                )
            }
            completedBatches++
            exported += part.exported
            removed += part.removed
            kept += part.kept
            skipped += part.skipped
            totalBytes += part.totalBytes
            truncated = truncated || part.truncated
            exportedPaths += part.exportedPaths
            if (part.partialFailure != null) {
                return BbdSandboxExportResult(
                    exported,
                    removed,
                    kept,
                    skipped,
                    totalBytes,
                    truncated,
                    exportedPaths,
                    partialFailure = part.partialFailure,
                )
            }
        }
        return BbdSandboxExportResult(exported, removed, kept, skipped, totalBytes, truncated, exportedPaths)
    }

    override suspend fun clearSandboxFiles(
        uid: Int,
        packageName: String,
        paths: List<String>?,
        installId: String?,
    ): BbdSandboxClearResult = decode {
        val userId = userIdOf(uid)
        val installArg = installIdArg(installId)
        if (paths == null) {
            return@decode JSONObject(
                rootShell.bbd(
                    "sandbox",
                    " storage clear ${packageName.shellQuoted()} --user $userId --uid $uid$installArg --all",
                    json = true,
                    timeoutMs = null,
                    bulk = true,
                ),
            ).toBbdSandboxClearResult()
        }
        if (paths.isEmpty()) {
            return@decode BbdSandboxClearResult(0, 0, false)
        }
        var deleted = 0
        var freedBytes = 0L
        var truncated = false
        var completedBatches = 0
        for (chunk in chunkStoragePaths(paths)) {
            val part = try {
                val payload = JSONArray(chunk).toString()
                JSONObject(
                    rootShell.bbd(
                        "sandbox",
                        " storage clear ${packageName.shellQuoted()} --user $userId --uid $uid$installArg --paths-json",
                        json = true,
                        stdin = payload,
                        timeoutMs = null,
                        bulk = true,
                    ),
                ).toBbdSandboxClearResult()
            } catch (e: RecordsException) {
                if (completedBatches == 0) throw e
                return@decode BbdSandboxClearResult(deleted, freedBytes, truncated, partialFailure = e.toLoadFailure())
            }
            completedBatches++
            deleted += part.deleted
            freedBytes += part.freedBytes
            truncated = truncated || part.truncated
            if (part.partialFailure != null) {
                return@decode BbdSandboxClearResult(deleted, freedBytes, truncated, partialFailure = part.partialFailure)
            }
        }
        BbdSandboxClearResult(deleted, freedBytes, truncated)
    }

    private fun installIdArg(installId: String?): String = installId?.takeIf { it.isNotBlank() }?.let { " --install-id ${it.shellQuoted()}" } ?: ""

    private fun TimeRange.argument(): String = if (hours > 0) " --hours $hours" else ""

    private suspend fun sandbox(args: String): String = rootShell.bbd("sandbox", " $args", json = true)

    private suspend fun sandboxChange(args: String) {
        withContext(ioDispatcher) { sandbox(args) }
    }

    private suspend fun net(args: String): JSONObject {
        val answer = JSONObject(rootShell.bbd("net", " $args", json = true))
        // The daemon can refuse a command even when it exits successfully.
        if (!answer.optBoolean("ok", true)) {
            throw daemonCommandFailure(answer.optString("error"))
        }
        return answer
    }

    private suspend fun <T> decode(block: suspend () -> T): T = withContext(ioDispatcher) {
        try {
            block()
        } catch (_: JSONException) {
            throw RecordsException.BadResponse()
        } catch (_: SerializationException) {
            throw RecordsException.BadResponse()
        }
    }

    /**
     * The app and daemon need the same end of the range to agree on its
     * last day. Only the app has the device's time zone rules.
     */
    private fun chartRange(since: Long, until: Long?, bucket: BucketSize, zone: ZoneId): String {
        if (bucket == BucketSize.HOUR) {
            return "--since $since" + (until?.let { " --until $it" } ?: "") + " --bucket ${bucket.id}"
        }
        val end = until ?: Instant.now().epochSecond
        if (since >= end) throw RecordsException.CommandFailed(LoadFailure.Operation.INVALID_PERIOD)
        val firstDay = Instant.ofEpochSecond(since).atZone(zone).toLocalDate()
        val starts = generateSequence(firstDay) { it.plusDays(1) }
            .map { it.atStartOfDay(zone).toEpochSecond() }
            .takeWhile { it < end }
            .distinct() // A skipped date has the same start as the following date.
            .take(MOST_BUCKETS + 1)
            .toList()
        if (starts.size > MOST_BUCKETS) throw RecordsException.CommandFailed(LoadFailure.Operation.INVALID_PERIOD)
        return "--since $since --until $end --bucket ${bucket.id} --day-starts=${starts.joinToString(",")}"
    }

    private companion object {
        /**
         * The module's files that decide whether it starts, the bytes of its
         * pid files, and why the device last restarted. The files are named
         * one by one, so that nothing else in the directory is listed. printf,
         * as Android's echo would turn od's `\0` back into a NUL. Errors go to
         * the output, so that a file od cannot read does not pass for an empty
         * one. In a subshell, as the root shell is shared.
         */
        const val MODULE_STATE = "(d=/data/adb/big_brother; " +
            "for f in supervisor.pid bbd.pid boot_pending bbd.sock bbd.ctl bbd.log bbd.log.old " +
            "bb.db bb.db-wal sandbox.db sandbox.db-wal; do ls -ldn \"\$d/\$f\"; done; " +
            "for f in supervisor.pid bbd.pid; do [ ! -f \"\$d/\$f\" ] || printf '%s:%s\\n' \$f \"\$(od -An -c -N 64 \"\$d/\$f\")\"; done; " +
            "for p in sys.boot.reason ro.boot.bootreason persist.sys.boot.reason.history; do printf '%s: %s\\n' \$p \"\$(getprop \$p)\"; done) 2>&1"
        const val MOST_BUCKETS = 1000
        const val STORAGE_PATH_BATCH_SIZE = 200
        const val STORAGE_BATCH_MAX_BYTES = 32_768
    }

    /**
     * Splits [paths] into JSON-array batches bounded by both item count and
     * encoded UTF-8 byte size so long or non-ASCII paths stay well below shell
     * and pipe limits.
     */
    private fun chunkStoragePaths(paths: List<String>): List<List<String>> {
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentBytes = 2 // "[]"
        for (path in paths) {
            // Match JSONArray's exact escaping (e.g. `\/`) plus the separating comma.
            val itemBytes = JSONArray().put(path).toString().toByteArray(Charsets.UTF_8).size - 2 + if (current.isEmpty()) 0 else 1
            if (current.isNotEmpty() && (current.size >= STORAGE_PATH_BATCH_SIZE || currentBytes + itemBytes > STORAGE_BATCH_MAX_BYTES)) {
                batches += current
                current = mutableListOf()
                currentBytes = 2
            }
            current += path
            currentBytes += itemBytes
        }
        if (current.isNotEmpty()) batches += current
        return batches
    }
}
