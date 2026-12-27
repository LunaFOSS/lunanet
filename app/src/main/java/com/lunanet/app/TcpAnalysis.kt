package com.lunanet.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class TcpPacket(val page: Int, val index: Int, val number: Long, val micros: Long, val received: Boolean)

internal class TcpFinding(val packet: TcpPacket, val details: String, val earlier: TcpPacket? = null)

internal class TcpFindings(val title: String) {
    var count = 0L
        private set
    val examples = mutableListOf<TcpFinding>()

    fun record(packet: TcpPacket, earlier: TcpPacket? = null, details: () -> String) {
        count++
        if (examples.size < 48) examples += TcpFinding(packet, details(), earlier)
    }
}

// TCP sequence numbers wrap at 2^32. Compare using the signed distance within the current window.
private fun Long.follows(other: Long) = (this - other).toInt() > 0
private data class Segment(val start: Long, val size: Int, val syn: Boolean, val fin: Boolean) {
    val end = (start + size + (if (syn) 1 else 0) + (if (fin) 1 else 0)) and 0xffffffffL
}

private class Sender {
    var lastAck: Long? = null
    var lastWindow: Int? = null
    var dataEnd: Long? = null
    private val recent = LinkedHashMap<Segment, TcpPacket>()

    // Keep only sequence ranges and packet references, never payloads or entire pages.
    fun remember(segment: Segment, packet: TcpPacket): TcpPacket? {
        if (segment.end == segment.start) return null
        val prior = recent.remove(segment)
        recent[segment] = packet
        if (recent.size > 1024) recent.remove(recent.keys.first())
        if (segment.size != 0 && segment.end.follows(dataEnd ?: segment.start)) dataEnd = segment.end
        return prior
    }
}

internal class TcpAnalysis {
    var firstMicros = 0L
        private set
    var packets = 0L
        private set
    var skipped = 0L
        private set
    var missingPage: Int? = null
        private set
    var syn: TcpPacket? = null
        private set
    var synAck: TcpPacket? = null
        private set
    var ack: TcpPacket? = null
        private set
    private var clientNext: Long? = null
    private var serverNext: Long? = null
    private val client = Sender()
    private val server = Sender()
    private var peerAddress: ByteArray? = null
    val repeats = TcpFindings("Likely retransmissions")
    val duplicates = TcpFindings("Duplicate ACKs")
    val resets = TcpFindings("Resets")
    val zeroWindows = TcpFindings("Zero-window events")

    private fun observe(page: Int, index: Int, p: PacketInfo) {
        if (packets++ == 0L) firstMicros = p.slice.micros
        // A capture belongs to one flow. Resolve its numeric peer once, then
        // compare the raw IP bytes without formatting addresses for every packet.
        val address = peerAddress ?: p.peerAddress()?.also { peerAddress = it }
        val received = address?.let(p::receivedFrom)
        if (!p.tcp || p.more || received == null) {
            skipped++
            return
        }
        val ref = TcpPacket(page, index, packets, p.slice.micros, received)
        if (p.flags and 4 != 0) {
            resets.record(ref) { p.summary }
            return
        }
        val sender = if (received) server else client
        val peer = if (received) client else server
        val segment = Segment(requireNotNull(p.sequence), requireNotNull(p.dataBytes), p.flags and 2 != 0, p.flags and 1 != 0)
        val n = p.ack
        if (resets.count == 0L && !segment.fin) {
            when {
                syn == null && !received && segment.syn && n == null -> {
                    syn = ref
                    clientNext = segment.end
                }
                synAck == null && received && segment.syn && n != null && n == clientNext -> {
                    synAck = ref
                    serverNext = segment.end
                }
                ack == null && !received && !segment.syn && n != null && n == serverNext &&
                    segment.start == clientNext -> ack = ref
            }
        }
        sender.remember(segment, ref)?.let { prior ->
            repeats.record(ref, prior) { "Seq ${segment.start} · " + if (segment.size > 0) "${segment.size} bytes" else p.summary }
        }
        if (n != null) {
            // RFC 5681 §2. An unchanged ACK alone also occurs during normal bidirectional data transfer.
            if (segment.end == segment.start && n == sender.lastAck && p.window == sender.lastWindow &&
                peer.dataEnd?.follows(n) == true) {
                duplicates.record(ref) { "ACK $n" }
            }
            if (p.window == 0 && sender.lastWindow != 0) zeroWindows.record(ref) { "Window closed · ACK $n" }
            if (sender.lastAck?.follows(n) != true) {
                sender.lastAck = n
                sender.lastWindow = p.window
            }
        }
    }

    companion object {
        suspend fun scan(source: CaptureParts, ip: String, progress: (Int) -> Unit = {}): TcpAnalysis {
            val result = TcpAnalysis()
            val context = currentCoroutineContext()
            for (page in 0 until source.count("pcap")) {
                context.ensureActive()
                val data = source.read("pcap", page) ?: ByteArray(0)
                val slices = parsePackets(data)
                if (slices.isEmpty()) {
                    // Don't guess packet numbers or infer sequence continuity across a missing page.
                    result.missingPage = page
                    break
                }
                for ((index, slice) in slices.withIndex()) {
                    if (index % 128 == 0) context.ensureActive()
                    result.observe(page, index, PacketInfo(data, slice, ip, source.filePeerPort))
                }
                progress(page + 1)
            }
            return result
        }
    }
}
