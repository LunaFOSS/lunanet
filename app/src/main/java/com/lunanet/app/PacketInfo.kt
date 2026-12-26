package com.lunanet.app

import android.net.InetAddresses
import java.net.InetAddress
import java.nio.ByteBuffer

internal fun flagNames(flags: Int): String =
    listOf("FIN", "SYN", "RST", "PSH", "ACK", "URG", "ECE", "CWR")
        .filterIndexed { i, _ -> flags and (1 shl i) != 0 }.joinToString(" ")

internal class PacketInfo(bytes: ByteArray, val slice: PacketSlice, remote: String) {
    private val packet = ByteBuffer.wrap(bytes, slice.offset, slice.size).slice()
    private fun u8(at: Int) = packet.get(at).toInt() and 255
    private fun u16(at: Int) = packet.getShort(at).toInt() and 65535
    private fun u32(at: Int) = packet.getInt(at).toLong() and 0xffffffffL
    val version = u8(0) shr 4
    private val v6 = version == 6
    init { require((v6 && slice.size >= 40) || (version == 4 && slice.size >= 20)) }
    private fun ip(at: Int): InetAddress = InetAddress.getByAddress(
        ByteArray(if (v6) 16 else 4).also { packet.duplicate().apply { position(at) }.get(it) })
    val from = ip(if (v6) 8 else 12)
    val to = ip(if (v6) 24 else 16)
    val received = when (remote) {
        from.hostAddress -> true
        to.hostAddress -> false
        else -> InetAddresses.isNumericAddress(remote) && InetAddresses.parseNumericAddress(remote) == from
    }
    val direction get() = if (received) "Received" else "Sent"
    val ttl = u8(if (v6) 7 else 8)
    val id = if (v6) u32(0) and 0xfffff else u16(4).toLong()
    private val fragmented = v6 && u8(6) == 44 && slice.size >= 48
    private val later = if (v6) fragmented && (u16(42) and 0xfff8) != 0 else u16(6) and 0x1fff != 0
    private val proto = u8(if (fragmented) 40 else if (v6) 6 else 9)
    private val start = if (fragmented) 48 else if (v6) 40 else (u8(0) and 15) * 4
    private val tcp = !later && proto == 6 && start + 20 <= slice.size
    private val udp = !later && proto == 17 && start + 8 <= slice.size
    val summary = when {
        tcp -> flagNames(u8(start + 13)).ifEmpty { "TCP" }
        udp -> "UDP"
        else -> "IP fragment"
    }
    val srcPort = if (tcp || udp) u16(start) else 0
    val dstPort = if (tcp || udp) u16(start + 2) else 0
    val sequence = if (tcp) u32(start + 4) else null
    val ack = if (tcp && u8(start + 13) and 16 != 0) u32(start + 8) else null
    val window = if (tcp) u16(start + 14) else null
    val dataBytes = when {
        tcp -> (slice.size - start - (u8(start + 12) shr 4) * 4).coerceAtLeast(0)
        udp -> slice.size - start - 8
        else -> null
    }
}
