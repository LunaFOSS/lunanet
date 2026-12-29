package com.lunanet.app

import android.net.InetAddresses
import java.net.InetAddress
import org.json.JSONArray

internal const val MAX_DEVICE_PATHS = 8
internal const val MAX_DEVICE_WIFI_NAMES = 32
internal val devicePathFields = setOf("route", "ip", "wifi", "otherWifi", "anyWifi", "trustedNetwork")

private fun Doc.accessPath() = Doc().also { path ->
    for (field in devicePathFields) path.put(field, opt(field))
}

internal fun Doc.devicePaths(): List<Doc> = listOf(accessPath()) + rows("paths")

internal fun Doc.withDevicePaths(paths: List<Doc>): Doc {
    val first = paths.first()
    val backups = if (paths.size > 1) JSONArray(paths.drop(1).map { it.accessPath() }) else null
    return change("paths" to backups).also { device ->
        for (field in devicePathFields) device.put(field, first.opt(field))
    }
}

internal fun Doc.deviceWifiNames() = if (has("wifi")) listOf(text("wifi")) + values("otherWifi") else emptyList()

internal fun Doc.withDeviceWifiNames(names: List<String>) = change(
    "wifi" to names.firstOrNull(), "otherWifi" to if (names.size > 1) JSONArray(names.drop(1)) else null,
    "anyWifi" to null, "trustedNetwork" to null,
)

internal fun Doc.deviceWifiLabel(cfg: Doc? = null) = when {
    text("route") != "lan" -> ""
    has("trustedNetwork") -> cfg?.trustedName(text("trustedNetwork")) ?: "Trusted network"
    optBoolean("anyWifi") -> "Any Wi-Fi"
    !has("wifi") -> "Any local network"
    else -> deviceWifiNames().joinToString(", ") { "“$it”" }
}

internal fun Doc.sameDevicePath(other: Doc) =
    text("route") == other.text("route") && deviceAddress(text("ip")) == deviceAddress(other.text("ip")) &&
        text("trustedNetwork") == other.text("trustedNetwork") &&
        optBoolean("anyWifi") == other.optBoolean("anyWifi") && deviceWifiNames().toSet() == other.deviceWifiNames().toSet()

internal fun Doc.deviceWifiIssue(multiplePaths: Boolean): String? {
    val more = optJSONArray("otherWifi")
    if (has("anyWifi") && opt("anyWifi") !is Boolean || has("wifi") && opt("wifi") !is String ||
        has("otherWifi") && (more == null || (0 until more.length()).any { more.opt(it) !is String }))
        return "Invalid Wi-Fi settings."
    if (text("route") != "lan") {
        return if (has("wifi") || has("otherWifi") || optBoolean("anyWifi") || has("trustedNetwork"))
            "Only a local network path can specify Wi-Fi." else null
    }
    if (has("trustedNetwork")) return when {
        opt("trustedNetwork") !is String || text("trustedNetwork").isBlank() -> "Choose a trusted network."
        has("wifi") || has("otherWifi") || has("anyWifi") -> "Choose only one Wi-Fi restriction."
        else -> null
    }
    if (optBoolean("anyWifi")) return if (has("wifi") || has("otherWifi"))
        "Choose either specific networks or Any Wi-Fi." else null
    if (!has("wifi")) return if (multiplePaths || has("otherWifi")) "Choose the Wi-Fi for local access." else null
    if (more != null && more.length() >= MAX_DEVICE_WIFI_NAMES) return "Use up to $MAX_DEVICE_WIFI_NAMES Wi-Fi names."
    val names = deviceWifiNames()
    if (names.any { it.isBlank() || it == UNKNOWN_WIFI_NAME || '\n' in it || '\r' in it })
        return "Enter a name for each Wi-Fi network."
    if (names.any { it.toByteArray().size > 32 }) return "Use Wi-Fi names up to 32 bytes each."
    if (names.distinct().size != names.size) return "Use each Wi-Fi name only once."
    return null
}

internal fun deviceAddress(ip: String): InetAddress? = localAnswerAddress(ip)?.takeIf {
    val bytes = it.address
    if (bytes.size == 16) (bytes[0].toInt() and 254) == 252
    else it.isSiteLocalAddress || bytes[0].toInt() == 100 && (bytes[1].toInt() and 192) == 64
}

