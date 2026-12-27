package com.lunanet.app

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CaptureReaderTest {
    private val little = ByteOrder.LITTLE_ENDIAN
    private val big = ByteOrder.BIG_ENDIAN
    private val v4 = ByteBuffer.allocate(28).put(0x45).put(0).putShort(28).putInt(0).put(64).put(17)
        .putShort(0).putInt(0xc0000201.toInt()).putInt(0xc0000202.toInt()).putShort(7200).putShort(53)
        .putShort(8).putShort(0).array()
    private val v6 = ByteBuffer.allocate(40).put(0x60).putInt(0).put(0).put(59).put(64).array()

    private fun classic(link: Int, vararg frames: ByteArray, order: ByteOrder = little, nanos: Boolean = false): ByteArray {
        val header = if (nanos) 0xa1b23c4d else 0xa1b2c3d4
        val file = ByteBuffer.allocate(24 + frames.sumOf { 16 + it.size }).order(order)
        file.putInt(header.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(link)
        for (frame in frames) {
            file.putInt(2_200_000_000L.toInt()).putInt(if (nanos) 123_456_987 else 123_456)
            file.putInt(frame.size).putInt(frame.size).put(frame)
        }
        return file.array()
    }

    private fun block(type: Int, order: ByteOrder = little, body: ByteBuffer.() -> Unit): ByteArray {
        val data = ByteBuffer.allocate(512).order(order).putInt(type).putInt(0)
        data.body()
        while (data.position() % 4 != 0) data.put(0)
        val size = data.position() + 4
        return data.putInt(4, size).putInt(size).array().copyOf(size)
    }

    private fun section(order: ByteOrder = little, length: Long = -1) = block(0x0a0d0d0a, order) {
        putInt(0x1a2b3c4d).putShort(1).putShort(0).putLong(length)
    }

    private fun packet(id: Int, ticks: Long, data: ByteArray) = block(6) {
        putInt(id).putInt((ticks ushr 32).toInt()).putInt(ticks.toInt())
        putInt(data.size).putInt(data.size).put(data)
    }

    @Test fun ethernetVlansSkipNonIpAndStripPaddingAcrossShortReads() = runBlocking {
        val vlan = ByteBuffer.allocate(22).apply { position(12) }.putShort(0x88a8.toShort()).putShort(12)
            .putShort(0x8100.toShort()).putShort(1).putShort(0x0800).array()
        val arp = ByteArray(12) + byteArrayOf(8, 6) + v4
        val bytes = classic(1, arp, vlan + v4 + ByteArray(10), order = big, nanos = true)
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        val progress = mutableListOf<Long>()
        val packets = mutableListOf<CaptureFrame>()
        val stats = readCapture(input, progress::add, packets::add)
        assertEquals(CaptureReadStats("PCAP", 2, 1, 0, 1, bytes.size.toLong()), stats)
        assertEquals(stats.bytes, progress.last())
        assertEquals(2_200_000_000_123_456, packets.single().micros)
        assertArrayEquals(v4, packets.single().ip)
    }

    @Test fun classicRawCookedAndLoopbackCheckTheTransportTypeAndCompleteIpHeader() = runBlocking {
        for ((link, prefix, ip) in listOf(
            Triple(101, ByteArray(0), v4), Triple(228, ByteArray(0), v4), Triple(229, ByteArray(0), v6),
            Triple(113, ByteArray(14) + byteArrayOf(8, 0), v4),
            Triple(276, byteArrayOf(0x86.toByte(), 0xdd.toByte()) + ByteArray(18), v6),
            Triple(0, byteArrayOf(2, 0, 0, 0), v4), Triple(108, byteArrayOf(0, 0, 0, 30), v6),
        )) {
            val rows = mutableListOf<CaptureFrame>()
            val stats = readCapture(classic(link, prefix + ip, prefix + ip.copyOf(12)).inputStream(), accept = rows::add)
            assertEquals(1L, stats.skipped)
            assertArrayEquals(ip, rows.single().ip)
            assertEquals(2_200_000_000_123_456L, rows.single().micros)
        }
        for (file in listOf(classic(229, v4), classic(228, v6), classic(1, byteArrayOf(0)), classic(127, v4))) {
            assertEquals(1L, readCapture(file.inputStream()) { fail() }.skipped)
        }
    }

    @Test fun multipleSectionsKeepDistinctInterfacesAndTheirOwnTimestampUnits() = runBlocking {
        val first = block(1) { putShort(101).putShort(0).putInt(24) } +
            block(1) {
                putShort(101).putShort(0).putInt(0)
                putShort(2).putShort(3).putInt(0)
                putShort(9).putShort(1).put(0x8a.toByte()).put(0).putShort(0)
                putShort(14).putShort(8).putLong(-1).putInt(0)
            } +
            block(3) { putInt(v4.size).put(v4, 0, 24) } +
            block(0x999) { putInt(42) } +
            packet(1, 1536, v6)
        val second = block(1, big) {
            putShort(228).putShort(0).putInt(65_535)
            putShort(9).putShort(1).put(9).put(0).putShort(0)
        } + block(2, big) {
            putShort(0).putShort(-1).putInt(1).putInt(123).putInt(v4.size).putInt(v4.size).put(v4)
        }
        val file = section(length = first.size.toLong()) + first + section(big) + second
        val rows = mutableListOf<CaptureFrame>()
        val stats = readCapture(file.inputStream(), accept = rows::add)
        assertEquals(CaptureReadStats("PCAPNG", 3, 0, 1, 3, file.size.toLong()), stats)
        assertEquals(listOf(0, 1, 2), rows.map { it.interfaceId })
        assertEquals(listOf(null, 500_000L, 4_294_967L), rows.map { it.micros })
        assertArrayEquals(v4.copyOf(24), rows.first().ip)
        assertTrue(rows.first().truncated)
        assertArrayEquals(v6, rows[1].ip)
        assertArrayEquals(v4, rows[2].ip)
    }

    @Test fun outOfRangeTimesStayUnknownAndSnapLengthDoesNotPadMissingBytes() = runBlocking {
        val idb = block(1) { putShort(101).putShort(0).putInt(65_535) }
        val data = section() + idb + packet(0, -1L, v4) + packet(0, 0L, v4.copyOf(21))
        val rows = mutableListOf<CaptureFrame>()
        readCapture(data.inputStream(), accept = rows::add)
        assertNull(rows.first().micros)
        assertEquals(0L, rows.last().micros)
        assertTrue(rows.last().truncated)
        assertArrayEquals(v4.copyOf(21), rows.last().ip)
    }

    @Test fun invalidLengthsHeadersAndInterfacesFailBeforePresentingTheBadPacket() {
        val raw = classic(101, v4)
        val before = section() + block(1) { putShort(101).putShort(0).putInt(65_535) }
        val broken = packet(0, 1, v4).also { it[it.size - 1] = 1 }
        for (bytes in listOf(
            raw.copyOf(raw.size - 1), raw.copyOf(7), raw.copyOf().also { it[0] = 0 },
            raw.copyOf().also { ByteBuffer.wrap(it).order(little).putInt(32, -1) },
            before + broken, before + packet(1, 0, v4), before + section(big) + block(3, big) { putInt(0) },
            before + block(1) { putLong(0).putShort(9).putShort(5).putInt(0) },
            before + block(6) { putInt(0).putLong(0).putInt(-1).putInt(-1) },
            section(length = 24) + block(1) { putLong(0) },
        )) {
            assertThrows(CaptureReadException::class.java) {
                runBlocking { readCapture(bytes.inputStream()) { fail("Invalid frame emitted") } }
            }
        }
    }

    @Test fun cancellingDuringAnUnknownBlockStopsBeforeReadingTheRemainingFile() = runBlocking {
        val size = 1_048_576
        val metadata = ByteBuffer.allocate(size).order(little).putInt(0x999).putInt(size).putInt(size - 4, size)
        val input = (section() + metadata.array()).inputStream()
        val job = launch { readCapture(input, { cancel() }) { fail() } }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(input.available() > 0)
    }
}
