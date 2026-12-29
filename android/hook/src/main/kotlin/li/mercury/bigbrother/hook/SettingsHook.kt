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

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import io.github.libxposed.api.XposedInterface

/**
 * Intercepts `SettingsProvider` `call` requests (`GET_*` and `LIST_*`) for
 * sandboxed callers:
 * - substitutes per-app `ANDROID_ID`,
 * - masks user-set `device_name` and `bluetooth_name` with the model name,
 * - hides non-AOSP vendor identifier and package-list keys.
 *
 * Named class, not a lambda: see `ProviderHook.RecordingHooker`.
 */
internal class SettingsCallHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val neutralName: String = neutralDeviceName(Build.MODEL),
) : XposedInterface.Hooker {
    private sealed interface CallPlan {
        data object Pass : CallPlan
        class Single(val action: SettingsAction) : CallPlan
        class BulkList(val table: SettingsTable, val androidId: String?, val hidesApps: Boolean) : CallPlan
    }

    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        val plan = try {
            decide(chain)
        } catch (_: Throwable) {
            health.degrade("sandbox ANDROID_ID hook failed; passing calls through")
            CallPlan.Pass
        }
        return when (plan) {
            CallPlan.Pass -> chain.proceed()
            is CallPlan.Single -> handleSingle(chain, plan.action)
            is CallPlan.BulkList -> rewriteListResult(chain.proceed(), plan)
        }
    }

    private fun handleSingle(chain: XposedInterface.Chain, action: SettingsAction): Any? = when (action) {
        SettingsAction.Pass -> chain.proceed()
        is SettingsAction.Replace -> Bundle().apply { putString(VALUE_KEY, action.value) }
        SettingsAction.Hide -> Bundle().apply { putString(VALUE_KEY, null) }
        is SettingsAction.MaskIfPresent -> maskResult(chain.proceed(), action.value)
    }

    private fun decide(chain: XposedInterface.Chain): CallPlan {
        val authority = chain.getArg(1) as String?
        if (!isSettingsAuthority(authority)) return CallPlan.Pass
        val method = chain.getArg(2) as String?
        val getTable = SettingsTable.fromGetMethod(method)
        val listTable = if (getTable == null) SettingsTable.fromListMethod(method) else null
        if (getTable == null && listTable == null) return CallPlan.Pass
        val uid = Binder.getCallingUid()
        val androidId = list.androidIdOf(uid)
        val hidesApps = list.visibleExceptions(uid) != null
        if (androidId == null && !hidesApps) return CallPlan.Pass
        if (listTable != null) return CallPlan.BulkList(listTable, androidId, hidesApps)
        val key = chain.getArg(3) as String?
        val action = settingsKeyAction(checkNotNull(getTable), key, androidId, hidesApps, neutralName)
        return if (action == SettingsAction.Pass) CallPlan.Pass else CallPlan.Single(action)
    }

    private fun maskResult(result: Any?, replacement: String): Any? {
        val bundle = result as? Bundle ?: return result
        return try {
            val current = bundle.getString(VALUE_KEY)
            if (current.isNullOrEmpty()) {
                bundle
            } else {
                // Copy into a new Bundle so any framework-held instance stays untouched.
                Bundle(bundle).apply {
                    putString(VALUE_KEY, replacement)
                    // With these the app would cache the replacement until the setting itself changes.
                    GENERATION_KEYS.forEach(::remove)
                }
            }
        } catch (_: Throwable) {
            health.degrade("sandbox ANDROID_ID hook failed; passing calls through")
            result
        }
    }

    private fun rewriteListResult(result: Any?, plan: CallPlan.BulkList): Any? {
        val bundle = result as? Bundle ?: return result
        return try {
            val lines = bundle.getStringArrayList(RESULT_SETTINGS_LIST) ?: return bundle
            val filtered = rewriteSettingsListEntries(plan.table, lines, plan.androidId, plan.hidesApps, neutralName)
            Bundle(bundle).apply { putStringArrayList(RESULT_SETTINGS_LIST, filtered) }
        } catch (_: Throwable) {
            health.degrade("sandbox ANDROID_ID hook failed; passing calls through")
            result
        }
    }

    private companion object {
        const val VALUE_KEY = "value"
        const val RESULT_SETTINGS_LIST = "result_settings_list"

        /** `Settings.CALL_METHOD_*_KEY`: `NameValueCache` in the app caches a value only with these. */
        val GENERATION_KEYS = arrayOf("_track_generation", "_generation_index", "_generation")
    }
}

/**
 * Rewrites `SettingsProvider` `query` cursors for sandboxed callers with the
 * same rules as [SettingsCallHooker]. Named class, not a lambda: see
 * `ProviderHook.RecordingHooker`.
 */
