package com.lunanet.app

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

// This is a view over two already captured streams. It is never used for routing,
// and it never searches a body for what looks like another request.
internal class HttpTransactions(
    val exchanges: List<HttpExchange>,
    val frames: List<WebSocketFrame>,
    val notes: List<String>,
)

internal class HttpExchange(
    val request: HttpMessage,
    val response: HttpMessage?,
    val interim: List<HttpMessage>,
) {
    fun matches(search: String): Boolean = search.isBlank() || request.contains(search) ||
        response?.contains(search) == true || interim.any { it.contains(search) }
}

internal typealias HttpFields = List<Pair<String, String>>

internal class HttpMessage(
    val line: String,
    val headers: HttpFields,
    val headerBytes: Int,
    val body: ByteArray,
    val bodyBytesOnWire: Int,
    val trailers: HttpFields,
    val incomplete: String,
    val offset: Int,
    val lineBytes: Int,
) {
    val method get() = line.substringBefore(' ')
    val target get() = line.substringAfter(' ').substringBeforeLast(' ')
    val status get() = line.substringAfter(' ').take(3).toInt()
    fun header(name: String) = headers.firstOrNull { it.first.equals(name, true) }?.second.orEmpty()
    fun contains(search: String) = line.contains(search, true) || headers.matches(search) || trailers.matches(search)

    private fun HttpFields.matches(search: String) = any { (key, value) ->
        key.contains(search, true) || value.contains(search, true)
    }

    // Bound decompression independently of advertised lengths. On failure the
    // original bytes are still available. No content is loaded from the web.
    fun decodeBody(maxBytes: Int = HTTP_PREVIEW_BYTES): ByteArray? {
        val encoding = header("Content-Encoding").lowercase()
        if (encoding.isEmpty() || encoding == "identity" || body.isEmpty()) return body
        if (maxBytes <= 0 || headers.count { it.first.equals("Content-Encoding", true) } != 1) return null
        return try {
            val stream = when (encoding) {
                "gzip", "x-gzip" -> GZIPInputStream(body.inputStream())
                "deflate" -> InflaterInputStream(body.inputStream())
                else -> return null
            }
            stream.use {
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = it.read(buffer)
                    if (n == -1) break
                    if (out.size() + n > maxBytes) return null
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: java.io.IOException) {
            null
        }
    }
}

internal fun ByteArray.httpText(): String? {
    val text = try {
        decodeToString(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        return null
    }
    return text.takeIf { it.isDisplayableCapture() }
}

internal fun readHttp(entry: HistoryEntry, payload: CapturedBytes): HttpTransactions {
    val decoder = Base64.getDecoder()
    val sent = decoder.decode(payload.sent)
    val received = decoder.decode(payload.received)
    return readHttp(sent, received, entry.up > sent.size, entry.down > received.size, entry.status == "active",
        payload.inspectionClipped)
}

internal fun readHttp(
    sent: ByteArray, received: ByteArray, sentPartial: Boolean = false, receivedPartial: Boolean = false,
    active: Boolean = false, previewOnly: Boolean = false,
): HttpTransactions {
    val notes = mutableListOf<String>()
    val exchanges = mutableListOf<HttpExchange>()
    val frames = mutableListOf<WebSocketFrame>()
    val requests = HttpStream(sent, false, previewOnly)
    val replies = HttpStream(received, active || receivedPartial, previewOnly)
    while (requests.more) {
        val request = requests.message() ?: break
        val interim = mutableListOf<HttpMessage>()
        var response: HttpMessage? = null
        while (replies.more) {
            val message = replies.message(request.method) ?: break
            if (message.status !in 100..199 || message.status == 101) {
                response = message
                break
            }
            interim.add(message)
        }
        exchanges.add(HttpExchange(request, response, interim))
        if (response?.status == 101 || request.method == "CONNECT" && response?.status in 200..299) {
            if (response?.status == 101 && request.incomplete.isEmpty() && response.incomplete.isEmpty() &&
                response.header("Upgrade").equals("websocket", true) && request.header("Upgrade").equals("websocket", true)) {
                readFrames(sent, requests.cursor, true, frames, notes)
                readFrames(received, replies.cursor, false, frames, notes)
            } else notes.add(if (response?.status == 101) "Protocol switched" else "CONNECT tunnel established")
            break
        }
    }
    if (previewOnly) notes.add("HTTP preview · First 2 MiB each way. Open Request and response data for the full capture.")
    else if (sentPartial || receivedPartial) notes.add("Capture limit reached")
    if (requests.problem.isNotEmpty()) notes.add("Sent · " + requests.problem)
    if (replies.problem.isNotEmpty()) notes.add("Received · " + replies.problem)
    return HttpTransactions(exchanges, frames, notes)
}

private val methodToken = Regex("""[!#$%&'*+.^_\x60|~0-9A-Za-z-]+""")
internal val httpStatus = Regex("""HTTP/1\.[01] [0-9]{3}( .*)?""")
private val emptyBody = byteArrayOf()

internal fun String.httpChunkSize(): Long? {
    val raw = substringBefore(';').trimEnd()
    if (raw.any { it !in "0123456789abcdefABCDEF" }) return null
    return raw.toLongOrNull(16)
}

// RFC 9112 §6.3 and §7.1. One character per byte keeps cursor offsets exact for
// UTF-8 targets, binary bodies, and characters split across HTTP chunks.
private class HttpStream(private val bytes: ByteArray, private val openEnded: Boolean, private val previewOnly: Boolean) {
    private val wire = bytes.toString(Charsets.ISO_8859_1)
    var cursor = 0
        private set
    var problem = ""
        private set
    val more get() = problem.isEmpty() && cursor < bytes.size

    private fun line(): String? {
        val end = wire.indexOf("\r\n", cursor)
        if (end < 0) return null
        val start = cursor
        cursor = end + 2
        val text = bytes.decodeToString(start, end)
        if (!text.isDisplayableCapture(multiline = false)) return null
        return text
    }

    private fun fields(output: MutableList<Pair<String, String>>): Boolean {
        while (true) {
            val field = line() ?: return false
            if (field.isEmpty()) return true
            val colon = field.indexOf(':')
            if (colon <= 0 || output.size >= 1024) return false
            val name = field.substring(0, colon)
            if (!methodToken.matches(name)) return false
            output.add(name to field.substring(colon + 1).trim(' ', '\t'))
        }
    }

    fun message(method: String? = null): HttpMessage? {
        val start = cursor
        val first = line()
        val valid = when {
            first == null -> false
            method != null -> httpStatus.matches(first)
            else -> {
                val pieces = first.split(' ', limit = 4)
                pieces.size == 3 && methodToken.matches(pieces[0]) &&
                    pieces[1].isNotEmpty() && '\t' !in pieces[1] && pieces[2] in listOf("HTTP/1.0", "HTTP/1.1")
            }
        }
        if (first == null || !valid) {
            problem = "Incomplete or unreadable HTTP message"
            return null
        }
        val lineBytes = cursor - start - 2
        val headers = mutableListOf<Pair<String, String>>()
        val trailers = mutableListOf<Pair<String, String>>()
        if (!fields(headers)) {
            problem = "Incomplete or malformed headers"
            return HttpMessage(first, headers, -1, emptyBody, -1, trailers, problem, start, lineBytes)
        }
        val bodyStart = cursor
        fun result(data: ByteArray = emptyBody) = HttpMessage(
            first, headers, bodyStart - start, data, if (problem.isEmpty()) cursor - bodyStart else -1, trailers, problem, start, lineBytes,
        )
        if (method != null) {
            val status = first.substring(9, 12).toInt()
            if (method == "HEAD" || status in 100..199 || status == 204 || status == 304 ||
                method == "CONNECT" && status in 200..299) return result()
        }
        val lengths = headers.filter { it.first.equals("Content-Length", true) }
        val transfer = headers.filter { it.first.equals("Transfer-Encoding", true) }
        val raw = lengths.singleOrNull()?.second
        val length = raw?.takeIf { s -> s.all { it in '0'..'9' } }?.toLongOrNull()
        if ((lengths.isNotEmpty() && (length == null || transfer.isNotEmpty())) ||
            (transfer.isNotEmpty() && !transfer.singleOrNull()?.second.equals("chunked", true))) {
            problem = "Unclear body length"
            return result()
        }
        if (transfer.isNotEmpty()) {
            val out = ByteArrayOutputStream()
            if (!chunks(out, trailers)) problem = "Incomplete or malformed chunked body"
            return result(out.toByteArray())
        }
        if (length == null && method == null) return result()
        val available = bytes.size - cursor
        if (length == null && openEnded) problem = "Reply end unknown"
        if (length != null && length > available) problem = if (previewOnly) "$available of $length body bytes in preview"
            else "Only $available of $length body bytes captured"
        cursor += minOf(length ?: available.toLong(), available.toLong()).toInt()
        return result(bytes.copyOfRange(bodyStart, cursor))
    }

    private fun chunks(out: ByteArrayOutputStream, trailers: MutableList<Pair<String, String>>): Boolean {
        while (true) {
            val size = line()?.httpChunkSize() ?: return false
            if (size == 0L) return fields(trailers)
            val count = minOf(size, (bytes.size - cursor).toLong()).toInt()
            out.write(bytes, cursor, count)
            cursor += count
            if (size > count || !wire.startsWith("\r\n", cursor)) return false
            cursor += 2
        }
    }
}

internal class WebSocketFrame(
    val sent: Boolean, val type: String, val isFinal: Boolean, val compressed: Boolean,
    val payload: ByteArray, val declaredSize: Long,
) {
    val partial get() = declaredSize > payload.size
    val closeCode get() = if (type == "Close" && payload.size >= 2)
        (payload[0].toInt() and 255) * 256 + (payload[1].toInt() and 255) else null
}

// The two streams have independent order. Never invent timestamps or merge
// fragmented frames across directions. Unmask into a copy for inspection.
private fun readFrames(
    bytes: ByteArray, start: Int, sent: Boolean, frames: MutableList<WebSocketFrame>, notes: MutableList<String>,
) {
    val direction = if (sent) "Sent" else "Received"
    var cursor = start
    var count = 0
    var compressedMessage = false
    fun next() = bytes[cursor++].toInt() and 255
    while (cursor < bytes.size) {
        if (bytes.size - cursor < 2) break
        if (++count > 8192) {
            notes.add("$direction · First 8,192 WebSocket frames")
            return
        }
        val first = next()
        val second = next()
        val opcode = first and 15
        val type = when (opcode) {
            0 -> "Continuation"
            1 -> "Text"
            2 -> "Binary"
            8 -> "Close"
            9 -> "Ping"
            10 -> "Pong"
            else -> break
        }
        if ((second and 128 != 0) != sent) break
        val fin = first and 128 != 0
        val shortLength = second and 127
        val extra = when (shortLength) { 126 -> 2; 127 -> 8; else -> 0 }
        if (bytes.size - cursor < extra + if (sent) 4 else 0) break
        var size = if (extra == 0) shortLength.toLong() else 0L
        repeat(extra) { size = (size shl 8) or next().toLong() }
        if (size < 0 || extra == 2 && size < 126 || extra == 8 && size < 65536 ||
            opcode >= 8 && (!fin || size > 125)) break
        val mask = cursor
        if (sent) cursor += 4
        val end = cursor + minOf(size, (bytes.size - cursor).toLong()).toInt()
        val data = bytes.copyOfRange(cursor, end)
        if (sent) data.indices.forEach { i ->
            data[i] = (data[i].toInt() xor bytes[mask + i % 4].toInt()).toByte()
        }
        if (opcode == 1 || opcode == 2) compressedMessage = first and 64 != 0
        frames.add(WebSocketFrame(sent, type, fin, opcode < 8 && compressedMessage, data, size))
        cursor = end
        if (opcode < 8 && fin) compressedMessage = false
        if (size > data.size) return
        if (cursor == bytes.size) return
    }
    if (start < bytes.size) notes.add("$direction · Incomplete or unsupported WebSocket frame")
}