internal fun virtualAddress(ip: String): InetAddress? = localAnswerAddress(ip)?.takeIf {
    val bytes = it.address
    if (bytes.size == 4) (bytes[0].toInt() and 255) == 198 && (bytes[1].toInt() and 254) == 18 &&
        ip != "198.18.0.0" && ip != "198.19.255.255"
    else bytes.take(8) == virtualPrefix && bytes.drop(8).any { part -> part.toInt() != 0 }
}

private val virtualPrefix by lazy { InetAddresses.parseNumericAddress("fd91:7573:2::").address.take(8) }

// Never use a default route as evidence that an address is on the LAN.
private class DeviceRoute(val address: ByteArray, val bits: Int) {
    fun contains(ip: InetAddress): Boolean {
        val other = ip.address
        if (other.size != address.size) return false
        for (i in 0 until (bits + 7) / 8) {
            val mask = 255 shl (8 - minOf(8, bits - i * 8))
            if ((other[i].toInt() xor address[i].toInt()) and mask != 0) return false
        }
        return true
    }
}

private fun String.deviceRoute(): DeviceRoute? {
    val raw = substringBefore('/')
    if (!InetAddresses.isNumericAddress(raw)) return null
    val bytes = InetAddresses.parseNumericAddress(raw).address
    val bits = if ('/' in this) substringAfter('/').toIntOrNull() ?: return null else bytes.size * 8
    return if (bits in 0..bytes.size * 8) DeviceRoute(bytes, bits) else null
}

private fun List<Doc>.liveIds() = mapTo(hashSetOf()) { it.text("ID") }

private fun Doc.routeConflicts(env: Doc, vpnIds: Set<String>, links: List<Doc> = emptyList()): List<DeviceRoute> = buildList<String> {
    addAll(env.values("lanRoutes"))
    for (c in connections) if (c.id in vpnIds && c.isVpn) {
        addAll(c.values("allowed"))
        addAll(c.values("addresses").map { it.substringBefore('/') })
    }
    for (link in links) {
        val tail = link.optJSONObject("Tail") ?: continue
        if (tail.text("State") != "Running") continue
        for (peer in tail.rows("Peers")) {
            // Only routes can intersect the virtual pool. Peer IPs are
            // from Tailscale's distinct IPv4 and IPv6 ranges.
            addAll(peer.values("Routes"))
        }
    }
}.mapNotNull { it.deviceRoute() }.filter { it.bits > 1 }

// A new address must survive profile switches. An inactive VPN cannot
// interrupt an existing binding or prevent edits to its name and services.
private fun Doc.deviceRoutes(env: Doc, links: List<Doc>, routes: Collection<String>, allocating: Boolean): List<DeviceRoute> {
    val ids = links.liveIds()
    ids.addAll(routes)
    if (allocating) profiles.flatMapTo(ids) { it.activeIds }
    return routeConflicts(env, ids, links)
}

internal fun Doc.suggestVirtual(ip: String, env: Doc, links: List<Doc> = emptyList(), targets: List<String> = emptyList()): String {
    val v6 = ':' in ip
    val used = rows("devices").mapNotNullTo(hashSetOf()) { virtualAddress(it.text("virtual")) }
    values("retiredVirtual").mapNotNullTo(used, ::virtualAddress)
    val routes = deviceRoutes(env, links, targets, allocating = true)
    val head = InetAddresses.parseNumericAddress(if (v6) "fd91:7573:2::" else "198.18.0.0")
    if (routes.any { it.bits <= (if (v6) 64 else 15) && it.contains(head) }) return ""
    val last = if (v6) ULong.MAX_VALUE else 131070uL
    var offset = 1uL
    while (offset in 1uL..last) {
        val text = if (v6) {
            val groups = (3 downTo 0).map { (offset shr (it * 16)) and 65535uL }.dropWhile { it == 0uL }
            "fd91:7573:2::" + groups.joinToString(":") { it.toString(16) }
        } else {
            val n = offset.toInt()
            "198.${18 + (n ushr 16)}.${(n ushr 8) and 255}.${n and 255}"
        }
        val addr = InetAddresses.parseNumericAddress(text)
        val collision = routes.firstOrNull { it.contains(addr) }
        if (collision == null && addr !in used) return text
        // Skip an entire occupied prefix, even when a VPN owns most of the pool.
        val hostBits = if (collision == null) 0 else addr.address.size * 8 - collision.bits
        offset = (offset or ((1uL shl hostBits) - 1uL)) + 1uL
    }
    return ""
}

