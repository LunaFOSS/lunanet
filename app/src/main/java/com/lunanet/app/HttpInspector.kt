package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun HttpInspector(entry: HistoryEntry, history: History) = key(entry.id) {
    Disclosure("HTTP requests") {
        var loading by remember { mutableStateOf(true) }
        val result by produceState<HttpTransactions?>(null, entry.up, entry.down, entry.status, entry.payload) {
            val data = entry.payload ?: history.loadPayload(entry.id)
            value = data?.let { withContext(Dispatchers.Default) { readHttp(entry, it) } }
            loading = false
        }
        val log = result
        when {
            loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            log == null -> Caption("Couldn’t load the captured data.")
            log.exchanges.isEmpty() -> Caption("No complete HTTP/1 request line")
            else -> {
                HttpRequestList(log)
                if (log.frames.isNotEmpty()) FrameList(log.frames)
                log.notes.forEach { HistoryCaption(it) }
            }
        }
    }
}

@Composable
private fun HttpRequestList(log: HttpTransactions) {
    var selected by remember { mutableStateOf<Int?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    val all = remember(log) { log.exchanges.indices.toList() }
    val matches by produceState(all, log, search) {
        value = withContext(Dispatchers.Default) {
            val term = search.trim()
            if (term.isEmpty()) all else log.exchanges.indices.filter { log.exchanges[it].matches(term) }
        }
    }
    val count = log.exchanges.size
    OutlinedTextField(
        search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        label = { Text("Search requests and replies") },
        placeholder = { Text("Address, method, status or header") },
    )
    when {
        matches.isEmpty() -> Caption("No matches")
        matches.size != count -> HistoryCaption("${matches.size} of $count requests")
        count > 1 -> HistoryCaption("$count requests")
    }
    if (matches.isNotEmpty()) Panel {
        CaptureList {
            items(matches, key = { it }) { index ->
                val item = log.exchanges.getOrNull(index) ?: return@items
                val request = item.request
                val status = item.response?.line?.substringAfter(' ') ?: "No final reply"
                val target = "${request.method} ${request.target}"
                val partial = request.incomplete.isNotEmpty() || item.response?.incomplete?.isNotEmpty() == true
                Line(target.shortLabel(), joinFields(request.header("Host").shortLabel(), status.shortLabel(),
                    if (partial) "Partial" else ""), onClick = { selected = index })
            }
        }
    }
    selected?.let { index ->
        val item = log.exchanges.getOrNull(index) ?: return@let
        Sheet("HTTP request ${index + 1}", { selected = null }) { ExchangeDetails(item) }
    }
}

@Composable
internal fun ExchangeDetails(item: HttpExchange) {
    MessageDetails("Request", item.request)
    if (item.interim.size == 1) MessageDetails("Interim reply", item.interim.single())
    else if (item.interim.isNotEmpty()) Disclosure("Interim replies", item.interim.size.toString()) {
        CaptureList {
            items(item.interim) { interim -> MessageDetails("Interim reply", interim) }
        }
    }
    if (item.response != null) MessageDetails("Reply", item.response)
    else Caption("No final reply captured.")
}

private fun String.shortLabel() = if (length > 90) take(89) + "…" else this

@Composable
private fun MessageDetails(title: String, message: HttpMessage) {
    Section(title)
    Panel {
        ByteText(message.line)
        if (message.incomplete.isNotEmpty()) Caption(message.incomplete)
        if (message.headers.isNotEmpty()) {
            Disclosure("Headers", message.header("Host").ifEmpty { message.header("Content-Type") }.shortLabel()) {
                HeaderFields(message.headers)
            }
        }
        if (message.trailers.isNotEmpty()) Disclosure("Trailers") { HeaderFields(message.trailers) }
        if (message.body.isNotEmpty()) {
            val encoding = message.header("Content-Encoding")
            val label = joinFields(trafficBytes(message.body.size.toLong()), encoding.shortLabel())
            Disclosure("Body", label, initiallyOpen = true) {
                val preview by produceState<BodyPreview?>(null, message) {
                    value = withContext(Dispatchers.Default) {
                        val decoded = message.decodeBody()
                        BodyPreview(decoded?.httpText(), decoded?.size, decoded != null && decoded !== message.body)
                    }
                }
                val body = preview
                if (body == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else {
                    if (body.size == null) Caption("$label · Decode failed (2 MiB limit)")
                    else if (body.decoded) Caption("$label · ${body.size} bytes decoded")
                    else Caption(label)
                    BodyBytes(message.body, body.text)
                }
            }
        } else if (message.incomplete.isEmpty()) Caption("No body")
    }
}

private class BodyPreview(val text: String?, val size: Int?, val decoded: Boolean)

@Composable
private fun HeaderFields(headers: HttpFields) {
    ByteText(remember(headers) { headers.joinToString("\n") { (name, value) -> "$name: $value" } })
}

@Composable
private fun BodyBytes(data: ByteArray, text: String?) {
    if (text != null) ByteText(text)
    Disclosure("Body bytes (hex)", initiallyOpen = text == null) {
        HexBytes(data)
    }
}

@Composable
private fun FrameList(frames: List<WebSocketFrame>) {
    Section("WebSocket frames")
    var sent by rememberSaveable { mutableStateOf(frames.any { it.sent }) }
    val items = remember(frames, sent) { frames.filter { it.sent == sent } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(sent, { sent = true }, { Text("Sent") })
        FilterChip(!sent, { sent = false }, { Text("Received") })
    }
    if (items.isEmpty()) Caption("No frames captured.")
    key(sent) {
        var selected by remember { mutableStateOf<Int?>(null) }
        if (items.isNotEmpty()) Panel {
            CaptureList {
                items(items.size) { index ->
                    val frame = items[index]
                    val detail = joinFields(trafficBytes(frame.payload.size.toLong()),
                        if (frame.partial) "Partial" else "", if (frame.compressed) "Compressed" else "",
                        if (!frame.isFinal) "Continues" else "")
                    Line("${index + 1} · ${frame.type}", detail, onClick = { selected = index })
                }
            }
        }
        selected?.let { index ->
            val frame = items.getOrNull(index) ?: return@let
            Sheet("WebSocket frame ${index + 1}", { selected = null }) {
                DetailField("Direction", if (sent) "Sent" else "Received")
                DetailField("Type", frame.type)
                DetailField("Final frame", if (frame.isFinal) "Yes" else "No")
                DetailField("Payload", if (frame.partial) "${frame.payload.size} of ${frame.declaredSize} bytes" else "${frame.payload.size} bytes")
                frame.closeCode?.let { code ->
                    DetailField("Close code", code.toString())
                    frame.payload.copyOfRange(2, frame.payload.size).httpText()?.let { DetailField("Reason", it) }
                }
                if (frame.compressed) Caption("Compressed")
                if (frame.payload.isNotEmpty()) {
                    val text = remember(frame) { if (frame.compressed) null else frame.payload.httpText() }
                    BodyBytes(frame.payload, text)
                }
            }
        }
    }
}
