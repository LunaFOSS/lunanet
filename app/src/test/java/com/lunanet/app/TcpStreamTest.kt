package com.lunanet.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal object StreamFixture {
    const val peer = "192.0.2.17"

    fun segment(seq: Int, text: String = "", incoming: Boolean = false, flags: Int = 16,
        bytes: ByteArray = text.encodeToByteArray()): ByteArray {
        val local = 0x0a000001
        val remote = 0xc0000211.toInt()
        val size = 40 + bytes.size
        return ByteBuffer.allocate(size).putShort(0x4500).putShort(size.toShort()).putInt(0).putInt(0x40060000)
            .putInt(if (incoming) remote else local).putInt(if (incoming) local else remote)
            .putShort(if (incoming) 443 else 1234).putShort(if (incoming) 1234 else 443)
            .putInt(seq).putInt(0).put(0x50).put(flags.toByte()).putShort(512).putInt(0).put(bytes).array()
    }

    fun page(start: Int, vararg packets: ByteArray): ByteArray {
        val file = ByteBuffer.allocate(24 + packets.sumOf { it.size + 16 }).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        for ((index, frame) in packets.withIndex()) {
            file.putInt(1_700_000_000).putInt(start + index * 250).putInt(frame.size).putInt(frame.size).put(frame)
        }
        return file.array()
    }

    fun capture(vararg pages: ByteArray, sent: String = ""): CaptureParts {
        val tail = if (sent.isEmpty()) null else CapturedBytes.preview(sent.encodeToByteArray(), ByteArray(0), false)
        return CaptureParts(mapOf("pcap" to pages.size), tail) { _, page -> pages[page] }
    }
}

internal class TcpStreamTest {
    @Test fun mergesDirectionsAndKeepsTheFirstCopyOfEachByteAcrossSequenceWrap() = runBlocking {
        with(StreamFixture) {
            val reader = TcpStreamReader(capture(page(0,
                segment(-3, "ab", flags = 2),
                segment(40, incoming = true, flags = 18),
                segment(41, "answer", incoming = true),
                segment(-2, "ab"),
                segment(-1, "Bcd"),
                segment(2, flags = 17),
                segment(47, incoming = true, flags = 17))), peer)
            val result = reader.page(0)
            assertEquals(listOf("ab", "answer", "cd"), result.rows.map { it.text })
            assertEquals(listOf(0L, 0L, 2L), result.rows.map { it.offset })
            assertEquals(listOf(1L, 3L, 5L), result.rows.map { it.packet.number })
            assertEquals(41..42, result.rows.last().selection(null))
            assertTrue(result.rows[1].packet.received)
            assertTrue(result.rows.all { it.missing == 0L })
            assertEquals(3L, result.omitted)
        }
    }

    @Test fun repairsHolesFromLaterPagesWithoutDuplicatingTheirDataOrLosingSourceOffsets() = runBlocking {
        with(StreamFixture) {
            val reader = TcpStreamReader(capture(
                page(0, segment(20, flags = 2), segment(22, "B"), segment(24, "D")),
                page(750, segment(21, "abcde"), segment(26, "f"))), peer)
            val first = reader.page(0)
            assertTrue(first.reordered)
            assertEquals("aBcD", first.rows.joinToString("") { it.text })
            assertEquals(listOf(4L, 2L, 4L, 3L), first.rows.map { it.packet.number })
            assertEquals(listOf(40, 40, 42, 40), first.rows.map { it.start })
            val second = reader.page(1)
            assertEquals("ef", second.rows.joinToString("") { it.text })
            assertEquals(4L, second.rows.first().offset)
            assertEquals(44, second.rows.first().start)
            assertEquals(5L, second.rows.last().packet.number)
            assertEquals(0, reader.locate(4L, null)?.index)
        }
    }

    @Test fun skipsFragmentsAndResetsAndReportsSequenceGapsIncludingAtFin() = runBlocking {
        with(StreamFixture) {
            val fragment = segment(101, "part").apply { this[6] = 0x20 }
            val reader = TcpStreamReader(capture(page(0, segment(100, flags = 2), fragment,
                segment(105, "ok"), segment(109, flags = 17), segment(900, "reset", flags = 4))), peer)
            val result = reader.page(0)
            assertEquals(1, result.skipped)
            assertEquals(listOf("ok", ""), result.rows.map { it.text })
            assertEquals(listOf(4L, 2L), result.rows.map { it.missing })
            assertEquals(listOf(4L, 8L), result.rows.map { it.offset })
        }
    }

