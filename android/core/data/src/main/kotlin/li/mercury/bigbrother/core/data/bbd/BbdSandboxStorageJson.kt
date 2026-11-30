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

import li.mercury.bigbrother.core.data.root.daemonCommandFailure
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.SandboxFileKind
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.toBbdSandboxStorageSummary(): BbdSandboxStorageSummary {
    val apps = getJSONArray("apps").mapObjects(JSONObject::toBbdSandboxAppStorage)
    val locked = optJSONArray("locked_users").toIntSet()
    return BbdSandboxStorageSummary(apps = apps, lockedUsers = locked)
}

internal fun JSONObject.toBbdSandboxAppStorage(): BbdSandboxAppStorage = BbdSandboxAppStorage(
    uid = getInt("uid"),
    packageName = getString("package"),
    installId = optString("install_id"),
    enabled = getBoolean("enabled"),
    fileCount = getInt("file_count"),
    totalBytes = getLong("total_bytes"),
    truncated = optBoolean("truncated"),
    omitted = optInt("omitted"),
)

internal fun JSONObject.toBbdSandboxStorageListing(): BbdSandboxStorageListing = BbdSandboxStorageListing(
    uid = getInt("uid"),
    packageName = getString("package"),
    installId = optString("install_id"),
    enabled = getBoolean("enabled"),
    totalBytes = getLong("total_bytes"),
    truncated = optBoolean("truncated"),
    omitted = optInt("omitted"),
    files = getJSONArray("files").mapObjects(JSONObject::toBbdSandboxFile),
)

internal fun JSONObject.toBbdSandboxFile(): BbdSandboxFile = BbdSandboxFile(
    path = getString("path"),
    size = getLong("size"),
    modifiedTs = getLong("modified_ts"),
    kind = SandboxFileKind.fromId(optString("kind")),
)

internal fun JSONObject.toBbdSandboxExportResult(): BbdSandboxExportResult = BbdSandboxExportResult(
    exported = getInt("exported"),
    removed = getInt("removed"),
    kept = getInt("kept"),
    skipped = getInt("skipped"),
    totalBytes = getLong("total_bytes"),
    truncated = optBoolean("truncated"),
    exportedPaths = optJSONArray("exported_paths").toStringList(),
    partialFailure = optString("partial_error").takeIf { it.isNotBlank() }?.let { daemonCommandFailure(it).toLoadFailure() },
)

internal fun JSONObject.toBbdSandboxClearResult(): BbdSandboxClearResult = BbdSandboxClearResult(
    deleted = getInt("deleted"),
    freedBytes = getLong("freed_bytes"),
    truncated = optBoolean("truncated"),
    partialFailure = optString("partial_error").takeIf { it.isNotBlank() }?.let { daemonCommandFailure(it).toLoadFailure() },
)

private fun JSONArray?.toIntSet(): Set<Int> {
    if (this == null) return emptySet()
    return buildSet(length()) {
        for (i in 0 until length()) add(getInt(i))
    }
}

private fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return List(length()) { getString(it) }
}
