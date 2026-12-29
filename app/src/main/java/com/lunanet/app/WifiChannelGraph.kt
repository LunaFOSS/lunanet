package com.lunanet.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize

@Composable
internal fun WifiChannels(points: List<WifiAccessPoint>, connected: String?, open: (WifiAccessPoint) -> Unit) {
    val current = points.find { it.bssid == connected }
    val bands = WifiBand.entries.filter { it.widths.isNotEmpty() }
    var selection by rememberSaveable { mutableStateOf<WifiBand?>(null) }
    val band = selection ?: current?.band?.takeIf { it in bands }
        ?: bands.firstOrNull { candidate -> points.any { it.band == candidate } } ?: WifiBand.BAND_24
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in bands) FilterChip(band == option, { selection = option }, { Text(option.title) })
    }
    val signals = remember(points, band) {
        points.filter { it.band == band }.sortedByDescending { it.level }.map(::WifiSignal)
    }
    if (signals.isEmpty()) {
        Caption("No ${band.title} access points in this scan.")
        return
    }
    val active = signals.firstOrNull { it.point.bssid == connected }
    key(band) {
        PageColumns(first = {
            Panel { ChannelGraph(band, signals, active, open) }
        }, second = {
            if (signals.size == 1 && active != null) {
                Caption("No other access points on this band to compare.")
            } else Panel {
                ChannelComparison(band, signals, active)
            }
        })
    }
}

@Composable
private fun ChannelComparison(band: WifiBand, signals: List<WifiSignal>, active: WifiSignal?) {
    val widths = band.widths
    var chosen by rememberSaveable { mutableStateOf<Int?>(null) }
    val width = chosen ?: active?.blocks?.first()?.width?.takeIf { it in widths } ?: 20
    val ranking = remember(signals, active, width) { channelEstimates(band, width, signals, active?.point?.bssid) }
    val best = ranking.firstOrNull() ?: return
    val tied = ranking.count { it.score == best.score }
    val suggestion = when {
        tied == ranking.size -> "All channels have similar overlap"
        best.current -> "Your channel has the least overlap"
        width == 20 -> "Least overlap on channel ${best.block.channels}"
        else -> "Least overlap on channels ${best.block.channels}"
    }
    Line(suggestion, joinFields(best.summary(), if (tied > 1) "$tied tied" else "")) {
        HelpButton("How channel overlap works") {
            Caption("A wider channel can overlap more neighbors. Luna counts how much of each block they cover and gives a stronger signal twice the weight for every 10 dB.")
            if (active != null) Caption("Your connected access point is excluded. Other access points with its Wi-Fi name still count.")
            Caption("Luna compares common channel choices. Your router may offer different channels depending on its settings and region.")
        }
    }
    if (!best.current && tied < ranking.size) {
        for (estimate in ranking.filter { it.current }) {
            Caption("Connected on ${estimate.block.channels} · ${estimate.summary()}")
        }
    }
    if (widths.size > 1) {
        HorizontalDivider()
        Pick("Compare at", width.toString(), widths.associate { it.toString() to "$it MHz" }) { chosen = it.toInt() }
    }
    Caption("Estimated from visible Wi-Fi signals. Actual traffic and interference can differ.")
    Disclosure("Channel ranking", if (width == 20) "20 MHz channels" else "$width MHz blocks") {
        for ((index, estimate) in ranking.withIndex()) {
            if (index > 0) HorizontalDivider()
            val label = if (estimate.current) " · Connected" else ""
            val unit = if (width == 20) "Channel" else "Channels"
            Line("$unit ${estimate.block.channels}$label", estimate.summary())
        }
    }
}

private fun WifiChannelEstimate.summary() = when (count) {
    0 -> "No overlapping signals"
    1 -> "1 overlapping signal at $strongest dBm"
    else -> "$count overlapping signals · Strongest $strongest dBm"
}

private data class ChannelTrace(val signal: WifiSignal, val color: Color, val connected: Boolean)

@Composable
private fun ChannelGraph(
    band: WifiBand, signals: List<WifiSignal>, active: WifiSignal?, open: (WifiAccessPoint) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val traces = remember(signals, active, colors) {
        val dark = colors.surfaceContainerLow.luminance() < .4f
        signals.sortedByDescending { it == active }.map { signal ->
            // Radios on one router often have consecutive addresses.
            val hue = Math.floorMod(signal.point.bssid.hashCode() * 137L, 360L).toFloat()
            val color = if (signal == active) colors.primary else Color.hsl(hue, .65f, if (dark) .7f else .36f)
            ChannelTrace(signal, color, signal == active)
        }
    }
    Section("Signal by channel (dBm)")
    Spectrum(band, traces, open)
    HistoryCaption("Tap a curve to see its access point.")
    if (signals.any { it.incomplete }) Caption("Some channel widths are incomplete. Only known segments are shown.")
    SignalLine(traces.first(), open)
    if (traces.size > 1) {
        HorizontalDivider()
        Disclosure("More signals", "${traces.size - 1} on ${band.title}") {
            for (trace in traces.drop(1)) SignalLine(trace, open)
        }
    }
}

@Composable
private fun SignalLine(trace: ChannelTrace, open: (WifiAccessPoint) -> Unit) {
    val point = trace.signal.point
    val channel = point.channel?.let { "Ch $it" } ?: "${point.frequency} MHz"
    Line(point.name, joinFields(if (trace.connected) "Connected" else "", channel, point.widthLabel, "${point.level} dBm"),
        description = point.bssid, onClick = { open(point) }, leading = {
            Canvas(Modifier.size(12.dp)) { drawCircle(trace.color) }
        })
}

