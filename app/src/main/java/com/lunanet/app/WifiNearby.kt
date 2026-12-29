package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal class NearbyOptions {
    var query by mutableStateOf("")
    var group by mutableStateOf(true)
    var sort by mutableStateOf("level")
    val expanded = mutableStateMapOf<String, Boolean>()

    fun networks(points: List<WifiAccessPoint>): List<List<WifiAccessPoint>> {
        val term = query.trim()
        val matches = points.filter {
            it.name.contains(term, true) || it.bssid.contains(term, true) || it.security.contains(term, true)
        }
        val sorted = when (sort) {
            "name" -> matches.sortedWith(compareBy<WifiAccessPoint> { it.name.lowercase() }.thenByDescending { it.level })
            "frequency" -> matches.sortedBy { it.frequency }
            "recent" -> matches.sortedByDescending { it.seenMs }
            else -> matches.sortedByDescending { it.level }
        }
        // Hidden networks have no shared name. Never collapse them together.
        return sorted.groupBy { if (group && it.ssid.isNotBlank()) "name:${it.ssid}" else it.bssid }.values.toList()
    }
}

@Composable
internal fun ColumnScope.NearbyNetworks(
    survey: WifiSurvey, options: NearbyOptions, header: @Composable () -> Unit, open: (WifiAccessPoint) -> Unit,
) {
    val networks = remember(survey.points, options.query, options.group, options.sort) { options.networks(survey.points) }
    val connected = survey.network?.wifi?.bssid
    SheetList {
        item { header() }
        if (survey.scan?.available != true) return@SheetList
        item {
            Spacer(Modifier.height(12.dp))
            SearchField("Name, BSSID or security", options.query) { options.query = it }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(options.group, { options.group = !options.group }, { Text("Group by name") })
                var sort by rememberMenuState(false)
                val order = mapOf("level" to "Strongest", "name" to "Name", "frequency" to "Frequency", "recent" to "Newest")
                AssistChip({ sort = true }, { Text(order.getValue(options.sort)) },
                    trailingIcon = { Icon(Icons.Outlined.ExpandMore, "Sort by") })
                if (sort) PickOptions("Sort by", options.sort, order, close = { sort = false }) { options.sort = it }
            }
            if (networks.isEmpty() && options.query.isNotBlank()) Caption("No matching access points.")
            else if (networks.isNotEmpty()) Caption("Open an access point to compare up to three signals in History.")
            Spacer(Modifier.height(8.dp))
        }
        for (group in networks) {
            if (group.size > 1) {
                val name = group.first().ssid
                val expanded = options.expanded[name] == true
                item(key = "name:$name") {
                    HorizontalDivider()
                    val bands = group.map { it.band }.distinct().sorted().joinToString(", ") { it.title }
                    val summary = joinFields(if (group.any { it.bssid == connected }) "Connected" else "",
                        "${group.size} access points", bands, "Best ${group.maxOf { it.level }} dBm")
                    Line(name, summary, onClick = { options.expanded[name] = !expanded }) {
                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                            if (expanded) "Collapse" else "Expand")
                    }
                }
                if (!expanded) continue
            }
            items(group, key = { it.bssid }) { point ->
                HorizontalDivider()
                val band = point.band.title
                val channel = point.channel?.let { "Ch $it" } ?: "${point.frequency} MHz"
                val status = when {
                    point.bssid == connected -> "Connected"
                    survey.selected.any { it.bssid == point.bssid } -> "Comparing"
                    else -> ""
                }
                val name = if (group.size == 1) point.name else point.bssid
                val detail = joinFields(status, band, channel, point.widthLabel, "${point.level} dBm")
                val address = if (group.size == 1) point.bssid else ""
                Line(name, detail, onClick = { open(point) },
                    description = joinFields(address, point.security, seenAgo(survey.nowMs, point.seenMs)))
            }
        }
    }
}

@Composable
internal fun AccessPointDetails(
    survey: WifiSurvey, point: WifiAccessPoint, live: Boolean, close: () -> Unit, compare: () -> Unit,
) {
    val comparing = survey.selected.any { it.bssid == point.bssid }
    val full = !comparing && survey.selected.size >= 3
    Sheet("Access point", close) {
        Panel {
            val status = if (survey.network?.wifi?.bssid == point.bssid) "Connected" else ""
            Line(point.name, joinFields(status, point.band.title, "${point.level} dBm"), Icons.Outlined.Wifi)
            HorizontalDivider()
            CopyAddress("BSSID", point.bssid)
            MacVendorDetails(point.bssid)
            Line("Last seen", seenAgo(survey.nowMs, point.seenMs))
            if (!live) Caption("Missing from the latest results. Showing the last reading.")
        }
        FilledTonalButton(compare, enabled = !full) {
            Text(if (comparing) "Remove from comparison" else "Compare in History")
        }
        if (full) Caption("Remove an access point in History to compare another one.")
        Panel {
            val channel = point.channel?.let { "Channel $it" }.orEmpty()
            Line("Primary frequency", joinFields(channel, "${point.frequency} MHz"))
            Line("Channel width", point.widthLabel)
            if (point.center0 > 0) Line("Center frequency",
                joinFields("${point.center0} MHz", if (point.center1 > 0) "${point.center1} MHz" else ""))
            point.standard?.let { Line("Standard", it) }
            Line("Security", point.security)
        }
    }
}
