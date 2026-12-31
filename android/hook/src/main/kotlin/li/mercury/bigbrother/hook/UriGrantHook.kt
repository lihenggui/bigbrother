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

import android.annotation.SuppressLint
import android.net.Uri
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Where Android 11 and later ask how strong a grant to a file is:
 * [strength] is `UriPermission.getStrength`, called by [callers].
 */
internal class UriGrantChecks private constructor(
    val strength: Method,
    val callers: List<Method>,
    val targetUid: Field,
    val ownedModeFlags: Field,
    val globalModeFlags: Field,
    private val granted: Field,
    private val sourceUserId: Field,
    private val uri: Field,
) {
    /** Whether what [grant] gives [uid] is in one of [folders], which are of the app's own user. */
    fun isIn(folders: Set<String>, uid: Int, grant: Any): Boolean {
        val file = granted.get(grant)
        if (sourceUserId.getInt(file) != uid / PER_USER_RANGE) return false
        val document = uri.get(file) as Uri
        return document.authority == STORAGE_DOCUMENTS && isInFolders(folders, document.pathSegments)
    }

    companion object {
        private const val GRANT_CLASS = "com.android.server.uri.UriPermission"
        private const val SERVICE_CLASS = "com.android.server.uri.UriGrantsManagerService"
        private const val GRANTED_CLASS = "com.android.server.uri.GrantUri"

        /** `null` if this system lacks a method of a known shape. */
        @SuppressLint("PrivateApi")
        fun find(classLoader: ClassLoader): UriGrantChecks? {
            val grant = Class.forName(GRANT_CLASS, false, classLoader)
            val granted = Class.forName(GRANTED_CLASS, false, classLoader)
            val strength = grant.declaredMethods.asList().targets("getStrength") { it.matches("int", "int") }?.singleOrNull() ?: return null
            val callers = Class.forName(SERVICE_CLASS, false, classLoader).declaredMethods.asList()
                .targets("checkUriPermissionLocked") { it.matches("boolean", GRANTED_CLASS, "int", "int") } ?: return null
            return UriGrantChecks(
                strength,
                callers,
                targetUid = grant.field("targetUid", Int::class.javaPrimitiveType),
                ownedModeFlags = grant.field("ownedModeFlags", Int::class.javaPrimitiveType),
                globalModeFlags = grant.field("globalModeFlags", Int::class.javaPrimitiveType),
                granted = grant.field("uri", granted),
                sourceUserId = granted.field("sourceUserId", Int::class.javaPrimitiveType),
                uri = granted.field("uri", Uri::class.java),
            )
        }

        private fun Class<*>.field(name: String, type: Class<*>?): Field = getDeclaredField(name).apply {
            check(this.type == type && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
    }
}

/**
 * Answers how strong a grant to a file is, for an app whose storage is
 * isolated, from the grants of the moment alone, unless the file is in a
 * folder shared with the app. Named class, not a lambda: see
 * `ProviderHook.RecordingHooker`.
 */
internal class UriGrantHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
    private val grants: UriGrantChecks,
) : SandboxHook.FailSafeHooker(health, "file grants") {
    override fun replacement(chain: XposedInterface.Chain): Any? {
        val grant = chain.thisObject ?: return null
        val uid = grants.targetUid.getInt(grant)
        if (!list.isolatesStorageOf(uid)) return null
        val folders = list.foldersSharedWith(uid)
        if (folders.isNotEmpty() && grants.isIn(folders, uid, grant)) return null
        return strengthOfTheMoment(
            chain.getArg(0) as Int,
            grants.ownedModeFlags.getInt(grant),
            grants.globalModeFlags.getInt(grant),
        )
    }
}
