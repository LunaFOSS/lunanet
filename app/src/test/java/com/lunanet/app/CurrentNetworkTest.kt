package com.lunanet.app

import android.Manifest
import android.location.LocationManager
import android.net.*
import android.net.NetworkCapabilities.*
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w380dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CurrentNetworkTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val cm get() = shadowOf(app.connectivity)
    private val network get() = requireNotNull(app.connectivity.activeNetwork)

    private fun wifi(): NetworkCapabilities {
        val caps = ShadowNetworkCapabilities.newInstance()
        val info = WifiInfo.Builder().setSsid("Lab Wi-Fi".toByteArray()).setBssid("02:11:22:33:44:55")
            .setCurrentSecurityType(WifiInfo.SECURITY_TYPE_SAE).setRssi(-53).build()
        shadowOf(info).setFrequency(5180)
        shadowOf(info).setLinkSpeed(866)
        shadowOf(caps).apply {
            addCapability(NET_CAPABILITY_INTERNET)
            addCapability(NET_CAPABILITY_VALIDATED)
            addCapability(NET_CAPABILITY_NOT_METERED)
            addTransportType(TRANSPORT_WIFI)
            setTransportInfo(info)
            setLinkDownstreamBandwidthKbps(120000)
            setLinkUpstreamBandwidthKbps(30000)
        }
        cm.setNetworkCapabilities(network, caps)
        return caps
    }

    private fun localLink() {
        val router = InetAddress.getByName("192.0.2.1") as Inet4Address
        val link = LinkProperties().apply {
            interfaceName = "wlan0"
            mtu = 1500
            dhcpServerAddress = router
            setDnsServers(listOf(router, InetAddress.getByName("192.0.2.2")))
            val constructor = LinkAddress::class.java.getConstructor(String::class.java)
            setLinkAddresses(listOf(constructor.newInstance("192.0.2.8/24"), constructor.newInstance("2001:db8::3/64")))
            val route = RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java, String::class.java)
            addRoute(route.newInstance(IpPrefix(InetAddress.getByName("0.0.0.0"), 0), router, "wlan0"))
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setUsePrivateDns",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setPrivateDnsServerName",
                ReflectionHelpers.ClassParameter.from(String::class.java, "resolver.example"))
        }
        cm.setLinkProperties(network, link)
    }

    private fun open() {
        ui.awaitText("Activity")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Current network").performScrollTo().performClick()
    }

    @Test fun wifiNamesFollowBothTheSwitchAndAndroidAccess() {
        wifi()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val location = shadowOf(app.getSystemService(LocationManager::class.java))
        location.setLocationEnabled(true)
        val disabled = app.currentNetwork(false)
        assertEquals(WifiAccess.OFF, disabled.wifiAccess)
        assertEquals("-53 dBm", disabled.radio.toMap()["Signal"])
        assertFalse(disabled.radio.toMap().containsKey("Network name"))
        assertFalse(disabled.radio.toMap().containsKey("BSSID"))
        val enabled = app.currentNetwork(true)
        assertEquals("Lab Wi-Fi", enabled.radio.toMap()["Network name"])
        assertEquals("02:11:22:33:44:55", enabled.radio.toMap()["BSSID"])
        location.setLocationEnabled(false)
        val hidden = app.currentNetwork(true)
        assertEquals(WifiAccess.LOCATION, hidden.wifiAccess)
        assertEquals(disabled.radio, hidden.radio)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertEquals(WifiAccess.PERMISSION, app.currentNetwork(true).wifiAccess)
    }

    @Test @Config(sdk = [29])
    @Suppress("DEPRECATION")
    fun androidTenCanShowLinkDetailsWithoutWifiIdentifiers() {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(TRANSPORT_WIFI)
        shadowOf(caps).addCapability(NET_CAPABILITY_CAPTIVE_PORTAL)
        cm.setNetworkCapabilities(network, caps)
        val radio = app.getSystemService(WifiManager::class.java).connectionInfo
        shadowOf(radio).apply {
            setSSID("Private network")
            setFrequency(2412)
            setRssi(-65)
        }
        open()
        ui.awaitText("-65 dBm")
        ui.onNodeWithText("Private network").assertDoesNotExist()
        ui.onNodeWithText("2412 MHz", substring = true).assertExists()
        ui.onNodeWithText("Sign-in required", substring = true).assertExists()
    }

    @Test fun rejectsRedactedIdentifiersAndWifiInfoFromAnotherNetwork() {
        val other = wifi().transportInfo as WifiInfo
        val redacted = WifiInfo.Builder().setBssid("02:00:00:00:00:00").setRssi(-127).build()
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(TRANSPORT_WIFI)
        shadowOf(caps).setTransportInfo(redacted)
        cm.setNetworkCapabilities(network, caps)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        val old = org.robolectric.shadows.ShadowNetwork.newInstance(888)
        val hidden = app.currentNetwork(true, old to other).radio.toMap()
        assertFalse("Network name" in hidden)
        assertFalse("BSSID" in hidden)
        assertFalse("Signal" in hidden)
        val matched = app.currentNetwork(true, network to other)
        assertEquals("Lab Wi-Fi", matched.radio.toMap()["Network name"])
    }

    @Test fun showsNetworkAddressesAndSwitchesToMobileWithoutStartingTheService() {
        ui.awaitText("Activity")
        app.settings.value = initial().change("theme" to "DARK", "readWifi" to true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        wifi()
        localLink()
        val callbacks = cm.networkCallbacks.toSet()
        open()
        ui.awaitText("Lab Wi-Fi")
        ui.onNodeWithText("WPA3 Personal").assertIsDisplayed()
        ui.onNodeWithText("36").assertIsDisplayed()
        ui.onNodeWithText("192.0.2.8/24").assertIsDisplayed()
        ui.onNodeWithText("IPv6").assertExists()
        ui.onNodeWithText("Gateway").assertExists()
        ui.onNodeWithText("resolver.example").assertExists()
        ui.preview("current-network-wifi", isDialog())
        ui.onNodeWithContentDescription("Calculate subnet for 192.0.2.8/24").performClick()
        ui.onNodeWithText("Address or subnet").assertTextContains("192.0.2.8/24")
        ui.onNodeWithText("192.0.2.0/24").assertExists()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Interface").performScrollTo().performClick()
        ui.onNodeWithText("1500 bytes").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Routes").performScrollTo().performClick()
        ui.onNodeWithText("Next hop").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("0.0.0.0/0").assertIsDisplayed()
        ui.preview("current-network-routes", isDialog())

        val cfg = requireNotNull(app.settings.value)
        app.settings.value = cfg.createAndSwitch("Travel", null)
        val data = ShadowNetworkCapabilities.newInstance()
        shadowOf(data).apply {
            addTransportType(TRANSPORT_CELLULAR)
            addCapability(NET_CAPABILITY_VALIDATED)
            addCapability(NET_CAPABILITY_NOT_ROAMING)
        }
        app.installMobileRadio(lteRsrp = -95)
        cm.setNetworkCapabilities(network, data)
        cm.setLinkProperties(network, LinkProperties().apply {
            interfaceName = "rmnet0"
            mtu = 1420
            setLinkAddresses(listOf(LinkAddress::class.java.getConstructor(String::class.java).newInstance("192.0.2.77/32")))
            setDnsServers(listOf(InetAddress.getByName("192.0.2.53")))
        })
        (cm.networkCallbacks - callbacks).single().onCapabilitiesChanged(network, data)
        ui.awaitText("Example Mobile")
        ui.onNodeWithText("Mobile data").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("-95 dBm").assertIsDisplayed()
        ui.onNodeWithText("Lab Wi-Fi").assertDoesNotExist()
        ui.onNodeWithText("resolver.example").assertDoesNotExist()
        ui.preview("current-network-mobile", isDialog())
        assertEquals(Phase.OFF, app.phase.value)
        ui.onNodeWithContentDescription("Close").performClick()
        ui.awaitDialogsClosed()
        ui.onNode(hasText("Tools") and hasClickAction()).assertIsSelected()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Current network").assertDoesNotExist()
        ui.waitUntil(5_000) { cm.networkCallbacks == callbacks }
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
    fun permissionShortcutReturnsToNetworkDetailsAndRefreshHandlesDisconnect() {
        ui.awaitText("Activity")
        app.settings.value = initial().change("theme" to "LIGHT", "uiScale" to "1.2")
        wifi()
        localLink()
        open()
        ui.awaitText("Name access is off")
        ui.onNodeWithText("Lab Wi-Fi").assertDoesNotExist()
        ui.preview("current-network-compact", isDialog())
        ui.onNodeWithText("Wi-Fi name").performClick()
        ui.onNodeWithText("Wi-Fi name access").performScrollTo().assertIsOff()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Wi-Fi name access").assertDoesNotExist()
        ui.onNodeWithText("Routes").performScrollTo().assertIsDisplayed()
        cm.setActiveNetworkInfo(null)
        ui.onNodeWithContentDescription("Refresh network details").performClick()
        ui.awaitText("No active network")
        ui.onNodeWithText("192.0.2.8/24").assertDoesNotExist()
        assertEquals(Phase.OFF, app.phase.value)
    }

    @Test fun vpnWithWifiTransportDoesNotExposeAnUnrelatedRadio() {
        val caps = wifi()
        shadowOf(caps).addTransportType(TRANSPORT_VPN)
        cm.setNetworkCapabilities(network, caps)
        val details = app.currentNetwork(true)
        assertEquals(LinkType.VPN, details.type)
        assertTrue(details.radio.isEmpty())
        assertNull(details.wifiAccess)
    }
}
