package com.lunanet.app

import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class CaptureReadException(message: String) : Exception(message)

internal class CaptureFrame(val micros: Long?, val ip: ByteArray, val interfaceId: Int, val truncated: Boolean)

internal data class CaptureReadStats(
    val format: String, val frames: Long, val skipped: Long, val truncated: Long, val interfaces: Int, val bytes: Long,
)

internal suspend fun readCapture(
    input: InputStream, progress: (Long) -> Unit = {}, accept: (CaptureFrame) -> Unit,
): CaptureReadStats = CaptureReader(input.buffered(64 * 1024), currentCoroutineContext(), progress, accept).read()

private const val PCAP = 0xa1b2c3d4L
private const val PCAP_NANOS = 0xa1b23c4dL
private const val SECTION = 0x0a0d0d0aL
private const val MAX_IP = 65_535
private const val LAST_MICRO = 0xffffffffL * 1_000_000 + 999_999
private const val MILLION = 1_000_000L
private val microsPerSecond = BigInteger.valueOf(MILLION)
private val nanosPerSecond = BigInteger.valueOf(1_000_000_000L)

private fun padded(size: Long) = (size + 3) and -4L

private fun malformed(): Nothing = throw CaptureReadException("The capture has an invalid header or record length.")

private class CaptureInterface(val id: Int, val link: Int, val snap: Long) {
    var units: BigInteger = microsPerSecond
    var offset: Long = 0

    // PCAPNG uses two unsigned words in high/low order, even in little-endian sections.
    // Preserve subsecond precision and apply the signed offset before checking PCAP's range.
    fun micros(high: Long, low: Long): Long? {
        if (offset == 0L && (units == microsPerSecond || units == nanosPerSecond)) {
            val ticks = (high shl 32) or low
            if (ticks < 0) return null
            val time = if (units == microsPerSecond) ticks else ticks / 1000
            return time.takeIf { it <= LAST_MICRO }
        }
        val ticks = BigInteger.valueOf(high).shiftLeft(32).add(BigInteger.valueOf(low))
        val time = ticks.multiply(microsPerSecond).divide(units)
            .add(BigInteger.valueOf(offset).multiply(microsPerSecond))
        return if (time.signum() >= 0 && time <= BigInteger.valueOf(LAST_MICRO)) time.toLong() else null
    }
}

