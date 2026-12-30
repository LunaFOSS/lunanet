package com.lunanet.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.net.RouteInfo
import android.net.wifi.WifiInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

internal enum class LinkType(val title: String) {
    WIFI("Wi-Fi"), MOBILE("Mobile data"), ETHERNET("Ethernet"), VPN("Android VPN"),
    USB("USB"), BLUETOOTH("Bluetooth"), SATELLITE("Satellite"), OTHER("Other network"),
    OFFLINE("No active network"), UNAVAILABLE("Network details unavailable")
}

internal enum class WifiAccess(val hint: String) {
    OFF("Name access is off"), PERMISSION("Precise location required"), LOCATION("Location is off")
}

internal typealias NetworkFields = List<Pair<String, String>>

internal data class CurrentNetwork(
    val type: LinkType,
    val status: String = "",
    val radio: NetworkFields = emptyList(),
    val wifiAccess: WifiAccess? = null,
    val addresses: NetworkFields = emptyList(),
    val dns: NetworkFields = emptyList(),
    val interfaceName: String = "",
    val interfaceDetails: NetworkFields = emptyList(),
    val routes: NetworkFields = emptyList(),
    val wifi: WifiLink? = null,
)

internal fun NetworkCapabilities.linkType() = when {
    // VPNs can advertise their underlying transports alongside TRANSPORT_VPN.
    hasTransport(TRANSPORT_VPN) -> LinkType.VPN
    Build.VERSION.SDK_INT >= 35 && hasTransport(TRANSPORT_SATELLITE) -> LinkType.SATELLITE
    hasTransport(TRANSPORT_WIFI) -> LinkType.WIFI
    hasTransport(TRANSPORT_CELLULAR) -> LinkType.MOBILE
    hasTransport(TRANSPORT_ETHERNET) -> LinkType.ETHERNET
    Build.VERSION.SDK_INT >= 31 && hasTransport(TRANSPORT_USB) -> LinkType.USB
    hasTransport(TRANSPORT_BLUETOOTH) -> LinkType.BLUETOOTH
    else -> LinkType.OTHER
}

private fun NetworkCapabilities.status(): String {
    val internet = when {
        hasCapability(NET_CAPABILITY_CAPTIVE_PORTAL) -> "Sign-in required"
        hasCapability(NET_CAPABILITY_VALIDATED) -> "Internet verified"
        hasCapability(NET_CAPABILITY_INTERNET) -> "Internet unverified"
        else -> "Local access only"
    }
    val cost = when {
        hasCapability(NET_CAPABILITY_NOT_METERED) -> "Unmetered"
        !isMeteredNetwork() -> "Temporarily unmetered"
        else -> "Metered"
    }
    return joinFields(internet, cost, if (isRoamingNetwork()) "Roaming" else "")
}

private fun LinkProperties.addresses(): NetworkFields = buildList {
    fun addresses(ipv4: Boolean) = linkAddresses.filter {
        if (ipv4) it.address is Inet4Address else it.address is Inet6Address
    }.joinToString("\n") { "${it.address.hostAddress}/${it.prefixLength}" }
    add("IPv4" to addresses(true))
    add("IPv6" to addresses(false))
    val routers = routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway?.hostAddress }
    add("Gateway" to routers.distinct().joinToString("\n"))
    if (Build.VERSION.SDK_INT >= 30) dhcpServerAddress?.hostAddress?.let { add("DHCP server" to it) }
}.filterValuesPresent()

private fun NetworkFields.filterValuesPresent() = filter { it.second.isNotBlank() }

private fun LinkProperties.dnsDetails(): NetworkFields = buildList {
    add("Servers" to dnsServers.mapNotNull(InetAddress::getHostAddress).joinToString("\n"))
    val name = privateDnsServerName
    add("Private DNS" to when {
        isPrivateDnsActive -> name ?: "Active"
        name != null -> "Inactive · $name"
        else -> "Inactive"
    })
    add("Search domains" to domains.orEmpty())
}.filterValuesPresent()

private fun Int.bandwidth() = if (this % 1000 == 0) "${this / 1000} Mbps" else "$this kbps"