internal class SettingsQueryHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val neutralName: String = neutralDeviceName(Build.MODEL),
) : XposedInterface.Hooker {
    private class Pending(
        val query: SettingsQuery,
        val androidId: String?,
        val hidesApps: Boolean,
        val augmentedArgs: Array<Any?>?,
        val originalProjectionSize: Int,
    )

    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        // Every provider in system_server comes through here: check the authority first.
        val pending = guarded { resolve(chain) }
        val result = if (pending?.augmentedArgs != null) chain.proceed(pending.augmentedArgs) else chain.proceed()
        if (pending == null || result !is Cursor) return result
        val rewritten = guarded {
            val position = result.position
            try {
                rewriteCursor(result, pending.query, pending.androidId, pending.hidesApps, pending.originalProjectionSize)
            } catch (e: Throwable) {
                result.moveToPosition(position)
                throw e
            }
        }
        if (rewritten != null) return rewritten
        if (pending.augmentedArgs != null) {
            try {
                result.close()
            } catch (_: Throwable) {
                // Best-effort cleanup before retrying with the caller's original projection.
            }
            return chain.proceed()
        }
        return result
    }

    private fun resolve(chain: XposedInterface.Chain): Pending? {
        val uri = chain.getArg(1) as Uri?
        if (uri == null || !isSettingsAuthority(uri.authority)) return null
        val query = parseSettingsQuery(uri.pathSegments) ?: return null
        val uid = Binder.getCallingUid()
        val androidId = list.androidIdOf(uid)
        val hidesApps = list.visibleExceptions(uid) != null
        if (androidId == null && !hidesApps) return null
        if (query is SettingsQuery.Row &&
            settingsKeyAction(query.table, query.key, androidId, hidesApps, neutralName) == SettingsAction.Pass
        ) {
            return null
        }
        val (augmentedArgs, originalSize) = augmentProjection(chain, query)
        return Pending(query, androidId, hidesApps, augmentedArgs, originalSize)
    }

    /**
     * Table URIs can carry `name=?` selections with a value-only projection
     * (Android's `NameValueCache` query fallback). Append `name` internally so
     * each row can be classified and then project back to the caller's columns.
     */
    private fun augmentProjection(chain: XposedInterface.Chain, query: SettingsQuery): Pair<Array<Any?>?, Int> {
        if (query !is SettingsQuery.Table) return null to -1
        val raw = chain.getArg(2) as? Array<*> ?: return null to -1
        if (raw.any { it !is String } || raw.any { it == "name" }) return null to -1
        val args = chain.args.toTypedArray()
        args[2] = Array(raw.size + 1) { index -> if (index < raw.size) raw[index] as String else "name" }
        return args to raw.size
    }

    /** Returns a copy of [cursor] with protected rows replaced, masked or omitted. */
    internal fun rewriteCursor(
        cursor: Cursor,
        query: SettingsQuery,
        androidId: String?,
        hidesApps: Boolean,
        trimToColumnCount: Int = -1,
    ): Cursor {
        val columns = cursor.columnNames
        val outCount = if (trimToColumnCount in 0..columns.size) trimToColumnCount else columns.size
        val outColumns = if (outCount == columns.size) columns else columns.copyOf(outCount)
        val nameIndex = columns.lastIndexOf("name")
        val hasValueColumn = outColumns.any { it == "value" }
        val rowAction = (query as? SettingsQuery.Row)?.let {
            settingsKeyAction(it.table, it.key, androidId, hidesApps, neutralName)
        }
        if (rowAction == SettingsAction.Pass) return cursor
        if (rowAction == SettingsAction.Hide) return emptyCopy(cursor, outColumns)
        if (!hasValueColumn && query is SettingsQuery.Row) return cursor
        if (!hasValueColumn && nameIndex < 0) return cursor

        val copy = cursorCopy(cursor, outColumns)
        cursor.moveToPosition(-1)
        // Values of a whole table without row names: which row is sensitive cannot be told.
        if (query is SettingsQuery.Table && nameIndex < 0) return copy
        while (cursor.moveToNext()) {
            val rowName = if (query is SettingsQuery.Table) cursor.readValue(nameIndex) else null
            val action = rowAction ?: settingsKeyAction(query.table, rowName as? String, androidId, hidesApps, neutralName)
            if (action == SettingsAction.Hide) continue
            copy.addRow(buildRow(cursor, outColumns, nameIndex, query, rowName, action))
        }
        return copy
    }

    private fun buildRow(
        cursor: Cursor,
        outColumns: Array<String>,
        nameIndex: Int,
        query: SettingsQuery,
        rowName: Any?,
        action: SettingsAction,
    ): Array<Any?> = Array(outColumns.size) { column ->
        when {
            outColumns[column] == "value" -> rewriteValue(cursor.readValue(column), action)
            column == nameIndex && query is SettingsQuery.Table -> rowName
            else -> cursor.readValue(column)
        }
    }

    private fun rewriteValue(original: Any?, action: SettingsAction): Any? = when (action) {
        is SettingsAction.Replace -> action.value
        is SettingsAction.MaskIfPresent -> if (original is String && original.isNotEmpty()) action.value else original
        SettingsAction.Pass, SettingsAction.Hide -> original
    }

    private fun emptyCopy(cursor: Cursor, columns: Array<String>): Cursor = cursorCopy(cursor, columns, capacity = 0)

    private fun cursorCopy(cursor: Cursor, columns: Array<String>, capacity: Int = cursor.count): MatrixCursor = object : MatrixCursor(columns, capacity) {
        override fun close() {
            try {
                cursor.close()
            } finally {
                super.close()
            }
        }
    }.apply {
        extras = cursor.extras
    }

    private fun Cursor.readValue(column: Int): Any? = when (getType(column)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(column)
        Cursor.FIELD_TYPE_FLOAT -> getDouble(column)
        Cursor.FIELD_TYPE_STRING -> getString(column)
        Cursor.FIELD_TYPE_BLOB -> getBlob(column)
        else -> error("unknown cursor field type")
    }

    private inline fun <T> guarded(block: () -> T): T? = try {
        block()
    } catch (_: Throwable) {
        health.degrade("sandbox ANDROID_ID query hook failed; passing results through")
        null
    }
}
