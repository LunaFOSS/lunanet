package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timelineClock = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss.SSS")
private fun stamp(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(timelineClock)
private fun appCountText(n: Int) = when (n) {
    0 -> "Unknown app"
    1 -> "1 app"
    else -> "$n apps"
}

internal data class TimelineFilter(
    val period: HistoryQuery, val view: TimelineView = TimelineView.ALL, val radius: Long = 60_000,
    val sameApp: Boolean = false,
)

// Kept by the owning detail visit when a second event replaces it. Keep only
// controls and identifiers here so deleted records never survive a visit.
internal class TimelineControls(period: HistoryQuery = HistoryQuery()) {
    var filter by mutableStateOf(TimelineFilter(period))
    var scroll = LazyListState()
    var focusSelection = true
    var spanKey by mutableStateOf<String?>(null)
    var spanScroll = LazyListState()
}

@Composable
internal fun ConnectionTimeline(context: ReportContext, initialPeriod: HistoryQuery, close: () -> Unit) {
    val controls = remember { TimelineControls(initialPeriod) }
    val details = remember { mutableStateListOf<HistoryVisit>() }
    var report by rememberMenuState<ReportSubject?>(null)
    TimelineSheet(context.app.history, controls, null, close) {
        details.add(HistoryVisit(it.id, HistorySource.EVENTS))
    }
    ReportDetailPages(context, details) { report = it }
    report?.let {
        var period by remember(it) { mutableStateOf(controls.filter.period) }
        SubjectReport(context, it, period, { period = it }, { report = null })
    }
}

@Composable
internal fun TimelineSheet(
    history: ActivityRecords, controls: TimelineControls, anchor: HistoryEntry?, close: () -> Unit, inspect: (HistoryEntry) -> Unit,
) {
    val state by history.state.collectAsStateWithLifecycle()
    val filter = controls.filter
    var refresh by remember { mutableIntStateOf(0) }
    var editing by rememberMenuState(false)
    val result by key(filter, refresh, state.removalRevision, state.sessionStart, state.ready,
        state.restoring && state.events.isEmpty()) {
        produceState<TimelineResult?>(null) {
            value = withContext(Dispatchers.Default) {
                val current = history.state.value
                val now = System.currentTimeMillis()
                val window = filter.period.window(now, ZoneId.systemDefault(), current.sessionStart)
                connectionTimeline(current.events, filter.view, anchor?.id.orEmpty(), anchor?.app?.takeIf { filter.sameApp }) { row ->
                    if (anchor != null) row.timelineTime in (anchor.timelineTime - filter.radius)..(anchor.timelineTime + filter.radius)
                    else window != null && filter.period.period.timestamp(row, now) in window.start until window.end
                }
            }
        }
    }
    val data = result
    val labels = rememberAppNames(data?.apps.orEmpty())
    val scope = rememberCoroutineScope()
    fun jump(index: Int) {
        // Include one preceding row for context and the controls at index zero.
        scope.launch { controls.scroll.scrollToItem(index.coerceAtLeast(0)) }
    }
    SheetFrame("Timeline", close, titleAction = {
        if (data != null && data.selectedIndex >= 0) {
            CompactAction("Show selected event", Icons.Outlined.MyLocation) { jump(data.selectedIndex) }
        }
        CompactAction("Refresh timeline", Icons.Outlined.Refresh) { refresh++ }
        CompactAction("Timeline filters", Icons.Outlined.FilterList, active = filter.view != TimelineView.ALL || filter.sameApp) {
            editing = true
        }
    }) {
        if (data == null) DelayedProgress()
        else {
            LaunchedEffect(data) {
                if (controls.focusSelection && data.selectedIndex >= 0)
                    controls.scroll.scrollToItem(data.selectedIndex)
                controls.focusSelection = false
            }
            SheetList(controls.scroll) {
                item("controls") {
                    if (state.restoring) {
                        Caption("Partial results. The timeline updates when loading finishes.")
                        HistoryProgress(state)
                    }
                    val range = if (anchor == null) filter.period.period.title else "± ${historyDuration(filter.radius)}"
                    val scopeName = when {
                        data.count == 0 -> ""
                        filter.sameApp && anchor != null -> HistoryField.APP.display(anchor.app, labels)
                        else -> appCountText(data.apps.size)
                    }
                    val counts = if (data.issues == 0) "" else
                        "${data.issues} failed or blocked" + if (data.affectedApps.isEmpty()) "" else " in ${appCountText(data.affectedApps.size)}"
                    Line(joinFields(filter.view.title, range), joinFields(requestCount(data.count), scopeName, counts),
                        onClick = { editing = true }) { Icon(Icons.Outlined.ExpandMore, null) }
                    if (filter.view == TimelineView.PROTECTION)
                        Caption("Active includes direct traffic. Gaps over 30 seconds separate observations.")
                    if (data.items.isEmpty()) Caption(if (state.restoring) "No matches in the events loaded so far."
                        else "No matching events in this time range.")
                }
                itemsIndexed(data.items, key = { _, item -> item.key }) { index, item ->
                    when (item) {
                        is TimelineEvent -> TimelineRow(item, labels, index == data.selectedIndex, inspect)
                        is TimelineChange -> Line(item.text, stamp(item.at),
                            if (item.boundary) Icons.Outlined.History else Icons.Outlined.SwapHoriz,
                            onClick = { inspect(item.row) })
                        is ProtectionSpan -> SpanRow(item, index == data.selectedIndex) {
                            controls.spanScroll = LazyListState()
                            controls.spanKey = item.key
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
    if (editing) TimelineFilters(filter, state.sessionStart, anchor, { editing = false }) {
        editing = false
        if (it != filter) {
            controls.focusSelection = true
            controls.scroll = LazyListState()
            controls.filter = it
        }
    }
    controls.spanKey?.let { key ->
        val span = remember(data, key) { data?.items?.find { it.key == key } as? ProtectionSpan }
        if (span != null) SpanDetails(span, labels, anchor, controls.spanScroll, { controls.spanKey = null }, inspect)
        else if (data != null) LaunchedEffect(key) { controls.spanKey = null }
    }
}

@Composable
private fun TimelineFilters(
    original: TimelineFilter, session: Long, anchor: HistoryEntry?, close: () -> Unit, apply: (TimelineFilter) -> Unit,
) {
    var draft by remember { mutableStateOf(original) }
    val valid = anchor != null || draft.period.window(System.currentTimeMillis(), ZoneId.systemDefault(), session) != null
    Sheet("Timeline filters", close) {
        Panel {
            Pick("Show", draft.view.name, TimelineView.entries.associate { it.name to it.title }) {
                draft = draft.copy(view = TimelineView.valueOf(it))
            }
            if (anchor == null) {
                val periods = HistoryPeriod.entries.filter { it != HistoryPeriod.SESSION || session > 0 }
                FilterPeriod(draft.period, periods, valid, comparisons = false) { draft = draft.copy(period = it) }
            } else {
                val radii = listOf(10_000L, 60_000L, 300_000L, 900_000L, 3_600_000L)
                Pick("Before and after the event", draft.radius.toString(), radii.associate { it.toString() to historyDuration(it) }) {
                    draft = draft.copy(radius = it.toLong())
                }
                if (anchor.app.isNotEmpty()) Toggle("Only this app", appDisplayName(anchor.app), draft.sameApp) {
                    draft = draft.copy(sameApp = it)
                }
            }
        }
        Button(onClick = { apply(draft) }, enabled = valid, modifier = Modifier.fillMaxWidth()) { Text("Apply") }
    }
}

@Composable
private fun TimelineRow(event: TimelineEvent, labels: Map<String, String>, selected: Boolean, inspect: (HistoryEntry) -> Unit) {
    val row = event.row
    val colors = MaterialTheme.colorScheme
    val response = row.dnsResponse
    val modifier = if (selected) Modifier.background(colors.primaryContainer, MaterialTheme.shapes.medium) else Modifier
    Row(modifier.fillMaxWidth().clickable(role = Role.Button) { inspect(row) }.padding(horizontal = 6.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppIcon(row.app)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            HistoryCaption(joinFields(if (selected) "Selected" else "", stamp(event.at)))
            Text(HistoryField.APP.display(row.app, labels), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text((if (row.inferred) "≈ " else "") + row.destination, style = MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val status = when {
                event.interruption -> joinFields(activityStatus(row.status), event.cause)
                row.stoppedByBudget -> row.statusLabel
                row.reason == "Data budget" -> joinFields(row.statusLabel, row.reason)
                row.refusedAnswer -> "Answer withheld"
                row.status == "blocked" -> joinFields("Blocked", row.rule.ifEmpty { row.list.ifEmpty { row.reason } })
                row.status == "failed" -> "Failed"
                row.dns -> ""
                else -> row.statusLabel
            }
            val protocol = if (row.dns) "DNS ${row.dnsType}".trim() else
                joinFields(row.applicationProtocol.ifEmpty { row.protocol }, row.destPort.takeIf { it > 0 }?.toString().orEmpty())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (response != null) DnsResponseIcon(response, response.meaning)
                Text(joinFields(protocol, response?.title.orEmpty(), status), style = MaterialTheme.typography.labelMedium,
                    color = if (event.issue) colors.error else colors.onSurfaceVariant)
            }
            val detail = joinFields(
                if (event.repeat) "Repeat after failure" else "",
                if (event.attempts > 1) "${event.attempts} attempts" else "",
                if (!event.interruption && (row.status != "blocked" || row.stoppedByBudget || row.refusedAnswer)) activityRouteLabel(row.connection) else "",
                if (row.duration > 0) historyDuration(row.duration) else "",
            )
            if (detail.isNotBlank()) HistoryCaption(detail)
        }
    }
}

@Composable
private fun SpanRow(span: ProtectionSpan, selected: Boolean, open: () -> Unit) {
    if (span.gap.isNotEmpty()) HistoryCaption(span.gap, Modifier.padding(top = 10.dp))
    val icon = when (span.sample) {
        ProtectionSample.ACTIVE -> Icons.Outlined.CheckCircleOutline
        ProtectionSample.DEGRADED -> Icons.Outlined.WarningAmber
        ProtectionSample.BLOCKED -> Icons.Outlined.GppBad
        ProtectionSample.UNAVAILABLE -> Icons.Outlined.CloudOff
    }
    val duration = if (span.last > span.at) "over ${historyDuration(span.last - span.at)}" else ""
    Line(joinFields(if (selected) "Selected" else "", span.sample.title, span.cause),
        joinFields(stamp(span.at), duration), icon, onClick = open,
        description = joinFields(requestCount(span.events.size), appCountText(span.apps.size)))
}

@Composable
private fun SpanDetails(
    span: ProtectionSpan, labels: Map<String, String>, anchor: HistoryEntry?, scroll: LazyListState, close: () -> Unit,
    inspect: (HistoryEntry) -> Unit,
) {
    SheetFrame(span.sample.title, close) {
        SheetList(scroll) {
            item {
                Panel {
                    if (span.cause.isNotBlank()) Text(span.cause, style = MaterialTheme.typography.titleMedium)
                    DetailField("First observed", stamp(span.at))
                    if (span.last > span.at) {
                        DetailField("Last observed", stamp(span.last))
                        DetailField("Observed over", historyDuration(span.last - span.at))
                    }
                    DetailField("Activity", joinFields(requestCount(span.events.size), appCountText(span.apps.size)))
                    span.nextTraffic?.let { next ->
                        Line("Next traffic forwarded", "${historyDuration(next.row.time - span.last)} later",
                            onClick = { inspect(next.row) })
                    }
                }
            }
            items(span.events, key = { it.key }) {
                TimelineRow(it, labels, it.row.id == anchor?.id, inspect)
                HorizontalDivider()
            }
        }
    }
}