private fun NetworkCapabilities.interfaceDetails(link: LinkProperties?): NetworkFields = buildList {
    if (link != null) {
        if (link.mtu > 0) add("MTU" to "${link.mtu} bytes")
        if (Build.VERSION.SDK_INT >= 30) link.nat64Prefix?.let { add("NAT64 prefix" to it.toString()) }
        link.httpProxy?.let { proxy ->
            add("HTTP proxy" to if (proxy.host.isNullOrBlank()) "Automatic (PAC)" else "${proxy.host}:${proxy.port}")
        }
    }
    if (linkDownstreamBandwidthKbps > 0) add("Est. downlink" to linkDownstreamBandwidthKbps.bandwidth())
    if (linkUpstreamBandwidthKbps > 0) add("Est. uplink" to linkUpstreamBandwidthKbps.bandwidth())
}.filterValuesPresent()

private fun RouteInfo.nextHop(): String = when {
    Build.VERSION.SDK_INT >= 33 && type == RouteInfo.RTN_UNREACHABLE -> "Unreachable"
    Build.VERSION.SDK_INT >= 33 && type == RouteInfo.RTN_THROW -> "Continue lookup"
    hasGateway() -> gateway?.hostAddress.orEmpty()
    else -> "On link"
}

internal fun Context.wifiNameAccess(enabled: Boolean) = when {
    !enabled -> WifiAccess.OFF
    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
        WifiAccess.PERMISSION
    getSystemService(LocationManager::class.java)?.isLocationEnabled == false -> WifiAccess.LOCATION
    else -> null
}

internal fun NetApplication.currentNetwork(readWifi: Boolean, identifiedWifi: Pair<Network, WifiInfo>? = null): CurrentNetwork {
    val cm = connectivity
    val network = cm.activeNetwork ?: return CurrentNetwork(LinkType.OFFLINE)
    val caps = cm.getNetworkCapabilities(network) ?: return CurrentNetwork(LinkType.UNAVAILABLE)
    val link = cm.getLinkProperties(network)
    val type = caps.linkType()
    val access = if (type == LinkType.WIFI) wifiNameAccess(readWifi) else null
    val wifi = if (type == LinkType.WIFI)
        wifiDetails(caps, access == null, identifiedWifi?.takeIf { it.first == network }?.second) else null
    val radio = if (type == LinkType.MOBILE) mobileDetails(caps) else wifi?.fields.orEmpty()
    if (cm.activeNetwork != network) return CurrentNetwork(LinkType.UNAVAILABLE)
    return CurrentNetwork(type, caps.status(), radio, access, link?.addresses().orEmpty(),
        link?.dnsDetails().orEmpty(), link?.interfaceName.orEmpty(), caps.interfaceDetails(link),
        link?.routes.orEmpty().map { it.destination.toString() to it.nextHop() }, wifi?.link)
}

// Observe only while the sheet is visible. This is independent of the service's
// routing snapshot, so radio updates cannot trigger tunnel reconfiguration.
private class NetworkObserver : NetworkCallback {
    constructor() : super()
    @RequiresApi(31) constructor(flags: Int) : super(flags)

    val changes = Channel<Unit>(Channel.CONFLATED)
    @Volatile var wifi: Pair<Network, WifiInfo>? = null
        private set

    override fun onAvailable(network: Network) {
        wifi = null
        changes.trySend(Unit)
    }
    override fun onLost(network: Network) {
        wifi = null
        changes.trySend(Unit)
    }
    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        wifi = (caps.transportInfo as? WifiInfo)?.let { network to it }
        changes.trySend(Unit)
    }
    override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
        changes.trySend(Unit)
    }
}

internal fun NetApplication.networkDetails(readWifi: Boolean, pollMillis: Long = 5_000) = flow {
    val callback = if (Build.VERSION.SDK_INT >= 31 && readWifi &&
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
        NetworkObserver(NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) else NetworkObserver()
    val registered = try {
        connectivity.registerDefaultNetworkCallback(callback)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) { false }
    try {
        while (currentCoroutineContext().isActive) {
            val info = try {
                currentNetwork(readWifi, callback.wifi)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                CurrentNetwork(LinkType.UNAVAILABLE)
            }
            emit(info)
            // Signal and link speed can change without a connectivity callback.
            withTimeoutOrNull(pollMillis) { callback.changes.receive() }
        }
    } finally {
        if (registered) connectivity.unregisterNetworkCallback(callback)
    }
}.flowOn(Dispatchers.IO)
