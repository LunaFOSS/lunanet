package com.lunanet.app

import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class CaptureSearchMode(val title: String) { TEXT("Text"), HEX("Hex"), REGEX("Regex") }

internal data class CaptureHit(val record: Int, val part: String, val offset: Long, val length: Int)
internal class CaptureResults(
    val hits: List<CaptureHit> = emptyList(),
    val next: CaptureHit? = null,
    val unavailable: Int = 0,
    val partial: Int = 0,
    val clipped: Boolean = false,
    val error: String? = null,
)

internal class MatchBytes(val bytes: ByteArray, val base: Long, val range: IntRange)

private const val PAGE_HITS = 100
internal const val MAX_MATCH = 8 * 1024
private const val REGEX_WINDOW = 32 * 1024
private const val RUNE_BYTES = 4

// A final inline block can be larger than a regular storage chunk. Keep
// adjacent pages for overlapping reads without decrypting them repeatedly.
private class PayloadReader(private val source: CaptureParts, private val part: String) {
    val size = source.streamSize(part)
    private val last = source.count(part) - 1
    private val pages = linkedMapOf<Int, ByteArray>()

    suspend fun read(start: Long, limit: Int): ByteArray? {
        if (start !in 0 until size) return null
        val bytes = ByteArray(minOf(size - start, limit.toLong()).toInt())
        var used = 0
        while (used < bytes.size) {
            currentCoroutineContext().ensureActive()
            val position = start + used
            val index = minOf(last, (position / STREAM_CHUNK_BYTES).toInt())
            val base = index.toLong() * STREAM_CHUNK_BYTES
            val page = pages[index] ?: source.read(part, index)?.also {
                val expected = if (index == last) size - base else STREAM_CHUNK_BYTES.toLong()
                if (it.size.toLong() != expected) return null
                if (pages.size >= 2) pages.remove(pages.keys.first())
                pages[index] = it
            } ?: return null
            val from = (position - base).toInt()
            val count = minOf(bytes.size - used, page.size - from)
            page.copyInto(bytes, used, from, from + count)
            used += count
        }
        return bytes
    }
}

internal suspend fun CaptureParts.matchBytes(hit: CaptureHit): MatchBytes? {
    val reader = PayloadReader(this, hit.part)
    if (hit.length !in 1..MAX_MATCH || hit.offset !in 0..reader.size - hit.length) return null
    val base = (hit.offset - 4096).coerceAtLeast(0)
    val first = (hit.offset - base).toInt()
    val bytes = reader.read(base, first + hit.length + 4096) ?: run {
        val exact = reader.read(hit.offset, hit.length) ?: return null
        return MatchBytes(exact, hit.offset, exact.indices)
    }
    return MatchBytes(bytes, base, first until first + hit.length)
}

private class CaptureScan(val literal: ByteArray?, val regex: String?) {
    val hits = mutableListOf<CaptureHit>()
    var clipped = false
    var processed = 0L

    suspend fun direction(
        source: CaptureParts, record: Int, part: String, start: Long, progress: () -> Unit,
    ): Boolean {
        val reader = PayloadReader(source, part)
        var offset = start
        while (offset < reader.size && hits.size <= PAGE_HITS) {
            currentCoroutineContext().ensureActive()
            val next = if (literal != null) {
                // Look back just short of a full match, so a lost next page
                // cannot hide matches in the bytes we can still read.
                val base = maxOf(start, offset - literal.size + 1)
                val end = minOf(reader.size, (offset / STREAM_CHUNK_BYTES + 1) * STREAM_CHUNK_BYTES)
                val bytes = reader.read(base, (end - base).toInt()) ?: return false
                val found = bytes.findBytes(literal)
                var previous = -1
                repeat(minOf(found.count, PAGE_HITS + 1 - hits.size)) {
                    previous = requireNotNull(found.next(previous, true)).first
                    hits += CaptureHit(record, part, base + previous, literal.size)
                }
                end
            } else {
                val prefix = minOf(RUNE_BYTES.toLong(), offset).toInt()
                val base = offset - prefix
                val bytes = reader.read(base, prefix + REGEX_WINDOW + MAX_MATCH + RUNE_BYTES) ?: return false
                val reply = Native.request("captureRegex", doc("id" to regex, "start" to prefix,
                    "block" to Base64.getEncoder().encodeToString(bytes), "last" to (base + bytes.size == reader.size)))
                val ranges = reply.optJSONArray("hits")
                if (ranges != null) for (i in 0 until ranges.length()) {
                    val pair = ranges.getJSONArray(i)
                    val first = pair.getInt(0)
                    hits += CaptureHit(record, part, base + first, pair.getInt(1) - first)
                    if (hits.size > PAGE_HITS) break
                }
                clipped = clipped || reply.optBoolean("clipped")
                base + reply.getInt("next")
            }
            processed += next - offset
            offset = next
            progress()
        }
        return true
    }
}

