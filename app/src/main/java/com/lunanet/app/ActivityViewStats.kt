package com.lunanet.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.ZoneId

@Composable
internal fun ActivityViewStats(
    app: NetApplication, view: SavedActivityView, close: () -> Unit, open: (HistoryQuery) -> Unit,
) {
    val state by app.history.state.collectAsStateWithLifecycle()
    val source = view.source
    val rows = if (source == HistorySource.DAILY) state.daily else state.events
    val sessionStart = state.sessionStart
    // Only text search needs every app label. Otherwise resolve just the leaders.
    val names = if (view.query.search.isNotBlank()) historyAppNames(rows) else emptyMap()
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val trackers = remember(revision) { ActivityTrackers { app.noBackupFilesDir } }

    // These choices only change the report. Opening a ranking carries its filters into Activity.
    var query by remember(view) { mutableStateOf(view.query.copy(compare = view.query.period.supportsComparison)) }
    val options = remember(source, sessionStart, query) { ActivityFilterOptions(source, sessionStart > 0, query, emptySet()) }
    var order by remember(view) {
        mutableStateOf(when {
            query.order != HistoryOrder.RECENT -> query.order
            HistoryFilter.BLOCKED in query.filters || HistoryFilter.FAILED in query.filters -> HistoryOrder.COUNT
            else -> HistoryOrder.BYTES
        })
    }
    val valid = query.period != HistoryPeriod.CUSTOM ||
        query.window(System.currentTimeMillis(), ZoneId.systemDefault(), sessionStart) != null
    val stats = if (valid && state.ready) {
        val grouped = query.copy(group = HistoryField.APP)
        val result = activityResults(grouped, source, rows, names, sessionStart, trackers)
        key(grouped, sessionStart) {
            val metric = order
            val report by produceState<ActivityStatistics?>(null, metric, result) {
                snapshotFlow { result.value }.collect { shown ->
                    value = shown?.let {
                        withContext(Dispatchers.Default) {
                            it.statistics(grouped, source, metric, ZoneId.systemDefault(), sessionStart) { ensureActive() }
                        }
                    }
                }
            }
            report
        }
    } else null

    Sheet("Statistics", close, titleAction = {
        HelpButton("How statistics work") {
            Caption("Changing the period or ranking here keeps the saved view unchanged.")
            Section("Time and totals")
            Caption(if (source == HistorySource.DAILY)
                "Data usage groups transfers by day, app and route. It has no destination records."
            else "Each bar counts the full transfer at its start time. Active or just finished uses the end time, or now for active connections.")
            Caption("Only available history counts. A partial period can have less data than a full one.")
        }
    }) {
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        PageColumns(first = {
            Panel {
                Line(view.name, source.title, leading = { SavedViewIcon(view) },
                    onClick = if (valid) ({ open(query) }) else null) {
                    if (valid) Icon(Icons.Outlined.ChevronRight, "Open in Activity")
                }
                HorizontalDivider()
                FilterPeriod(query, options.periods, valid) { next ->
                    query = if (query.period != next.period && next.period.supportsComparison)
                        next.copy(compare = query.compare || !query.period.supportsComparison) else next
                }
            }
            if (valid && stats == null && state.error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (stats != null) StatisticsOverview(stats)
        }, second = {
            if (stats != null && stats.timeline.isNotEmpty()) {
                val ranks = options.orders.filterNot { it == HistoryOrder.RECENT }.associate { it.name to it.title }
                Panel {
                    Pick("Rank by", order.name, ranks) { order = HistoryOrder.valueOf(it) }
                }
                val labels = if (query.search.isBlank()) rememberAppNames(stats.apps.mapTo(mutableSetOf()) { it.name }) else names
                Leaders("apps", stats.apps, query.copy(group = HistoryField.APP, order = stats.order), labels, open)
                val daily = source == HistorySource.DAILY
                val field = if (daily) HistoryField.TUNNEL else HistoryField.DESTINATION
                Leaders(if (daily) "routes" else "destinations", stats.destinations,
                    query.copy(group = field, order = stats.order), names, open)
            }
        })
    }
}

@Composable
private fun Leaders(
    title: String, groups: List<HistoryGroup>, query: HistoryQuery, labels: Map<String, String>, open: (HistoryQuery) -> Unit,
) {
    if (groups.isEmpty()) return
    val max = groups.first().summary.metric(query.order).coerceAtLeast(1)
    Panel {
        Section("Top $title")
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 290.dp * LocalDensity.current.fontScale
            Column {
                for (item in groups) {
                    GroupRow(item, query.group.display(item.name, labels), query, query.order, max, stacked) {
                        open(query.drillDown(item.name))
                    }
                }
            }
        }
        TextButton(onClick = { open(query) }) { Text("Show all $title") }
    }
}

