package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun elapsedText(micros: Long?): String = when {
    micros == null -> "—"
    micros < 1_000 -> "$micros µs"
    micros < 1_000_000 -> "${micros / 1000.0} ms"
    micros < 60_000_000 -> "${micros / 1000 / 1000.0} s"
    else -> historyDuration(micros / 1000)
}

private fun flowCount(count: Int) = if (count == 1) "1 flow" else "$count flows"

private fun CaptureChange.label(group: CaptureGroup) =
    if (group == CaptureGroup.NAME && before.inferred + after.inferred > 0) "≈ $name" else name

private fun CaptureChange.traffic() = "${trafficBytes(before.bytes)} → ${trafficBytes(after.bytes)}"

private fun CaptureChange.summary(sort: CaptureSort): String {
    if (sort == CaptureSort.DURATION) return "Mean duration  ${elapsedText(before.meanMicros)} → ${elapsedText(after.meanMicros)}"
    if (sort == CaptureSort.PACKETS) return "Packets  ${before.packets} → ${after.packets}"
    if (sort == CaptureSort.FLOWS) return "Flows  ${before.flows} → ${after.flows}"
    val difference = if (byteDelta == 0L) "" else (if (byteDelta > 0) "+" else "−") + trafficBytes(abs(byteDelta))
    return joinFields(traffic(), difference)
}

private fun CaptureChange.signals() = joinFields(
    if (before.resets + after.resets > 0) "TCP resets ${before.resets} → ${after.resets}" else "",
    if (before.dnsErrors + after.dnsErrors > 0) "DNS errors ${before.dnsErrors} → ${after.dnsErrors}" else "",
    if (before.noReply + after.noReply > 0) "No reply ${before.noReply} → ${after.noReply}" else "",
)

@Composable
private fun ComparisonHelp() {
    HelpButton("How capture comparison works") {
        Caption("Arrows show before → after in the order you chose. Swap the files to reverse it. Only before and Only after refer to the selected grouping.")
        Section("Traffic and timing")
        Caption("Totals count captured IP bytes, including headers and retransmissions. Longer recordings can show more traffic. Mean duration uses flows with multiple packets and available times.")
        Section("Evidence")
        Caption("Connection names exclude DNS questions. ≈ marks groups with names inferred from DNS. A reset or a DNS error is visible in a packet. A missing reply may fall outside the recording.")
    }
}

@Composable
private fun Totals(change: CaptureChange) = with(change) {
    DetailField("Traffic", traffic())
    DetailField("To destination", "${trafficBytes(before.sent)} → ${trafficBytes(after.sent)}")
    DetailField("From destination", "${trafficBytes(before.received)} → ${trafficBytes(after.received)}")
    DetailField("Flows", "${before.flows} → ${after.flows}")
    DetailField("IP packets", "${before.packets} → ${after.packets}")
    DetailField("Time covered", "${elapsedText(before.spanMicros)} → ${elapsedText(after.spanMicros)}")
    DetailField("Mean duration", "${elapsedText(before.meanMicros)} → ${elapsedText(after.meanMicros)}")
    DetailField("Timed flows", "${before.timedFlows} → ${after.timedFlows}")
    DetailField("TCP resets", "${before.resets} → ${after.resets}")
    DetailField("DNS errors", "${before.dnsErrors} → ${after.dnsErrors}")
    DetailField("No reply seen", "${before.noReply} → ${after.noReply}")
    if (before.inferred + after.inferred > 0) DetailField("Inferred names", "${before.inferred} → ${after.inferred}")
    if (before.truncated + after.truncated > 0) DetailField("Truncated", "${before.truncated} → ${after.truncated}")
}

@Composable
private fun RowScope.FileSummary(title: String, file: OfflineCapture, sample: CaptureSample) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(trafficBytes(sample.bytes), style = MaterialTheme.typography.titleMedium)
        Caption(joinFields(flowCount(sample.flows), sample.spanMicros?.let(::elapsedText).orEmpty()))
        if (file.stats.skipped > 0 || sample.truncated > 0 || file.untimed > 0) Caption(joinFields(
            if (file.stats.skipped > 0) "${file.stats.skipped} skipped" else "",
            if (sample.truncated > 0) "${sample.truncated} truncated" else "",
            if (file.untimed > 0) "${file.untimed} without time" else ""))
    }
}

@Composable
private fun FileTotals(before: OfflineCapture, after: OfflineCapture, totals: CaptureChange, swapped: Boolean) {
    Panel {
        Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FileSummary(if (swapped) "Before · B" else "Before · A", before, totals.before)
            FileSummary(if (swapped) "After · A" else "After · B", after, totals.after)
        }
        HorizontalDivider()
        Disclosure("Compare totals", totals.signals()) {
            DetailField("Before", before.name)
            DetailField("After", after.name)
            Totals(totals)
        }
    }
}

@Composable
internal fun CaptureComparison(
    before: OfflineCapture, after: OfflineCapture, inspect: (OfflineCapture, OfflineFlow) -> Unit, close: () -> Unit,
) {
    val options = retain { ComparisonOptions() }
    val left = if (options.swapped) after else before
    val right = if (options.swapped) before else after
    var selected by rememberMenuState<CaptureChange?>(null)
    val group = options.group
    var report by retain(left, right, group) { mutableStateOf<CaptureDiff?>(null) }
    LaunchedEffect(left, right, group) {
        if (report == null) report = withContext(Dispatchers.Default) {
            CaptureDiff.compare(left.flows, right.flows, group)
        }
    }
    SheetFrame("Compare captures", close, back = { if (!options.back()) close() }, titleAction = {
        CompactAction("Swap captures", Icons.Outlined.SwapVert) { options.swapped = !options.swapped }
        ComparisonHelp()
    }) {
        val loaded = report
        if (loaded == null) DelayedProgress()
        else ChangesList(left, right, loaded, options) { selected = it }
    }
    selected?.let { change ->
        ChangeDetails(left, right, options, change, inspect) { selected = null }
    }
}

