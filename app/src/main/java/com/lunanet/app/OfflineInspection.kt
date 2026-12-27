package com.lunanet.app

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Keep each direction independent. A gap ends a parseable prefix even if
// the stream viewer can display later data on the other side of that hole.
private class FlowPrefix(private val limit: Int) {
    private val bytes = ByteArrayOutputStream()
    var clipped = false
        private set
    val done get() = clipped || bytes.size() == limit
    val empty get() = bytes.size() == 0

    fun append(row: TcpStreamRow) {
        if (row.offset != bytes.size().toLong() || row.missing != 0L) clipped = true
        if (clipped) return
        val count = minOf(limit - bytes.size(), row.bytes.size)
        bytes.write(row.bytes, 0, count)
        clipped = count < row.bytes.size
    }

    fun datagram(packet: PacketInfo) {
        if (!empty || !packet.udp || packet.more || packet.ipSize > packet.slice.size) return
        val payload = packet.bytes(requireNotNull(packet.dataStart), packet.dataEnd)
        val data = ByteArray(payload.remaining())
        payload.get(data)
        bytes.write(data)
    }

    fun content(dnsTcp: Boolean): ByteArray {
        val data = bytes.toByteArray()
        if (!dnsTcp) return data
        if (data.size < 2) return byteArrayOf()
        val size = ((data[0].toInt() and 255) shl 8) + (data[1].toInt() and 255)
        return if (size <= data.size - 2) data.copyOfRange(2, size + 2) else byteArrayOf()
    }
}

// Only build application previews on demand. Packet/stream navigation still
// has access to the entire file and the original packet positions.
internal suspend fun CaptureParts.forOfflineInspection(entry: HistoryEntry): CaptureParts? {
    val count = count("pcap")
    val tcp = entry.protocol == "tcp"
    val reader = if (tcp) TcpStreamReader(this, entry.ip) else null
    val limit = if (entry.applicationProtocol == "HTTP") HTTP_PREVIEW_BYTES else MAX_INLINE_CAPTURE_KIB * 1024
    val sent = FlowPrefix(limit)
    val received = FlowPrefix(limit)
    var index = 0
    while (index < minOf(count, 64)) {
        currentCoroutineContext().ensureActive()
        if (reader != null) {
            val page = reader.page(index++)
            if (page.unavailable) return null
            for (row in page.rows) (if (row.packet.received) received else sent).append(row)
            if (sent.done && received.done) break
        } else {
            val data = read("pcap", index++) ?: return null
            for (slice in parsePackets(data)) {
                val packet = PacketInfo(data, slice, entry.ip, filePeerPort)
                (if (packet.received) received else sent).datagram(packet)
                if (!sent.empty && !received.empty) break
            }
            if (!sent.empty && !received.empty) break
        }
    }
    val dns = tcp && entry.dns
    val preview = CapturedBytes.preview(sent.content(dns), received.content(dns), sent.clipped || received.clipped || index < count)
    return CaptureParts(mapOf("pcap" to count), preview, packetCount, filePeerPort) { part, page -> read(part, page) }
}
