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

import android.content.ContentProvider
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.Log
import io.github.libxposed.api.XposedInterface
import li.mercury.bigbrother.hook.HookThreads.finish
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** Loaded only in the contacts provider. Control messages never cross an app's process. */
internal class ContactTransport(private val provider: Method?) {
    private val warned = AtomicBoolean()
    private val policies = ContactPolicies(SystemClock::uptimeMillis, ::notifyChanged)

    private val lease = ContactLease(policies)

    @Volatile
    private var resolver: ContentResolver? = null

    @Volatile
    var installed = false

    private fun warn() {
        if (warned.compareAndSet(false, true)) Log.w("BigBrother", "Contact selection unavailable")
    }

    private val notifying = AtomicBoolean()
    private val notifications = lazy { HookThreads.singleThreadExecutor("BigBrother contacts") { warn() } }

    /** Ends the policy, which the daemon publishes again to the hook that takes over. */
    fun close() {
        installed = false
        lease.close()
        if (notifications.isInitialized()) notifications.value.finish()
    }

    // A notification can synchronously call back into the provider. Never send it under the policy lock.
    private fun notifyChanged() {
        if (installed && resolver != null && notifying.compareAndSet(false, true)) {
            notifications.value.execute {
                notifying.set(false)
                notifyObservers()
            }
        }
    }

