package com.lunanet.app

import java.nio.ByteBuffer
import java.nio.CharBuffer

private const val PREVIEW_LIMIT = MAX_INLINE_CAPTURE_KIB * 1024

internal class BytePage(val bytes: ByteArray, val preview: BytePreview)

internal suspend fun CaptureParts.bytePage(part: String, index: Int, protocol: String, partial: Boolean): BytePage? {
    val bytes = read(part, index) ?: return null
    // If UTF-8 straddles the boundary, show the character on the page where
    // it ends. Hex always shows the exact bytes at their original offsets.
    fun continuation(byte: Byte) = byte.toInt() and 0xc0 == 0x80
    val text = if (index > 0 && bytes.isNotEmpty() && continuation(bytes[0])) {
        val previous = read(part, index - 1)
        if (previous == null || previous.isEmpty()) bytes else {
            var first = previous.lastIndex
            while (first > 0 && first > previous.size - 3 && continuation(previous[first])) first--
            previous.copyOfRange(first, previous.size) + bytes
        }
    } else bytes
    return BytePage(bytes, previewBytes(text, if (index == 0) protocol else "", partial))
}

// Keep the default object toString. Captured text must stay out of logs.
internal class BytePreview(
    val title: String,
    val note: String = "",
    val startLine: String? = null,
    val headers: String? = null,
    val text: String? = null,
)

private val requestLine = Regex("""[A-Z-]+ \S+ HTTP/1\.[01]""")

internal fun previewBytes(bytes: ByteArray, protocol: String, partial: Boolean = bytes.size > PREVIEW_LIMIT): BytePreview {
    val size = bytes.size.coerceAtMost(PREVIEW_LIMIT)
    if (size == 0) return BytePreview("No data")
    if (protocol.equals("tcp", ignoreCase = true)) {
        if (bytes.isTlsRecord()) return BytePreview("Likely TLS")

        // One character per byte keeps HTTP offsets exact, even for a non-ASCII URL.
        val wire = String(bytes, 0, size, Charsets.ISO_8859_1)
        val lineEnd = wire.indexOf("\r\n")
        if (lineEnd > 0) {
            val line = bytes.readable(0, lineEnd)
            if (line != null && (requestLine.matches(line) || httpStatus.matches(line))) {
                return previewHttp(bytes, wire, line, lineEnd, partial)
            }
        }
    }
    val text = bytes.readable(0, size, partial)
    return if (text != null) BytePreview("Text", text = text)
    else BytePreview("Binary data")
}

// Only interpret the first HTTP message. A connection can carry several requests and replies.
private fun previewHttp(bytes: ByteArray, wire: String, line: String, lineEnd: Int, partial: Boolean): BytePreview {
    val response = line.startsWith("HTTP/")
    val title = if (response) "HTTP response" else "HTTP request"
    val end = wire.indexOf("\r\n\r\n")
    if (end < 0) return BytePreview(title, "Incomplete headers", line)
    val headers = if (end > lineEnd) bytes.readable(lineEnd + 2, end) else null
    fun message(note: String) = BytePreview(title, note, line, headers)
    if (end > lineEnd && headers == null) return message("Unreadable headers")
    val fields = headers.orEmpty().lineSequence().mapNotNull {
        val name = it.substringBefore(':').trim().lowercase()
        when (name) {
            "content-encoding", "transfer-encoding", "content-length" -> name to it.substringAfter(':').trim()
            else -> null
        }
    }.groupBy({ it.first }, { it.second })
    if (response && line.substring(9, 12).toInt().let { it in 100..199 || it == 204 || it == 304 }) {
        return message("No body")
    }
    val transfer = fields["transfer-encoding"]
    if ("content-encoding" in fields || (transfer != null && !transfer.singleOrNull().equals("chunked", true))) {
        return message("Encoded body")
    }
    val length = fields["content-length"]?.singleOrNull()?.toLongOrNull()
    if ("content-length" in fields && (transfer != null || length == null || length < 0)) {
        return message("Unclear body length")
    }
    if (length == 0L || (!response && length == null && transfer == null)) return message("No body")
    val start = end + 4
    val available = wire.length - start
    if (available == 0) return message("Body missing from capture")
    val body = if (transfer != null) {
        chunkedBody(bytes, wire, start) ?: return message("Invalid chunked body")
    } else {
        val count = minOf(length ?: available.toLong(), available.toLong()).toInt()
        Body(bytes, start, start + count, partial = if (length == null) partial else length > count)
    }
    if (body.start == body.end) return message("No body bytes captured")
    val text = body.data.readable(body.start, body.end, partial = body.partial)
        ?: return message("Non-text body")
    val note = when {
        !body.partial -> ""
        length != null -> "${body.end - body.start} of $length body bytes"
        else -> "Partial body"
    }
    return BytePreview(title, note, line, headers, text)
}

private class Body(val data: ByteArray, val start: Int, val end: Int, val partial: Boolean = false)

// Allocate only for captured bytes, never for a size declared by the sender.
// Decode UTF-8 after joining chunks because a character can straddle a boundary.
private fun chunkedBody(bytes: ByteArray, wire: String, start: Int): Body? {
    val joined = ByteArray(wire.length - start)
    var cursor = start
    var used = 0
    while (cursor < wire.length) {
        val sizeEnd = wire.indexOf("\r\n", cursor)
        if (sizeEnd < 0) break
        val size = wire.substring(cursor, sizeEnd).httpChunkSize() ?: return null
        if (size == 0L) return Body(joined, 0, used)
        cursor = sizeEnd + 2
        val count = minOf(size, (wire.length - cursor).toLong()).toInt()
        bytes.copyInto(joined, used, cursor, cursor + count)
        used += count
        cursor += count
        if (wire.length - cursor < 2) break
        if (!wire.startsWith("\r\n", cursor)) return null
        cursor += 2
    }
    return Body(joined, 0, used, partial = true)
}

private fun ByteArray.readable(start: Int, end: Int, partial: Boolean = false): String? {
    val chars = CharBuffer.allocate(end - start)
    val decoder = Charsets.UTF_8.newDecoder()
    val result = decoder.decode(ByteBuffer.wrap(this, start, end - start), chars, !partial)
    if (result.isError || chars.position() == 0) return null
    chars.flip()
    return chars.toString().takeIf { it.isDisplayableCapture() }
}

// Keep raw bytes available in hex. Direction overrides can disguise captured text.
internal fun String.isDisplayableCapture(multiline: Boolean = true) = none {
    (it.isISOControl() && it != '\t' && !(multiline && (it == '\r' || it == '\n'))) ||
        it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
}