// Keep the virtual IP when paths change order or the user adds a second
// way to reach the same device. A full replacement retires the old binding.
internal fun Doc.sharesDeviceEndpoint(other: Doc): Boolean {
    val paths = other.devicePaths()
    return devicePaths().any { path ->
        val ip = deviceAddress(path.text("ip"))
        ip != null && paths.any { path.text("route") == it.text("route") && ip == deviceAddress(it.text("ip")) }
    }
}

internal fun Doc.deviceProblem(device: Doc, env: Doc? = null, links: List<Doc> = emptyList()): String? {
    val paths = device.devicePaths()
    if (paths.size > MAX_DEVICE_PATHS) return "Save up to $MAX_DEVICE_PATHS access paths per device."
    val routes = hashSetOf<String>()
    val ip = deviceAddress(device.text("ip")) ?: return "Enter a private IPv4, IPv6 or Tailscale address."
    for (path in paths) {
        val route = path.text("route")
        val address = deviceAddress(path.text("ip")) ?: return "Enter a private IP for each access path."
        if (address.address.size != ip.address.size) return "Use IPv4 on every path or IPv6 on every path."
        if (address.address.size == 16 && address.address.take(8) == virtualPrefix)
            return "Use the device’s real address outside the virtual range."
        if (!routes.add(route)) return "Choose a different network for each path."
        path.deviceWifiIssue(paths.size > 1)?.let { return it }
        if (route == "lan") {
            if (path.has("trustedNetwork") && rows(TRUSTED).none { it.id == path.text("trustedNetwork") })
                return "This trusted network is missing. Choose another network."
            if (!address.localAddress()) return "Use a private LAN address for this path."
        } else if (connection(route) == null) return "Choose a saved VPN, Tailscale network or local network."
    }
    val alias = virtualAddress(device.text("virtual")) ?: return if (ip.address.size == 4)
        "Choose a virtual address from 198.18.0.1 to 198.19.255.254." else "Use a virtual IPv6 address in fd91:7573:2::/64."
    if (ip.address.size != alias.address.size) return "Use the same IP version for both addresses."
    if (device.name.isBlank() || device.name.length > 100) return "Enter a device name up to 100 characters."
    val host = device.text("hostname").lowercase().removeSuffix(".")
    if (host.isNotBlank() && !host.isHostName()) return "Enter one hostname without spaces, wildcards or a path."
    if (values("retiredVirtual").any { virtualAddress(it) == alias }) return "That address was retired. Choose a different one."
    var allocating = true
    for (other in rows("devices")) {
        val sameAddress = virtualAddress(other.text("virtual")) == alias
        if (other.id == device.id) {
            if (sameAddress && !device.sharesDeviceEndpoint(other)) return "Choose a new virtual address for the changed destination."
            allocating = !sameAddress
            continue
        }
        if (device.sharesDeviceEndpoint(other)) return "That destination is already saved as ${other.name}."
        if (sameAddress) return "That virtual address belongs to ${other.name}."
        if (other.name.equals(device.name, true)) return "Choose a different device name."
        if (host.isNotEmpty() && host == other.text("hostname")) return "That hostname belongs to ${other.name}."
    }
    if (env != null && deviceRoutes(env, links, routes, allocating).any { it.contains(alias) })
        return "This virtual address overlaps another network route."
    val services = device.rows("services")
    if (services.size > 128) return "Save up to 128 services per device."
    val names = hashSetOf<String>()
    val ports = hashSetOf<Pair<String, Int>>()
    for (service in services) {
        val port = service.optInt("port")
        val protocol = service.text("protocol")
        if (service.name.isBlank() || service.name.length > 100) return "Enter a service name up to 100 characters."
        if (!names.add(service.name.trim().lowercase())) return "Choose a different name for each service."
        if (protocol != "tcp" && protocol != "udp" || port !in 1..65535) return "Choose TCP or UDP and a port from 1 to 65535."
        if (port == 53) return "Port 53 is reserved for DNS."
        if (!ports.add(protocol to port)) return "Each service needs a different port or protocol."
    }
    return null
}

