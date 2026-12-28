package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun HistoryTitle(label: String, modifier: Modifier = Modifier, maxLines: Int = 1) {
    Text(label, modifier, style = MaterialTheme.typography.titleMedium,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

private fun TrafficSummary.metricLabel(metric: HistoryOrder): String = when (metric) {
    HistoryOrder.SENT -> "${trafficBytes(up)} sent"
    HistoryOrder.RECEIVED -> "${trafficBytes(down)} received"
    HistoryOrder.COUNT -> requestCount(count)
    HistoryOrder.BLOCKED -> "$blocked blocked"
    HistoryOrder.FAILED -> "$failed failed"
    HistoryOrder.DURATION -> historyDuration(duration)
    else -> trafficBytes(up + down)
}

@Composable
internal fun CountryTraffic(view: HistoryView, result: HistoryResult, metric: HistoryOrder, open: (String) -> Unit) {
    val values = remember(result.groups, metric) {
        result.groups.filter { it.name in countryCodes && it.summary.count > 0 }
            .associate { it.name to it.summary.metric(metric) }
    }
    if (values.isEmpty()) {
        Caption("No public IPs with a known country in this view.")
        return
    }
    val selected = view.selectedCountry?.takeIf { it in values }
    val group = selected?.let { code -> result.groups.first { it.name == code } }
    Panel {
        TrafficMap(values, selected, view.map) { view.selectedCountry = it }
        if (group == null) {
            val count = if (values.size == 1) "1 country" else "${values.size} countries"
            HistoryCaption("$count · Tap a country to see its traffic")
        } else Line(countryLabel(group.name), group.summary.metricLabel(metric),
            onClick = { open(group.name) }) { Icon(Icons.Outlined.ChevronRight, "Show records") }
    }
}

@Composable
internal fun GroupRow(
    group: HistoryGroup, title: String, query: HistoryQuery, metric: HistoryOrder, max: Long,
    stacked: Boolean, report: ((ReportSubject) -> Unit)? = null, open: () -> Unit,
) {
    val value = group.summary.metricLabel(metric)
    val stats = if (query.usesCatalog) group.summary.domainStats(metric) else ""
    val field = query.group
    val action = if (query.opensServices) "Show services" else "Show records"
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = action, onClick = open)
        .padding(vertical = 8.dp)) {
        Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (field == HistoryField.APP) ReportAppIcon(group.name, title, report)
            if (field == HistoryField.DNS_RESPONSE && group.name.isNotEmpty()) {
                val response = DnsResponse.valueOf(group.name)
                DnsResponseIcon(response, response.meaning)
            }
            if ((query.usesCatalog || field == HistoryField.DOMAIN || field == HistoryField.DESTINATION) &&
                (group.summary.inferred > 0 || (group.previous?.inferred ?: 0) > 0)) {
                InferredMarker("Includes inferred names")
            }
            Column(Modifier.weight(1f)) {
                if (stacked) {
                    HistoryTitle(title, maxLines = 2)
                    Caption(if (stats.isEmpty()) value else joinFields(value, stats))
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HistoryTitle(title, Modifier.weight(1f), maxLines = 2)
                        Text(value, style = MaterialTheme.typography.labelLarge)
                    }
                    if (stats.isNotEmpty()) HistoryCaption(stats)
                }
                group.previous?.let { HistoryCaption("Previous period  ·  " + it.metricLabel(metric)) }
            }
            if (field != HistoryField.APP && report != null) field.reportSubject(group.name)?.let { subject ->
                CompactAction("Network report for $title", Icons.Outlined.Assessment) { report(subject) }
            }
        }
        Spacer(Modifier.height(5.dp))
        val fraction = group.summary.metric(metric).toFloat() / max
        Box(Modifier.fillMaxWidth().height(3.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(MaterialTheme.colorScheme.primary))
        }
    }
}

