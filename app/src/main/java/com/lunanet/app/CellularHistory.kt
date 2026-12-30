package com.lunanet.app

import android.telephony.CellInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

private const val WINDOW_MS = 15 * 60_000L
private const val POLL_GAP_MS = 12_000L
private const val CELL_GAP_MS = 45_000L

// Each subscription owns one history. Retain the last observation for comparisons,
// then only signal values and changes. Neighbor lists can be large and volatile.
internal class CellularHistory {
    private val samples = mutableMapOf<String, ArrayDeque<SignalReading>>()
    private val events = ArrayDeque<SignalChange>()
    private val connected = mutableSetOf<String>()
    private var discardThrough = -1L
    private var lastSignalStamp = -1L
    private var lastCellStamp = -1L
    private var serving: RadioCell? = null
    private var paused = false
    var latest by mutableStateOf<CellularFrame?>(null)
        private set

    fun gap() {
        paused = latest != null
    }

    fun clear(nowElapsed: Long) {
        samples.clear()
        events.clear()
        connected.clear()
        discardThrough = maxOf(discardThrough, nowElapsed)
        serving = null
        latest = null
        paused = false
    }

    fun add(frame: CellularFrame) {
        val old = latest
        val now = frame.elapsed
        if (now <= discardThrough || old != null && now < old.elapsed) return
        val since = now - WINDOW_MS
        val gap = paused || old != null && now - old.elapsed > POLL_GAP_MS
        if (gap) {
            discardThrough = maxOf(discardThrough, now - 1)
            connected.clear()
            serving = null
            events.add(SignalChange(now, "Observation resumed"))
        }

        // Asynchronous cell reports can arrive out of order. Never use an
        // older report as the starting point for the next comparison.
        val cell = frame.primaryCell(discardThrough)
        val stamp = cell?.stampMs
        val before = serving?.takeIf { stamp != null && stamp - lastCellStamp in 1L..CELL_GAP_MS }
        if (stamp == null) serving = null
        else if (stamp > lastCellStamp) {
            serving = cell
            lastCellStamp = stamp
        }
        if (!gap && old != null) {
            frame.changeSince(old, before, cell)?.let {
                events.add(it)
                connected.clear()
            }
        }
        while (events.isNotEmpty() && (events.first().at < since || events.size > 150)) events.removeFirst()

        recordSignals(frame, if (gap) null else old)
        for (series in samples.values) {
            while (series.isNotEmpty() && (series.first().at < since || series.size > 360)) series.removeFirst()
        }
        latest = frame
        paused = false
    }

    private fun recordSignals(frame: CellularFrame, old: CellularFrame?) {
        if (frame.signals.none { it.dbm != null }) {
            connected.clear()
            return
        }
        val at = frame.signalStamp ?: frame.elapsed
        if (at <= discardThrough || at <= lastSignalStamp || at !in frame.elapsed - WINDOW_MS..frame.elapsed) return
        lastSignalStamp = at
        val signals = frame.signals.filter { it.dbm != null }.associateBy { it.radio }
        connected.retainAll(signals.keys)
        for ((radio, signal) in signals) {
            val dbm = signal.dbm ?: continue
            // Android 10 has no SignalStrength timestamp. Only plot the first
            // observation and subsequent changes when the sample could be cached.
            if (frame.signalStamp == null && old?.signals?.any { it.radio == radio && it.dbm == dbm } == true) continue
            val series = samples.getOrPut(radio) { ArrayDeque() }
            val last = series.lastOrNull()
            val continuous = last != null && radio in connected && at - last.at <= POLL_GAP_MS
            series.add(SignalReading(at, dbm, continuous))
            connected.add(radio)
        }
    }

    fun changes(since: Long) = events.filter { it.at >= since }
    fun readings(since: Long) = samples.mapValues { (_, series) -> series.filter { it.at >= since } }
        .filterValues { it.isNotEmpty() }
}

// Never assume the first entry is the serving cell. Secondary radios and
// neighboring cells may come and go between reports or arrive in a new order.
private fun CellularFrame.primaryCell(discardThrough: Long): RadioCell? {
    val primary = cells.filter { it.role == CellInfo.CONNECTION_PRIMARY_SERVING }
    val cell = if (primary.isNotEmpty()) primary.singleOrNull() else
        cells.filter { it.registered }.singleOrNull()?.takeUnless { it.role == CellInfo.CONNECTION_SECONDARY_SERVING }
    val stamp = cell?.stampMs ?: return null
    return cell.takeIf { stamp > discardThrough && elapsed - stamp in 0L..CELL_GAP_MS }
}

private fun CellularFrame.changeSince(old: CellularFrame, from: RadioCell?, to: RadioCell?): SignalChange? {
    val fields = mutableListOf<Pair<String, String>>()
    fun compare(label: String, before: String?, after: String?) {
        if (!before.isNullOrBlank() && !after.isNullOrBlank() && before != after)
            fields += label to "$before → $after"
    }

    compare("Data radio", old.dataRadio, dataRadio)
    if (from != null && to != null) {
        if (fields.isEmpty()) compare("Serving radio", from.signal.radio, to.signal.radio)
        compare("Operator", from.operator, to.operator)
        if (from.signal.radio == to.signal.radio) {
            compare("Serving cell", from.cellId, to.cellId)
            // Compare like with like. A missing band list alone isn't a band change.
            val reported = from.bands.isNotEmpty() && to.bands.isNotEmpty()
            fun RadioCell.bandLabel() = cellularBandLabel(signal.radio, if (reported) bands.sorted() else emptyList(), channel)
            compare("Band", from.bandLabel(), to.bandLabel())
            compare("Channel", from.channel?.toString(), to.channel?.toString())
        }
    }
    compare("Connection", old.network, network)
    compare("Voice service", old.service, service)
    fun Boolean.label() = if (this) "Data SIM" else "Other SIM"
    compare("Data SIM role", old.dataSim?.label(), dataSim?.label())
    val main = fields.firstOrNull()?.first ?: return null
    return SignalChange(elapsed, "$main changed", fields)
}