private class ChannelAxis(band: WifiBand, traces: List<ChannelTrace>) {
    val ticks = when (band) {
        WifiBand.BAND_24 -> listOf(2412, 2422, 2437, 2447, 2462, 2472)
        WifiBand.BAND_5 -> listOf(5180, 5260, 5320, 5500, 5580, 5660, 5745, 5825)
        else -> (5955..7115 step 160).toList() + 7115
    }
    private val blocks = traces.flatMap { it.signal.blocks }
    private val low = minOf(ticks.first() - 10, blocks.minOf { it.low })
    private val high = maxOf(ticks.last() + 10, blocks.maxOf { it.high })
    private val dbms = traces.map { it.signal.point.level }
    private val weakest = if (dbms.min() <= -100) -130 else -100
    private val strongest = if (dbms.max() >= -20) 0 else -20
    val levels = (weakest / 20 * 20..strongest step 20)

    fun x(frequency: Int) = (frequency - low).toFloat() / (high - low)
    fun y(level: Int) = (strongest - level).toFloat() / (strongest - weakest)
}

// These outlines visualize nominal channel width and signal level. Use
// the same points for drawing and picking narrow or overlapping signals.
private class SpectrumPlot(val axis: ChannelAxis, size: Size, left: Float, bottom: Float) {
    private val right = size.width - left / 2f
    private val width = (right - left).coerceAtLeast(1f)
    private val height = (size.height - 1.6f * bottom).coerceAtLeast(1f)
    val baseline = height + bottom * .6f
    fun x(frequency: Int) = right - width * (1f - axis.x(frequency))
    fun y(level: Int) = baseline - height * (1f - axis.y(level))

    fun sample(block: WifiChannelBlock, level: Int, index: Int): Offset {
        val t = index / 16f - 1f
        return Offset(x(block.center) + t * (x(block.high) - x(block.center)),
            baseline - (baseline - y(level)) * (1f - t * t * t * t))
    }

    fun pick(traces: List<ChannelTrace>, tap: Offset, radius: Float): WifiAccessPoint? {
        var best = radius * radius
        var point: WifiAccessPoint? = null
        for (trace in traces) {
            val candidate = trace.signal.point
            for (block in trace.signal.blocks) {
                for (i in 0..32) {
                    val distance = (sample(block, candidate.level, i) - tap).getDistanceSquared()
                    if (distance < best) {
                        best = distance
                        point = candidate
                    }
                }
            }
        }
        return point
    }
}

@Composable
private fun Spectrum(band: WifiBand, traces: List<ChannelTrace>, open: (WifiAccessPoint) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val axis = remember(band, traces) { ChannelAxis(band, traces) }
    val labels = remember(axis, style, measurer) {
        (axis.ticks + axis.levels).associateWith {
            measurer.measure(if (it > 0) wifiChannel(it).toString() else it.toString(), style)
        }
    }
    val padding = with(LocalDensity.current) { 6.dp.toPx() }
    val left = labels.values.maxOf { it.size.width } + padding
    val bottom = labels.values.maxOf { it.size.height } + padding
    val height = 176.dp + with(LocalDensity.current) { (2 * bottom).toDp() }
    val onOpen by rememberUpdatedState(open)
    Canvas(Modifier.fillMaxWidth().height(height)
        .semantics { contentDescription = "${band.title} signal graph. Access point details below." }
        .pointerInput(axis, left, bottom) {
            detectTapGestures { tap ->
                SpectrumPlot(axis, size.toSize(), left, bottom).pick(traces, tap, 18.dp.toPx())?.let(onOpen)
            }
        }) {
        val plot = SpectrumPlot(axis, size, left, bottom)
        val grid = colors.outlineVariant
        for (level in axis.levels) {
            val label = labels.getValue(level)
            val y = plot.y(level)
            drawText(label, topLeft = Offset(0f, y - label.size.height / 2f))
            drawLine(grid, Offset(left, y), Offset(size.width, y))
        }
        var end = 0f
        for (frequency in axis.ticks) {
            val label = labels.getValue(frequency)
            val x = plot.x(frequency)
            val start = x - label.size.width / 2f
            if (start < end) continue
            drawLine(grid, Offset(x, plot.baseline), Offset(x, plot.baseline + 3.dp.toPx()))
            drawText(label, topLeft = Offset(start, plot.baseline + 3.dp.toPx()))
            end = start + label.size.width + 6.dp.toPx()
        }
        for (trace in traces.asReversed()) {
            val point = trace.signal.point
            for (block in trace.signal.blocks) {
                val path = Path()
                path.moveTo(plot.x(block.low), plot.baseline)
                for (i in 1..32) {
                    val p = plot.sample(block, point.level, i)
                    path.lineTo(p.x, p.y)
                }
                drawPath(path, trace.color.copy(alpha = if (trace.connected) .16f else .06f))
                drawPath(path, trace.color, style = Stroke(if (trace.connected) 3.dp.toPx() else 1.5.dp.toPx()))
                if (trace.connected) drawCircle(trace.color, 4.dp.toPx(), Offset(plot.x(block.center), plot.y(point.level)))
            }
        }
    }
}
