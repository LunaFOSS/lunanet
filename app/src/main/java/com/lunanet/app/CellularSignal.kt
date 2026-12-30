package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun RatingGuide() {
    Text("Luna ratings", style = MaterialTheme.typography.titleSmall)
    Text("These are the minimum values for Fair, Good and Excellent, in that order. Lower readings are Poor.")
    for (scale in CellularScale.entries) {
        Spacer(Modifier.height(8.dp))
        Text(scale.title, style = MaterialTheme.typography.labelLarge)
        Text("${scale.fair}  /  ${scale.good}  /  ${scale.excellent} ${scale.unit}")
    }
    Spacer(Modifier.height(8.dp))
    Text("Ratings are approximate. Network congestion can slow down even an excellent connection.")
}

@Composable
internal fun SignalFields(signal: RadioSignal) {
    val nr = signal.radio == "5G NR"
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(signal.radio, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (signal.dbm != null || signal.rsrq != null || signal.snr != null) HistoryCaption("Luna rating")
    }
    val power = when (signal.radio) {
        "LTE" -> "Power · RSRP"
        "5G NR" -> "Power · SS-RSRP"
        else -> "Power"
    }
    SignalPower(signal, power)
    signal.rsrq?.let { RatedReading(if (nr) "Quality · SS-RSRQ" else "Quality · RSRQ", it, CellularScale.QUALITY) }
    signal.snr?.let { RatedReading(if (nr) "Signal to noise · SS-SINR" else "Signal to noise · RSSNR", it, CellularScale.RATIO) }
    signal.rssi?.let { DetailField("RSSI", "$it dBm") }
    signal.timingAdvance?.let { DetailField("Timing advance", it.toString()) }
    signal.androidLevel?.let { level ->
        val rating = when (level) {
            1 -> "Poor"
            2 -> "Fair"
            3 -> "Good"
            4 -> "Excellent"
            else -> "None or unknown"
        }
        DetailField("Android rating", "$rating · $level/4", MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SignalPower(signal: RadioSignal, title: String) {
    val value = signal.dbm ?: return
    val scale = signal.powerScale
    if (scale == null) DetailField(title, "$value dBm") else RatedReading(title, value, scale)
}

@Composable
private fun RatedReading(title: String, value: Int, scale: CellularScale) {
    val rating = scale.rating(value)
    val colors = MaterialTheme.colorScheme
    val tint = when (rating) {
        CellularRating.POOR -> colors.error
        CellularRating.FAIR -> colors.signalPalette()[2]
        CellularRating.GOOD, CellularRating.EXCELLENT -> colors.signalPalette()[5]
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryCaption(title, Modifier.weight(0.4f))
        FlowRow(Modifier.weight(0.6f), horizontalArrangement = Arrangement.SpaceBetween) {
            SelectionContainer {
                Text("$value ${scale.unit}", Modifier.padding(end = 6.dp), style = MaterialTheme.typography.bodyMedium)
            }
            Text(rating.label, color = tint, style = MaterialTheme.typography.labelLarge)
        }
    }
}