// A page retains offsets only. The extra hit marks where the next page
// begins, so a full final page never leads to an empty one.
internal suspend fun searchCaptures(
    rows: List<HistoryEntry>, mode: CaptureSearchMode, query: String, from: CaptureHit? = null,
    progress: (record: Int, bytes: Long, hits: List<CaptureHit>) -> Unit = { _, _, _ -> },
    load: suspend (HistoryEntry) -> CaptureParts?,
): CaptureResults = withContext(Dispatchers.Default) {
    val literal = if (mode == CaptureSearchMode.REGEX) null else {
        bytePattern(query, mode == CaptureSearchMode.HEX)
            ?: return@withContext CaptureResults(error = if (mode == CaptureSearchMode.HEX) "Enter complete hex pairs." else "Enter text.")
    }
    if (literal != null && literal.size > MAX_MATCH) return@withContext CaptureResults(error = "Enter up to 8 KiB of data.")
    if (literal == null && query.encodeToByteArray().size > 512)
        return@withContext CaptureResults(error = "Enter a regular expression up to 512 UTF-8 bytes.")
    val regex = if (literal == null) try {
        Native.request("beginCaptureRegex", doc("text" to query)).id
    } catch (_: InvalidSettings) {
        return@withContext CaptureResults(error = "Invalid or overly complex regular expression.")
    } else null
    try {
        val scan = CaptureScan(literal, regex)
        var unavailable = 0
        var partial = 0
        var lastUpdate = 0L
        for (i in (from?.record ?: 0) until rows.size) {
            ensureActive()
            val row = rows[i]
            fun report() {
                val now = System.nanoTime()
                if (lastUpdate == 0L || now - lastUpdate >= 100_000_000L) {
                    progress(i, scan.processed, scan.hits.take(PAGE_HITS))
                    lastUpdate = now
                }
            }
            report()
            val source = load(row)
            if (source == null || source.streamSize("sent") + source.streamSize("received") == 0L) {
                unavailable++
                continue
            }
            if (source.streamSize("sent") < row.up || source.streamSize("received") < row.down) partial++
            var readable = true
            val resume = from?.takeIf { it.record == i }
            for (part in listOf("sent", "received")) {
                if (resume?.part == "received" && part == "sent") continue
                val offset = resume?.takeIf { it.part == part }?.offset ?: 0L
                if (!scan.direction(source, i, part, offset, ::report)) readable = false
                if (scan.hits.size > PAGE_HITS) break
            }
            if (!readable) unavailable++
            if (scan.hits.size > PAGE_HITS) break
        }
        CaptureResults(scan.hits.take(PAGE_HITS), scan.hits.getOrNull(PAGE_HITS), unavailable, partial, scan.clipped)
    } catch (_: InvalidSettings) {
        CaptureResults(error = "Couldn’t finish the search. Try again.")
    } finally {
        if (regex != null) Native.request("closeCaptureRegex", doc("id" to regex))
    }
}
