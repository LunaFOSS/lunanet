package com.lunanet.app

import org.json.JSONArray
import java.io.OutputStream
import java.io.Writer
import java.net.URLDecoder
import java.time.Instant
import java.util.Base64

private fun beginHar(out: OutputStream, version: String): Writer {
    val writer = out.bufferedWriter()
    val creator = doc("name" to "Luna Net", "version" to version)
    writer.write("""{"log":{"version":"1.2","creator":$creator,"entries":[""")
    return writer
}

// HAR 1.2 requires nonnegative timings. The capture records stream prefixes,
// not the clock for each HTTP request, so zero timings are marked explicitly.
// Write one exchange at a time. The document owner closes the output stream.
internal fun writeHar(out: OutputStream, entry: HistoryEntry, payload: CapturedBytes, version: String = "") {
    val log = readHttp(entry, payload)
    require(log.exchanges.isNotEmpty()) { "No readable HTTP requests in this capture." }
    val writer = beginHar(out, version)
    writeEntries(writer, log, entry)
    writer.write("]")
    if (log.frames.isNotEmpty()) {
        writer.write(",\"_webSocketFrames\":[")
        log.frames.forEachIndexed { index, frame ->
            if (index > 0) writer.write(",")
            writer.write(doc("direction" to if (frame.sent) "sent" else "received",
                "type" to frame.type, "final" to frame.isFinal, "compressed" to frame.compressed,
                "payloadSize" to frame.declaredSize, "encoding" to "base64",
                "payload" to Base64.getEncoder().encodeToString(frame.payload)).toString())
        }
        writer.write("]")
    }
    writer.write(",\"_captureNotes\":")
    writer.write(JSONArray(log.notes).toString())
    writer.write("}}")
    writer.flush()
}

internal suspend fun writeHarSelection(out: OutputStream, rows: List<HistoryEntry>, version: String,
    load: suspend (HistoryEntry) -> CapturedBytes?): Int {
    val writer = beginHar(out, version)
    var skipped = 0
    var first = true
    for (row in rows) {
        if (!row.canInspectHttp) continue
        val log = (row.payload ?: load(row))?.let { readHttp(row, it) }
        if (log == null || log.exchanges.isEmpty()) { skipped++; continue }
        if (!first) writer.write(",")
        first = false
        writeEntries(writer, log, row)
    }
    writer.write("]}}")
    writer.flush()
    return skipped
}

private fun writeEntries(writer: Writer, log: HttpTransactions, entry: HistoryEntry) {
    val started = Instant.ofEpochMilli(entry.time).toString()
    val budget = DecodeBudget()
    log.exchanges.forEachIndexed { index, exchange ->
        if (index > 0) writer.write(",")
        val item = doc(
            "startedDateTime" to started, "time" to 0,
            "request" to exchange.request.harRequest(entry, budget),
            "response" to exchange.response.harResponse(budget),
            "cache" to Doc(), "timings" to doc("send" to 0, "wait" to 0, "receive" to 0),
            "serverIPAddress" to entry.ip, "connection" to entry.id,
            "_app" to entry.app, "_route" to entry.connection, "_connectionDurationMs" to entry.duration,
            "comment" to "Connection start time. Individual HTTP timings were unavailable and are shown as zero.",
        )
        if (exchange.interim.isEmpty()) writer.write(item.toString())
        else {
            writer.write(item.toString().dropLast(1))
            writer.write(",\"_informationalResponses\":[")
            exchange.interim.forEachIndexed { i, message ->
                if (i > 0) writer.write(",")
                writer.write(message.harResponse(budget).toString())
            }
            writer.write("]}")
        }
    }
}

private fun HttpFields.toHarPairs() = JSONArray().apply {
    for ((name, value) in this@toHarPairs) put(doc("name" to name, "value" to value))
}

