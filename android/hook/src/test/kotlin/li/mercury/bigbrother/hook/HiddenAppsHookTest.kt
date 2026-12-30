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

@file:Suppress("DEPRECATION")

package li.mercury.bigbrother.hook

import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Parcel
import android.os.Parcelable
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Answers from the object itself what Robolectric would answer from its stand-in. */
@Implements(NetworkInfo::class)
class PlainNetworkInfo : ShadowNetworkInfo() {
    @RealObject
    private lateinit var network: NetworkInfo

    @Implementation
    override fun getType(): Int = ReflectionHelpers.getField(network, "mNetworkType")

    @Implementation
    override fun getDetailedState(): NetworkInfo.DetailedState = ReflectionHelpers.getField(network, "mDetailedState")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], shadows = [PlainNetworkInfo::class])
class HiddenAppsHookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val health = SandboxHook.Health {}

    /** 10205 sees no other app, 10206 is isolated and sees them all, and 10207 is not isolated. */
    private val list by lazy {
        val file = temporary.newFile().apply {
            writeText("10205 00000000000000aa\nitems 10205 installed_apps\n10206 00000000000000bb\nitems 10206 device_ids\n")
        }
        SandboxList(file, { error("unreadable") }, { _, _ -> }).apply { reload() }
    }
    private val hidden by lazy { AppFilter(health, list::hidesAppsFrom) { name, _ -> name.startsWith("com.hidden") } }

    /** Robolectric leaves out what the class sets up as it is loaded. */
    @BeforeTest
    fun setUp() = Shadow.directInitialize(NetworkInfo::class.java)

    private fun vpn(app: String) = NetworkInfo(ConnectivityManager.TYPE_VPN, 0, "VPN", "").apply {
        setDetailedState(NetworkInfo.DetailedState.CONNECTED, "reason", "VPN:$app")
    }

    @Test
    fun givenComponentsListed_whenTheCallerSeesNoOtherApp_thenTheHiddenOnesAreLeftOut() {
        val shown = ComponentName("com.android.settings", "Admin")
        val listed = listOf(ComponentName("com.hidden.admin", "Admin"), shown)
        fun answer(uid: Int, answer: Any?): Any? {
            ShadowBinder.setCallingUid(uid)
            return AppListingHooker(health, hidden) { (it as ComponentName).packageName }.intercept(TestHookChain { answer })
        }

        assertEquals(listOf(shown), answer(10_205, listed))
        assertSame(listed, answer(10_206, listed))
        assertSame(listed, answer(10_207, listed))
        assertNull(answer(10_205, null))
        assertEquals(2, listed.size)
    }

    @Test
    fun givenACallerThatSeesEveryApp_whenAppsAreListed_thenTheListIsNotGoneThrough() {
        ShadowBinder.setCallingUid(10_206)
        val listed = listOf("com.hidden.app")
        val hooker = AppListingHooker(health, hidden) { error("read") }
        assertSame(listed, hooker.intercept(TestHookChain { listed }))
        assertTrue(health.active)
    }

    @Test
    fun givenThePackageManagerFails_whenAppsAreListed_thenTheyAreAllLeftAndTheHookStops() {
        ShadowBinder.setCallingUid(10_205)
        val broken = AppFilter(health, list::hidesAppsFrom) { _, _ -> error("not started") }
        val listed = listOf("com.hidden.app")
        assertEquals(listed, AppListingHooker(health, broken) { it as String }.intercept(TestHookChain { listed }))
        assertFalse(health.active)
        assertFalse(hidden.leavesOut("com.hidden.app", 10_205))
    }

    @Test
    fun givenAVpnOfAHiddenApp_whenItsNetworkIsReturned_thenItIsWrittenWithoutTheName() {
        val network = vpn("com.hidden.vpn")
        fun written(uid: Int, flags: Int = Parcelable.PARCELABLE_WRITE_RETURN_VALUE): NetworkInfo {
            ShadowBinder.setCallingUid(uid)
            val parcel = Parcel.obtain()
            val chain = TestHookChain(listOf(parcel, flags), network) { network.writeToParcel(parcel, flags) }
            NetworkInfoHooker(health, hidden).intercept(chain)
            parcel.setDataPosition(0)
            return NetworkInfo.CREATOR.createFromParcel(parcel).also { assertEquals(0, parcel.dataAvail()) }
        }

        val shown = written(10_205)
        assertNull(shown.extraInfo)
        assertEquals(ConnectivityManager.TYPE_VPN, shown.type)
        assertEquals(NetworkInfo.DetailedState.CONNECTED, shown.detailedState)
        assertEquals("reason", shown.reason)
        assertEquals("VPN:com.hidden.vpn", written(10_206).extraInfo)
        // Not an answer to the caller but something sent on its behalf.
        assertEquals("VPN:com.hidden.vpn", written(10_205, flags = 0).extraInfo)
        assertEquals("VPN:com.hidden.vpn", network.extraInfo)
    }

    @Test
    fun givenABroadcastAboutAVpn_whenItGoesToTheApp_thenOnlyTheNameIsMissing() {
        val rule = ConnectionRule(hidden)
        fun sent(app: String) = Intent(ConnectivityManager.CONNECTIVITY_ACTION).apply {
            putExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, ConnectivityManager.TYPE_VPN)
            putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, vpn(app))
            putExtra(ConnectivityManager.EXTRA_EXTRA_INFO, "VPN:$app")
        }
        val intent = sent("com.hidden.vpn")

        val shown = checkNotNull(rule.shown(intent, 10_205))
        assertFalse(shown.hasExtra(ConnectivityManager.EXTRA_EXTRA_INFO))
        assertNull(shown.getParcelableExtra<NetworkInfo>(ConnectivityManager.EXTRA_NETWORK_INFO)?.extraInfo)
        assertEquals(ConnectivityManager.TYPE_VPN, shown.getIntExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, -1))
        assertNull(rule.shown(intent, 10_206))
        assertNull(rule.shown(sent("com.shown.vpn"), 10_205))
        assertEquals("VPN:com.hidden.vpn", intent.getStringExtra(ConnectivityManager.EXTRA_EXTRA_INFO))

        assertTrue(rule.concerns(intent))
        assertFalse(rule.concerns(Intent(ConnectivityManager.CONNECTIVITY_ACTION).putExtra(ConnectivityManager.EXTRA_EXTRA_INFO, "internet")))
        assertFalse(rule.concerns(Intent("com.example.OTHER").putExtra(ConnectivityManager.EXTRA_EXTRA_INFO, "VPN:com.hidden.vpn")))
    }
}
