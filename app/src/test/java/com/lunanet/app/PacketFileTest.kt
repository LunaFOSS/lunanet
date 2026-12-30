package com.lunanet.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class PacketFileTest {
    private val base = 2_200_000_000_000_000L // unsigned PCAP seconds beyond 2038

    private fun trace(vararg packets: Pair<Long, Int>): ByteArray {
        val file = ByteBuffer.allocate(24 + packets.size * 64).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        for ((at, tag) in packets) {
            val ipv6 = tag % 2 == 1
            val size = if (ipv6) 48 else 28
            file.putInt((at / 1_000_000).toInt()).putInt((at % 1_000_000).toInt()).putInt(size).putInt(size)
            val bytes = ByteArray(size)
            if (ipv6) {
                bytes[0] = 0x60
                bytes[5] = 8
                bytes[6] = 17
            } else {
                bytes[0] = 0x45
                bytes[3] = 28
                bytes[9] = 17
            }
            bytes[size - 8] = tag.toByte()
            bytes[size - 3] = 8
            file.put(bytes)
        }
        return file.array().copyOf(file.position())
    }

    private fun payload(bytes: ByteArray) =
        requireNotNull(CapturedBytes.read(doc("pcap" to Base64.getEncoder().encodeToString(bytes))))

    @Test fun readsUnsignedTimestampsAndOffsetsToRawIPv4AndIPv6() {
        val file = trace(base + 987654 to 0, base + 999999 to 1)
        assertEquals(listOf(PacketSlice(base + 987654, 40, 28), PacketSlice(base + 999999, 84, 48)), parsePackets(file))
    }

    @Test fun rejectsMalformedOrTruncatedRecordsBeforeExposingAnyOffsets() {
        val file = trace(base to 0, base + 3 to 1)
        assertTrue(parsePackets(file.copyOf(23)).isEmpty())
        assertTrue(parsePackets(file.copyOf(file.size - 1)).isEmpty())
        assertTrue(parsePackets(file + byteArrayOf(0)).isEmpty())
        for ((offset, bad) in listOf(0 to 0, 20 to 1, 28 to 1_000_000, 32 to -1, 36 to 27, 76 to Int.MAX_VALUE)) {
            val copy = file.copyOf()
            ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, bad)
            assertTrue(parsePackets(copy).isEmpty())
        }
    }

    @Test fun interleavesPacketsAcrossRowsEvenWithinTheSameMillisecond() = runBlocking {
        val a = HistoryEntry("a", 300, details = doc("firstPacketMs" to base / 1000).toString(), hasPackets = true)
        val b = HistoryEntry("b", 200, details = a.diagnostics, status = "closed",
            payload = payload(trace(base + 600 to 3, base + 100 to 1)))
        val c = HistoryEntry("c", 500, payload = payload(trace(base + 600 to 4)))
        val output = ByteArrayOutputStream()
        val skipped = mergePacketFile(output, listOf(a, b, c)) { row ->
            val bytes = row.payload ?: payload(trace(base + 450 to 2, base + 700 to 5))
            CaptureParts.inline(bytes)
        }
        assertEquals(0, skipped)
        assertArrayEquals(trace(base + 100 to 1, base + 450 to 2, base + 600 to 3, base + 600 to 4, base + 700 to 5),
            output.toByteArray())
    }

    @Test fun missingOrCorruptCapturesAreCountedAndMetadataOnlyRowsAreIgnored() = runBlocking {
        val rows = listOf(HistoryEntry("no packets", 1), HistoryEntry("deleted", 2, hasPackets = true),
            HistoryEntry("damaged", 3, payload = payload(byteArrayOf(1, 2, 3))),
            HistoryEntry("retained", 4, payload = payload(trace(base to 5))))
        val output = ByteArrayOutputStream()
        val skipped = mergePacketFile(output, rows) { row ->
            row.payload?.let { CaptureParts.inline(it) }
        }
        assertEquals(2, skipped)
        assertArrayEquals(trace(base to 5), output.toByteArray())
        val empty = ByteArrayOutputStream()
        assertEquals(0, mergePacketFile(empty, emptyList()) { error("No rows to load") })
        assertArrayEquals(trace(), empty.toByteArray())
    }

    @Test fun reloadingOverlappingLiveEventsKeepsTheirOriginalSnapshot() = runBlocking {
        val rows = (0..130).map { HistoryEntry(it.toString(), 0, hasPackets = true) }
        val loads = IntArray(rows.size)
        val output = ByteArrayOutputStream()
        val skipped = mergePacketFile(output, rows) { row ->
            val n = row.id.toInt()
            val first = base + n to n
            val second = base + n + 2000 to n
            val trace = if (++loads[n] == 1) trace(first, second)
                else trace(first, second, base + n + 3000 to n)
            CaptureParts.inline(payload(trace))
        }
        assertTrue(loads.any { it > 1 })
        assertEquals(0, skipped)
        assertEquals(rows.indices.map { base + it } + rows.indices.map { base + it + 2000 },
            parsePackets(output.toByteArray()).map { it.micros })
    }

    @Test fun mergesDiskPagesAndTailsAcrossConnectionsWithJustOneFileHeader() = runBlocking {
        val a = HistoryEntry("a", 0, hasPackets = true)
        val b = HistoryEntry("b", 0, hasPackets = true)
        val left = CaptureParts(mapOf("pcap" to 2), payload(trace(base + 9 to 8))) { part, index ->
            assertEquals("pcap", part)
            when (index) {
                0 -> trace(base + 1 to 0, base + 4 to 2)
                1 -> trace(base + 5 to 3, base + 7 to 5)
                else -> error("Absent chunk")
            }
        }
        val right = CaptureParts(mapOf("pcap" to 1), payload(trace(base + 7 to 6, base + 8 to 7))) { _, _ ->
            trace(base + 2 to 1, base + 6 to 4)
        }
        val output = ByteArrayOutputStream()
        assertEquals(0, mergePacketFile(output, listOf(a, b)) { if (it == a) left else right })
        assertArrayEquals(trace(base + 1 to 0, base + 2 to 1, base + 4 to 2, base + 5 to 3,
            base + 6 to 4, base + 7 to 5, base + 7 to 6, base + 8 to 7, base + 9 to 8), output.toByteArray())
    }

    @Test fun reloadAfterLiveTailRollsToDiskPreservesTheFirstExportBoundary() = runBlocking {
        val rows = (0..130).map { HistoryEntry(it.toString(), 0, hasPackets = true) }
        val loads = IntArray(rows.size)
        val output = ByteArrayOutputStream()
        val skipped = mergePacketFile(output, rows) { row ->
            val n = row.id.toInt()
            val first = trace(base + n to n)
            if (++loads[n] == 1) {
                CaptureParts(mapOf("pcap" to 1), payload(trace(base + n + 1000 to n))) { _, _ -> first }
            } else {
                CaptureParts(mapOf("pcap" to 2), payload(trace(base + n + 3000 to n))) { _, index ->
                    if (index == 0) first else trace(base + n + 1000 to n, base + n + 2000 to n)
                }
            }
        }
        assertTrue(loads.any { it > 1 })
        assertEquals(0, skipped)
        assertEquals(rows.indices.map { base + it } + rows.indices.map { base + it + 1000 },
            parsePackets(output.toByteArray()).map { it.micros })
    }

    @Test fun largeExportReadsPagesInTurnAndFlagsMissingFinalData() = runBlocking {
        val pages = 10
        val records = 4_000
        val output = ByteArrayOutputStream()
        val source = CaptureParts(mapOf("pcap" to pages + 1), null) { _, page ->
            // The next page isn't needed until the preceding one has reached disk.
            assertEquals(24 + page * records * 64, output.size())
            if (page == pages) null
            else trace(*Array(records) { i -> base + page * records + i to 1 })
        }
        val row = HistoryEntry("large", 0, hasPackets = true)
        assertEquals(1, mergePacketFile(output, listOf(row)) { source })
        val packets = parsePackets(output.toByteArray())
        assertEquals(pages * records, packets.size)
        assertEquals(base + pages * records - 1, packets.last().micros)
    }
}