private class ComparisonOptions {
    var swapped by mutableStateOf(false)
    var group by mutableStateOf(CaptureGroup.IP)
    var filter by mutableStateOf(CaptureFilter.ALL)
    var sort by mutableStateOf(CaptureSort.BYTES)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var controls by mutableStateOf(false)

    fun back(): Boolean {
        when {
            searching -> { searching = false; query = "" }
            controls -> controls = false
            filter != CaptureFilter.ALL -> filter = CaptureFilter.ALL
            else -> return false
        }
        return true
    }
}

@Composable
private fun ComparisonControls(report: CaptureDiff, options: ComparisonOptions) = with(options) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Pick("Group by", group.name, CaptureGroup.entries.associate { it.name to it.title }) {
                group = CaptureGroup.valueOf(it)
                query = ""
            }
        }
        CompactAction("Search groups", Icons.Outlined.Search, toggled = searching) {
            searching = !searching
            query = ""
        }
        CompactAction("Filter and sort", Icons.Outlined.Tune, toggled = controls,
            active = filter != CaptureFilter.ALL || sort != CaptureSort.BYTES) { controls = !controls }
    }
    if (searching) SearchField("Search groups", query) { query = it }
    if (controls) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f)) {
            Pick("Show", filter.name, CaptureFilter.entries.associate { it.name to it.title }) {
                filter = CaptureFilter.valueOf(it)
            }
        }
        Box(Modifier.weight(1f)) {
            Pick("Sort by", sort.name, CaptureSort.entries.associate { it.name to it.title }) {
                sort = CaptureSort.valueOf(it)
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (choice in listOf(CaptureFilter.REMOVED, CaptureFilter.ADDED)) {
            val count = if (choice == CaptureFilter.ADDED) report.added else report.removed
            FilterChip(filter == choice, { filter = if (filter == choice) CaptureFilter.ALL else choice },
                { Text("${choice.title} · $count") })
        }
        if (filter != CaptureFilter.ALL && filter != CaptureFilter.REMOVED && filter != CaptureFilter.ADDED) {
            FilterChip(true, { filter = CaptureFilter.ALL }, { Text(filter.title) })
        }
    }
}

@Composable
private fun ColumnScope.ChangesList(
    before: OfflineCapture, after: OfflineCapture, report: CaptureDiff,
    options: ComparisonOptions, open: (CaptureChange) -> Unit,
) {
    val filter = options.filter
    val sort = options.sort
    val query = options.query
    var changes by retain(report, filter, sort, query) { mutableStateOf<List<CaptureChange>?>(null) }
    LaunchedEffect(report, filter, sort, query) {
        if (changes == null) changes = withContext(Dispatchers.Default) { report.select(filter, sort, query) }
    }
    SheetList {
        item(contentType = "totals") { FileTotals(before, after, report.totals, options.swapped) }
        item(contentType = "controls") { ComparisonControls(report, options) }
        val rows = changes
        if (rows == null) item { DelayedProgress() }
        else if (rows.isEmpty()) item { Caption("No matching groups") }
        else items(rows, contentType = { "changes" }) { change ->
            HorizontalDivider()
            val side = when {
                change.before.flows == 0 -> "Only after"
                change.after.flows == 0 -> "Only before"
                else -> ""
            }
            val other = if (sort == CaptureSort.BYTES || sort == CaptureSort.AFTER)
                "Flows ${change.before.flows} → ${change.after.flows}" else change.traffic()
            Line(change.label(options.group), change.summary(sort),
                description = joinFields(side, other, change.signals()), onClick = { open(change) })
        }
    }
}

@Composable
private fun ChangeDetails(
    before: OfflineCapture, after: OfflineCapture, options: ComparisonOptions, change: CaptureChange,
    inspect: (OfflineCapture, OfflineFlow) -> Unit, close: () -> Unit,
) {
    var earlier by retain(change) { mutableStateOf(change.after.flows == 0) }
    val group = options.group
    val file = if (earlier) before else after
    var rows by retain(file, change) { mutableStateOf<List<OfflineFlow>?>(null) }
    LaunchedEffect(file, change) {
        if (rows == null) rows = withContext(Dispatchers.Default) { group.matching(file.flows, change.name) }
    }
    SheetFrame(group.title, close) {
        SheetList {
            item(contentType = "totals") {
                Panel {
                    Line(change.label(group), change.summary(CaptureSort.BYTES))
                    Disclosure("Compare totals", change.signals()) { Totals(change) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(earlier, { earlier = true }, { Text("Before · ${change.before.flows}") },
                        enabled = change.before.flows > 0)
                    FilterChip(!earlier, { earlier = false }, { Text("After · ${change.after.flows}") },
                        enabled = change.after.flows > 0)
                }
                Caption(joinFields(if (earlier == options.swapped) "B" else "A", file.name))
            }
            val shown = rows
            if (shown == null) item { DelayedProgress() }
            else items(shown) { flow -> OfflineFlowRow(flow) { inspect(file, flow) } }
        }
    }
}