private fun HttpMessage.harCommon(request: Boolean): Doc {
    val version = if (request) line.substringAfterLast(' ') else line.substringBefore(' ')
    val cookies = JSONArray()
    for ((field, value) in headers) {
        if (!field.equals(if (request) "Cookie" else "Set-Cookie", true)) continue
        for (part in value.splitToSequence(';')) {
            if (cookies.length() >= 4096) break // The full header remains available.
            if ('=' in part) cookies.put(doc("name" to part.substringBefore('=').trim(), "value" to part.substringAfter('=').trim()))
            if (!request) break
        }
    }
    return doc(
        "httpVersion" to version, "headers" to headers.toHarPairs(), "cookies" to cookies,
        "headersSize" to headerBytes, "bodySize" to bodyBytesOnWire,
    ).also {
        if (incomplete.isNotEmpty()) it.put("comment", incomplete)
        if (trailers.isNotEmpty()) it.put("_trailers", trailers.toHarPairs())
    }
}

private fun decodeQuery(value: String) = try {
    URLDecoder.decode(value, "UTF-8")
} catch (_: IllegalArgumentException) {
    value
}

private fun HttpMessage.harRequest(entry: HistoryEntry, budget: DecodeBudget): Doc {
    val authority = header("Host").ifBlank {
        val address = if (':' in entry.ip) "[${entry.ip}]" else entry.ip
        if (entry.destPort in 1..65535 && entry.destPort != 80) "$address:${entry.destPort}" else address
    }
    val url = when {
        target.startsWith("http://", true) || target.startsWith("https://", true) -> target
        method == "CONNECT" -> "http://$target/"
        target.startsWith("/") -> "http://$authority$target"
        else -> "http://$authority/"
    }
    val query = JSONArray()
    val raw = url.substringAfter('?', "").substringBefore('#')
    if (raw.isNotEmpty()) for (p in raw.splitToSequence('&')) {
        if (query.length() >= 4096) break // The full query remains in the URL.
        if (p.isNotEmpty()) query.put(doc(
            "name" to decodeQuery(p.substringBefore('=')), "value" to decodeQuery(p.substringAfter('=', "")),
        ))
    }
    return harCommon(true).apply {
        put("method", method)
        put("url", url)
        put("_target", target)
        put("queryString", query)
        if (body.isNotEmpty()) put("postData", budget.content(this@harRequest, true))
    }
}

private fun HttpMessage?.harResponse(budget: DecodeBudget): Doc {
    if (this == null) return doc(
        "status" to 0, "statusText" to "", "httpVersion" to "", "cookies" to JSONArray(), "headers" to JSONArray(),
        "content" to doc("size" to 0, "mimeType" to ""), "redirectURL" to "", "headersSize" to -1, "bodySize" to -1,
        "comment" to "No final response was captured.",
    )
    return harCommon(false).apply {
        put("status", status)
        put("statusText", line.substringAfter(' ').substringAfter(' ', ""))
        put("redirectURL", header("Location"))
        put("content", budget.content(this@harResponse, false))
    }
}

// Limit expansion per connection. Preserve the encoded bytes in Base64 when decoding exceeds the budget.
private class DecodeBudget {
    private var remaining = 4 * 1024 * 1024
    fun content(message: HttpMessage, request: Boolean): Doc = with(message) {
        val decoded = decodeBody(minOf(remaining, HTTP_PREVIEW_BYTES))
        if (decoded != null && decoded !== body) remaining -= decoded.size
        val bytes = decoded ?: body
        val text = decoded?.httpText()
        val type = header("Content-Type").ifEmpty { if (bytes.isEmpty()) "" else "application/octet-stream" }
        doc("mimeType" to type, "text" to (text ?: Base64.getEncoder().encodeToString(bytes))).apply {
            if (!request) put("size", bytes.size)
            if (text == null) put(if (request) "_encoding" else "encoding", "base64")
            if (decoded == null) put("_contentEncoding", header("Content-Encoding"))
        }
    }
}
