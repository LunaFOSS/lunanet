package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType

private val speedPattern = Regex("[0-9]*([.,][0-9]*)?")
private val speedUnits = bandwidthUnits.keys.associateWith { it }

// Rates are stored as whole bytes per second. Never round a small limit down to zero.
internal fun speedBytes(value: String, unit: String): Long? {
    if (value.isEmpty() || value.length > 24 || !speedPattern.matches(value)) return null
    val speed = value.replace(',', '.').toBigDecimalOrNull() ?: return null
    return try {
        (speed * bandwidthUnits.getValue(unit).toBigDecimal()).longValueExact().takeIf { it in 1..MAX_BANDWIDTH_RATE }
    } catch (_: ArithmeticException) {
        null
    }
}

private class SpeedInput(initial: Long) {
    private var unit by mutableStateOf(bandwidthUnit(initial))
    private var value by mutableStateOf(if (initial == 0L) "" else (initial / bandwidthUnits.getValue(unit)).toString())
    private val bytes get() = speedBytes(value, unit)
    val invalid get() = value.isNotEmpty() && bytes == null

    fun clear() {
        unit = "Mbps"
        value = ""
    }

    @Composable
    fun Fields(direction: String, change: (Long?) -> Unit) {
        OutlinedTextField(value, {
            value = it
            change(bytes)
        }, Modifier.fillMaxWidth(), singleLine = true, isError = invalid,
            label = { Text("$direction limit") }, placeholder = { Text("Unlimited") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        Pick("$direction unit", unit, speedUnits, "8 Mbps is 1 MB/s. Changing the unit keeps the number you entered.") {
            unit = it
            change(bytes)
        }
    }
}

// Keep the selected units and any unfinished input when the user collapses the section.
internal class BandwidthEditor(initial: Doc) {
    private val download = SpeedInput(initial.optLong("downloadRate"))
    private val upload = SpeedInput(initial.optLong("uploadRate"))
    val problem: String? get() = if (download.invalid || upload.invalid)
        "Enter a speed from 1 B/s to ${bandwidthRateLabel(MAX_BANDWIDTH_RATE)} in whole bytes per second." else null

    @Composable
    fun Fields(cfg: Doc, draft: Doc, update: (Doc) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Caption("Matching apps and connections share each limit. Leave a field blank for no limit in that direction.")
            }
            HelpButton("How bandwidth works") {
                Line("Shared limits", "With a 10 Mbps download limit, two apps together can download up to 10 Mbps. A single app can use it all. Every matching limit applies.")
                Line("Traffic priority", "For example, set a download limit on all traffic, then give a video app High priority in a separate rule. It gets a larger share when downloads compete.")
                Line("Rule order", "The first matching rule that sets a priority wins. Inherit leaves the choice to other rules. If none set it, Luna uses Normal.")
                Line("Units", "Mbps and kbps measure bits per second. MB/s and kB/s measure bytes per second. 8 Mbps equals 1 MB/s.")
            }
        }
        download.Fields("Download") { update(draft.change("downloadRate" to it)) }
        upload.Fields("Upload") { update(draft.change("uploadRate" to it)) }
        problem?.let { RuleWarning(it) }
        HorizontalDivider()
        Pick("Traffic priority", draft.text("trafficPriority"), bandwidthPriorities) {
            update(draft.change("trafficPriority" to it.ifBlank { null }))
        }
        Caption("Priority only matters when traffic competes for a shared limit.")
        val routes = remember(cfg) { cfg.trafficRoutes() }
        Pick("Apply bandwidth controls on", draft.text("bandwidthRoute"), routes) {
            update(draft.change("bandwidthRoute" to it.ifBlank { null }))
        }
        Caption("Checks the route carrying the traffic, including backups. Routing and DNS choices stay separate.")
        if (problem != null || bandwidthFields.any { draft.has(it) }) {
            TextButton(onClick = {
                download.clear()
                upload.clear()
                update(draft.change(*bandwidthFields.map { it to null }.toTypedArray()))
            }) { Text("Clear bandwidth and priority") }
        }
    }
}
