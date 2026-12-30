package com.lunanet.app

import android.app.Application
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class OfflineFlowsTest : InspectionSamples() {
    private val clientIp = 0x0a000001
    private val resolver = 0xc0000201.toInt()
    private val answerIp = octets(192, 0, 2, 17)
    private val query = word(1) + word(0x0100) + word(1) + ByteArray(6) + question
    private val reply = response(1) + answer(1, answerIp)
    private fun udp(data: ByteArray, incoming: Boolean = false, port: Int = 53): ByteArray {
        val size = data.size + 28
        return ByteBuffer.allocate(size).putShort(0x4500).putShort(size.toShort()).putInt(0).putInt(0x40110000)
            .putInt(if (incoming) resolver else clientIp).putInt(if (incoming) clientIp else resolver)
            .putShort(if (incoming) port.toShort() else 34000.toShort()).putShort(if (incoming) 34000.toShort() else port.toShort())
            .putShort((data.size + 8).toShort()).putShort(0).put(data).array()
    }

    private fun OfflineFlows.packet(ip: ByteArray, time: Long? = 1_000_000, iface: Int = 0, truncated: Boolean = false) =
        add(CaptureFrame(time, ip, iface, truncated))

    @Test fun retransmissionsReuseTheFlowButResetAndNewHandshakesSplitIt() {
        val traces = OfflineFlows()
        with(StreamFixture) {
            val syn = segment(11, flags = 2)
            assertEquals(0, traces.packet(syn))
            assertEquals(0, traces.packet(syn, 1_100_000))
            assertEquals(0, traces.packet(segment(42, incoming = true, flags = 0x14), 1_200_000))
            assertEquals(1, traces.packet(syn, 2_000_000))
            assertEquals(2, traces.packet(segment(51, flags = 2), 3_000_000))
            assertEquals(3, traces.packet(syn, iface = 1))
        }
        val flows = traces.finish()
        val reset = flows.first()
        assertEquals(CaptureOutcome.RESET, reset.outcome)
        assertEquals(200L, reset.entry.duration)
        assertEquals(80L, reset.entry.up)
        assertEquals(40L, reset.entry.down)
        assertEquals(3, reset.packets)
        assertEquals(StreamFixture.peer, reset.entry.ip)
        assertEquals(443, reset.entry.destPort)
        assertEquals(CaptureOutcome.NO_REPLY, flows[1].outcome)
        assertNotEquals(reset.entry.recordingSegment, flows[3].entry.recordingSegment)
    }

    @Test fun missingTimesAndTruncatedRepliesPreserveTheVisibleHeadersAndByteCounts() {
        val traces = OfflineFlows()
        val reply = StreamFixture.segment(10, "response", incoming = true).copyOf(43)
        traces.packet(reply, null, truncated = true)
        traces.packet(StreamFixture.segment(21, flags = 17))
        traces.packet(StreamFixture.segment(19, incoming = true, flags = 17), 900_000)
        val flow = traces.finish().single()
        assertEquals(CaptureOutcome.CLOSED, flow.outcome)
        assertEquals(1, flow.truncated)
        assertEquals(900_000L, flow.firstMicros)
        assertEquals(1_000_000L, flow.lastMicros)
        assertEquals(1, Doc(flow.entry.diagnostics).getInt("untimed"))
        assertEquals(83L, flow.entry.down)
        assertEquals(40L, flow.entry.up)
        assertEquals(StreamFixture.peer, flow.entry.ip)
    }

    @Test fun udpQuestionsShareASocketButKeepTheirOwnResponsesAndScope() {
        val traces = OfflineFlows()
        val other = query.copyOf().apply { this[1] = 2 }
        val failed = response(0).apply { this[1] = 2; this[3] = 0x83.toByte() }
        assertEquals(0, traces.packet(udp(query)))
        assertEquals(1, traces.packet(udp(other)))
        assertEquals(1, traces.packet(udp(failed, incoming = true)))
        assertEquals(0, traces.packet(udp(reply, incoming = true)))
        val syn = StreamFixture.segment(10, flags = 2)
        traces.packet(syn, 2_000_000)
        traces.packet(syn, 2_000_000, iface = 1)
        traces.packet(syn.copyOf().apply { this[15] = 2 }, 2_000_000)
        traces.packet(StreamFixture.segment(11, flags = 2), 128_000_000)
        val flows = traces.finish()
        assertEquals(listOf(StreamFixture.peer), flows[0].entry.dnsAnswers)
        assertEquals(CaptureOutcome.DNS_ERROR, flows[1].outcome)
        assertEquals("NXDOMAIN", flows[1].entry.dnsCode)
        val connection = flows[2].entry
        assertTrue(connection.inferred)
        assertEquals("cdn.example", connection.domain)
        assertEquals(flows[0].entry.id, Doc(connection.diagnostics).getString("lookupId"))
        assertTrue(flows.drop(3).all { it.entry.domain.isEmpty() })
    }

    @Test fun findAnAnswerAndLinkOnlyTheOriginalClientsFlowsOnItsInterface() = runBlocking {
        val traces = OfflineFlows()
        traces.packet(udp(query))
        traces.packet(udp(reply, incoming = true))
        val syn = StreamFixture.segment(10, flags = 2)
        traces.packet(syn, 2_000_000)
        traces.packet(syn, 2_000_000, iface = 1)
        traces.packet(syn.copyOf().apply { this[15] = 2 }, 2_000_000)
        val flows = traces.finish()
        val lookup = FlowQuery(text = StreamFixture.peer, protocol = "DNS").apply(flows).single()
        val match = FlowQuery(text = "CDN.example", protocol = "tcp", outcome = CaptureOutcome.NO_REPLY,
            network = 0).apply(flows).single()
        val rows = flows.map { it.entry }
        val links = ActivityLinks(offline = true)
        assertEquals(match.entry.id, links.related(lookup.entry, rows).single().row.id)
        assertEquals(lookup.entry.id, links.related(match.entry, rows).single().row.id)
    }

    @Test fun conflictingAnswersAndUnrelatedOwnersCannotIdentifyAConnection() {
        val traces = OfflineFlows()
        val alias = octets(3) + "www".encodeToByteArray() + octets(0xc0, 16)
        val address = answer(1, answerIp)
        val unrelated = alias + address.copyOfRange(2, address.size)
        traces.packet(udp(response(1) + unrelated, true))
        val cname = response(2) + unrelated + answer(5, alias)
        traces.packet(udp(cname.apply { this[1] = 2 }, true))
        traces.packet(udp(reply.copyOf().apply { this[13] = 'a'.code.toByte() }, true))
        traces.packet(StreamFixture.segment(500, flags = 2), 2_000_000)
        val flows = traces.finish()
        assertTrue(flows[0].entry.dnsAnswers.isEmpty())
        assertEquals(listOf(StreamFixture.peer), flows[1].entry.dnsAnswers)
        assertEquals("", flows.last().entry.domain)
    }

    @Test fun onlyCompleteDnsMessagesCanSupplyNames() {
        val traces = OfflineFlows()
        val partial = udp(reply, true).dropLast(1).toByteArray()
        traces.packet(partial, truncated = true)
        val loop = reply.copyOf().apply { this[12] = 0xc0.toByte(); this[13] = 12 }
        traces.packet(udp(loop, true))
        traces.packet(StreamFixture.segment(20, flags = 2))
        val request = StreamFixture.segment(10, bytes = vector(query))
        val answer = StreamFixture.segment(50, incoming = true, bytes = vector(reply))
        ByteBuffer.wrap(request).putShort(22, 53)
        ByteBuffer.wrap(answer).putShort(20, 53)
        assertEquals(traces.packet(request), traces.packet(answer))
        val flows = traces.finish()
        assertTrue(flows.dropLast(1).all { it.entry.domain.isEmpty() })
        val dns = flows.last().entry
        assertEquals("DNS", dns.applicationProtocol)
        assertEquals("cdn.example", dns.domain)
        assertEquals(listOf(StreamFixture.peer), dns.dnsAnswers)
        assertEquals("NOERROR", dns.dnsResult)
    }

    @Test fun ipv6UdpCanStartWithAResponseBehindAnExtensionHeader() {
        fun frame(incoming: Boolean): ByteArray {
            val udp = udp(octets(5, 4), incoming, 443)
            val payload = udp.size - 20 + 8
            val prefix = 0x20010db800000000L
            return ByteBuffer.allocate(40 + payload).putInt(0x60000000).putShort(payload.toShort()).putShort(0x3c40)
                .putLong(prefix).putLong(if (incoming) 2 else 1)
                .putLong(prefix).putLong(if (incoming) 1 else 2)
                .putLong(0x1100000000000000L).put(udp, 20, udp.size - 20).array()
        }
        val traces = OfflineFlows()
        traces.packet(frame(true))
        traces.packet(frame(false))
        val flow = traces.finish().single()
        assertEquals(443, flow.entry.destPort)
        assertEquals("udp", flow.entry.protocol)
        assertEquals(58L, flow.entry.up)
        assertEquals(58L, flow.entry.down)
        assertEquals(CaptureOutcome.OBSERVED, flow.outcome)
    }

    @Test fun capturesOnlyTheFirstContiguousRequestNameAndRejectsGapsOrDuplicateHosts() {
        val wire = "GET / HTTP/1.1\r\nHost: NEWS.example:8080\r\n"
        fun capture(skip: Int = 0, end: String = "\r\n"): HistoryEntry {
            val traces = OfflineFlows()
            traces.packet(StreamFixture.segment(40, flags = 2))
            traces.packet(StreamFixture.segment(41, wire.take(25)))
            traces.packet(StreamFixture.segment(41, wire.take(25)))
            traces.packet(StreamFixture.segment(66 + skip, wire.drop(25) + end))
            return traces.finish().single().entry
        }
        val entry = capture()
        assertEquals("news.example", entry.domain)
        assertEquals("http", entry.visibility)
        assertEquals("HTTP", entry.applicationProtocol)
        assertTrue(Doc(entry.diagnostics).getBoolean("hasData"))
        assertEquals("", capture(skip = 1).domain)
        assertEquals("", capture(end = "Host: other.example\r\n\r\n").domain)
    }

    @Test fun outerNameSurvivesSplitHandshakeAndSequenceWrap() {
        val traces = OfflineFlows()
        val hello = hello(true, sni + ext(0xfe0d, octets(0, 1, 2)))
        val wire = record(hello.copyOf(9)) + record(hello.copyOfRange(9, hello.size))
        traces.packet(StreamFixture.segment(-9, flags = 2))
        traces.packet(StreamFixture.segment(-8, bytes = wire.copyOf(24)))
        traces.packet(StreamFixture.segment(16, bytes = wire.copyOfRange(24, wire.size)))
        val entry = traces.finish().single().entry
        assertEquals("cdn.example", entry.domain)
        assertEquals("outer", entry.visibility)
        assertEquals("TLS", entry.applicationProtocol)
    }

    @Test fun fragmentsFollowOnlyTheirFirstPacketAndTheSameInterface() {
        val first = udp(ByteArray(8), port = 8443).apply { this[6] = 0x20 }
        val second = first.copyOf().apply { this[6] = 0; this[7] = 2 }
        val traces = OfflineFlows()
        assertEquals(0, traces.packet(first))
        assertEquals(0, traces.packet(second))
        assertEquals(1, traces.packet(second, iface = 1))
        assertEquals(2, traces.packet(second.copyOf().apply { this[5] = 1 }))
        assertEquals(3, traces.packet(first, 122_000_000))
        val flows = traces.finish()
        assertEquals(8443, flows.first().entry.destPort)
        assertEquals(2, flows.first().packets)
        assertEquals(0, flows[1].entry.destPort)
    }
}
