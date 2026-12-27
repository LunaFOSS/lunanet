package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class StreamFormat(val title: String) { TEXT("Text"), HEX("Hex"), BOTH("Both") }

@Composable
internal fun TcpStreamSheet(
    source: CaptureParts, ip: String, limited: Boolean,
    packet: Long? = null, match: CaptureHit? = null, httpEntry: HistoryEntry? = null, close: () -> Unit,
) {
    var reading by rememberMenuState(false)
    SheetFrame("TCP stream", close, titleAction = {
        if (httpEntry?.canInspectHttp == true) {
            TextButton(onClick = { reading = true }) { Text("Read HTTP") }
        }
    }) {
        if (reading && httpEntry != null) {
            Sheet("HTTP requests", { reading = false }) {
                val scope = rememberCoroutineScope()
                val capture = remember(source) { DetailCapture(scope, httpEntry, "") { source } }
                HttpList(httpEntry, capture)
            }
        }
        val count = source.count("pcap")
        val reader = remember(source, ip) { TcpStreamReader(source, ip) }
        var format by retain { mutableStateOf(if (match == null) StreamFormat.TEXT else StreamFormat.BOTH) }
        var requested by retain { mutableStateOf<Int?>(null) }
        var found by remember(reader, packet, match) { mutableStateOf(false) }
        val target = requested
        Column(Modifier.fillMaxWidth().weight(1f)) {
            key(target, packet, match) {
                val stream = retainManagedRetainedValuesStore()
                var pages by remember { mutableIntStateOf(0) }
                val result by produceState<TcpStreamPage?>(null, reader) {
                    value = withContext(Dispatchers.Default) {
                        if (target == null && (packet != null || match != null)) {
                            val location = reader.locate(packet, match) { pages = it }
                            found = location != null
                            location ?: reader.page(0)
                        } else reader.page(target ?: 0) { pages = it }
                    }
                }
                val page = result
                if (page == null) {
                    Box(Modifier.padding(horizontal = 18.dp)) { Caption("Reading saved packets · $pages of $count pages") }
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Column(Modifier.padding(horizontal = 18.dp)) {
                        CapturePager(page.index, if (page.unavailable) page.index + 1 else count) { requested = it }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (option in StreamFormat.entries) {
                                FilterChip(format == option, { format = option }, { Text(option.title) })
                            }
                        }
                    }
                    val notice = when {
                        target != null || found -> null
                        match != null -> "Couldn’t verify this match in the saved packets."
                        packet != null -> "Packet #$packet has no separate data in the reconstructed stream."
                        else -> null
                    }
                    stream.Visit { StreamContents(page, count, limited, format, packet, match?.takeIf { found }, notice) }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.StreamContents(
    page: TcpStreamPage, count: Int, limited: Boolean, format: StreamFormat,
    packet: Long?, focus: CaptureHit?, notice: String?,
) {
    val initial = remember(page) {
        page.rows.indexOfFirst { it.packet.number == packet || focus?.intersects(it) == true }
            .takeIf { it > 0 }?.plus(1) ?: 0
    }
    // Several requests can share one packet, and a long packet spans rows.
    // Keep the selected offset instead of defaulting to the packet's first row.
    var selected by rememberMenuState<Int?>(null)
    SheetList(rememberLazyListState(initial)) {
        item(key = "summary", contentType = "summary") {
            Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (limited) RuleWarning("Partial capture · Capture limit reached or recording incomplete.")
                if (page.unavailable) RuleWarning("Stopped at page ${page.index + 1}. Saved packets unavailable.")
                if (notice != null) RuleWarning(notice)
                if (page.skipped > 0) Caption("Skipped ${page.skipped} fragmented or unreadable packets")
                if (page.missingStart) Caption("Opening SYN missing · Offsets start with the first available bytes.")
                if (page.omitted > 0) Caption("${page.omitted} earlier or overlapping bytes omitted")
                if (page.reordered) Caption("Out-of-order packets shown in TCP sequence order.")
                if (page.rows.isEmpty() && !page.unavailable) {
                    Caption(if (count > 1) "No new TCP payload on this page." else "No TCP payload captured.")
                } else if (page.rows.isNotEmpty()) {
                    Caption("${packetEndpoints()} · Tap data to inspect its packet.")
                }
            }
        }
        // A single packet can span many rows. Keep one layout root per
        // recycled item even when a sequence hole adds a warning above it.
        itemsIndexed(page.rows, key = { _, row -> "${row.packet.number}/${row.start}" },
            contentType = { _, _ -> "data" }) { index, row ->
            Column {
                StreamRow(row, page.firstMicros, format, focus, packet == row.packet.number) { selected = index }
            }
        }
        if (limited && page.index + 1 == count && page.rows.isNotEmpty()) {
            item(key = "end", contentType = "end") { Caption("End of saved packets · Further bytes unavailable") }
        }
    }
    selected?.let { page.rows.getOrNull(it) }?.let { row ->
        Sheet("Packet ${row.packet.number}", { selected = null }) {
            PacketContent(row.info, page.firstMicros, row.selection(focus).takeUnless { it.isEmpty() })
        }
    }
}

@Composable
private fun StreamRow(
    row: TcpStreamRow, firstMicros: Long, format: StreamFormat, match: CaptureHit?, selected: Boolean, open: () -> Unit,
) {
    val packet = row.packet
    val direction = if (packet.received) "Received" else "Sent"
    val colors = MaterialTheme.colorScheme
    val hit = match?.intersects(row) == true
    val background = when {
        hit || selected -> colors.secondaryContainer
        packet.received -> colors.surfaceContainerHigh
        else -> colors.surfaceContainerLow
    }
    if (row.missing > 0) RuleWarning("$direction · ${row.missing} missing " + if (row.missing == 1L) "byte" else "bytes")
    Surface(Modifier.fillMaxWidth().padding(vertical = 3.dp), color = background, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.clickable(role = Role.Button, onClickLabel = "Inspect packet ${packet.number}", onClick = open)
            .padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val time = packetOffset(packet.micros, firstMicros)
            Text("$direction · #${packet.number} · $time", style = MaterialTheme.typography.labelLarge,
                color = if (packet.received) colors.tertiary else colors.primary)
            if (row.bytes.isNotEmpty()) {
                val range = if (hit) row.selection(match) else row.bytes.indices
                val base = if (hit) row.offset - row.start else row.offset
                Text((if (hit) "Match · " else "") + byteRangeLabel(range, base), style = MaterialTheme.typography.labelMedium)
                if (format != StreamFormat.HEX) Text(row.text, style = byteStyle())
                if (format != StreamFormat.TEXT) {
                    val hex = remember(row) { row.bytes.copyAs(ByteFormat.HEX_BYTES, row.bytes.indices, 0, 0).orEmpty() }
                    Text(buildAnnotatedString {
                        append(hex)
                        if (hit) {
                            val start = (range.first - row.start) * 3
                            val end = (range.last - row.start) * 3 + 2
                            addStyle(SpanStyle(color = colors.onPrimary, background = colors.primary), start, end)
                        }
                    }, style = byteStyle())
                }
            }
        }
    }
}
