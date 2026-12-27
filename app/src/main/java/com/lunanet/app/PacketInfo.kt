package com.lunanet.app

import android.net.InetAddresses
import java.net.InetAddress
import java.nio.ByteBuffer

internal fun flagNames(flags: Int): String =
    listOf("FIN", "SYN", "RST", "PSH", "ACK", "URG", "ECE", "CWR")
        .filterIndexed { i, _ -> flags and (1 shl i) != 0 }.joinToString(" ")

internal class PacketInfo(bytes: ByteArray, val slice: PacketSlice, private val remote: String, private val peerPort: Int? = null) {
    // All field offsets refer to the IP packet, independent of its PCAP page and record header.
    private val packet = ByteBuffer.wrap(bytes, slice.offset, slice.size).slice()
    fun u8(at: Int) = packet.get(at).toInt() and 255
    fun u16(at: Int) = packet.getShort(at).toInt() and 65535
    fun u32(at: Int) = packet.getInt(at).toLong() and 0xffffffffL
    fun bytes(at: Int, end: Int): ByteBuffer = packet.asReadOnlyBuffer().apply { position(at); limit(end) }.slice()

    val version = u8(0) shr 4
    private val v6 = version == 6
    init { require((v6 && slice.size >= 40) || (version == 4 && slice.size >= 20)) }
    private fun ip(at: Int): InetAddress = InetAddress.getByAddress(
        ByteArray(if (v6) 16 else 4).also { packet.duplicate().apply { position(at) }.get(it) })
    private val source = if (v6) 8 else 12
    private val destination = if (v6) 24 else 16
    val from get() = ip(source)
    val to get() = ip(destination)

    fun peerAddress(): ByteArray? = when (remote) {
        from.hostAddress -> from.address
        to.hostAddress -> to.address
        else -> if (InetAddresses.isNumericAddress(remote)) InetAddresses.parseNumericAddress(remote).address else null
    }

    fun receivedFrom(peer: ByteArray): Boolean? {
        if (peer.size != destination - source) return null
        fun matches(at: Int) = peer.indices.all { packet.get(at + it) == peer[it] }
        return when {
            matches(source) && peerPort != null && matches(destination) -> srcPort == peerPort
            matches(source) -> true
            matches(destination) -> false
            else -> null
        }
    }
    val received get() = peerAddress()?.let(::receivedFrom) == true
    val direction get() = if (received) "Received" else "Sent"
    val ttl = u8(if (v6) 7 else 8)
    val id = if (v6) u32(0) and 0xfffff else u16(4).toLong()
    val ipHeader = if (v6) 40 else (u8(0) and 15) * 4
    val ipSize = if (v6) u16(4) + 40 else u16(2)
    class Extension(val type: Int, val offset: Int, val size: Int)

    // Imported IPv6 packets can have several headers before the transport.
    // A later fragment starts mid-datagram, even if its next header names an extension.
    val extensions = if (!v6) emptyList() else buildList {
        var type = u8(6)
        var offset = 40
        var fragment = false
        while (size < 16 && offset + 2 <= slice.size) {
            val length = when (type) {
                0, 43, 60 -> (u8(offset + 1) + 1) * 8
                44 -> if (fragment) break else 8
                51 -> (u8(offset + 1) + 2) * 4
                else -> break
            }
            if (length > slice.size - offset) break
            add(Extension(type, offset, length))
            if (type == 44) {
                fragment = true
                if (u16(offset + 2) and 0xfff8 != 0) break
            }
            type = u8(offset)
            offset += length
        }
    }
    private val fragment = extensions.firstOrNull { it.type == 44 }?.offset
    val fragmentOffset = when {
        !v6 -> (u16(6) and 0x1fff) * 8
        fragment != null -> u16(fragment + 2) and 0xfff8
        else -> 0
    }
    val more = if (v6) fragment != null && u8(fragment + 3) and 1 != 0 else u16(6) and 0x2000 != 0
    val fragmentId = if (more || fragmentOffset != 0) fragment?.let { u32(it + 4) } ?: id else null
    val protocol = u8(extensions.lastOrNull()?.offset ?: if (v6) 6 else 9)
    val fragmentProtocol = fragment?.let(::u8) ?: protocol
    val start = extensions.lastOrNull()?.let { it.offset + it.size } ?: ipHeader
    private val transport = ipHeader in 20..slice.size && ipSize >= slice.size && fragmentOffset == 0
    val tcp = transport && protocol == 6 && start + 20 <= slice.size &&
        (u8(start + 12) shr 4) * 4 in 20..(slice.size - start)
    val udp = transport && protocol == 17 && start + 8 <= slice.size &&
        u16(start + 4) >= 8 && (more || u16(start + 4) <= ipSize - start)
    val flags = if (tcp) u8(start + 13) else 0
    val summary get() = when {
        tcp -> flagNames(flags).ifEmpty { "TCP" }
        udp -> "UDP"
        fragmentOffset > 0 || more -> "IP fragment"
        else -> "IPv$version"
    }
    private val ports = tcp || udp || (transport && ipSize > slice.size && start + 4 <= slice.size && (protocol == 6 || protocol == 17))
    val srcPort = if (ports) u16(start) else 0
    val dstPort = if (ports) u16(start + 2) else 0
    val sequence = if (tcp) u32(start + 4) else null
    val ack = if (flags and 16 != 0) u32(start + 8) else null
    val window = if (tcp) u16(start + 14) else null
    val dataStart = when {
        tcp -> start + (u8(start + 12) shr 4) * 4
        udp -> start + 8
        else -> null
    }
    val dataEnd = if (udp) minOf(slice.size, start + u16(start + 4)) else slice.size
    val dataBytes = dataStart?.let { dataEnd - it }
}
