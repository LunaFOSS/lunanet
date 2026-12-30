package com.lunanet.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

internal data class SignalReading(val at: Long, val dbm: Int, val continuous: Boolean = false)
internal data class SignalChange(val at: Long, val title: String, val fields: NetworkFields = emptyList())

internal data class SignalSeries(
    val name: String, val readings: List<SignalReading>, val color: Color, val marker: Int, val discrete: Boolean = false,
)

internal fun ColorScheme.signalPalette(): List<Color> {
    val dark = surfaceContainerLow.usesLightInk()
    return listOf(primary, tertiary,
        if (dark) Color(0xFFFFBD70) else Color(0xFF934D00),
        if (dark) Color(0xFFFFACD0) else Color(0xFFA0346D),
        if (dark) Color(0xFF9BC6FF) else Color(0xFF245091),
        if (dark) Color(0xFFC2E885) else Color(0xFF46641D))
}

@Composable
internal fun SignalWindow(minutes: Int, set: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (period in listOf(2, 5, 15)) FilterChip(minutes == period, { set(period) }, { Text("$period min") })
    }
}

@Composable
internal fun SignalLegend(
    row: SignalSeries, now: Long, origin: Long, detail: String = "", action: @Composable (() -> Unit)? = null,
) {
    var inspect by rememberTransientMenuState(false, row.name)
    val last = row.readings.lastOrNull()
    val latest = if (last == null) "No readings in this period" else "${last.dbm} dBm · ${seenAgo(now, last.at)}"
    Line(row.name, if (detail.isEmpty()) latest else "$detail\n$latest",
        leading = { Canvas(Modifier.size(18.dp)) { marker(row, center, 5.dp.toPx()) } },
        onClick = if (last != null) ({ inspect = true }) else null, action = action)
    if (inspect) SheetFrame(row.name, { inspect = false }) {
        val samples = row.readings
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            if (detail.isNotEmpty()) Caption(detail)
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
internal fun SignalChanges(changes: List<SignalChange>, origin: Long) {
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
internal fun SignalChart(
    series: List<SignalSeries>, since: Long, now: Long, origin: Long, changes: List<SignalChange>,
    label: String, ceiling: Int = -20, floor: Int = -100, endLabel: String = "Now",
) {
    val colors = MaterialTheme.colorScheme
    val text = MaterialTheme.typography.labelSmall
    val pad = with(LocalDensity.current) { text.lineHeight.toDp() / 2 }
    val earliest = series.minOf { it.readings.firstOrNull()?.at ?: now }
    val start = maxOf(since, minOf(earliest, changes.firstOrNull()?.at ?: now, now - 15_000))
    val top = if (series.any { it.readings.any { sample -> sample.dbm > ceiling } }) 0 else ceiling
    val minimum = series.minOf { it.readings.minOfOrNull(SignalReading::dbm) ?: floor }
    val bottom = minOf(floor, Math.floorDiv(minimum, 20) * 20)
    val ticks = top downTo bottom step 20
    val height = maxOf(168.dp, pad * (ticks.count() * 3))
    Text("dBm", style = text, color = colors.onSurfaceVariant)
    Row(Modifier.fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            for (value in ticks) Text(value.toString(), style = text, color = colors.onSurfaceVariant)
        }
        Canvas(Modifier.weight(1f).fillMaxHeight().padding(vertical = pad, horizontal = 4.dp)
            .semantics { contentDescription = "$label signal strength over time. Open a signal below for readings." }) {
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
                    if (row.discrete || prior == null || !reading.continuous || reading == row.readings.last())
                        marker(row, spot, if (!row.discrete) 3.dp.toPx() else 4.dp.toPx())
                    prior = spot
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(start.atClock(origin), style = text, color = colors.onSurfaceVariant)
        Text(endLabel, style = text, color = colors.onSurfaceVariant)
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
        3 -> drawCircle(row.color, r, at, style = Stroke(width = 2.dp.toPx()))
        4 -> drawRect(row.color, at - Offset(r, r), Size(r * 2, r * 2), style = Stroke(width = 2.dp.toPx()))
        else -> {
            drawLine(row.color, at - Offset(r, r), at + Offset(r, r), strokeWidth = 2.dp.toPx())
            drawLine(row.color, at - Offset(r, -r), at + Offset(r, -r), strokeWidth = 2.dp.toPx())
        }
    }
}