private class CaptureReader(
    private val input: InputStream,
    private val context: CoroutineContext,
    private val progress: (Long) -> Unit,
    private val accept: (CaptureFrame) -> Unit,
) {
    // Even a multi-gigabyte unknown block only occupies this fixed buffer.
    private val bytes = ByteArray(MAX_IP + 256)
    private val header = ByteBuffer.wrap(bytes)
    private val section = ArrayList<CaptureInterface>()
    private var position = 0L
    private var reported = 0L
    private var frames = 0L
    private var skipped = 0L
    private var truncated = 0L
    private var interfaces = 0

    private fun u16(at: Int) = header.getShort(at).toInt() and 65535
    private fun u32(at: Int) = header.getInt(at).toLong() and 0xffffffffL

    private fun fill(size: Int, allowEnd: Boolean = false): Boolean {
        var offset = 0
        while (offset < size) {
            context.ensureActive()
            val n = try {
                input.read(bytes, offset, size - offset)
            } catch (_: IOException) {
                context.ensureActive()
                throw CaptureReadException("Couldn’t read the capture. Check file access and try again.")
            }
            if (n < 0 && allowEnd && offset == 0) return false
            if (n <= 0) throw CaptureReadException("The file ends partway through a capture record.")
            offset += n
            position += n
            if (position - reported >= 262_144) {
                reported = position
                progress(position)
            }
        }
        return true
    }

    private fun discard(length: Long) {
        var left = length
        while (left > 0) {
            val n = minOf(left, bytes.size.toLong()).toInt()
            fill(n)
            left -= n
        }
    }

    fun read(): CaptureReadStats {
        fill(4)
        val magic = u32(0)
        val format = if (magic == SECTION) {
            pcapng()
            "PCAPNG"
        } else {
            if (magic != PCAP && magic != PCAP_NANOS) header.order(ByteOrder.LITTLE_ENDIAN)
            val signature = u32(0)
            if (signature != PCAP && signature != PCAP_NANOS) {
                throw CaptureReadException("Choose a PCAP or PCAPNG file.")
            }
            classic(signature == PCAP_NANOS)
            "PCAP"
        }
        if (reported != position) progress(position)
        return CaptureReadStats(format, frames, skipped, truncated, interfaces, position)
    }

    private fun classic(nanos: Boolean) {
        fill(20)
        if (u16(0) != 2 || u16(2) != 4) throw CaptureReadException("This PCAP version isn’t supported.")
        val source = CaptureInterface(interfaces++, u32(16).toInt() and 65535, u32(12))
        if (source.snap == 0L) malformed()
        while (fill(16, allowEnd = true)) {
            val fraction = u32(4) / if (nanos) 1000 else 1
            if (fraction >= MILLION) malformed()
            val micros = u32(0) * MILLION + fraction
            frame(source, micros, u32(8), u32(12))?.let(accept)
        }
    }

    private fun pcapng() {
        var sectionEnd: Long? = null
        do {
            val type = u32(0)
            val start = position - 4
            if (type == SECTION) {
                if (sectionEnd != null && sectionEnd != start) malformed()
                sectionEnd = sectionHeader(start)
                continue
            }
            fill(4)
            val length = u32(0)
            if (length < 12 || length % 4 != 0L || sectionEnd != null && start + length > sectionEnd) malformed()
            val size = length - 12
            val packet = when (type) {
                2L, 6L -> packetBlock(size, legacy = type == 2L)
                3L -> simplePacket(size)
                else -> {
                    if (type == 1L) interfaceBlock(size) else discard(size)
                    null
                }
            }
            trailer(length)
            if (packet != null) accept(packet)
        } while (fill(4, allowEnd = true))
        if (sectionEnd != null && position != sectionEnd) malformed()
    }

    private fun trailer(length: Long) {
        fill(4)
        if (u32(0) != length) malformed()
    }

    private fun sectionHeader(start: Long): Long? {
        fill(8)
        header.order(ByteOrder.BIG_ENDIAN)
        when (u32(4)) {
            0x1a2b3c4dL -> Unit
            0x4d3c2b1aL -> header.order(ByteOrder.LITTLE_ENDIAN)
            else -> malformed()
        }
        val length = u32(0)
        if (length < 28 || length % 4 != 0L) malformed()
        fill(12)
        if (u16(0) != 1 || u16(2) != 0 && u16(2) != 2) {
            throw CaptureReadException("This PCAPNG version isn’t supported.")
        }
        val following = header.getLong(4)
        val end = start + length
        if (following != -1L && (following < 0 || following % 4 != 0L || following > Long.MAX_VALUE - end)) malformed()
        discard(length - 28)
        trailer(length)
        section.clear()
        return if (following == -1L) null else end + following
    }

    private fun interfaceBlock(size: Long) {
        if (size < 8) malformed()
        if (section.size >= 4096 || interfaces == Int.MAX_VALUE) {
            throw CaptureReadException("Too many capture interfaces in one section.")
        }
        fill(8)
        val source = CaptureInterface(interfaces++, u16(0), u32(4))
        section.add(source)
        var left = size - 8
        while (left > 0) {
            fill(4)
            val code = u16(0)
            val length = u16(2)
            val aligned = padded(length.toLong())
            left -= 4 + aligned
            if (left < 0) malformed()
            when (code) {
                0 -> {
                    if (length != 0) malformed()
                    discard(left)
                    return
                }
                9 -> {
                    if (length != 1) malformed()
                    fill(4)
                    val base = if (bytes[0] < 0) 2L else 10L
                    source.units = BigInteger.valueOf(base).pow(bytes[0].toInt() and 127)
                }
                14 -> {
                    if (length != 8) malformed()
                    fill(8)
                    source.offset = header.getLong(0)
                }
                else -> discard(aligned)
            }
        }
    }

    private fun packetBlock(size: Long, legacy: Boolean): CaptureFrame? {
        if (size < 20) malformed()
        fill(20)
        val source = section.getOrNull(if (legacy) u16(0) else header.getInt(0)) ?: malformed()
        val captured = u32(12)
        if (padded(captured) > size - 20) malformed()
        val frame = frame(source, source.micros(u32(4), u32(8)), captured, u32(16))
        discard(size - 20 - captured)
        return frame
    }

    private fun simplePacket(size: Long): CaptureFrame? {
        val source = section.firstOrNull() ?: malformed()
        if (size < 4) malformed()
        fill(4)
        val original = u32(0)
        val captured = if (source.snap == 0L) original else minOf(original, source.snap)
        if (padded(captured) != size - 4) malformed()
        val frame = frame(source, null, captured, original)
        discard(size - 4 - captured)
        return frame
    }

    private fun frame(source: CaptureInterface, micros: Long?, captured: Long, original: Long): CaptureFrame? {
        if (captured > original || source.snap > 0 && captured > source.snap) malformed()
        frames++
        val frame = if (captured > bytes.size) {
            discard(captured)
            null
        } else {
            fill(captured.toInt())
            bytes.ipFrame(source, micros, captured.toInt(), captured < original)
        }
        if (frame == null) skipped++ else if (frame.truncated) truncated++
        return frame
    }
}

private fun ByteArray.ipFrame(source: CaptureInterface, micros: Long?, size: Int, clipped: Boolean): CaptureFrame? {
    fun octet(at: Int) = this[at].toInt() and 255
    fun networkShort(at: Int) = (octet(at) shl 8) or octet(at + 1)
    var offset = when (source.link) {
        101, 228, 229 -> 0 // Raw IP, IPv4, IPv6
        0, 108 -> 4 // BSD NULL, LOOP
        1 -> 14 // Ethernet
        113 -> 16 // Linux cooked
        276 -> 20 // Linux cooked v2
        else -> return null
    }
    if (offset + 20 > size) return null
    val expected = when (source.link) {
        101 -> octet(0) ushr 4
        228 -> 4
        229 -> 6
        0, 108 -> {
            val family = networkShort(0) shl 16 or networkShort(2)
            val value = if (source.link == 0 && family and 0xffffff == 0) Integer.reverseBytes(family) else family
            when (value) {
                2 -> 4
                10, 24, 28, 30 -> 6
                else -> return null
            }
        }
        else -> {
            var type = networkShort(if (source.link == 276) 0 else offset - 2)
            while (type == 0x8100 || type == 0x88a8 || type == 0x9100) {
                if (offset + 4 + 20 > size) return null
                type = networkShort(offset + 2)
                offset += 4
            }
            when (type) {
                0x0800 -> 4
                0x86dd -> 6
                else -> return null
            }
        }
    }
    if (octet(offset) ushr 4 != expected) return null
    val available = size - offset
    val length = when (expected) {
        4 -> {
            val header = (octet(offset) and 15) * 4
            val total = networkShort(offset + 2)
            if (header !in 20..available || total < header) return null
            total
        }
        6 -> {
            if (available < 40) return null
            40 + networkShort(offset + 4)
        }
        else -> return null
    }
    val end = minOf(length, available, MAX_IP)
    return CaptureFrame(micros, copyOfRange(offset, offset + end), source.id, clipped || end < length)
}
