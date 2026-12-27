package com.lunanet.app

import android.Manifest
import android.location.LocationManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.wifi.WifiManager
import java.net.InetAddress
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanRoutesTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val cm get() = app.connectivity
    private val network get() = requireNotNull(cm.activeNetwork)

    @org.junit.Before fun awaitInitialSettings() {
        runBlocking { withTimeout(10_000) { app.settings.filterNotNull().first() } }
    }

    // RouteInfo constructors are hidden from the public Android SDK.
    private fun route(address: String, bits: Int, type: Int = RouteInfo.RTN_UNICAST): RouteInfo =
        RouteInfo::class.java.getConstructor(IpPrefix::class.java, Int::class.javaPrimitiveType)
            .newInstance(IpPrefix(InetAddress.getByName(address), bits), type)

    @Test fun advertisesSortedUnicastPrefixesFromTheActiveLink() {
        val dns = InetAddress.getByName("192.168.1.1")
        shadowOf(cm).setLinkProperties(network, LinkProperties().apply {
            setDnsServers(listOf(dns))
            addRoute(route("fd00:abcd::", 64))
            addRoute(route("192.168.1.0", 24))
            addRoute(route("10.0.0.7", 32))
            addRoute(route("192.168.1.0", 24))
            addRoute(route("224.0.0.0", 4))
            addRoute(route("10.2.0.0", 16, RouteInfo.RTN_THROW))
            addRoute(route("fd00:9876::", 64, RouteInfo.RTN_UNREACHABLE))
        })
        val env = app.network()
        val v6 = InetAddress.getByName("fd00:abcd::").hostAddress
        assertEquals(listOf("10.0.0.7/32", "192.168.1.0/24", "$v6/64"), env.values("lanRoutes"))
        assertEquals(listOf("192.168.1.1"), env.values("servers"))
    }

    @Test fun defaultsAreKnownEmptyAndMissingLinkIsUnknown() {
        assertFalse(app.network().has("lanRoutes"))
        shadowOf(cm).setLinkProperties(network, LinkProperties().apply {
            addRoute(route("0.0.0.0", 0))
            addRoute(route("::", 0))
            addRoute(route("0.0.0.0", 1))
            addRoute(route("128.0.0.0", 1))
            addRoute(route("::", 1))
            addRoute(route("8000::", 1))
        })
        assertEquals(0, app.network().getJSONArray("lanRoutes").length())
    }

    @Test fun vpnRoutesAreNeverUsedForLanAccess() {
        val caps = requireNotNull(cm.getNetworkCapabilities(network))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        shadowOf(cm).setLinkProperties(network, LinkProperties().apply {
            addRoute(route("10.0.0.0", 8))
        })
        assertFalse(app.network().has("lanRoutes"))
    }

    @Test
    @Suppress("DEPRECATION")
    fun trustedSocketRechecksLiveAccessPointRouteAndSavedCriteriaBeforeBinding() {
        val caps = requireNotNull(cm.getNetworkCapabilities(network))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        val link = LinkProperties().apply { addRoute(route("192.168.50.0", 24)) }
        shadowOf(cm).setLinkProperties(network, link)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val info = shadowOf(app.getSystemService(WifiManager::class.java).connectionInfo)
        val accessPoint = "02:11:22:33:44:55"
        info.setSSID("Studio")
        info.setBSSID(accessPoint)
        val base = initial().change("readWifi" to true)
        app.settings.value = base
        val saved = networkDraft(app.network(inspectWifi = true)).normalizedNetwork()
        assertEquals(listOf(accessPoint), saved.values("bssids"))
        assertEquals(listOf("192.168.50.0/24"), saved.values("subnets"))
        app.settings.value = base.replace(TRUSTED, saved)
        fun request(item: Doc) = doc("handle" to network.networkHandle.toString(), "ip" to "192.168.50.9",
            "wifi" to "", "trustedNetwork" to item.id, "fingerprint" to item.text("fingerprint"))
        val original = request(saved)
        fun verdict() = app.network().getJSONObject("trusted").text(saved.id)
        assertEquals("match", verdict())
        assertEquals(network, app.deviceWifiNetwork(original))
        assertNull(app.deviceWifiNetwork(original.change("anyWifi" to true)))
        info.setBSSID("02:11:22:33:44:66")
        assertEquals("away", verdict())
        assertNull(app.deviceWifiNetwork(original))
        info.setBSSID("02:00:00:00:00:00")
        assertEquals("unknown", verdict())
        assertNull(app.deviceWifiNetwork(original))
        info.setBSSID(accessPoint)
        val edited = saved.change("ssids" to JSONArray(listOf("Studio", "Annex"))).normalizedNetwork()
        app.settings.value = base.replace(TRUSTED, edited)
        assertEquals("match", verdict())
        assertNull(app.deviceWifiNetwork(original))
        assertEquals(network, app.deviceWifiNetwork(request(edited)))
        shadowOf(cm).setLinkProperties(network, LinkProperties().apply { addRoute(route("0.0.0.0", 0)) })
        assertNull(app.deviceWifiNetwork(request(edited)))
    }

    @Test
    @Suppress("DEPRECATION")
    fun savedDeviceRechecksLiveWifiAndNeverInfersAnyWifiFromAnEmptyName() {
        val caps = requireNotNull(cm.getNetworkCapabilities(network))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        shadowOf(cm).setLinkProperties(network, LinkProperties().apply {
            addRoute(route("192.168.8.0", 24))
            addRoute(route("0.0.0.0", 0))
        })
        val name = "Sample network"
        val named = doc("handle" to network.networkHandle.toString(), "ip" to "192.168.8.42", "wifi" to name)
        val any = named.change("wifi" to "", "anyWifi" to true)
        val location = shadowOf(app.getSystemService(LocationManager::class.java))
        val info = shadowOf(app.getSystemService(WifiManager::class.java).connectionInfo)
        location.setLocationEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        info.setSSID(name)
        app.settings.value = initial().change("readWifi" to true)
        assertEquals(name, app.network().text("ssid"))
        assertEquals(network, app.deviceWifiNetwork(named))
        info.setSSID("Guest")
        assertNull(app.deviceWifiNetwork(named))
        assertEquals(network, app.deviceWifiNetwork(any))
        info.setSSID(name)
        location.setLocationEnabled(false)
        assertEquals("", app.network().text("ssid"))
        assertNull(app.deviceWifiNetwork(named))
        assertNull(app.deviceWifiNetwork(named.change("wifi" to "")))
        assertNull(app.deviceWifiNetwork(named.change("anyWifi" to true)))
        location.setLocationEnabled(true)
        app.settings.value = initial()
        assertNull(app.deviceWifiNetwork(named))
        assertEquals(network, app.deviceWifiNetwork(any))
        assertNull(app.deviceWifiNetwork(any.change("handle" to "stale")))
        assertNull(app.deviceWifiNetwork(any.change("ip" to "192.168.9.42")))
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(network, caps)
        assertNull(app.deviceWifiNetwork(any))
    }
}
