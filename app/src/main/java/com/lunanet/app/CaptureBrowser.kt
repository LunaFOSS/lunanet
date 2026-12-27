package com.lunanet.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class FlowSort(val title: String) {
    FILE("File order"), RECENT("Most recent"), SIZE("Most traffic"), PACKETS("Most packets"), DURATION("Longest duration")
}

internal data class FlowQuery(
    val text: String = "", val protocol: String = "", val outcome: CaptureOutcome? = null,
    val network: Int? = null, val sort: FlowSort = FlowSort.FILE,
) {
    fun apply(flows: List<OfflineFlow>): List<OfflineFlow> {
        val term = text.trim()
        val rows = if (term.isEmpty() && protocol.isEmpty() && outcome == null && network == null) flows else flows.filter { flow ->
            val row = flow.entry
            (network == null || flow.interfaceId == network) && (outcome == null || flow.outcome == outcome) &&
                (protocol.isEmpty() || row.protocol == protocol || row.applicationProtocol == protocol) &&
                (term.isEmpty() || row.domain.contains(term, true) || row.ip.contains(term, true) ||
                    flow.source.contains(term, true) || row.dnsAnswers.any { it.contains(term, true) } ||
                    row.destPort.toString() == term || row.sourcePort.toString() == term ||
                    row.protocol.equals(term, true) || row.applicationProtocol.equals(term, true) ||
                    row.dnsCode.equals(term, true) || row.dnsType.equals(term, true))
        }
        return when (sort) {
            FlowSort.FILE -> rows
            FlowSort.RECENT -> rows.sortedByDescending { it.firstMicros }
            FlowSort.SIZE -> rows.sortedByDescending { it.entry.bytes }
            FlowSort.PACKETS -> rows.sortedByDescending { it.packets }
            FlowSort.DURATION -> rows.sortedByDescending { row -> row.firstMicros?.let { row.lastMicros?.minus(it) } }
        }
    }
}

