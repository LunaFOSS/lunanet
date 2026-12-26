package com.lunanet.app

import android.annotation.SuppressLint
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.util.TimeZone
import org.json.JSONArray

internal fun NetworkCapabilities.isMeteredNetwork() =
    !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
        (Build.VERSION.SDK_INT < 30 || !hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))

internal fun NetworkCapabilities.isRoamingNetwork() = !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)

private fun LinkProperties.lanRoutes(): JSONArray {
    val prefixes = routes.mapNotNull { route ->
        // Android exposes only unicast routes to apps below API 33.
        if (Build.VERSION.SDK_INT >= 33 && route.type != RouteInfo.RTN_UNICAST) return@mapNotNull null
        val prefix = route.destination
        val address = prefix.address
        // A pair of /1 routes can also serve as a default route.
        if (prefix.prefixLength <= 1 || address.isMulticastAddress) return@mapNotNull null
        address.hostAddress?.substringBefore('%')?.let { "$it/${prefix.prefixLength}" }
    }
    return JSONArray(prefixes.distinct().sorted())
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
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
    val ssid = if (type == "wifi" && settings.value?.optBoolean("readWifi") == true) {
        try {
            getSystemService(WifiManager::class.java).connectionInfo.ssid.removeSurrounding("\"")
                .takeUnless { it == "<unknown ssid>" }.orEmpty()
        } catch (_: SecurityException) { "" }
    } else ""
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