    @Test fun joinsSplitUtf8OnlyAcrossContiguousBytesAndRemovesDirectionOverrides() = runBlocking {
        with(StreamFixture) {
            val euro = "€".encodeToByteArray()
            val reader = TcpStreamReader(capture(
                page(0, segment(77, bytes = euro.copyOfRange(0, 1))),
                page(250, segment(78, bytes = euro.copyOfRange(1, 3)), segment(80, "x\u202ey\u0000"),
                    segment(86, bytes = euro.copyOfRange(0, 1)), segment(88, bytes = euro.copyOfRange(1, 3)))), peer)
            val result = reader.page(1)
            assertTrue(result.missingStart)
            assertEquals("€", result.rows.first().text)
            assertEquals("x·y·", result.rows[1].text)
            assertEquals(1L, result.rows.last().missing)
            assertFalse(result.rows.last().text.contains("€"))
        }
    }

    @Test fun searchChecksTheWholeMatchAcrossPagesAndNeedsEvidenceForTheOffset() = runBlocking {
        with(StreamFixture) {
            val hit = CaptureHit(0, "sent", 1, 3)
            fun source(sent: String) = capture(
                page(0, segment(11, flags = 2), segment(12, "ab")),
                page(500, segment(14, "cde")), sent = sent)
            val reader = TcpStreamReader(source("abcde"), peer)
            val first = requireNotNull(reader.locate(null, hit))
            assertEquals(41..41, first.rows.single().selection(hit))
            assertEquals(40..41, reader.page(1).rows.single().selection(hit))
            assertNull(TcpStreamReader(source("abcXe"), peer).locate(null, hit))
            val noSyn = capture(page(0, segment(12, "abcde")), sent = "abcde")
            assertNull(TcpStreamReader(noSyn, peer).locate(null, hit))
            val gap = capture(page(0, segment(11, flags = 2), segment(12, "ab"), segment(15, "de")), sent = "abcde")
            assertNull(TcpStreamReader(gap, peer).locate(null, hit))
        }
    }

    @Test fun pageReadsStopOnMissingDataAndCanBeCancelled() = runBlocking {
        with(StreamFixture) {
            val read = mutableListOf<Int>()
            val source = CaptureParts(mapOf("pcap" to 50), null) { _, index ->
                read += index
                if (index == 2) null else page(index * 250, segment(index + 1, "a"))
            }
            val reader = TcpStreamReader(source, peer)
            assertEquals("a", reader.page(0).rows.single().text)
            assertEquals(listOf(0), read)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { reader.page(45) { cancel() } }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(listOf(0, 1), read)
            val missing = reader.page(45)
            assertTrue(missing.unavailable)
            assertEquals(2, missing.index)
            assertEquals(listOf(0, 1, 2), read)
        }
    }

    @Test fun seekingBackBeyondTheCheckpointCachePreservesOffsetsAndPacketNumbers() = runBlocking {
        with(StreamFixture) {
            val source = CaptureParts(mapOf("pcap" to 40), null) { _, index ->
                page(index * 250, segment(index * 3, "abc"))
            }
            val reader = TcpStreamReader(source, peer)
            assertEquals(117L, reader.page(39).rows.single().offset)
            val earlier = reader.page(5).rows.single()
            assertEquals(15L, earlier.offset)
            assertEquals(6L, earlier.packet.number)
        }
    }

    @Test fun aLargeSequenceHoleDoesNotAllocateMissingBytesOrReadTheWholeTrace() = runBlocking {
        with(StreamFixture) {
            val read = mutableListOf<Int>()
            val source = CaptureParts(mapOf("pcap" to 100_000), null) { _, index ->
                read += index
                if (index == 0) page(0, segment(-1, flags = 2), segment(1_000_000_000, "x"))
                else page(index * 500, segment(1_000_000_001))
            }
            val row = TcpStreamReader(source, peer).page(0).rows.single()
            assertEquals(1_000_000_000L, row.missing)
            assertEquals("x", row.text)
            assertEquals(listOf(0, 1, 2, 3, 4), read)
        }
    }
}
