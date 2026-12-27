package com.lunanet.app

import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class OfflineInspectionTest {
    @Test fun keepFirstContiguousBytesAcrossPagesAndDoNotJoinAcrossHoles() = runBlocking {
        val source = with(StreamFixture) {
            capture(page(0, segment(8, flags = 2), segment(9, "GET ")),
                page(1000, segment(13, "/ok"), segment(10, "ET /ok")),
                page(2000, segment(19, "missing"), segment(3, "answer", incoming = true)))
        }
        val entry = HistoryEntry("1", 1, ip = StreamFixture.peer, protocol = "tcp")
        val parts = requireNotNull(source.forOfflineInspection(entry))
        assertEquals("GET /ok", parts.prefix("sent", 256)?.decodeToString())
        assertEquals("answer", parts.prefix("received", 256)?.decodeToString())
        assertTrue(requireNotNull(parts.inspection(256)).inspectionClipped)
        assertArrayEquals(source.read("pcap", 2), parts.read("pcap", 2))
    }

    @Test fun separateLoopbackDirectionsAndOmitDnsLengthFieldsFromRecordInspection() = runBlocking {
        fun frame(incoming: Boolean, message: String): ByteArray {
            val payload = ByteBuffer.allocate(message.length + 2).putShort(message.length.toShort()).put(message.encodeToByteArray())
            val tcp = StreamFixture.segment(5, incoming = incoming, bytes = payload.array())
            ByteBuffer.wrap(tcp).putInt(12, 0x7f000001).putInt(16, 0x7f000001).putShort(if (incoming) 20 else 22, 53)
            return tcp
        }
        val page = StreamFixture.page(0, frame(false, "question"), frame(true, "response"))
        val source = CaptureParts(mapOf("pcap" to 1), null, 2, 53) { _, _ -> page }
        val row = HistoryEntry("one", 1, ip = "127.0.0.1", protocol = "tcp", dns = true)
        val parts = requireNotNull(source.forOfflineInspection(row))
        assertEquals("question", parts.prefix("sent", 256)?.decodeToString())
        assertEquals("response", parts.prefix("received", 256)?.decodeToString())
    }

    @Test fun ipv6HeaderChainPreservesFieldOffsetsAndRejectsTransportOnLaterFragments() {
        fun frame(offset: Int, take: Int = 67): PacketInfo {
            val bytes = ByteBuffer.allocate(67).putInt(0x60000000).putShort(27).put(0).put(64)
                .put(ByteArray(32)).put(44).put(ByteArray(7)).put(17).put(0).putShort(offset.toShort()).putInt(777)
                .putShort(5689).putShort(53).putShort(11).putShort(0).put(byteArrayOf(9, 8, 7)).array()
            return PacketInfo(bytes.copyOf(take), PacketSlice(0, 0, take), "")
        }
        val complete = frame(0)
        assertTrue(complete.udp)
        assertEquals(3, complete.dataBytes)
        assertEquals(58..59, complete.fields().single { it.name == "Destination port" }.range)
        val fragment = frame(8)
        assertEquals(777L, fragment.fragmentId)
        assertFalse(fragment.udp)
        assertEquals(0, fragment.dstPort)
        val clipped = frame(0, 65)
        assertEquals(1, clipped.dataBytes)
        val ports = frame(0, 60)
        assertFalse(ports.udp)
        assertEquals(53, ports.dstPort)
        for (length in 40..67) assertTrue(frame(0, length).fields().all { it.range.last < length })
    }
}
