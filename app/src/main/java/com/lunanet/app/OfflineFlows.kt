package com.lunanet.app

import java.net.InetAddress

private const val SESSION_IDLE_US = 120_000_000L
private const val FRAGMENT_WINDOW_US = 30_000_000L

private data class FlowEndpoint(val address: InetAddress, val port: Int) {
    val service get() = port in 1..1023 || port == 8080 || port == 8443 || port == 5353
    val ip get() = requireNotNull(address.hostAddress)
}

private data class FlowKey(
    val iface: Int, val protocol: Int, val client: FlowEndpoint, val peer: FlowEndpoint, val question: CapturedQuestion?,
) {
    fun reverse() = FlowKey(iface, protocol, peer, client, question)
}

private data class Fragment(
    val iface: Int, val from: InetAddress, val to: InetAddress, val protocol: Int, val id: Long,
)

private val PacketInfo.syn get() = flags and 2 != 0
private val PacketInfo.initialSyn get() = syn && flags and 16 == 0

// A midstream capture may begin with a response. Prefer a handshake or DNS
// direction, then a recognizable service, then the first sender we saw.
private fun FlowKey.incoming(packet: PacketInfo, dns: CapturedDns?) = when {
    packet.syn -> !packet.initialSyn
    dns != null -> dns.reply
    client.service != peer.service -> client.service
    else -> client.port in 1..49151 && peer.port >= 49152
}

internal class OfflineFlows {
    private val flows = mutableListOf<Conversation>()
    private val active = mutableMapOf<FlowKey, Conversation>()
    private val fragments = linkedMapOf<Fragment, Conversation>()
    private val openings = LinkedHashMap<Int, OfflineOpening>(64, 0.75f, true)
    private val dns = OfflineDns()

    fun add(frame: CaptureFrame): Int {
        val packet = PacketInfo(frame.ip, PacketSlice(frame.micros ?: 0L, 0, frame.ip.size), "")
        val from = packet.from
        val to = packet.to
        val fragment = packet.fragmentId?.let { Fragment(frame.interfaceId, from, to, packet.fragmentProtocol, it) }
        val message = packet.capturedDns()
        // UDP lookups can share a socket and have interleaved replies. TCP
        // packets must stay with their stream even when it carries several questions.
        val question = message?.question?.takeIf { packet.udp }
        val direction = FlowKey(frame.interfaceId, packet.protocol,
            FlowEndpoint(from, packet.srcPort), FlowEndpoint(to, packet.dstPort), question)
        val old = if (fragment != null && packet.fragmentOffset > 0) {
            fragments[fragment]?.takeUnless { it.idle(frame.micros, FRAGMENT_WINDOW_US) }
        } else active[direction] ?: active[direction.reverse()]
        val flow = if (old != null && !old.reused(packet, message, frame.micros)) old else {
            val key = if (direction.incoming(packet, message)) direction.reverse() else direction
            val match = if (message == null && packet.fragmentOffset == 0)
                dns.lookup(key.iface, key.client.address, key.peer.address, frame.micros) else null
            Conversation(flows.size, key, match).also {
                flows += it
                if (packet.fragmentOffset == 0) {
                    if (old != null) active.remove(old.key)
                    active[key] = it
                }
            }
        }
        if (fragment != null && (old == null || packet.fragmentOffset == 0)) {
            fragments[fragment] = flow
            if (fragments.size > 1_024) fragments.remove(fragments.keys.first())
        }
        val sent = if (packet.fragmentOffset > 0) flow.key.client.address == from else flow.key.client == direction.client
        flow.record(frame, packet, sent)
        if (message != null) flow.lookup(message, dns, frame.micros)
        else if (sent && packet.tcp && !packet.more && packet.flags and 4 == 0 &&
            packet.dataBytes != 0 && !flow.inspected) {
            inspectOpening(frame, packet, flow)
        }
        return flow.index
    }

    // Bound partial headers independently of the number of conversations.
    // An evicted prefix must never restart in the middle of a stream.
    private fun inspectOpening(frame: CaptureFrame, packet: PacketInfo, flow: Conversation) {
        val prefix = openings.getOrPut(flow.index) {
            if (openings.size >= 64) {
                val oldest = openings.keys.first()
                flows[oldest].inspected = true
                openings.remove(oldest)
            }
            OfflineOpening(flow.initialSequence?.plus(1) ?: requireNotNull(packet.sequence))
        }
        if (prefix.complete(frame, packet)) {
            flow.inspected = true
            openings.remove(flow.index)
            flow.domain = prefix.domain
            flow.visibility = prefix.visibility
        }
        flow.application = prefix.protocol
    }

    fun finish(): List<OfflineFlow> = flows.map { it.finish() }
}