internal data class DevicePathStatus(val issue: String? = null, val peer: Doc? = null)

// Check the virtual address against every route once, including tailnets
// outside this device. Only the selected tailnet may establish reachability.
internal fun Doc.devicePathStatuses(device: Doc, env: Doc, links: List<Doc>): Map<String, DevicePathStatus> {
    val alias = virtualAddress(device.text("virtual"))
    val conflict = when {
        alias == null -> "Invalid virtual address"
        routeConflicts(env, links.liveIds(), links).any { it.contains(alias) } -> "Virtual address overlaps a network route"
        else -> null
    }
    return device.devicePaths().associate { path ->
        val route = path.text("route")
        val address = deviceAddress(path.text("ip"))
        val network = connection(route)
        val status = when {
            conflict != null -> DevicePathStatus(conflict)
            address == null -> DevicePathStatus("Invalid destination")
            route == "lan" -> DevicePathStatus(path.localPathIssue(env, address))
            network == null -> DevicePathStatus("Network removed")
            network.isTail -> tailPathStatus(links.status(route), address)
            network.values("allowed").let { allowed ->
                allowed.isNotEmpty() && allowed.none { it.deviceRoute()?.contains(address) == true }
            } -> DevicePathStatus("WireGuard doesn’t cover this IP")
            else -> DevicePathStatus()
        }
        route to status
    }
}

private fun tailPathStatus(link: Doc?, ip: InetAddress): DevicePathStatus {
    val tail = link?.optJSONObject("Tail")?.takeIf { it.text("State") == "Running" }
    var subnet = false
    for (peer in tail?.rows("Peers").orEmpty()) {
        if (!peer.isMullvadExit && peer.values("IPs").any { deviceAddress(it) == ip }) return DevicePathStatus(peer = peer)
        if (!subnet) subnet = peer.values("Routes").any { it.deviceRoute()?.run { bits > 1 && contains(ip) } == true }
    }
    return DevicePathStatus(if (subnet) null else "No matching Tailscale device or subnet")
}

internal fun Doc.localPathIssue(env: Doc, ip: InetAddress): String? {
    val wifi = env.text("network") == "wifi"
    if (optBoolean("anyWifi") && !wifi) return "Waiting for Wi-Fi"
    if (has("trustedNetwork")) {
        if (!wifi) return "Waiting for Wi-Fi"
        when (env.optJSONObject("trusted")?.text(text("trustedNetwork"))) {
            "away" -> return "Outside the trusted network"
            "match" -> Unit
            else -> return "Can’t verify the trusted network"
        }
    }
    if (has("wifi")) {
        val ssid = env.text("ssid")
        if (wifi && (ssid.isBlank() || ssid == UNKNOWN_WIFI_NAME)) return "Wi-Fi name unavailable"
        if (!wifi || ssid !in deviceWifiNames()) return "Waiting for selected Wi-Fi"
    }
    if (env.isNull("lanRoutes")) return "Local routes unavailable"
    if (env.values("lanRoutes").none { it.deviceRoute()?.run { bits > 1 && contains(ip) } == true })
        return "Outside the current local network"
    return null
}

private fun Doc.retireAddress(device: Doc) = change("retiredVirtual" to
    JSONArray(values("retiredVirtual") + device.text("virtual")))

internal fun Doc.removeDevice(id: String): Doc {
    val item = rows("devices").firstOrNull { it.id == id } ?: throw InvalidSettings("This device was removed.")
    return retireAddress(item).without("devices", id)
}

internal fun Doc.saveDevice(device: Doc): Doc {
    val saved = device.change("name" to device.name.trim(), "hostname" to device.text("hostname").trim().lowercase().removeSuffix("."))
    deviceProblem(saved)?.let { throw InvalidSettings(it) }
    val old = rows("devices").firstOrNull { it.id == saved.id }
    if (old != null && !old.sharesDeviceEndpoint(saved))
        return removeDevice(old.id).replace("devices", saved.change("id" to newId(), "wake" to null))
    val base = if (old != null && virtualAddress(old.text("virtual")) != virtualAddress(saved.text("virtual")))
        retireAddress(old) else this
    return base.replace("devices", saved)
}
