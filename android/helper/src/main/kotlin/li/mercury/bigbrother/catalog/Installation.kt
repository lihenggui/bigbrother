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

package li.mercury.bigbrother.catalog

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/** `UserHandle.PER_USER_RANGE`. */
private const val PER_USER_RANGE = 100_000

internal fun userOf(uid: Int): Int = uid / PER_USER_RANGE

internal fun uidInUser(uid: Int, user: Int): Int = user * PER_USER_RANGE + uid % PER_USER_RANGE

/** `PackageManager.MATCH_STATIC_SHARED_AND_SDK_LIBRARIES`. */
private const val MATCH_STATIC_SHARED_AND_SDK_LIBRARIES = 0x04000000

/** `PackageManager.MATCH_UNINSTALLED_PACKAGES`. */
private const val MATCH_UNINSTALLED_PACKAGES = 0x00002000

private const val SYSTEM_USER_DE_ROOT = "/proc/1/root/data/user_de"
private const val USER_DE_ROOT = "/data/user_de"

/** Use PID 1's mount view when available so offline recovery run from an app's root shell sees every package. */
private fun userDeRoot(): String = if (File(SYSTEM_USER_DE_ROOT).isDirectory) SYSTEM_USER_DE_ROOT else USER_DE_ROOT

internal sealed interface InstallCheck {
    data object Match : InstallCheck

    data object Mismatch : InstallCheck

    data class Missing(val cause: ErrnoException) : InstallCheck
}

internal data class Installation(val packageName: String, val token: String) {
    fun check(uid: Int): InstallCheck {
        val directory = "${userDeRoot()}/${userOf(uid)}/$packageName"
        val stat = try {
            Os.lstat(directory)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return InstallCheck.Missing(e)
            throw e
        }
        if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_uid != uid) return InstallCheck.Mismatch
        val raw = try {
            Os.getxattr(directory, "trusted.big_brother.install")
        } catch (e: ErrnoException) {
            return when (e.errno) {
                OsConstants.ENODATA -> InstallCheck.Mismatch
                OsConstants.ENOENT -> InstallCheck.Missing(e)
                else -> throw e
            }
        }
        return if (raw.joinToString("") { "%02x".format(it) } == token) InstallCheck.Match else InstallCheck.Mismatch
    }

    fun matches(uid: Int): Boolean = check(uid) == InstallCheck.Match

    /**
     * Returns the live installation owning [uid] under [token] (this package or a
     * surviving shared-UID sibling), or `null` once absence is confirmed.
     */
    fun resolveCurrent(uid: Int): Installation? = resolveCurrentInstallation(
        uid = uid,
        owner = this,
        userDirExists = { user -> File("${userDeRoot()}/$user").isDirectory },
        checkPackage = { pkg -> Installation(pkg, token).check(uid) },
        packagesOfUid = { Framework.packagesOf(uid) },
        allUserIds = { Framework.userIds(includeIncomplete = true) },
    )
}

internal fun resolveCurrentInstallation(
    uid: Int,
    owner: Installation,
    userDirExists: (Int) -> Boolean,
    checkPackage: (String) -> InstallCheck,
    packagesOfUid: () -> List<String>,
    allUserIds: () -> List<Int>,
): Installation? {
    val primaryError = when (val primary = checkPackage(owner.packageName)) {
        InstallCheck.Match -> return owner
        InstallCheck.Mismatch -> null
        is InstallCheck.Missing -> primary.cause
    }
    val user = userOf(uid)
    if (!userDirExists(user)) {
        // A secondary user absent from UserManager was permanently removed.
        if (primaryError != null && user != 0 && user !in allUserIds()) return null
        if (primaryError != null) throw primaryError
        return null
    }
    // The primary package may have been uninstalled while a shared-UID sibling still owns this installation.
    val livePackages = packagesOfUid()
    var missingSiblingError: ErrnoException? = null
    for (sibling in livePackages) {
        if (sibling == owner.packageName) continue
        when (val result = checkPackage(sibling)) {
            InstallCheck.Match -> return Installation(sibling, owner.token)
            InstallCheck.Mismatch -> Unit
            is InstallCheck.Missing -> if (missingSiblingError == null) missingSiblingError = result.cause
        }
    }
    if (primaryError != null && owner.packageName in livePackages) throw primaryError
    if (missingSiblingError != null) throw missingSiblingError
    return null
}

/**
 * Whether [packageName], one of [uid]'s packages, is a library rather
 * than an app, by the flags the package manager keeps for it.
 */
@SuppressLint("PrivateApi")
internal fun isLibrary(packageName: String, uid: Int): Boolean {
    val manager = Framework.packageManager()
    val managerType = Class.forName("android.content.pm.IPackageManager")

    // Libraries are left out of what the package manager answers unless
    // asked for.
    val flags = MATCH_STATIC_SHARED_AND_SDK_LIBRARIES or MATCH_UNINSTALLED_PACKAGES
    val userId = userOf(uid)
    // The flags are a long from Android 13 on.
    val int = Int::class.javaPrimitiveType!!
    val withLong = managerType.optionalMethod("getApplicationInfo", String::class.java, Long::class.javaPrimitiveType!!, int)
    val info = if (withLong != null) {
        withLong.invoke(manager, packageName, flags.toLong(), userId)
    } else {
        managerType.getMethod("getApplicationInfo", String::class.java, int, int).invoke(manager, packageName, flags, userId)
    } as ApplicationInfo? ?: error("no such package")
    check(info.uid == uid) { "not a package of the uid" }
    return info.isFlagged("isStaticSharedLibrary") || info.isFlagged("isSdkLibrary")
}

/** Whether [method], a flag this Android version may not have, is set. */
private fun ApplicationInfo.isFlagged(method: String): Boolean = javaClass.optionalMethod(method)?.invoke(this) as Boolean? ?: false
