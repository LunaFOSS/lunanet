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
private fun NetApplication.wifiObservation(link: LinkProperties?, detailed: Boolean): Doc {
    val info = try {
        if (wifiNameAccess(settings.value?.optBoolean("readWifi") == true) == null)
            getSystemService(WifiManager::class.java)?.connectionInfo else null
    } catch (_: SecurityException) { null }
    val name = info?.ssid?.removeSurrounding("\"")?.takeUnless { it == UNKNOWN_WIFI_NAME }.orEmpty()
    val env = doc("network" to "wifi", "ssid" to name)
    if (!detailed) return env
    val points = listOfNotNull(usableBssid(info?.bssid))
    val routers = link?.routes.orEmpty().filter { it.isDefaultRoute && it.hasGateway() }
        .mapNotNull { it.gateway?.hostAddress?.substringBefore('%') }.distinct().sorted()
    val subnets = link?.routes.orEmpty().filter { it.isLanRoute() && !it.hasGateway() }
        .mapNotNull { route -> route.destination.address.hostAddress?.substringBefore('%')?.let {
            "$it/${route.destination.prefixLength}"
        } }.distinct().sorted()
    return env.put("wifiEvidence", doc("bssids" to JSONArray(points), "gateways" to JSONArray(routers),
        "subnets" to JSONArray(subnets)))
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
    val trusted = request.text("trustedNetwork")
    if (trusted.isNotEmpty()) {
        if (wifi.isNotEmpty() || request.optBoolean("anyWifi")) return null
        val item = settings.value?.rows(TRUSTED)?.singleOrNull { it.id == trusted } ?: return null
        if (request.text("fingerprint") != item.text("fingerprint") ||
            item.recognize(wifiObservation(link, true)).status != "match") return null
    } else when (request.opt("anyWifi")) {
        true -> if (wifi.isNotEmpty()) return null
        null, false -> if (wifi.isBlank() || wifiObservation(link, false).text("ssid") != wifi) return null
        else -> return null
    }
    return net.takeIf { cm.activeNetwork == it }
}

internal fun NetApplication.network(inspectWifi: Boolean = false, cfg: Doc? = settings.value): Doc {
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
    val link = net?.let { cm.getLinkProperties(it) }
    val servers = link?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
    // Luna excludes itself from its VPN. Never use a tunnel's routes as evidence of LAN access.
    val lanRoutes = if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) link?.lanRoutes() else null
    val offset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
    val observed = if (type == "wifi" && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        wifiObservation(link, inspectWifi || cfg?.has(TRUSTED) == true) else Doc()
    val stable = cm.activeNetwork == net
    return doc("network" to if (stable) type else "offline", "ssid" to if (stable) observed.text("ssid") else "",
        "wifiEvidence" to observed.optJSONObject("wifiEvidence")?.takeIf { stable }, "handle" to (net?.networkHandle?.toString()?.takeIf { stable } ?: ""),
        "metered" to caps?.isMeteredNetwork()?.takeIf { stable }, "roaming" to caps?.isRoamingNetwork()?.takeIf { stable },
        "localAccessDenied" to localNetworkDenied(), "lanRoutes" to lanRoutes?.takeIf { stable },
        "offset" to offset, "servers" to JSONArray(if (stable) servers else emptyList()))
        .withRecognition(cfg).withTriggerReadings(this, cfg)
}

// Installing a new network snapshot cancels pending firewall prompts. Trigger
// readings affect native policy only through the actions they actually change.
private val triggerOnly = arrayOf("wifiEvidence", "foreground", "backgroundApps", "screenOn", "locked", "charging")
internal fun Doc.routingEnvironment(): Doc = if (triggerOnly.none(::has)) this
    else change().also { routing -> for (key in triggerOnly) routing.remove(key) }