@Composable
internal fun CaptureFilesSheet(workspace: CaptureWorkspace, close: () -> Unit) {
    val docs = LocalDocuments.current
    fun choose(compare: Boolean) = docs.read { uri -> workspace.open(uri, compare) }
    fun inspect(capture: OfflineCapture, flow: OfflineFlow) {
        workspace.visits.add(FlowVisit(capture, flow))
    }
    val first = workspace.first
    val second = workspace.second
    val selected = workspace.selected
    val loading = workspace.loading
    SheetFrame("Capture files", close, back = { if (loading != null) workspace.cancel() else close() }, titleAction = {
        if (selected != null && loading == null) TextButton(onClick = {
            if (second == null) choose(true) else workspace.comparing = true
        }) { Text("Compare") }
    }) {
        workspace.error?.let { message ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { RuleWarning(message) }
                TextButton(onClick = { workspace.error = null }) { Text("Dismiss") }
            }
        }
        when {
            loading != null -> ReadingCapture(loading, workspace::cancel)
            selected == null -> Page {
                Panel {
                    Line("Open a PCAP or PCAPNG file", "Inspect recorded traffic or compare two files. Files stay separate from Activity.")
                    MainButton("Open capture", icon = Icons.Outlined.FolderOpen) { choose(false) }
                }
            }
            else -> {
                if (first != null && second != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(first, second).forEachIndexed { index, tab ->
                            val prefix = if (index == 0) "A" else "B"
                            FilterChip(selected === tab, { workspace.selected = tab }, {
                                Text("$prefix  ·  ${tab.capture.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }, modifier = Modifier.weight(1f))
                        }
                    }
                }
                key(selected) {
                    CaptureRows(selected, replace = { choose(false) }, remove = { workspace.remove(selected) }) {
                        inspect(selected.capture, it)
                    }
                }
            }
        }
    }
    if (workspace.comparing && first != null && second != null) {
        CaptureComparison(first.capture, second.capture, ::inspect) { workspace.comparing = false }
    }
    workspace.visits.lastOrNull()?.let { visit ->
        key(visit) {
            OfflineFlowDetails(visit, { inspect(visit.capture, it) }) {
                if (workspace.visits.lastOrNull() === visit) workspace.visits.removeAt(workspace.visits.lastIndex)
            }
        }
    }
}

@Composable
private fun ReadingCapture(load: CaptureLoad, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val total = load.total
        if (total > 0) LinearProgressIndicator({ (load.bytes.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        val size = trafficBytes(load.bytes) + if (total > 0) " of ${trafficBytes(total)}" else ""
        Caption("Opening capture · $size · ${load.packets} IP packets")
        TextButton(onClick = cancel) { Text("Cancel") }
    }
}

@Composable
private fun ColumnScope.CaptureRows(tab: CaptureTab, replace: () -> Unit, remove: () -> Unit, inspect: (OfflineFlow) -> Unit) {
    val capture = tab.capture
    var details by rememberMenuState(false)
    var filters by rememberMenuState(false)
    val query = tab.query
    val list = remember(tab) { LazyListState(tab.firstVisible, tab.offset) }
    DisposableEffect(tab) {
        onDispose {
            tab.firstVisible = list.firstVisibleItemIndex
            tab.offset = list.firstVisibleItemScrollOffset
        }
    }
    val rows by produceState(capture.flows, query) {
        value = withContext(Dispatchers.Default) { query.apply(capture.flows) }
    }
    fun update(next: FlowQuery) {
        tab.query = next
        list.requestScrollToItem(0)
    }
    SheetList(list) {
        item(key = "controls", contentType = "controls") {
            Column {
                val stats = capture.stats
                val packets = stats.frames - stats.skipped
                val note = joinFields(stats.format, if (packets == 1L) "1 IP packet" else "$packets IP packets", trafficBytes(capture.bytes),
                    if (stats.skipped > 0) "${stats.skipped} skipped" else "",
                    if (stats.truncated > 0) "${stats.truncated} truncated" else "")
                Line(capture.name, note, onClick = { details = true })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { SearchField("Find a name, IP or port", query.text) { update(query.copy(text = it)) } }
                    CompactAction("Filter flows", Icons.Outlined.Tune, toggled = query != FlowQuery(text = query.text)) { filters = true }
                }
                Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                    val count = if (rows.size == capture.flows.size) "${rows.size}" else "${rows.size} of ${capture.flows.size}"
                    Caption(if (count == "1") "1 flow" else "$count flows")
                    Spacer(Modifier.weight(1f))
                    if (query != FlowQuery()) TextButton(onClick = { update(FlowQuery()) }) { Text("Reset") }
                }
            }
        }
        items(rows, key = { it.entry.id }) { row -> OfflineFlowRow(row) { inspect(row) } }
    }
    if (details) Sheet("File details", { details = false }) {
        Panel {
            val stats = capture.stats
            DetailField("File", capture.name)
            DetailField("Format", stats.format)
            DetailField("File size", trafficBytes(stats.bytes))
            DetailField("Interfaces", stats.interfaces.toString())
            DetailField("Frames", stats.frames.toString())
            DetailField("IP packets", (stats.frames - stats.skipped).toString())
            DetailField("IP traffic", trafficBytes(capture.bytes))
            if (stats.skipped > 0) DetailField("Non-IP or unsupported", stats.skipped.toString())
            if (stats.truncated > 0) DetailField("Truncated", stats.truncated.toString())
            if (capture.untimed > 0) DetailField("Without time", capture.untimed.toString())
            remember(capture) { capture.flows.minOfOrNull { it.firstMicros ?: Long.MAX_VALUE } }?.takeUnless { it == Long.MAX_VALUE }
                ?.let { DetailField("First packet", timestamp(it / 1000)) }
            remember(capture) { capture.flows.maxOfOrNull { it.lastMicros ?: -1L } }?.takeIf { it >= 0 }
                ?.let { DetailField("Last packet", timestamp(it / 1000)) }
        }
        Panel {
            Line("Replace file", onClick = { details = false; replace() })
            Line("Close file", onClick = { details = false; remove() })
        }
    }
    if (filters) FlowFilters(capture, query, ::update) { filters = false }
}

@Composable
private fun FlowFilters(capture: OfflineCapture, query: FlowQuery, update: (FlowQuery) -> Unit, close: () -> Unit) {
    Sheet("Filter flows", close) {
        var draft by retain { mutableStateOf(query) }
        val protocols = remember(capture) {
            capture.entries.flatMap { listOf(it.protocol, it.applicationProtocol) }.filter { it.isNotBlank() }.toSortedSet()
        }
        val interfaces = remember(capture) { capture.flows.map { it.interfaceId }.toSortedSet() }
        Panel {
            Pick("Protocol", draft.protocol, mapOf("" to "All protocols") + protocols.associateWith { it.uppercase() }) {
                draft = draft.copy(protocol = it)
            }
            Pick("Outcome", draft.outcome?.name.orEmpty(), mapOf("" to "Any outcome") +
                CaptureOutcome.entries.associate { it.name to it.title }) {
                draft = draft.copy(outcome = it.takeIf(String::isNotEmpty)?.let(CaptureOutcome::valueOf))
            }
            if (interfaces.size > 1) Pick("Interface", draft.network?.toString().orEmpty(), mapOf("" to "All interfaces") +
                interfaces.associate { it.toString() to "Interface ${it + 1}" }) {
                draft = draft.copy(network = it.toIntOrNull())
            }
            Pick("Sort by", draft.sort.name, FlowSort.entries.associate { it.name to it.title }) {
                draft = draft.copy(sort = FlowSort.valueOf(it))
            }
        }
        MainButton("Show flows") { update(draft); close() }
        TextButton(onClick = { draft = FlowQuery(text = query.text) }) { Text("Reset filters") }
    }
}

internal val HistoryEntry.fileProtocol get() = joinFields(applicationProtocol, protocol.uppercase() +
    if (destPort == 0) "" else " $destPort", dnsType)

@Composable
internal fun OfflineFlowRow(flow: OfflineFlow, open: () -> Unit) {
    val row = flow.entry
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            row.dnsResponse?.let { DnsResponseIcon(it, it.description) }
            if (row.inferred) InferredMarker("Inferred name")
            Text(row.domain.ifBlank { row.ip }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(trafficBytes(row.bytes), style = MaterialTheme.typography.labelLarge)
        }
        Caption(joinFields(row.fileProtocol, if (flow.outcome == CaptureOutcome.OBSERVED) "" else flow.outcome.title,
            flow.firstMicros?.let { timestamp(it / 1000) }.orEmpty(), if (flow.truncated > 0) "Truncated" else ""))
        HorizontalDivider(Modifier.padding(top = 10.dp))
    }
}
