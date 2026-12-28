package com.lunanet.app

import com.lunanet.app.StreamFixture.capture
import com.lunanet.app.StreamFixture.page
import com.lunanet.app.StreamFixture.peer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class TcpAnalysisTest {
    private fun tcp(seq: Int, ack: Int = 0, flags: Int = 16, received: Boolean = false, size: Int = 0, window: Int = 512) =
        StreamFixture.segment(seq, incoming = received, flags = flags, bytes = ByteArray(size), ack = ack, window = window)

    @Test fun joinsMatchingHandshakeAndRepeatedSegmentsAcrossPagesAndSequenceWrap() = runBlocking {
        val report = TcpAnalysis.scan(capture(
            page(0, tcp(-1, flags = 2), tcp(-1, flags = 2)),
            page(500, tcp(733, 0, 18, true), tcp(0, 734), tcp(0, 734, size = 8)),
            page(1250, tcp(0, 734, size = 8), tcp(734, 8, 20, true))),
            peer)
        val first = requireNotNull(report.syn)
        assertEquals(500L, requireNotNull(report.synAck).micros - first.micros)
        assertEquals(750L, requireNotNull(report.ack).micros - first.micros)
        assertEquals(listOf(2L, 6L), report.repeats.examples.map { it.packet.number })
        assertEquals(listOf(1L, 5L), report.repeats.examples.map { it.earlier?.number })
        val reset = report.resets.examples.single().packet
        assertTrue(reset.received)
        assertEquals(2, reset.page)
        assertEquals(1, reset.index)
        assertEquals(7L, reset.number)
    }

    @Test fun duplicateAcksRequireOutstandingDataAndNoWindowChangeOrNewData() = runBlocking {
        val report = TcpAnalysis.scan(capture(page(0,
            tcp(-4, 300, size = 8),
            tcp(300, -4, received = true),
            tcp(300, -4, received = true, window = 1024),
            tcp(300, -4, received = true, window = 1024, size = 1),
            tcp(301, -4, received = true, window = 1024),
            tcp(301, 4, received = true, window = 0),
            tcp(301, 4, received = true, window = 0),
            tcp(301, 4, received = true),
            tcp(301, 4, received = true, window = 0))),
            peer)
        assertNull(report.syn)
        assertEquals(5L, report.duplicates.examples.single().packet.number)
        assertEquals(listOf(6L, 9L), report.zeroWindows.examples.map { it.packet.number })
        assertEquals(0L, report.repeats.count)
    }

    @Test fun unmatchedHandshakeAndMissingPageDoNotCreateFalseEvidence() = runBlocking {
        val reads = mutableListOf<Int>()
        val source = CaptureParts(mapOf("pcap" to 3), null) { _, index ->
            reads += index
            when (index) {
                0 -> page(0, tcp(1, flags = 2), tcp(100, 7, 18, true))
                1 -> null
                else -> page(500, tcp(100, 2, 18, true), tcp(2, 101))
            }
        }
        val report = TcpAnalysis.scan(source, peer)
        assertEquals(listOf(0, 1), reads)
        assertEquals(1, report.missingPage)
        assertNull(report.synAck)
        assertNull(report.ack)
        assertEquals(2L, report.packets)
    }

    @Test fun keepsCountingAfterTheExamplesFillUp() = runBlocking {
        val report = TcpAnalysis.scan(capture(page(0, *Array(200) { tcp(42, flags = 2) })), peer)
        assertEquals(199L, report.repeats.count)
        assertTrue(report.repeats.examples.size in 1..198)
    }
}
