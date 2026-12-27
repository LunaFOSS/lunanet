package com.lunanet.app

import android.annotation.SuppressLint
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import java.util.TimeZone
import org.json.JSONArray

// Android 10 returns the same sentinel but doesn't expose WifiManager.UNKNOWN_SSID.
internal const val UNKNOWN_WIFI_NAME = "<unknown ssid>"

internal fun NetworkCapabilities.isMeteredNetwork() =
    !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
        (Build.VERSION.SDK_INT < 30 || !hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))

internal fun NetworkCapabilities.isRoamingNetwork() = !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)

// A pair of /1 routes can also serve as a default route. Android exposes
// only unicast routes to apps below API 33.
private fun RouteInfo.isLanRoute() = destination.prefixLength > 1 && !destination.address.isMulticastAddress &&
    (Build.VERSION.SDK_INT < 33 || type == RouteInfo.RTN_UNICAST)

private fun LinkProperties.lanRoutes(): JSONArray {
    val prefixes = routes.filter { it.isLanRoute() }.mapNotNull { route ->
        val prefix = route.destination
        prefix.address.hostAddress?.substringBefore('%')?.let { "$it/${prefix.prefixLength}" }
    }
    return JSONArray(prefixes.distinct().sorted())
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
private fun NetApplication.wifiName(): String {
    return try {
        if (wifiNameAccess(settings.value?.optBoolean("readWifi") == true) != null) return ""
        getSystemService(WifiManager::class.java)?.connectionInfo?.ssid?.removeSurrounding("\"")
            ?.takeUnless { it == UNKNOWN_WIFI_NAME }.orEmpty()
    } catch (_: SecurityException) { "" }
}

// Pin the socket before its first packet, even if connectivity callbacks
// haven't caught up. Go owns the descriptor, so bind through a duplicate.
internal fun NetApplication.bindDeviceWifi(request: Doc): Boolean {
    val net = deviceWifiNetwork(request) ?: return false
    ParcelFileDescriptor.fromFd(request.getInt("fd")).use { net.bindSocket(it.fileDescriptor) }
    return true
}

internal fun NetApplication.deviceWifiNetwork(request: Doc): Network? {
    val cm = connectivity
    val net = cm.activeNetwork ?: return null
    if (request.text("handle") != net.networkHandle.toString()) return null
    val caps = cm.getNetworkCapabilities(net) ?: return null
    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
    val ip = InetAddresses.parseNumericAddress(request.getString("ip"))
    val link = cm.getLinkProperties(net) ?: return null
    if (link.routes.none { it.isLanRoute() && it.destination.contains(ip) }) return null
    val wifi = request.opt("wifi") as? String ?: return null
    when (request.opt("anyWifi")) {
        true -> if (wifi.isNotEmpty()) return null
        null, false -> if (wifi.isBlank() || wifiName() != wifi) return null
        else -> return null
    }
    return net.takeIf { cm.activeNetwork == it }
}

internal fun NetApplication.network(): Doc {
    val cm = connectivity
    val net = cm.activeNetwork
    val caps = cm.getNetworkCapabilities(net)
    val type = when {
        caps == null -> "offline"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }
    val ssid = if (type == "wifi") wifiName() else ""
    val link = net?.let { cm.getLinkProperties(it) }
    val servers = link?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
    // Luna excludes itself from its VPN. Never use a tunnel's routes as evidence of LAN access.
    val lanRoutes = if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) link?.lanRoutes() else null
    val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
    return doc("network" to type, "ssid" to ssid, "handle" to (net?.networkHandle?.toString() ?: ""),
        "metered" to caps?.isMeteredNetwork(), "roaming" to caps?.isRoamingNetwork(),
        "localAccessDenied" to localNetworkDenied(), "lanRoutes" to lanRoutes,
        "offset" to offset, "servers" to JSONArray(servers), "foreground" to triggers())
}
