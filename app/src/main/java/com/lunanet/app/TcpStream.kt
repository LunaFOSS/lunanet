package com.lunanet.app

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.TreeMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val CaptureHit.end get() = offset + length
internal fun CaptureHit.intersects(row: TcpStreamRow) = row.packet.received == (part == "received") &&
    row.offset < end && row.offset + row.bytes.size > offset && row.bytes.isNotEmpty()

internal class TcpStreamRow(
    val packet: TcpPacket,
    val info: PacketInfo,
    val start: Int,
    val offset: Long,
    val bytes: ByteArray,
    val text: String,
    val missing: Long,
    val hasSyn: Boolean,
) {
    fun selection(match: CaptureHit?): IntRange {
        val all = start until start + bytes.size
        if (match?.intersects(this) != true) return all
        val from = maxOf(offset, match.offset) - offset
        val until = minOf(offset + bytes.size, match.end) - offset
        return start + from.toInt() until start + until.toInt()
    }
}

internal class TcpStreamPage(
    val index: Int,
    val firstMicros: Long,
    val rows: List<TcpStreamRow>,
    val skipped: Int,
    val omitted: Long,
    val missingStart: Boolean,
    val reordered: Boolean,
    val unavailable: Boolean = false,
    val lastPacket: Long = 0,
)

private const val LOOKAHEAD = 4
private const val ROW_BYTES = 256

// Store only the next sequence number, stream offset and an incomplete UTF-8
// character per sender between pages. Packet references stay on the open page.
private class Position(val sequence: Long, val offset: Long, val syn: Boolean, val carry: ByteArray)
private class Cursor(val count: Long = 0, val firstMicros: Long = 0, val sent: Position? = null, val received: Position? = null)

private class Piece(val ref: TcpPacket, val info: PacketInfo, val start: Int, val end: Long)

private class Direction(private val previous: Position?) {
    private val parts = TreeMap<Long, Piece>()
    private var sequence = previous?.sequence
    private var syn = previous?.syn ?: false
    private var first = 0L
    private var end = 0L
    private var covered = 0L
    private var fin: Piece? = null
    var omitted = 0L
        private set
    val hasGap get() = end - first > covered

    fun add(p: PacketInfo, ref: TcpPacket, ahead: Boolean) {
        val size = requireNotNull(p.dataBytes)
        val opens = p.flags and 2 != 0
        val closes = p.flags and 1 != 0
        if (p.flags and 4 != 0 || size == 0 && !opens && !closes) return
        val data = requireNotNull(p.sequence) + if (opens) 1 else 0
        if (sequence == null) {
            if (ahead || !opens && size == 0) return
            sequence = data
            syn = opens
        }
        // Signed distance from this page's origin unwraps the 32-bit TCP sequence.
        val at = (data - requireNotNull(sequence)).toInt().toLong()
        if (!ahead) {
            omitted += size
            if (previous == null && !syn) first = minOf(first, at)
            if (closes && at + size >= end) fin = Piece(ref, p, p.dataEnd, at + size)
            end = maxOf(end, at + size)
        }

        // Retain the first captured copy of each byte, including when a later
        // segment fills several holes. Lookahead can fill holes but never
        // extend this page or pull unrelated future traffic into the view.
        var from = maxOf(first, at)
        val until = minOf(end, at + size)
        if (from >= until) return
        from = maxOf(from, parts.floorEntry(from)?.value?.end ?: from)
        while (from < until) {
            val next = parts.ceilingEntry(from)
            val stop = minOf(until, next?.key ?: until)
            if (stop > from) {
                parts[from] = Piece(ref, p, requireNotNull(p.dataStart) + (from - at).toInt(), stop)
                covered += stop - from
                if (!ahead) omitted -= stop - from
            }
            from = next?.value?.end ?: stop
        }
    }

    suspend fun append(rows: MutableList<TcpStreamRow>): Position? {
        val origin = sequence ?: return null
        val base = previous?.offset ?: 0L
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
        val context = currentCoroutineContext()
        var carry = previous?.carry ?: ByteArray(0)
        var cursor = first
        for ((at, piece) in parts) {
            var position = at
            if (position != cursor) carry = ByteArray(0)
            while (position < piece.end) {
                if (rows.size % 128 == 0) context.ensureActive()
                val count = minOf(piece.end - position, ROW_BYTES.toLong()).toInt()
                val start = piece.start + (position - at).toInt()
                val data = ByteArray(count).also { piece.info.bytes(start, start + count).get(it) }
                // A character can straddle packets or pages. Show it once,
                // where it ends. Never join across a sequence gap.
                val input = ByteBuffer.wrap(if (carry.isEmpty()) data else carry + data)
                val chars = CharBuffer.allocate(input.remaining())
                decoder.reset().decode(input, chars, false)
                carry = ByteArray(input.remaining()).also { input.get(it) }
                chars.flip()
                val text = buildString {
                    for (c in chars) append(when {
                        c == '\t' || c == '\r' || c == '\n' -> c
                        c.isISOControl() || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' -> '·'
                        else -> c
                    })
                }
                rows += TcpStreamRow(piece.ref, piece.info, start, base + position - first, data, text, position - cursor, syn)
                position += count
                cursor = position
            }
        }
        // FIN consumes a sequence number but carries no extra application byte.
        fin?.let {
            if (cursor < it.end) {
                rows += TcpStreamRow(it.ref, it.info, it.start, base + it.end - first, ByteArray(0), "", it.end - cursor, syn)
                carry = ByteArray(0)
            }
        }
        return Position(origin + end, base + end - first, syn, carry)
    }
}