    private fun notifyObservers() {
        val client = resolver ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            client.notifyChange(ContactsContract.AUTHORITY_URI, null, 0)
        } catch (_: Throwable) {
            // Older consumers may need to query again to see the new selection.
            warn()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun control(chain: XposedInterface.Chain): Bundle {
        if (resolver == null && provider != null) {
            try {
                resolver = (provider.invoke(chain.thisObject) as ContentProvider).context?.contentResolver
            } catch (_: Throwable) {
                // The policy still applies to new queries if refresh notifications are unavailable.
                warn()
            }
        }
        val extras = chain.args[4] as Bundle
        val owner = requireNotNull(extras.getBinder("owner"))
        val active = lease.exchange(chain.args[3] as String, requireNotNull(extras.getString("rules")), extras.getLong("sent"), owner)
        return Bundle().apply { putString("value", active) }
    }

    fun intercept(operation: String, chain: XposedInterface.Chain): Any? {
        val action = try {
            classify(operation, chain)
        } catch (_: Throwable) {
            warn()
            null
        } ?: return chain.proceed()
        return when (action) {
            is Action.Control -> handleControl(chain)
            is Action.Enforce -> enforce(operation, chain, action.arg, action.uid, action.rule)
        }
    }

    private sealed interface Action {
        data object Control : Action
        class Enforce(val arg: Any?, val uid: Int, val rule: ContactPolicies.Rule) : Action
    }

    private fun classify(operation: String, chain: XposedInterface.Chain): Action? {
        val arg = chain.args.getOrNull(1)
        val authority = ((arg as? Uri)?.authority ?: arg as? String)?.substringAfterLast('@')
        if (authority != ContactsContract.AUTHORITY && authority != "contacts") return null
        val uid = Binder.getCallingUid()
        if (uid == 0 && operation == "call" && chain.args.getOrNull(2) == "big_brother.contacts.v1") {
            return Action.Control
        }
        if (!installed) return null
        val rule = policies.leased(uid) ?: return null
        return Action.Enforce(arg, uid, rule)
    }

    private fun handleControl(chain: XposedInterface.Chain): Bundle {
        if (!installed) return Bundle()
        return try {
            control(chain)
        } catch (_: Throwable) {
            warn()
            Bundle().apply { putString("value", "error") }
        }
    }

    private fun enforce(
        operation: String,
        chain: XposedInterface.Chain,
        arg: Any?,
        uid: Int,
        rule: ContactPolicies.Rule,
    ): Any? = when (operation) {
        "query" -> query(chain, arg as? Uri ?: return null, uid, rule)
        "update", "delete", "bulkInsert" -> 0
        "applyBatch" -> Array((chain.args.getOrNull(2) as? List<*>)?.size ?: 0) { ContentProviderResult(0) }
        "call" -> emptyCall(chain.args.getOrNull(2))
        else -> null
    }

    /** An empty Bundle is an invalid account state on Android 16. */
    private fun emptyCall(method: Any?) = Bundle().apply {
        if (method == "queryDefaultAccountForNewContacts") putInt("key_default_account_state", 1)
    }

    private fun query(chain: XposedInterface.Chain, uri: Uri, uid: Int, rule: ContactPolicies.Rule): Cursor? {
        val args = chain.args.toTypedArray()
        val columns = (args[2] as? Array<*>)?.filterIsInstance<String>()
        val bundle = args[3] as? Bundle
        // A readiness probe needs no READ_CONTACTS permission.
        if (uri.pathSegments == listOf("provider_status")) return ContactView.status(columns)
        if (rule.failed) return emptyCursor(columns)
        val ids = rule.selection.rows.keys
        // Transport still enforces the caller's real attribution, runtime permission and AppOps.
        args[1] = ContactsContract.Data.CONTENT_URI
        args[2] = ContactView.columns
        args[3] = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, if (ids.isEmpty()) "0" else "_id IN (" + ids.joinToString(",") + ")")
        }
        val view = try {
            val cursor = chain.proceed(args) as? Cursor ?: return null
            cursor.use { ContactView.read(it, rule.selection) }
        } catch (e: IllegalArgumentException) {
            // Invalid caller attribution must not change future requests.
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: android.os.OperationCanceledException) {
            throw e
        } catch (_: RuntimeException) {
            policies.failed(uid, rule)
            warn()
            // Fail closed with an empty view instead of exposing the real address book.
            return emptyCursor(columns)
        }
        val result = try {
            view.query(uri, columns, bundle)
        } catch (_: RuntimeException) {
            // Malformed caller input must never turn off the policy or expose the original cursor.
            emptyCursor(columns)
        }
        val client = resolver ?: return result
        try {
            result.setNotificationUri(client, ContactsContract.AUTHORITY_URI)
        } catch (_: RuntimeException) {
            // A failed observer does not invalidate the approved data.
            warn()
        }
        return result
    }

    private fun emptyCursor(columns: List<String>?): Cursor = MatrixCursor(columns.orEmpty().toTypedArray(), 0)

    /** Require the entire read and write surface before accepting any policy. */
    companion object {
        private const val SOURCE = "android.content.AttributionSource"
        private const val URI = "android.net.Uri"
        private const val STRING = "java.lang.String"
        private const val BUNDLE = "android.os.Bundle"
        private const val VALUES = "android.content.ContentValues"
        private const val CANCEL = "android.os.ICancellationSignal"
        private const val ASSET = "android.content.res.AssetFileDescriptor"
        private val required = mapOf(
            "query" to HookSignature("android.database.Cursor", listOf(SOURCE, URI, "$STRING[]", BUNDLE, CANCEL)),
            "insert" to HookSignature(URI, listOf(SOURCE, URI, VALUES, BUNDLE)),
            "bulkInsert" to HookSignature("int", listOf(SOURCE, URI, "$VALUES[]")),
            "delete" to HookSignature("int", listOf(SOURCE, URI, BUNDLE)),
            "update" to HookSignature("int", listOf(SOURCE, URI, VALUES, BUNDLE)),
            "applyBatch" to HookSignature("android.content.ContentProviderResult[]", listOf(SOURCE, STRING, "java.util.ArrayList")),
            "call" to HookSignature(BUNDLE, listOf(SOURCE, STRING, STRING, STRING, BUNDLE)),
            "openFile" to HookSignature("android.os.ParcelFileDescriptor", listOf(SOURCE, URI, STRING, CANCEL)),
            "openAssetFile" to HookSignature(ASSET, listOf(SOURCE, URI, STRING, CANCEL)),
            "openTypedAssetFile" to HookSignature(ASSET, listOf(SOURCE, URI, STRING, BUNDLE, CANCEL)),
            "canonicalize" to HookSignature(URI, listOf(SOURCE, URI)),
            "uncanonicalize" to HookSignature(URI, listOf(SOURCE, URI)),
        )

        fun covers(name: String) = name in required

        fun create(methods: List<Method>): ContactTransport? {
            for ((name, sig) in required) {
                val method = methods.singleOrNull { it.name == name } ?: return null
                if (method.signature() != sig) return null
            }
            val provider = methods.singleOrNull { it.name == "getContentProvider" && it.parameterCount == 0 }
            return try {
                ContactTransport(provider?.apply { isAccessible = true })
            } catch (_: RuntimeException) {
                // Keep ordinary provider recording on frameworks without this optional accessor.
                ContactTransport(null)
            }
        }
    }
}
