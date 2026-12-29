package com.lunanet.app

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val signalClock = DateTimeFormatter.ofPattern("HH:mm:ss")
private fun Long.atClock(origin: Long) =
    Instant.ofEpochMilli(origin + this).atZone(ZoneId.systemDefault()).format(signalClock)

private data class SignalSeries(
    val point: WifiAccessPoint?, val readings: List<SignalReading>, val color: Color, val marker: Int,
) {
    val name get() = point?.name ?: "Wi-Fi connection"
}

@Composable
internal fun WifiHistoryContent(
    history: WifiHistory, nowMs: Long, selected: List<WifiAccessPoint>,
    toggle: (WifiAccessPoint) -> Unit, choose: () -> Unit,
) {
    var minutes by rememberSaveable { mutableIntStateOf(2) }
    val since = nowMs - minutes * 60_000L
    val origin = remember(history) { System.currentTimeMillis() - SystemClock.elapsedRealtime() }
    val colors = MaterialTheme.colorScheme
    val dark = colors.surfaceContainerLow.usesLightInk()
    val palette = listOf(colors.tertiary, if (dark) Color(0xFFFFBD70) else Color(0xFF934D00),
        if (dark) Color(0xFFFFACD0) else Color(0xFFA0346D))
    val series = remember(history, history.revision, since, selected.toList(), colors) {
        buildList {
            add(SignalSeries(null, history.readings(since), colors.primary, 0))
            for ((i, point) in selected.withIndex())
                add(SignalSeries(point, history.readings(since, point.bssid), palette[i], i + 1))
        }
    }
    val changes = remember(history, history.revision, since) { history.changes(since) }
    var clear by rememberMenuState(false)
    PageColumns(first = {
        Panel {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (period in listOf(2, 5, 15)) FilterChip(minutes == period, { minutes = period }, { Text("$period min") })
            }
            if (series.all { it.readings.isEmpty() }) {
                Text("No Wi-Fi readings in this period", Modifier.padding(vertical = 8.dp))
                Caption("Connect to Wi-Fi or choose nearby access points to compare their signals.")
            } else {
                SignalChart(series, since, nowMs, origin, changes)
                Caption(buildString {
                    append("Higher is stronger.")
                    if (series.first().readings.isNotEmpty()) append(" The line follows active Wi-Fi.")
                    if (selected.isNotEmpty()) append(" Shapes mark individual scans.")
                    if (changes.isNotEmpty()) append(" Dotted lines mark network changes or pauses.")
                })
            }
            for (row in series) {
                HorizontalDivider()
                key(row.point?.bssid) { SignalLegend(row, nowMs, origin, toggle) }
            }
            TextButton(onClick = choose) {
                Icon(Icons.Outlined.Add, null)
                Spacer(Modifier.width(8.dp))
                Text("Compare access points")
            }
        }
    }, second = {
        Section("Network changes")
        if (changes.isEmpty()) Caption("No changes observed in the last $minutes minutes.")
        else NetworkChanges(changes, origin)
        Caption("Signal and network changes stay in memory for up to 15 minutes while this tool is open.")
        TextButton(onClick = { clear = true }) { Text("Clear session history") }
    })
    if (clear) DecisionDialog("Clear session history?", "Remove signal readings and network changes from this session. " +
        "Luna will keep your comparisons and continue taking readings.", "Clear", { clear = false }) {
        clear = false
        history.clear(SystemClock.elapsedRealtime())
    }
}