@Composable
internal fun InferredMarker(description: String) {
    Text("≈", Modifier.semantics { contentDescription = description },
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun HistoryRow(
    entry: HistoryEntry, source: HistorySource, appLabel: String, stacked: Boolean,
    report: ((ReportSubject) -> Unit)? = null, routeNote: String = "", bookmarked: Boolean = false, open: () -> Unit,
) = with(entry) {
    val daily = source == HistorySource.DAILY
    val subtitle = when {
        daily -> joinFields(dateText(source), activityNetworkLabel(network), if (route == "block") "" else activityRouteLabel(connection),
            if (sessionOnly) "Session only" else "")
        dns -> domain.ifBlank { "Name unavailable" }
        device != null -> {
            val path = if (device.pathCount > 1 && routeNote.isEmpty()) device.route else ""
            when {
                device.service.isNotEmpty() -> joinFields(device.name, device.service, path)
                inferred -> joinFields(destination, device.name, path)
                else -> joinFields(device.name, destination, path)
            }
        }
        else -> destination.ifBlank { "Unknown destination" }
    }
    val outcome = when {
        daily -> joinFields(if (blocked > 0) "$blocked blocked" else "", if (failed > 0) "$failed failed" else "")
        status == "closed" -> ""
        else -> statusLabel
    }
    val service = if (daily || dns) "" else listOf(
        applicationProtocol.ifEmpty { protocol.uppercase() },
        if (destPort > 0) destPort.toString() else ""
    ).filter { it.isNotEmpty() }.joinToString(" ")
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Show details", onClick = open)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ReportAppIcon(app, appLabel, report)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HistoryTitle(appLabel, Modifier.weight(1f))
                if (bookmarked) Icon(Icons.Filled.Bookmark, "Bookmarked", Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.primary)
                if (!stacked) {
                    if (!daily && bytes > 0) HistoryCaption(trafficBytes(bytes))
                    if (daily) Text(trafficBytes(bytes), style = MaterialTheme.typography.labelLarge)
                    else HistoryCaption(dateText(source))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!daily && !dns && ip.isNotEmpty()) {
                    val code = rememberCountry(ip)
                    if (code in countryCodes) Text(countryFlag(code),
                        Modifier.semantics { contentDescription = countryName(code) },
                        style = MaterialTheme.typography.bodySmall)
                }
                if (!daily && inferred && device?.service.isNullOrEmpty()) InferredMarker("Inferred name")
                Text(subtitle, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (stacked) 2 else 1, overflow = TextOverflow.Ellipsis)
                if (!stacked && dns) DnsLookupStatus(entry)
                if (!stacked && service.isNotEmpty() && (outcome.isEmpty() || applicationProtocol.isNotEmpty())) HistoryCaption(service)
                if (!stacked && !daily && outcome.isNotEmpty()) EventStatus(outcome, status)
            }
            if (routeNote.isNotEmpty()) HistoryCaption(routeNote)
            if (dns && !daily) {
                val summary = remember(details) { dnsCheckSummary() }
                if (summary.isNotEmpty()) HistoryCaption(summary)
            }
            val bandwidth = remember(details) { bandwidthNote() }
            if (bandwidth.isNotEmpty()) HistoryCaption(bandwidth)
            if (stacked || (daily && outcome.isNotEmpty())) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (dns) DnsLookupStatus(entry)
                    if (stacked && service.isNotEmpty()) HistoryCaption(service)
                    if (stacked && !daily && bytes > 0) HistoryCaption(trafficBytes(bytes))
                    if (outcome.isNotEmpty()) EventStatus(outcome, status)
                    if (stacked) HistoryCaption(if (daily) trafficBytes(bytes) else dateText(source))
                }
            }
        }
    }
}

@Composable
private fun DnsLookupStatus(entry: HistoryEntry) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val response = requireNotNull(entry.dnsResponse)
        DnsResponseIcon(response, response.description)
        HistoryCaption("DNS lookup")
    }
}

@Composable
private fun EventStatus(label: String, status: String) {
    Text(label, style = MaterialTheme.typography.labelLarge,
        color = if (status == "active") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
}
