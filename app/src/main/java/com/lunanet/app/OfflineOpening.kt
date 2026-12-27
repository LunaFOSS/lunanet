package com.lunanet.app

import java.nio.ByteBuffer

private const val MAX_OPENING = 32 * 1024

// Read only the first contiguous request. Never search the rest of a stream
// for something that looks like a name after a gap or a missing header.
internal class OfflineOpening(private val sequence: Long) {
    private var prefix = ByteArray(0)
    private var size = 0
    private var tlsOffset = 0
    private var records = 0
    var protocol = ""
        private set
    var visibility = "unknown"
        private set
    var domain = ""
        private set

    fun complete(frame: CaptureFrame, packet: PacketInfo): Boolean {
        val start = packet.dataStart ?: return true
        val first = requireNotNull(packet.sequence) + if (packet.flags and 2 != 0) 1 else 0
        val skip = (sequence + size - first).toInt()
        if (skip < 0) return true
        if (skip >= packet.dataEnd - start) return false
        val old = size
        size += minOf(packet.dataEnd - start - skip, MAX_OPENING - old)
        if (prefix.size < size) prefix = prefix.copyOf(maxOf(size, prefix.size * 2).coerceAtMost(MAX_OPENING))
        frame.ip.copyInto(prefix, old, start + skip, start + skip + size - old)
        val done = when (prefix[0].toInt()) {
            22 -> tls()
            in 65..90 -> http(old)
            else -> true
        }
        return done || size == MAX_OPENING || packet.ipSize > packet.slice.size
    }

    private fun tls(): Boolean {
        while (size - tlsOffset >= 5) {
            val record = ByteBuffer.wrap(prefix, tlsOffset, size - tlsOffset)
            if (record.u8() != 22 || record.u16() !in 0x0300..0x0303) return true
            val length = record.u16()
            if (length !in 1..16384) return true
            protocol = "TLS"
            if (record.remaining() < length) return false
            if (++records > 16) return true
            tlsOffset += length + 5
            val client = tlsClientName(ByteBuffer.wrap(prefix, 0, tlsOffset)) ?: continue
            visibility = if (client.outer) "outer" else "tls"
            domain = client.name.hostname()
            return true
        }
        return false
    }

    private fun http(previous: Int): Boolean {
        for (i in maxOf(3, previous) until size) {
            if (prefix[i].toInt() != 10 || prefix[i - 1].toInt() != 13 ||
                prefix[i - 2].toInt() != 10 || prefix[i - 3].toInt() != 13) continue
            val request = readHttp(prefix.copyOf(i + 1), byteArrayOf()).exchanges.firstOrNull()?.request ?: return true
            if (request.headerBytes <= 0) return true
            protocol = "HTTP"
            val host = request.headers.singleOrNull { it.first.equals("Host", true) }?.second ?: return true
            if (':' in host && host.substringAfter(':').toIntOrNull() !in 1..65535) return true
            visibility = "http"
            domain = host.substringBefore(':').hostname()
            return true
        }
        return false
    }

    private fun String.hostname() = removeSuffix(".").lowercase().takeIf { name ->
        name.length in 1..253 && name.any { it in 'a'..'z' } &&
            name.split('.').all { part ->
                part.length in 1..63 && part.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
            }
    }.orEmpty()
}
