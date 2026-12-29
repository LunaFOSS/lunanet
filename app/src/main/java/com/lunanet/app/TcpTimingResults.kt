package com.lunanet.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.ceil

internal fun tcpDuration(us: Number): String {
    val number = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
    return if (us.toDouble() < 1_000) "${number.format(us)} µs" else "${number.format(us.toDouble() / 1_000)} ms"
}

@Composable
internal fun TcpTimingResults(samples: List<TcpTiming>) {
    if (samples.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    fun result(row: TcpTiming) = joinFields(row.issue.ifEmpty { "Connected" }, tcpDuration(row.elapsedUs))

    Panel {
        if (samples.size == 1) {
            val row = samples.first()
            if (row.connected) DetailField("TCP setup", result(row))
            else {
                DetailField("TCP setup", row.issue, colors.error)
                DetailField("Time to failure", tcpDuration(row.elapsedUs))
            }
            return@Panel
        }

        val stats = tcpTimingStats(samples)
        val connected = stats?.successes ?: 0
        val total = samples.size
        val percent = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
        val failureRate = percent.format((total - connected).toDouble() / total)
        Line("TCP connection time", joinFields("$connected of $total connected", "$failureRate failed")) {
            HelpButton("How to read TCP timings") {
                Line("Failed attempts", "A connection could not be established. This can include a refused connection or a timeout. It doesn’t measure packet loss.")
                Line("Connection time", "Only successful attempts count. Lower times mean faster setup.")
                Line("95th percentile", "At least 95% of successful attempts finished in this time or less.")
                Line("Jitter", "Average absolute difference between consecutive successful connection times. A failure breaks the sequence.")
            }
        }
        if (stats == null) {
            for ((issue, count) in samples.groupingBy { it.issue }.eachCount())
                DetailField(if (count == 1) "1 attempt" else "$count attempts", issue, colors.error)
        } else {
            TimingGraph(samples, stats)
            if (connected == 1) DetailField("Connected in", tcpDuration(stats.minimumUs))
            else {
                DetailField("Median", tcpDuration(stats.medianUs))
                DetailField("Average", tcpDuration(stats.averageUs))
                DetailField("Jitter", stats.jitterUs?.let { tcpDuration(it) } ?: "No consecutive successes")
                DetailField("Minimum", tcpDuration(stats.minimumUs))
                DetailField("95th percentile", tcpDuration(stats.p95Us))
                DetailField("Maximum", tcpDuration(stats.maximumUs))
            }
        }
        HorizontalDivider()
        Disclosure("Attempt details") {
            CaptureList {
                items(samples) { row ->
                    DetailField("Attempt ${row.attempt}", result(row), if (row.connected) colors.onSurface else colors.error)
                }
            }
        }
    }
}

@Composable
private fun TimingGraph(samples: List<TcpTiming>, stats: TcpTimingStats) {
    val colors = MaterialTheme.colorScheme
    val text = MaterialTheme.typography.labelSmall
    val lineHeight = with(LocalDensity.current) { text.lineHeight.toDp() }
    val graphHeight = maxOf(108.dp, lineHeight * 5)
    val failures = stats.successes < samples.size
    val failureHeight = if (failures) lineHeight else 0.dp
    val micros = stats.maximumUs < 1_000
    val unit = if (micros) "µs" else "ms"
    val scale = if (micros) 1 else 1_000
    val step = ceil(stats.maximumUs / (scale * 2.0)).toLong().coerceAtLeast(1)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column {
            Column(Modifier.height(graphHeight), verticalArrangement = Arrangement.SpaceBetween) {
                for (i in 2 downTo 0) Text("${step * i} $unit", style = text, color = colors.onSurfaceVariant)
            }
            if (failures) Text("Failed", style = text, color = colors.error)
        }
        Column(Modifier.weight(1f)) {
            Canvas(Modifier.fillMaxWidth().height(graphHeight + failureHeight).padding(horizontal = 5.dp)
                .semantics { contentDescription = "TCP setup time by attempt. Read each result in Attempt details." }) {
                val top = lineHeight.toPx() / 2
                val baseline = graphHeight.toPx() - top
                val height = baseline - top
                val radius = minOf(3.dp.toPx(), size.width / samples.size * .4f)
                for (i in 0..2) {
                    val y = baseline - i * height / 2
                    drawLine(colors.outlineVariant, Offset(0f, y), Offset(size.width, y))
                }
                var previous: Offset? = null
                for ((index, row) in samples.withIndex()) {
                    val x = size.width * index / samples.lastIndex
                    if (row.connected) {
                        val spot = Offset(x, baseline - height * row.elapsedUs / (2 * step * scale))
                        if (previous != null) drawLine(colors.primary, previous, spot, strokeWidth = 1.5.dp.toPx())
                        drawCircle(colors.primary, radius, spot)
                        previous = spot
                    } else {
                        // Keep failed attempts off the time scale even if the socket failed immediately.
                        val center = Offset(x, baseline + lineHeight.toPx())
                        val r = radius + 1.dp.toPx()
                        for (delta in listOf(Offset(r, r), Offset(-r, r)))
                            drawLine(colors.error, center - delta, center + delta, strokeWidth = 1.5.dp.toPx())
                        previous = null
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(samples.first().attempt.toString(), style = text, color = colors.onSurfaceVariant)
                Text("Attempt", style = text, color = colors.onSurfaceVariant)
                Text(samples.last().attempt.toString(), style = text, color = colors.onSurfaceVariant)
            }
        }
    }
}
