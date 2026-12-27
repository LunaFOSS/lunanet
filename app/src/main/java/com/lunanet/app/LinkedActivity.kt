package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val linkClock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
private fun clock(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(linkClock)
private enum class LinkedView { HTTP, PROTOCOL, STREAM, PACKETS }

internal val HistoryEntry.limitedPackets get() = detailFields()?.let {
    it.optBoolean("packetsTruncated") || it.optBoolean("captureFailed")
} == true

@Composable
internal fun LinkedActivity(entry: HistoryEntry, history: ActivityRecords, inspect: (String) -> Unit, capture: DetailCapture?) {
    Disclosure("Linked activity", if (entry.dns) "Answers and connections" else "DNS, timing and attempts") {
        val state by history.state.collectAsStateWithLifecycle()
        var refresh by remember { mutableIntStateOf(0) }
        val links = remember(history, entry.id, entry.status, entry.domain, state.sessionStart,
            state.removalRevision, state.ready, refresh) { mutableStateOf<List<LinkedEvent>?>(null) }
        LaunchedEffect(links) {
            links.value = withContext(Dispatchers.Default) { history.links.related(entry, history.state.value.events) }
        }
        val info = remember(entry.details) { entry.detailFields() }
        val lookupId = info?.text("lookupId").orEmpty()
        val records = links.value
        var saving by remember { mutableStateOf<Set<String>?>(null) }
        val original = remember(records, lookupId) { records?.firstOrNull { it.row.id == lookupId && it.row.dns } }
        if (original != null) LinkedRow(original, inspect)
        else if (records != null && lookupId.isNotBlank() && state.ready) Caption("Original DNS lookup unavailable.")
        FlowSteps(entry, info, original)
        if (!entry.captureRemoved) LinkedViewers(entry, capture, history)
        val nearby = remember(records, original) {
            if (original == null) records else records?.filterNot { it === original }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val count = nearby?.size
            val text = if (count == null) "Other activity" else "Other activity · $count"
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (history is History && !records.isNullOrEmpty()) {
                CompactAction("Bookmark linked events", Icons.Outlined.BookmarkAdd) {
                    saving = records.mapTo(mutableSetOf(entry.id)) { it.row.id }
                }
            }
            CompactAction("Refresh linked activity", Icons.Outlined.Refresh) { refresh++ }
        }
        if (history is History) saving?.let { ids ->
            // Linked rows contain metadata only. Resolve the original captures once
            // and freeze membership so a refresh cannot add events to the selection.
            val selected by produceState<List<HistoryEntry>?>(null, ids) {
                value = withContext(Dispatchers.Default) { history.state.value.events.filter { it.id in ids } }
            }
            selected?.let { rows ->
                val retained by retainedSelection(rows, state.events)
                SaveToInvestigation(retained, history, linked = true) { saving = null }
            }
        }
        if (state.restoring) HistoryProgress(state)
        when {
            nearby == null -> DelayedProgress()
            nearby.isEmpty() -> Caption("No other matching records.")
            else -> {
                Caption("≈ Possible links based on DNS or nearby attempts by the same app.")
                Panel {
                    CaptureList {
                        items(nearby, key = { it.row.id }) { event ->
                            LinkedRow(event, inspect)
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkedRow(event: LinkedEvent, inspect: (String) -> Unit) {
    val row = event.row
    val target = if (row.dns) joinFields("DNS", row.dnsType, row.domain)
        else joinFields(row.ip, row.protocol.uppercase(), row.destPort.takeIf { it > 0 }?.toString().orEmpty())
    val name = if (row.dns) "" else if (row.inferred) "≈ ${row.domain}" else row.domain
    val outcome = if (row.dns && row.status == "closed") row.dnsResponse?.title.orEmpty() else row.statusLabel
    Line(target, joinFields(clock(row.time), outcome, name), leading = { AppIcon(row.app) },
        description = "≈ ${event.reason}", onClick = { inspect(row.id) })
}

internal class FlowStep(val at: Long, val label: String)

internal fun flowSteps(entry: HistoryEntry, info: Doc?, lookup: HistoryEntry?): List<FlowStep> = buildList {
    fun addOffset(key: String, label: String) {
        val delay = info?.optLong(key, -1) ?: return
        if (delay >= 0) add(FlowStep(entry.time + delay, label))
    }
    if (entry.dns) {
        add(FlowStep(entry.time, joinFields("DNS question", entry.dnsType)))
        if (entry.status != "active") add(FlowStep(entry.time + entry.duration,
            joinFields(if (entry.status == "closed") "DNS reply" else entry.statusLabel, entry.dnsResponse?.title.orEmpty())))
    } else {
        if (lookup != null) add(FlowStep(lookup.time, joinFields("DNS question", lookup.dnsType)))
        val reply = info?.optLong("lookupTime")?.takeIf { it > 0 } ?: lookup?.let { it.time + it.duration }
        if (reply != null) add(FlowStep(reply, "DNS reply"))
        add(FlowStep(entry.time, joinFields(entry.protocol.uppercase(), "Connection started")))
        if (info?.optBoolean("appSilent") != true) addOffset("websiteCheckMs", "Website check ended")
        addOffset("openMs", "Socket ready")
        addOffset("firstSentMs", "First data sent")
        addOffset("firstReceivedMs", "First data received")
        if (entry.status != "active" || entry.activeSnapshot) add(FlowStep(entry.time + entry.duration, entry.statusLabel))
    }
}.sortedBy { it.at }

@Composable
private fun FlowSteps(entry: HistoryEntry, info: Doc?, original: LinkedEvent?) {
    val steps = remember(entry.time, entry.status, entry.duration, info, original) { flowSteps(entry, info, original?.row) }
    Panel {
        for (step in steps) DetailField(clock(step.at), step.label)
        if (entry.dns && entry.dnsAnswers.isNotEmpty()) {
            HorizontalDivider()
            DetailField("Answers", entry.dnsAnswers.joinToString("\n"))
        }
        if (entry.observed) DetailField(entry.nameSource, entry.domain)
        if (entry.failure.isNotBlank()) Caption(entry.failure)
    }
}

@Composable
private fun LinkedViewers(entry: HistoryEntry, capture: DetailCapture?, history: ActivityRecords) {
    var open by rememberMenuState<LinkedView?>(null)
    val tcp = entry.hasPackets && !entry.dns && entry.protocol == "tcp"
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (entry.hasPackets) TextButton(onClick = { open = LinkedView.PACKETS }) { Text("Inspect packets") }
        if (tcp) TextButton(onClick = { open = LinkedView.STREAM }) { Text("Follow TCP stream") }
        if (capture != null && entry.canInspectHttp) TextButton(onClick = { open = LinkedView.HTTP }) { Text("Read HTTP requests") }
        if (capture != null) TextButton(onClick = { open = LinkedView.PROTOCOL }) { Text("Protocol details") }
    }
    val close = { open = null }
    when (open) {
        LinkedView.HTTP -> if (capture != null) Sheet("HTTP requests", close) { HttpList(entry, capture) }
        LinkedView.PROTOCOL -> if (capture != null) Sheet("Protocol details", close) { TrafficInspection(capture) }
        LinkedView.PACKETS, LinkedView.STREAM -> if (entry.hasPackets) {
            // Pin a single capture revision while scrolling. A live record
            // can gain another tail or move to disk on every History poll.
            val parts = rememberPacketRead(entry, history)
            if (open == LinkedView.PACKETS) PacketSheet(entry, parts, close)
            else if (tcp) parts.Display { TcpStreamSheet(it, entry.ip, entry.limitedPackets, httpEntry = entry, close = close) }
        }
        null -> Unit
    }
}
