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

import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InstallationTest {
    private val token = "a".repeat(32)
    private val missing = InstallCheck.Missing(ErrnoException("lstat", OsConstants.ENOENT))

    @Test
    fun givenMissingPrimary_whenSharedUidSiblingMatches_thenReturnsSiblingInstallation() {
        val resolved = resolveCurrentInstallation(
            uid = 10_100,
            owner = Installation("com.example.primary", token),
            userDirExists = { true },
            checkPackage = { pkg ->
                when (pkg) {
                    "com.example.primary" -> missing
                    "com.example.sibling" -> InstallCheck.Match
                    else -> InstallCheck.Mismatch
                }
            },
            packagesOfUid = { listOf("com.example.sibling") },
            allUserIds = { error("not needed when user dir exists") },
        )
        assertEquals(Installation("com.example.sibling", token), resolved)
    }

    @Test
    fun givenMissingPrimary_whenListedSiblingIsUnverifiable_thenThrowsInsteadOfRetiring() {
        // A listed sibling with a mismatched or missing cookie retires cleanly.
        assertNull(
            resolveCurrentInstallation(
                uid = 10_100,
                owner = Installation("com.example.gone", token),
                userDirExists = { true },
                checkPackage = { pkg ->
                    when (pkg) {
                        "com.example.gone" -> missing
                        else -> InstallCheck.Mismatch
                    }
                },
                packagesOfUid = { listOf("com.example.other") },
                allUserIds = { error("not needed when user dir exists") },
            ),
        )

        // A listed sibling whose directory is ENOENT (e.g. filtered mount view) must not retire.
        try {
            resolveCurrentInstallation(
                uid = 10_100,
                owner = Installation("com.example.gone", token),
                userDirExists = { true },
                checkPackage = { missing },
                packagesOfUid = { listOf("com.example.sibling") },
                allUserIds = { error("not needed when user dir exists") },
            )
            fail("expected ENOENT when a listed sibling directory cannot be verified")
        } catch (e: ErrnoException) {
            assertTrue(e.errno == OsConstants.ENOENT)
        }

        // A primary still listed by PackageManager must not retire on ENOENT.
        try {
            resolveCurrentInstallation(
                uid = 10_100,
                owner = Installation("com.example.live", token),
                userDirExists = { true },
                checkPackage = { missing },
                packagesOfUid = { listOf("com.example.live") },
                allUserIds = { error("not needed when user dir exists") },
            )
            fail("expected ENOENT when package is still installed")
        } catch (e: ErrnoException) {
            assertTrue(e.errno == OsConstants.ENOENT)
        }
    }

    @Test
    fun givenMissingSecondaryUserDir_whenProfileDeletedFromUserManager_thenRetires() {
        assertNull(
            resolveCurrentInstallation(
                uid = 1_010_100,
                owner = Installation("com.example.work", token),
                userDirExists = { false },
                checkPackage = { missing },
                packagesOfUid = { error("not needed when user dir is missing") },
                allUserIds = { listOf(0) },
            ),
        )

        try {
            resolveCurrentInstallation(
                uid = 1_010_100,
                owner = Installation("com.example.work", token),
                userDirExists = { false },
                checkPackage = { missing },
                packagesOfUid = { error("not needed when user dir is missing") },
                allUserIds = { listOf(0, 10) },
            )
            fail("expected ENOENT while secondary profile still exists in UserManager")
        } catch (e: ErrnoException) {
            assertTrue(e.errno == OsConstants.ENOENT)
        }
    }

    @Test
    fun givenMissingPrimaryUserDir_whenCheckingCurrent_thenNeverRetires() {
        try {
            resolveCurrentInstallation(
                uid = 10_100,
                owner = Installation("com.example.app", token),
                userDirExists = { false },
                checkPackage = { missing },
                packagesOfUid = { emptyList() },
                allUserIds = { emptyList() },
            )
            fail("expected ENOENT when user 0 dir is missing")
        } catch (e: ErrnoException) {
            assertTrue(e.errno == OsConstants.ENOENT)
        }
    }
}
