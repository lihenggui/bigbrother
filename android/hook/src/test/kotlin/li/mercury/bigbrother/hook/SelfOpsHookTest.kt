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

import android.app.AppOpsManager
import android.app.SyncNotedAppOp
import android.content.AttributionSource
import android.os.Binder
import android.os.Parcel
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val UID = 10_205
private const val OTHER = 10_206
private const val PKG = "com.example.player"
private const val SERVICE = "com.android.internal.app.IAppOpsService"
private const val STORAGE = "android:read_external_storage"
private const val STORAGE_PERMISSION = "android.permission.READ_EXTERNAL_STORAGE"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SelfOpsHookTest {
    private val loader = checkNotNull(javaClass.classLoader)
    private val checks = assertNotNull(OpChecks.find(loader))
    private val file = File(Files.createTempDirectory("self-ops").toFile(), "list")
    private val list = SandboxList(file, { error("unreadable list") }, { _, _ -> })
    private val health = SandboxHook.Health {}
    private val asked = mutableListOf<Pair<Int, String>>()
    private var granted = setOf(STORAGE_PERMISSION)
    private val hooker = SelfOpHooker(health, list, checks) { uid, permission ->
        asked += uid to permission
        permission in granted
    }

    @BeforeTest
    fun setUp() {
        list(STORAGE)
        ShadowBinder.setCallingUid(UID)
    }

    @AfterTest
    fun tearDown() {
        ShadowBinder.reset()
        file.parentFile?.deleteRecursively()
    }

    @Test
    fun givenAGrantedPermission_whenTheAppAsksAboutItself_thenEveryCheckSaysAllowed() {
        assertEquals(AppOpsManager.MODE_ALLOWED, check("checkOperation"))
        assertEquals(AppOpsManager.MODE_ALLOWED, check("checkOperationRaw"))
        assertEquals(AppOpsManager.MODE_ALLOWED, note("noteOperation") { writeInt(UID) })
        assertEquals(AppOpsManager.MODE_ALLOWED, note("noteProxyOperation") { writeTypedObject(source(UID, UID), 0) })
        assertEquals(AppOpsManager.MODE_ALLOWED, check("checkOperationForDevice"))
        assertEquals(AppOpsManager.MODE_ALLOWED, check("checkOperationRawForDevice"))
        assertEquals(AppOpsManager.MODE_ALLOWED, note("noteOperationForDevice") { writeInt(UID) })
        assertEquals(AppOpsManager.MODE_ALLOWED, note("noteProxyOperationWithState") { writeTypedObject(source(UID, UID), 0) })
    }

    @Test
    fun givenAPermissionNotGranted_whenTheAppAsks_thenTheAnswerStays() {
        granted = emptySet()

        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation"))
        assertEquals(AppOpsManager.MODE_IGNORED, note("noteOperation") { writeInt(UID) })
    }

    @Test
    fun givenAProvider_whenItAsksAboutTheApp_thenTheOpIsStillIgnored() {
        ShadowBinder.setCallingUid(OTHER)

        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation"))
        assertEquals(AppOpsManager.MODE_IGNORED, note("noteProxyOperation") { writeTypedObject(source(OTHER, UID), 0) })
        assertTrue(asked.isEmpty())
    }

    @Test
    fun givenTheApp_whenItAsksAboutAnother_thenTheAnswerStays() {
        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation", uid = OTHER))
        assertEquals(AppOpsManager.MODE_IGNORED, note("noteProxyOperation") { writeTypedObject(source(UID, OTHER), 0) })
        assertEquals(AppOpsManager.MODE_IGNORED, note("noteProxyOperation") { writeTypedObject(source(UID, null), 0) })
    }

    @Test
    fun givenAnOpNotListed_whenTheAppAsks_thenTheAnswerStays() {
        list("android:camera")

        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation"))
    }

    @Test
    fun givenAnOpThatFollowsAnother_whenTheAppAsks_thenTheOpAndPermissionFollowedDecide() {
        list("android:coarse_location")
        granted = setOf("android.permission.ACCESS_COARSE_LOCATION")

        assertEquals(AppOpsManager.MODE_ALLOWED, check("checkOperation", op = "android:wifi_scan"))
    }

    @Test
    fun givenAnotherAnswer_whenTheAppAsks_thenItStays() {
        for (mode in listOf(AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_FOREGROUND)) {
            assertEquals(mode, check("checkOperationRaw", mode = mode))
        }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun givenAnExceptionOrAnotherCall_whenAnswered_thenTheReplyStays() {
        val failed = transact(code("checkOperation"), { writeInt(op(STORAGE)).also { writeInt(UID) } }) { writeInt(-1) }
        val other = transact(code("startWatchingMode"), { writeInt(op(STORAGE)).also { writeInt(UID) } }) { answer(AppOpsManager.MODE_IGNORED) }

        assertEquals(-1, failed.readInt())
        assertEquals(listOf(0, AppOpsManager.MODE_IGNORED), listOf(other.readInt(), other.readInt()))
        assertTrue(health.active)
    }

    @Test
    fun givenAFailure_whenTheAppAsks_thenTheHookStopsAndTheAnswerStays() {
        val failing = SelfOpHooker(health, list, checks) { _, _ -> error("no package manager") }

        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation", hooker = failing))
        assertFalse(health.active)
        assertEquals(AppOpsManager.MODE_IGNORED, check("checkOperation"))
    }

    private fun list(vararg ops: String) {
        file.writeText("$UID 0000000000000001\nitems $UID none\nwithhold $UID none\nself_ops $UID ${ops.joinToString(",")}\n")
        list.reload()
    }

    private fun op(name: String): Int = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java).invoke(null, name) as Int

    private fun code(call: String): Int = Class.forName("$SERVICE\$Stub").getDeclaredField("TRANSACTION_$call").apply { isAccessible = true }.getInt(null)

    private fun source(uid: Int, next: Int?): AttributionSource = AttributionSource.Builder(uid).setPackageName(PKG)
        .apply { if (next != null) setNext(AttributionSource.Builder(next).setPackageName(PKG).build()) }
        .build()

    private fun Parcel.answer(mode: Int) {
        writeNoException()
        writeInt(mode)
    }

    private fun check(call: String, op: String = STORAGE, uid: Int = UID, mode: Int = AppOpsManager.MODE_IGNORED, hooker: SelfOpHooker = this.hooker): Int {
        val reply = transact(
            code(call),
            {
                writeInt(op(op))
                writeInt(uid)
                writeString(PKG)
            },
            hooker,
        ) { answer(mode) }
        reply.readException()
        return reply.readInt()
    }

    /** The mode noted, with the rest of the answer as the system gave it. */
    private fun note(call: String, subject: Parcel.() -> Unit): Int {
        val constructor = SyncNotedAppOp::class.java.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, String::class.java)
        fun noted(mode: Int) = constructor.newInstance(mode, op(STORAGE), "tag", PKG)
        val reply = transact(
            code(call),
            {
                writeInt(op(STORAGE))
                subject()
            },
        ) {
            writeNoException()
            writeTypedObject(noted(AppOpsManager.MODE_IGNORED), 0)
        }
        reply.readException()
        val answer = reply.readTypedObject(SyncNotedAppOp.CREATOR)
        assertEquals(0, reply.dataAvail())
        return listOf(AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_IGNORED).single { noted(it) == answer }
    }

    private fun transact(code: Int, arguments: Parcel.() -> Unit, hooker: SelfOpHooker = this.hooker, answer: Parcel.() -> Unit): Parcel {
        val data = Parcel.obtain().apply {
            writeInterfaceToken(SERVICE)
            arguments()
        }
        val reply = Parcel.obtain()
        val chain = TestHookChain(listOf(code, data, reply, 0), Binder()) {
            reply.answer()
            true
        }
        assertEquals(true, hooker.intercept(chain))
        assertEquals(1, chain.originalCalls)
        reply.setDataPosition(0)
        return reply
    }
}
