package com.lunanet.app

import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun wakeMac(input: String): String? {
    val digits = macDigits(input)?.takeIf { it.length == 12 } ?: return null
    if (digits.all { it == '0' } || digits[1].digitToInt(16) and 1 != 0) return null
    return digits.chunked(2).joinToString(":")
}

private val wakeFields = setOf("mac", "local", "route", "peer", "ip", "port")

internal fun Doc.validWake(): Boolean {
    if (keys().asSequence().any { it !in wakeFields } || opt("local") !is Boolean ||
        opt("mac") !is String || wakeMac(text("mac")) != text("mac")) return false
    if (!has("route")) return optBoolean("local") && !has("peer") && !has("ip") && !has("port")
    val ip = deviceAddress(opt("ip") as? String ?: return false)?.address ?: return false
    val tail = if (ip.size == 4) ip[0].toInt() == 100 && (ip[1].toInt() and 192) == 64
        else ip.take(6) == listOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0).map { it.toByte() }
    return tail && opt("route") is String && runCatching { UUID.fromString(text("route")).toString() }.getOrNull() == text("route") &&
        opt("peer") is String && text("peer").isNotBlank() && text("peer").length <= 128 &&
        opt("port") is Int && optInt("port") in 1..65535
}

internal fun Doc.wakeLabel(): String {
    val options = optJSONObject("wake") ?: return "Set up Wake-on-LAN"
    return when {
        !options.has("route") -> "Local network"
        !options.optBoolean("local") -> "Tailscale relay"
        else -> "Local network or Tailscale relay"
    }
}

internal fun Doc.wakeLan() = devicePaths().firstOrNull { it.text("route") == "lan" && ':' !in it.text("ip") }

// Use an assigned address and its prefix. A route via a gateway, including
// a VPN route to the same private range, cannot establish LAN membership.
internal fun wakeBroadcast(ip: String, assigned: List<Subnet>): String? {
    val target = SubnetIp.parse(ip)?.takeIf { it.bits == 32 } ?: return null
    val network = assigned.filter {
        it.ip.bits == 32 && it.prefix in 1..30 && target.value > it.first.value && target.value < it.last.value
    }.maxByOrNull { it.prefix } ?: return null
    if (assigned.any { it.ip == target } || deviceAddress(network.first.address)?.isSiteLocalAddress != true) return null
    return network.last.address.takeIf { deviceAddress(it)?.isSiteLocalAddress == true }
}

internal data class LocalWake(val handle: String, val broadcast: String)
internal data class WakePaths(
    val local: LocalWake? = null, val localIssue: String = "", val epoch: Long? = null, val relayIssue: String = "",
)

internal fun Doc.preferRelay(paths: WakePaths): Boolean {
    if (paths.local == null) return paths.epoch != null
    val path = wakeLan() ?: return true
    // A matching private prefix alone is weak evidence on a different Wi-Fi.
    return paths.epoch != null && !path.has("wifi") && !path.has("trustedNetwork")
}

private fun Doc.wakeArgs(remote: Boolean, broadcast: String? = null) =
    doc("device" to change("services" to null), "remote" to remote, "broadcast" to broadcast)

private fun NetApplication.wakeNetwork(handle: String): Network? {
    val net = connectivity.activeNetwork ?: return null
    val caps = connectivity.getNetworkCapabilities(net) ?: return null
    return net.takeIf {
        it.networkHandle.toString() == handle && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}

private fun NetApplication.localWake(device: Doc, profile: Doc, cfg: Doc, send: LocalWake? = null): LocalWake {
    fun unavailable(reason: String): Nothing = throw InvalidSettings(reason)
    val path = device.wakeLan() ?: unavailable("Add an IPv4 local access path to this device.")
    val ip = deviceAddress(path.text("ip")) ?: unavailable("Missing local address.")
    val env = network(inspectWifi = true, cfg = cfg)
    if (localNetworkDenied()) unavailable("Allow local network access in Android settings.")
    path.localPathIssue(env, ip)?.let { unavailable(it) }
    val handle = env.text("handle")
    val net = wakeNetwork(handle) ?: unavailable("Connect to the device’s Wi-Fi or Ethernet network.")
    val addresses = connectivity.getLinkProperties(net)?.linkAddresses.orEmpty().mapNotNull {
        val address = it.address.hostAddress ?: return@mapNotNull null
        SubnetIp.parse(address)?.let { parsed -> Subnet(parsed, it.prefixLength) }
    }
    val broadcast = wakeBroadcast(path.text("ip"), addresses) ?: unavailable("The device is outside the attached IPv4 subnet.")
    val selected = LocalWake(handle, broadcast)
    val packet = try {
        Native.request("wakeOptions", doc("wake" to device.wakeArgs(false, broadcast),
            "settings" to profile.localToolSettings(cfg)))
    } catch (_: InvalidSettings) { unavailable("Local wake is blocked by the current profile or global protections.") }
    if (send == null) return selected
    if (selected != send) unavailable("The local network changed. Check again.")
    val payload = Base64.decode(packet.getString("Packet"), Base64.DEFAULT)
    DatagramSocket().use { socket ->
        net.bindSocket(socket)
        socket.broadcast = true
        if (settings.value !== cfg || wakeNetwork(handle) != net || path.localPathIssue(network(true, cfg), ip) != null)
            unavailable("The local network or settings changed. Check again.")
        socket.send(DatagramPacket(payload, payload.size, InetAddresses.parseNumericAddress(broadcast), 9))
    }
    return selected
}

internal fun NetApplication.wakePaths(cfg: Doc, profile: Doc, device: Doc): WakePaths {
    val wake = device.getJSONObject("wake")
    var localIssue = ""
    val local = if (wake.optBoolean("local")) try {
        localWake(device, profile, cfg)
    } catch (e: InvalidSettings) {
        localIssue = e.message.orEmpty()
        null
    } catch (_: SecurityException) {
        localIssue = "Android denied local network access."
        null
    } else null
    val epoch = if (wake.has("route") && phase.value == Phase.ON) try {
        Native.request("wakeOptions", doc("wake" to device.wakeArgs(true))).getLong("Epoch")
    } catch (_: InvalidSettings) { null } else null
    val relayIssue = when {
        !wake.has("route") || epoch != null -> ""
        cfg.connection(wake.text("route")) == null -> "The relay network was removed. Edit wake settings."
        phase.value != Phase.ON -> "Start Luna Net and connect to the relay’s Tailscale network."
        else -> "Check the selected Tailscale network, relay device and global protections."
    }
    return WakePaths(local, localIssue, epoch, relayIssue)
}

internal suspend fun NetApplication.sendWake(cfg: Doc, profile: Doc, device: Doc, paths: WakePaths, remote: Boolean) {
    currentCoroutineContext().ensureActive()
    if (settings.value !== cfg || cfg.rows("devices").none { it === device }) throw InvalidSettings("Device changed.")
    if (remote) {
        val epoch = paths.epoch ?: throw InvalidSettings("Relay unavailable.")
        Native.request("wakeRelay", doc("wake" to device.wakeArgs(true), "epoch" to epoch))
    } else {
        val local = paths.local ?: throw InvalidSettings("Local path unavailable.")
        localWake(device, profile, cfg, local)
    }
}