private class Conversation(val index: Int, val key: FlowKey, private val hint: OfflineDns.Match?) {
    private var first: Long? = null
    private var last: Long? = null
    private var truncated = 0
    private var untimed = 0
    private var sent = 0
    private var received = 0
    private var up = 0L
    private var down = 0L
    private var sentFlags = 0
    private var receivedFlags = 0
    private var hasData = false
    private var question: CapturedQuestion? = null
    private var code = ""
    private var result = ""
    private var answers = emptyList<String>()
    var inspected = false
    var initialSequence: Long? = null
        private set
    var domain = ""
    var visibility = "unknown"
    var application = ""

    private val reset get() = (sentFlags or receivedFlags) and 4 != 0
    private val closed get() = sentFlags and receivedFlags and 1 != 0

    fun idle(time: Long?, window: Long) = time != null && last?.let { time - it > window } == true

    fun reused(packet: PacketInfo, message: CapturedDns?, time: Long?) = when {
        packet.initialSyn -> packet.sequence != initialSequence || reset || closed || idle(time, SESSION_IDLE_US)
        packet.protocol == 6 -> false
        message != null && !message.reply && code.isNotEmpty() -> true
        else -> idle(time, SESSION_IDLE_US)
    }

    fun record(frame: CaptureFrame, packet: PacketInfo, outgoing: Boolean) {
        val time = frame.micros
        if (time == null) untimed++ else {
            first = minOf(first ?: time, time)
            last = maxOf(last ?: time, time)
        }
        if (frame.truncated) truncated++
        if (outgoing) {
            if (packet.initialSyn) initialSequence = packet.sequence
            sent++
            up += frame.ip.size
            sentFlags = sentFlags or packet.flags
        } else {
            received++
            down += frame.ip.size
            receivedFlags = receivedFlags or packet.flags
        }
        if ((packet.dataBytes ?: 0) > 0) hasData = true
    }

    fun lookup(message: CapturedDns, dns: OfflineDns, time: Long?) {
        if (question != null && question != message.question || code.isNotEmpty()) return
        question = message.question
        inspected = true
        application = "DNS"
        if (message.reply) {
            code = message.code
            result = message.result
            answers = dns.remember(key.iface, key.client.address, index, time, message)
        }
    }

    fun finish(): OfflineFlow {
        val query = question
        val outcome = when {
            reset -> CaptureOutcome.RESET
            code.isNotEmpty() && code != "NOERROR" -> CaptureOutcome.DNS_ERROR
            query != null && code.isEmpty() -> CaptureOutcome.NO_REPLY
            closed -> CaptureOutcome.CLOSED
            initialSequence != null && received == 0 -> CaptureOutcome.NO_REPLY
            else -> CaptureOutcome.OBSERVED
        }
        val start = (first ?: 0L) / 1000
        val end = (last ?: 0L) / 1000
        val match = hint?.takeIf { query == null && it.micros <= (first ?: Long.MIN_VALUE) }
        val details = doc("packetsSent" to sent, "packetsReceived" to received, "packetsCaptured" to sent + received,
            "packetBytesSent" to up, "packetBytesReceived" to down, "hasData" to hasData)
        if (sentFlags != 0) details.put("tcpFlagsSent", sentFlags)
        if (untimed > 0) details.put("untimed", untimed)
        if (receivedFlags != 0) details.put("tcpFlagsReceived", receivedFlags)
        if (first != null) details.put("firstPacketMs", start).put("lastPacketMs", end)
        if (match != null) {
            details.put("lookupId", match.flow.toString()).put("lookupTime", match.micros / 1000)
                .put("dnsHint", match.name).put("lookupExpires", match.expires / 1000)
        }
        val protocol = when (key.protocol) {
            6 -> "tcp"
            17 -> "udp"
            1 -> "icmp"
            58 -> "icmpv6"
            else -> "ip-${key.protocol}"
        }
        val source = key.client.ip
        val entry = HistoryEntry(
            id = index.toString(), time = start, duration = end - start, ip = key.peer.ip,
            domain = query?.name ?: domain.ifEmpty { match?.name.orEmpty() },
            visibility = when {
                query != null -> "query"
                domain.isNotEmpty() -> visibility
                match != null -> "dns"
                else -> "unknown"
            },
            protocol = protocol, applicationProtocol = application, sourcePort = key.client.port, destPort = key.peer.port,
            status = if (reset) "failed" else "closed", up = up, down = down, hasPackets = true, details = details.toString(),
            dns = query != null, dnsType = query?.let { dnsRecordType(it.type) }.orEmpty(), dnsCode = code,
            dnsResult = result, dnsAnswers = answers, recordingSegment = "${key.iface}/$source",
        )
        return OfflineFlow(entry, source, key.iface, sent + received, truncated, first, last, outcome)
    }
}