@Composable
private fun SignalLegend(row: SignalSeries, now: Long, origin: Long, toggle: (WifiAccessPoint) -> Unit) {
    val point = row.point
    var inspect by rememberTransientMenuState(false, point?.bssid)
    val last = row.readings.lastOrNull()
    val latest = if (last == null) "No readings in this period" else "${last.dbm} dBm · ${seenAgo(now, last.at)}"
    Line(row.name, if (point == null) latest else "${point.bssid}\n$latest",
        leading = { Canvas(Modifier.size(18.dp)) { marker(row, center, 5.dp.toPx()) } },
        onClick = if (last != null) ({ inspect = true }) else null,
        action = if (point == null) null else ({
            CompactAction("Remove ${point.name} · ${point.bssid}", Icons.Outlined.Close) { toggle(point) }
        }))
    if (inspect) SheetFrame(row.name, { inspect = false }) {
        val samples = row.readings
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            if (point != null) Caption(point.bssid)
            if (samples.isEmpty()) Caption("No readings in this period")
            else Caption(joinFields(if (samples.size == 1) "1 reading" else "${samples.size} readings",
                "Weakest ${samples.minOf { it.dbm }} dBm", "Strongest ${samples.maxOf { it.dbm }} dBm"))
        }
        SheetList {
            items(samples.asReversed(), key = { it.at }) { reading ->
                DetailField(reading.at.atClock(origin), "${reading.dbm} dBm")
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun NetworkChanges(changes: List<WifiChange>, origin: Long) {
    var count by remember { mutableIntStateOf(6) }
    DisclosureGroup {
        for (change in changes.asReversed().take(count)) key(change) {
            val title = joinFields(change.at.atClock(origin), change.title)
            if (change.fields.isEmpty()) {
                Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 14.dp)) {
                    Line(title)
                }
            } else Disclosure(title) {
                for ((field, detail) in change.fields) {
                    HistoryCaption(field)
                    Text(detail, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    if (changes.size > count) TextButton(onClick = { count += 10 }) { Text("Show earlier changes") }
}

@Composable
private fun SignalChart(series: List<SignalSeries>, since: Long, now: Long, origin: Long, changes: List<WifiChange>) {
    val colors = MaterialTheme.colorScheme
    val text = MaterialTheme.typography.labelSmall
    val pad = with(LocalDensity.current) { text.lineHeight.toDp() / 2 }
    val earliest = series.minOf { it.readings.firstOrNull()?.at ?: now }
    val start = maxOf(since, minOf(earliest, changes.firstOrNull()?.at ?: now, now - 15_000))
    val top = if (series.any { it.readings.any { sample -> sample.dbm > -20 } }) 0 else -20
    val bottom = if (series.any { it.readings.any { sample -> sample.dbm < -100 } }) -140 else -100
    val ticks = top downTo bottom step 20
    val height = maxOf(168.dp, pad * (ticks.count() * 3))
    Text("dBm", style = text, color = colors.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            for (value in ticks) Text(value.toString(), style = text, color = colors.onSurfaceVariant)
        }
        Canvas(Modifier.weight(1f).fillMaxHeight().padding(vertical = pad, horizontal = 4.dp)
            .semantics { contentDescription = "Wi-Fi signal strength over time. Open a signal below for readings." }) {
            fun x(at: Long) = size.width * (at - start) / (now - start)
            fun y(dbm: Int) = size.height * (top - dbm) / (top - bottom)
            for (tick in ticks) drawLine(colors.outlineVariant, Offset(0f, y(tick)), Offset(size.width, y(tick)))
            val dotted = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx()))
            for (event in changes) drawLine(colors.outline, Offset(x(event.at), 0f), Offset(x(event.at), size.height),
                strokeWidth = 1.dp.toPx(), pathEffect = dotted)
            for (row in series) {
                var prior: Offset? = null
                for (reading in row.readings) {
                    val spot = Offset(x(reading.at), y(reading.dbm))
                    if (prior != null && reading.continuous) drawLine(row.color, prior, spot, strokeWidth = 2.dp.toPx())
                    if (row.point != null || prior == null || !reading.continuous || reading == row.readings.last())
                        marker(row, spot, if (row.point == null) 3.dp.toPx() else 4.dp.toPx())
                    prior = spot
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(start.atClock(origin), style = text, color = colors.onSurfaceVariant)
        Text("Now", style = text, color = colors.onSurfaceVariant)
    }
}

// Match the marker in the legend so similar accent colors remain distinguishable.
private fun DrawScope.marker(row: SignalSeries, at: Offset, r: Float) {
    when (row.marker) {
        0 -> drawCircle(row.color, r, at)
        1 -> drawRect(row.color, at - Offset(r, r), Size(r * 2, r * 2))
        2 -> drawPath(Path().apply {
            moveTo(at.x, at.y - r)
            lineTo(at.x + r, at.y + r)
            lineTo(at.x - r, at.y + r)
            close()
        }, row.color)
        else -> drawCircle(row.color, r, at, style = Stroke(width = 2.dp.toPx()))
    }
}
