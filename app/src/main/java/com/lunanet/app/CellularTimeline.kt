package com.lunanet.app

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

@Composable
internal fun CellularTimeline(history: CellularHistory) {
    var minutes by rememberSaveable { mutableIntStateOf(2) }
    val frame = history.latest
    if (frame == null) return Caption("Waiting for cellular readings.")
    val since = frame.elapsed - minutes * 60_000L
    val origin = frame.time - frame.elapsed
    val colors = MaterialTheme.colorScheme
    val series = remember(history, frame, minutes, colors) {
        val palette = colors.signalPalette()
        val order = listOf("LTE", "5G NR", "WCDMA", "GSM", "TD-SCDMA", "CDMA")
        history.readings(since).map { (radio, readings) ->
            val index = order.indexOf(radio).coerceAtLeast(0)
            SignalSeries(radio, readings, palette[index], index)
        }.sortedBy { it.marker }
    }
    val changes = remember(history, frame, minutes) { history.changes(since) }
    PageColumns(first = {
        Panel {
            SignalWindow(minutes) { minutes = it }
            if (series.isEmpty()) Caption("No new readings in this period. Check Signal for the latest values from Android.")
            else {
                SignalChart(series, since, frame.elapsed, origin, changes, "Cellular",
                    ceiling = -40, floor = -120, endLabel = "Last check")
                Caption(buildString {
                    append("Higher is stronger. Gaps can mean a change or a delay between measurements.")
                    if (changes.isNotEmpty()) append(" Dotted lines mark changes.")
                })
                for (row in series) key(row.name) {
                    HorizontalDivider()
                    SignalLegend(row, frame.elapsed, origin)
                }
            }
            if (frame.signalStamp == null && frame.signals.isNotEmpty())
                Caption("Android omitted measurement times. Points show when Luna first observed a value or saw it change.")
        }
    }, second = {
        Section("Observed changes")
        if (changes.isEmpty()) Caption("No changes observed in the last $minutes minutes.")
        else SignalChanges(changes, origin)
        Caption("Cell changes appear when Android reports a new serving cell. Short transitions can be missed. History stays in memory for up to 15 minutes during this visit.")
    })
}