internal class TcpStreamReader(private val source: CaptureParts, private val ip: String) {
    private val cursors = LinkedHashMap<Int, Cursor>()
    private val lock = Mutex()
    private var peer: ByteArray? = null
    private val count = source.count("pcap")

    private suspend fun load(index: Int, before: Cursor): TcpStreamPage {
        val sent = Direction(before.sent)
        val received = Direction(before.received)
        var firstMicros = before.firstMicros
        var packets = before.count
        var through = packets
        var skipped = 0
        val context = currentCoroutineContext()
        for (page in index until minOf(count, index + LOOKAHEAD + 1)) {
            context.ensureActive()
            val ahead = page > index
            if (ahead && !sent.hasGap && !received.hasGap) break
            val bytes = source.read("pcap", page) ?: ByteArray(0)
            val slices = parsePackets(bytes)
            if (slices.isEmpty()) {
                if (ahead) break
                return TcpStreamPage(index, firstMicros, emptyList(), 0, 0, false, false, unavailable = true)
            }
            if (packets == 0L) firstMicros = slices.first().micros
            for ((i, slice) in slices.withIndex()) {
                if (i % 128 == 0) context.ensureActive()
                val p = PacketInfo(bytes, slice, ip, source.filePeerPort)
                val address = peer ?: p.peerAddress()?.also { peer = it }
                val incoming = address?.let(p::receivedFrom)
                val number = ++packets
                if (!p.tcp || p.more || incoming == null) {
                    if (!ahead) skipped++
                    continue
                }
                val sender = if (incoming) received else sent
                sender.add(p, TcpPacket(page, i, number, slice.micros, incoming), ahead)
            }
            if (!ahead) through = packets
        }
        val outgoing = mutableListOf<TcpStreamRow>()
        val incoming = mutableListOf<TcpStreamRow>()
        val next = Cursor(through, firstMicros, sent.append(outgoing), received.append(incoming))
        cursors.remove(index + 1)
        cursors[index + 1] = next
        if (cursors.size > 32) cursors.remove(cursors.keys.first())

        // The recorder serializes timestamps across directions. Merge by
        // packet number, preserving sequence order within each sender.
        val rows = ArrayList<TcpStreamRow>(outgoing.size + incoming.size)
        var i = 0
        var j = 0
        var reordered = false
        while (i < outgoing.size || j < incoming.size) {
            val row = if (j == incoming.size || i < outgoing.size && outgoing[i].packet.number < incoming[j].packet.number)
                outgoing[i++] else incoming[j++]
            if (row.packet.page != index || row.packet.number < (rows.lastOrNull()?.packet?.number ?: 0)) reordered = true
            rows.add(row)
        }
        return TcpStreamPage(index, firstMicros, rows, skipped, sent.omitted + received.omitted,
            rows.any { !it.hasSyn }, reordered, lastPacket = through)
    }

    suspend fun page(index: Int, progress: (Int) -> Unit = {}): TcpStreamPage = lock.withLock {
        var current = cursors.keys.filter { it <= index }.maxOrNull() ?: 0
        while (current < index) {
            val result = load(current, cursors[current] ?: Cursor())
            if (result.unavailable) return@withLock result
            progress(++current)
        }
        load(index, cursors[index] ?: Cursor())
    }

    // Application data and app-side packets have independent capture limits.
    // Relate an application hit to packet offsets only when its direction has
    // an opening SYN and all matched bytes agree, even across page boundaries.
    suspend fun locate(packet: Long?, match: CaptureHit?, progress: (Int) -> Unit = {}): TcpStreamPage? {
        val expected = match?.let { source.matchBytes(it) ?: return null }
        var first: TcpStreamPage? = null
        var checked = 0
        for (index in 0 until count) {
            val page = page(index)
            if (page.unavailable) return null
            progress(index + 1)
            for (row in page.rows) {
                if (row.packet.number == packet) return page
                if (match == null || expected == null || row.packet.received != (match.part == "received")) continue
                if ((!row.hasSyn && source.filePeerPort == null) || row.offset > match.offset + checked) return null
                if (!match.intersects(row)) continue
                if (first == null) first = page
                val start = maxOf(match.offset, row.offset)
                if (start != match.offset + checked) return null
                val end = minOf(match.end, row.offset + row.bytes.size)
                for (i in start until end) {
                    if (row.bytes[(i - row.offset).toInt()] != expected.bytes[expected.range.first + checked++]) return null
                }
                if (checked == match.length) return first
            }
            if (packet != null && page.lastPacket >= packet) return null
        }
        return null
    }
}