private fun TrafficSummary.events() = joinFields(requestCount(count),
    if (lookups > 0) "$lookups DNS" else "",
    if (blocked > 0) "$blocked blocked" else "",
    if (failed > 0) "$failed failed" else "")

private fun TrafficSummary.transfers() = "${trafficBytes(down)} downloaded  ·  ${trafficBytes(up)} uploaded"

@Composable
private fun StatisticsOverview(stats: ActivityStatistics) {
    val total = stats.total
    Panel {
        if (stats.timeline.isEmpty()) {
            Text("No matches in this period", Modifier.padding(vertical = 12.dp))
        } else {
            Text(trafficBytes(total.up + total.down), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.headlineSmall)
            Caption(total.events())
            val events = total.up + total.down == 0L
            if (!events) {
                FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("↓ ${trafficBytes(total.down)}", color = MaterialTheme.colorScheme.primary)
                    Text("↑ ${trafficBytes(total.up)}", color = MaterialTheme.colorScheme.tertiary)
                }
            }
            TrafficBars(stats.timeline, events)
        }
        stats.previous?.let {
            HorizontalDivider()
            Disclosure("Previous period", joinFields(trafficBytes(it.up + it.down), requestCount(it.count))) {
                Text(it.events())
                Caption(it.transfers())
            }
        }
    }
}

@Composable
internal fun TrafficBars(buckets: List<ActivityBucket>, events: Boolean, open: ((ActivityBucket) -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    fun ActivityBucket.amount() = if (events) summary.count.toLong() else summary.up + summary.down
    val peak = buckets.maxOf { it.amount() }.coerceAtLeast(1)
    val busiest = buckets.indexOfLast { it.amount() == peak }.coerceAtLeast(0)
    var selected by remember { mutableStateOf<Int?>(null) }
    val index = selected?.coerceIn(buckets.indices) ?: busiest
    val bucket = buckets[index]
    Row(Modifier.fillMaxWidth().padding(top = 12.dp).height(96.dp)) {
        buckets.forEachIndexed { i, slot ->
            val description = joinFields(slot.label, slot.summary.events(), if (events) "" else slot.summary.transfers())
            val color = if (i == index) colors.primaryContainer else Color.Transparent
            Canvas(Modifier.weight(1f).fillMaxHeight().background(color)
                .selectable(i == index, onClick = { selected = i })
                .semantics { contentDescription = description }) {
                val width = minOf(size.width * 0.75f, 32.dp.toPx())
                val left = (size.width - width) / 2
                val height = size.height * slot.amount() / peak
                val upload = if (events) 0f else size.height * slot.summary.up / peak
                drawRect(colors.tertiary, Offset(left, size.height - height), Size(width, upload))
                drawRect(colors.primary, Offset(left, size.height - height + upload), Size(width, height - upload))
            }
        }
    }
    HorizontalDivider()
    if (buckets.size > 1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(buckets.first().label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            Text(buckets.last().label, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelSmall)
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (buckets.size > 1) CompactAction("Previous interval", Icons.Outlined.ChevronLeft, index > 0) { selected = index - 1 }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(joinFields(bucket.label, requestCount(bucket.summary.count)), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleSmall)
            if (!events) Text("↓ ${trafficBytes(bucket.summary.down)}  ·  ↑ ${trafficBytes(bucket.summary.up)}",
                textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        }
        if (buckets.size > 1) CompactAction("Next interval", Icons.Outlined.ChevronRight, index < buckets.lastIndex) { selected = index + 1 }
        if (open != null) CompactAction("Show events in this interval", Icons.AutoMirrored.Outlined.List, bucket.summary.count > 0) {
            open(bucket)
        }
    }
}
