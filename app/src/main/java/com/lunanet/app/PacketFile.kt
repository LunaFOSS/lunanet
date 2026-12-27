package com.lunanet.app

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONException

internal data class PacketSlice(val micros: Long, val offset: Int, val size: Int)

private const val RECORD_HEADER = 16
private const val RAW_IP = 101
private const val SNAP_LENGTH = 65535

// The Go recorder writes classic little-endian PCAP 2.4 with microsecond timestamps.
internal val pcapHeader = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
    .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0)
    .putInt(SNAP_LENGTH).putInt(RAW_IP).array()

// Validate the entire stored trace before offering any packet offsets. Each record
// from this recorder contains a whole app-side IP packet, including its IP header.
internal fun parsePackets(bytes: ByteArray): List<PacketSlice> {
    if (bytes.size < pcapHeader.size || pcapHeader.indices.any { pcapHeader[it] != bytes[it] }) return emptyList()
    val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    input.position(pcapHeader.size)
    val packets = mutableListOf<PacketSlice>()
    while (input.hasRemaining()) {
        if (input.remaining() < RECORD_HEADER) return emptyList()
        val seconds = input.int.toLong() and 0xffffffffL
        val micros = input.int
        val size = input.int
        val original = input.int
        if (micros !in 0..999999 || size !in 1..SNAP_LENGTH || original != size || size > input.remaining()) {
            return emptyList()
        }
        val offset = input.position()
        val minimum = when ((bytes[offset].toInt() and 255) ushr 4) {
            4 -> 20
            6 -> 40
            else -> return emptyList()
        }
        if (size < minimum) return emptyList()
        packets += PacketSlice(seconds * 1_000_000 + micros, offset, size)
        input.position(offset + size)
    }
    return packets
}

private fun HistoryEntry.firstPacketMicros(): Long {
    // Millisecond precision gives a lower bound. An event can start after
    // the first SYN arrives, so the event timestamp isn't a safe substitute.
    if (details.isBlank()) return 0
    val millis = try { Doc(details).optLong("firstPacketMs") } catch (_: JSONException) { 0L }
    return millis.coerceIn(0L, 0xffffffffL * 1000 + 999) * 1000
}

private class PacketCursor(val index: Int, var micros: Long) {
    var page = 0
    var pageCount = 0
    var tailSize = 0
    var next = 0

    suspend fun read(source: CaptureParts): ByteArray? {
        // A live tail retains its index when it moves to disk. Keep the
        // original endpoint even if we reload it after the event grows.
        if (pageCount == 0) {
            pageCount = source.count("pcap")
            tailSize = source.tailSize("pcap")
        }
        if (page >= pageCount) return null
        val bytes = source.read("pcap", page) ?: return null
        if (page != pageCount - 1 || tailSize == 0 || bytes.size == tailSize) return bytes
        return if (bytes.size >= tailSize) bytes.copyOf(tailSize) else null
    }
}

private class PacketBatch(val bytes: ByteArray, val packets: List<PacketSlice>) {
    // Budget the packet index too. Small packets can have as many bytes in
    // object headers and offsets as in the original datagram.
    val weight = bytes.size + packets.size * 48
}

private class PacketCache {
    private val recent = LinkedHashMap<Int, PacketBatch>(16, 0.75f, true)
    private var weight = 0
    // Reuse a snapshot for sequential reads without pinning an in-memory
    // tail for every event waiting in the queue.
    private var sourceIndex = -1
    private var source: CaptureParts? = null

    fun remove(index: Int) {
        weight -= recent.remove(index)?.weight ?: 0
    }

    suspend fun get(cursor: PacketCursor, row: HistoryEntry, load: suspend (HistoryEntry) -> CaptureParts?): PacketBatch? {
        recent[cursor.index]?.let { return it }
        if (cursor.index != sourceIndex) {
            source = load(row)
            sourceIndex = cursor.index
        }
        val bytes = cursor.read(source ?: return null) ?: return null
        val packets = parsePackets(bytes).sortedBy { it.micros }
        if (cursor.next >= packets.size) return null
        val batch = PacketBatch(bytes, packets)
        while (recent.isNotEmpty() && (recent.size >= 128 || weight + batch.weight > 4 * 1024 * 1024)) {
            remove(recent.keys.first())
        }
        recent[cursor.index] = batch
        weight += batch.weight
        return batch
    }
}

// Merge the selected events in timestamp order. Each queued cursor holds only
// a row index and position. Packet bytes are decoded as their time approaches.
// The caller owns the output stream. A failed write must reach the caller.
internal suspend fun mergePacketFile(
    out: OutputStream,
    rows: List<HistoryEntry>,
    load: suspend (HistoryEntry) -> CaptureParts?,
): Int {
    val pending = PriorityQueue(compareBy<PacketCursor> { it.micros }.thenBy { it.index })
    rows.forEachIndexed { index, row ->
        if (row.hasPackets) pending.add(PacketCursor(index, row.firstPacketMicros()))
    }
    val cache = PacketCache()
    var skipped = 0
    out.write(pcapHeader)
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val cursor = pending.remove()
        val batch = cache.get(cursor, rows[cursor.index], load)
        if (batch == null) {
            skipped++
            continue
        }
        val packet = batch.packets[cursor.next]
        if (cursor.micros != packet.micros) {
            // Replace the initial lower bound with the exact timestamp.
            cursor.micros = packet.micros
            pending.add(cursor)
            continue
        }
        out.write(batch.bytes, packet.offset - RECORD_HEADER, packet.size + RECORD_HEADER)
        cursor.next++
        if (cursor.next == batch.packets.size) {
            cache.remove(cursor.index)
            // The previous timestamp is the lower bound for the first
            // record in the next chunk.
            if (++cursor.page < cursor.pageCount) {
                cursor.next = 0
                pending.add(cursor)
            }
        } else {
            cursor.micros = batch.packets[cursor.next].micros
            pending.add(cursor)
        }
    }
    return skipped
}
