package com.lunanet.app

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun WifiHistoryContent(
    history: WifiHistory, nowMs: Long, selected: List<WifiAccessPoint>,
    toggle: (WifiAccessPoint) -> Unit, choose: () -> Unit,
) {
    var minutes by rememberSaveable { mutableIntStateOf(2) }
    val since = nowMs - minutes * 60_000L
    val origin = remember(history) { System.currentTimeMillis() - SystemClock.elapsedRealtime() }
    val colors = MaterialTheme.colorScheme
    val series = remember(history, history.revision, since, selected.toList(), colors) {
        val palette = colors.signalPalette()
        buildList {
            add(SignalSeries("Wi-Fi connection", history.readings(since), palette[0], 0))
            for ((i, point) in selected.withIndex())
                add(SignalSeries(point.name, history.readings(since, point.bssid), palette[i + 1], i + 1, discrete = true))
        }
    }
    val changes = remember(history, history.revision, since) { history.changes(since) }
    var clear by rememberMenuState(false)
    PageColumns(first = {
        Panel {
            SignalWindow(minutes) { minutes = it }
            if (series.all { it.readings.isEmpty() }) {
                Text("No Wi-Fi readings in this period", Modifier.padding(vertical = 8.dp))
                Caption("Connect to Wi-Fi or choose nearby access points to compare their signals.")
            } else {
                SignalChart(series, since, nowMs, origin, changes, "Wi-Fi")
                Caption(buildString {
                    append("Higher is stronger.")
                    if (series.first().readings.isNotEmpty()) append(" The line follows active Wi-Fi.")
                    if (selected.isNotEmpty()) append(" Shapes mark individual scans.")
                    if (changes.isNotEmpty()) append(" Dotted lines mark network changes or pauses.")
                })
            }
            for ((i, row) in series.withIndex()) {
                val point = selected.getOrNull(i - 1)
                HorizontalDivider()
                key(point?.bssid) {
                    SignalLegend(row, nowMs, origin, point?.bssid.orEmpty(), action = if (point == null) null else ({
                        CompactAction("Remove ${point.name} · ${point.bssid}", Icons.Outlined.Close) { toggle(point) }
                    }))
                }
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
        else SignalChanges(changes, origin)
        Caption("Signal and network changes stay in memory for up to 15 minutes while this tool is open.")
        TextButton(onClick = { clear = true }) { Text("Clear session history") }
    })
    if (clear) DecisionDialog("Clear session history?", "Remove signal readings and network changes from this session. " +
        "Luna will keep your comparisons and continue taking readings.", "Clear", { clear = false }) {
        clear = false
        history.clear(SystemClock.elapsedRealtime())
    }
}
