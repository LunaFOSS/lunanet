package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal val HistoryEntry.canInspectHttp get() = hasPayload && (applicationProtocol == "HTTP" || applicationProtocol == "WebSocket")

private data class RequestPosition(val connection: Int = 0, val request: Int = 0)
private class RequestPageState(val start: RequestPosition = RequestPosition()) {
    val scroll = LazyListState()
}
private class RequestHit(val position: RequestPosition, val title: String, val subtitle: String)
private class RequestPageResult(val hits: List<RequestHit>, val next: RequestPosition?, val unavailable: Int, val clipped: Boolean)

// Read one connection at a time and retain only short labels. Decompressed
// messages and credentials stay out of the index and saved instance state.
private suspend fun loadRequestPage(
    rows: List<HistoryEntry>, history: ActivityRecords, labels: Map<String, String>, term: String, from: RequestPosition,
): RequestPageResult = withContext(Dispatchers.Default) {
    val hits = mutableListOf<RequestHit>()
    var unavailable = 0
    var clipped = false
    for (i in from.connection until rows.size) {
        ensureActive()
        val row = rows[i]
        val payload = row.payload ?: history.loadPayload(row.id)
        if (payload == null) { unavailable++; continue }
        if (payload.inspectionClipped) clipped = true
        val name = HistoryField.APP.display(row.app, labels)
        val all = term.isEmpty() || name.contains(term, true) || row.app.contains(term, true) || row.ip.contains(term, true)
        val exchanges = readHttp(row, payload).exchanges
        if (exchanges.isEmpty()) unavailable++
        for (j in (if (i == from.connection) from.request else 0) until exchanges.size) {
            currentCoroutineContext().ensureActive()
            val item = exchanges[j]
            if (!all && !item.matches(term) && !item.request.bodyMatches(term) && item.response?.bodyMatches(term) != true) continue
            val pos = RequestPosition(i, j)
            if (hits.size == 100) return@withContext RequestPageResult(hits, pos, unavailable, clipped)
            val request = item.request
            val status = item.response?.status?.toString() ?: "No final reply"
            val host = request.header("Host").ifEmpty { row.ip }
            val target = request.target
            val url = if (target.startsWith("/")) host + target.take(128) else target
            hits.add(RequestHit(pos, "${request.method.take(20)} ${url.take(128)}" + if (url.length > 128) "…" else "",
                joinFields(name, status, "Started ${row.dateText(HistorySource.EVENTS)}")))
        }
    }
    RequestPageResult(hits, null, unavailable, clipped)
}

private fun HttpMessage.bodyMatches(term: String) =
    body.isNotEmpty() && decodeBody()?.httpText()?.contains(term, ignoreCase = true) == true

@Composable
internal fun HttpHistory(rows: List<HistoryEntry>, history: ActivityRecords, labels: Map<String, String>, close: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    // Page and hit indexes shift when cleanup removes a selected connection.
    val pages = remember(rows.size) { mutableStateListOf(RequestPageState()) }
    val current = pages.last()
    fun startSearch(term: String) {
        search = term
        pages.clear()
        pages.add(RequestPageState())
    }
    fun previous() {
        if (pages.size > 1) pages.removeAt(pages.lastIndex) else close()
    }
    var selected by remember(rows.size) { mutableStateOf<RequestPosition?>(null) }
    SheetFrame("HTTP requests", close, back = ::previous) {
        val focus = LocalFocusManager.current
        fun submit() {
            focus.clearFocus()
            startSearch(text.trim())
        }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp), singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            label = { Text("Search requests and replies") },
            placeholder = { Text("App, site, header, status or text body") },
            trailingIcon = {
                Row {
                    if (search.isNotEmpty() || text.isNotEmpty()) {
                        CompactAction("Clear search", Icons.Outlined.Clear) {
                            text = ""
                            startSearch("")
                        }
                    }
                    CompactAction("Search requests", Icons.Outlined.Search, onClick = ::submit)
                }
            })
        key(current) {
            val result by produceState<RequestPageResult?>(null, rows, labels) {
                value = loadRequestPage(rows, history, labels, search, current.start)
            }
            val page = result
            if (page == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                Column(Modifier.padding(horizontal = 18.dp)) {
                    if (page.unavailable > 0) HistoryCaption("Unreadable connections · ${page.unavailable}")
                    if (page.clipped) HistoryCaption("HTTP search · First 2 MiB each way per connection")
                    if (page.hits.isEmpty()) Caption("No matching requests")
                    if (pages.size > 1 || page.next != null) Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        CompactAction("Previous page", Icons.AutoMirrored.Outlined.NavigateBefore,
                            enabled = pages.size > 1, onClick = ::previous)
                        Text("Page ${pages.size}", style = MaterialTheme.typography.labelLarge)
                        CompactAction("Next page", Icons.AutoMirrored.Outlined.NavigateNext, enabled = page.next != null) {
                            page.next?.let { pages.add(RequestPageState(it)) }
                        }
                    }
                }
                SheetList(current.scroll) {
                    items(page.hits) { hit ->
                        val entry = rows[hit.position.connection]
                        Line(hit.title, hit.subtitle, leading = { AppIcon(entry.app) }, onClick = { selected = hit.position })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
    selected?.let { pos ->
        val entry = rows[pos.connection]
        Sheet("HTTP request ${pos.request + 1}", { selected = null }) {
            Line(HistoryField.APP.display(entry.app, labels), joinFields(entry.ip, entry.dateText()), leading = { AppIcon(entry.app) })
            var loading by remember { mutableStateOf(true) }
            val message by produceState<Pair<HttpExchange, CaptureParts>?>(null) {
                value = withContext(Dispatchers.Default) {
                    val source = history.captureParts(entry) ?: return@withContext null
                    val data = source.inspection(HTTP_PREVIEW_BYTES) ?: return@withContext null
                    readHttp(entry, data).exchanges.getOrNull(pos.request)?.let { it to source }
                }
                loading = false
            }
            if (loading) LinearProgressIndicator() else message?.let { ExchangeDetails(it.first, entry, it.second) }
                ?: Caption("Record unavailable.")
        }
    }
}
