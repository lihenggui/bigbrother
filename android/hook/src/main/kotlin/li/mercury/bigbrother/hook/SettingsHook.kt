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
 * Intercepts `SettingsProvider` `call` requests for sandboxed callers:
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
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        val action = try {
            decide(chain)
        } catch (_: Throwable) {
            health.degrade("sandbox ANDROID_ID hook failed; passing calls through")
            SettingsAction.Pass
        }
        return when (action) {
            SettingsAction.Pass -> chain.proceed()
            is SettingsAction.Replace -> Bundle().apply { putString(VALUE_KEY, action.value) }
            SettingsAction.Hide -> Bundle().apply { putString(VALUE_KEY, null) }
            is SettingsAction.MaskIfPresent -> maskResult(chain.proceed(), action.value)
        }
    }

    private fun decide(chain: XposedInterface.Chain): SettingsAction {
        val authority = chain.getArg(1) as String?
        if (!isSettingsAuthority(authority)) return SettingsAction.Pass
        val method = chain.getArg(2) as String?
        val table = SettingsTable.fromGetMethod(method) ?: return SettingsAction.Pass
        val key = chain.getArg(3) as String?
        val uid = Binder.getCallingUid()
        val androidId = list.androidIdOf(uid)
        val hidesApps = list.visibleExceptions(uid) != null
        if (androidId == null && !hidesApps) return SettingsAction.Pass
        return settingsKeyAction(table, key, androidId, hidesApps, neutralName)
    }

    private fun maskResult(result: Any?, replacement: String): Any? {
        val bundle = result as? Bundle ?: return result
        return try {
            val current = bundle.getString(VALUE_KEY)
            if (current.isNullOrEmpty()) {
                bundle
            } else {
                // Copy into a new Bundle so any framework-held instance stays untouched.
                Bundle(bundle).apply { putString(VALUE_KEY, replacement) }
            }
        } catch (_: Throwable) {
            health.degrade("sandbox ANDROID_ID hook failed; passing calls through")
            result
        }
    }

    private companion object {
        const val VALUE_KEY = "value"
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
    private class Pending(val query: SettingsQuery, val androidId: String?, val hidesApps: Boolean)

    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        // Every provider in system_server comes through here: check the authority first.
        val pending = guarded { resolve(chain) }
        val result = chain.proceed()
        if (pending == null || result !is Cursor) return result
        return guarded {
            val position = result.position
            try {
                rewriteCursor(result, pending.query, pending.androidId, pending.hidesApps)
            } catch (e: Throwable) {
                result.moveToPosition(position)
                throw e
            }
        } ?: result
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
        return Pending(query, androidId, hidesApps)
    }

    /** Returns a copy of [cursor] with protected rows replaced, masked or omitted. */
    internal fun rewriteCursor(
        cursor: Cursor,
        query: SettingsQuery,
        androidId: String?,
        hidesApps: Boolean,
    ): Cursor {
        val columns = cursor.columnNames
        val nameIndex = columns.indexOf("name")
        val valueIndex = columns.indexOf("value")
        val rowAction = (query as? SettingsQuery.Row)?.let {
            settingsKeyAction(it.table, it.key, androidId, hidesApps, neutralName)
        }
        if (rowAction == SettingsAction.Pass) return cursor
        if (rowAction == SettingsAction.Hide) return emptyCopy(cursor, columns)
        if (valueIndex < 0 && query is SettingsQuery.Row) return cursor
        if (valueIndex < 0 && nameIndex < 0) return cursor

        val copy = cursorCopy(cursor, columns)
        cursor.moveToPosition(-1)
        // Values of a whole table without row names: which row is sensitive cannot be told.
        if (query is SettingsQuery.Table && nameIndex < 0) return copy
        while (cursor.moveToNext()) {
            val rowName = if (query is SettingsQuery.Table) cursor.readValue(nameIndex) else null
            val action = rowAction ?: settingsKeyAction(query.table, rowName as? String, androidId, hidesApps, neutralName)
            if (action == SettingsAction.Hide) continue
            copy.addRow(buildRow(cursor, columns.size, nameIndex, valueIndex, query, rowName, action))
        }
        return copy
    }

    private fun buildRow(
        cursor: Cursor,
        columnCount: Int,
        nameIndex: Int,
        valueIndex: Int,
        query: SettingsQuery,
        rowName: Any?,
        action: SettingsAction,
    ): Array<Any?> = Array(columnCount) { column ->
        when {
            column == valueIndex -> rewriteValue(cursor.readValue(column), action)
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
