package com.lunanet.app

import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val clockTime = DateTimeFormatter.ofPattern("HH:mm:ss")
private val shortDate = DateTimeFormatter.ofPattern("MMM d, HH:mm")
private val fullDate = DateTimeFormatter.ofPattern("MMM d, yyyy  HH:mm:ss")

internal fun HistoryEntry.dateText(source: HistorySource? = null): String {
    val timestamp = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
    val style = when (source) {
        HistorySource.EVENTS -> if (timestamp.toLocalDate() == LocalDate.now(timestamp.zone)) clockTime else shortDate
        HistorySource.DAILY -> DateTimeFormatter.ISO_LOCAL_DATE
        null -> fullDate
    }
    return timestamp.format(style)
}

private val units = listOf("KiB", "MiB", "GiB", "TiB")

internal fun trafficBytes(value: Long): String {
    if (value < 1024) return "$value B"
    var amount = value / 1024.0
    var i = 0
    while (amount >= 1024 && i < units.lastIndex) {
        amount /= 1024
        i++
    }
    return String.format(Locale.getDefault(), "%.1f %s", amount, units[i])
}

internal fun joinFields(vararg fields: String) = fields.filter(String::isNotEmpty).joinToString("  ·  ")

internal fun historyDuration(milliseconds: Long) = when {
    milliseconds < 1000 -> "$milliseconds ms"
    milliseconds < 60_000 -> "${milliseconds / 1000} s"
    milliseconds < 3_600_000 -> "${milliseconds / 60_000} m ${milliseconds / 1_000 % 60} s"
    else -> "${milliseconds / 3_600_000} h ${milliseconds / 60_000 % 60} m"
}

internal fun requestCount(count: Int) = if (count == 1) "1 event" else "$count events"

internal fun activityNetworkLabel(value: String) = when (value) {
    "wifi" -> "Wi-Fi"
    "mobile" -> "Mobile data"
    "ethernet" -> "Ethernet"
    "other" -> "Other network"
    "offline" -> "Offline"
    else -> value
}

internal fun activityRouteLabel(value: String) = when {
    value == LOCAL_ANSWER -> LOCAL_ANSWER_LABEL
    value == "direct" -> "Direct (no VPN)"
    value == "lan" -> "Local network"
    value == "block" -> "Blocked"
    value.startsWith("provider:") -> value.removePrefix("provider:")
    value.startsWith("group:") -> value.removePrefix("group:")
    else -> value
}

internal val HistoryEntry.statusLabel get() = when {
    activeSnapshot -> "Active when saved"
    stoppedByBudget -> "Stopped by budget"
    else -> activityStatus(status)
}

internal fun activityStatus(value: String) = when (value) {
    "closed" -> "Completed"
    "failed" -> "Failed"
    "blocked" -> "Blocked"
    "active" -> "Active"
    else -> value
}

internal fun HistoryField.display(value: String, labels: Map<String, String>) = when (this) {
    HistoryField.APP -> labels[value] ?: value.ifEmpty { "Unknown app" }
    HistoryField.DEVICE -> if (value.isEmpty()) "No saved device" else labels[deviceLabelKey(value)] ?: "Device · ${value.take(8)}"
    HistoryField.DEVICE_SERVICE -> if (value.isEmpty()) "No saved service"
        else labels[deviceLabelKey(value)] ?: "Service · ${value.substringAfter('/').take(8)}"
    HistoryField.DEVICE_PATH -> if (value.isEmpty()) "No device path"
        else labels[deviceLabelKey(value)] ?: "Device path · ${value.substringAfterLast('/')}"
    HistoryField.DEVICE_IP -> value.ifEmpty { "No device IP" }
    HistoryField.DEVICE_RESULT -> DeviceObservation.entries.find { it.name == value }?.title ?: "No observation"
    HistoryField.VIRTUAL_IP -> value.ifEmpty { "No virtual IP" }
    HistoryField.CATEGORY -> value.ifEmpty { "Unknown (no name)" }
    HistoryField.COUNTRY -> countryLabel(value)
    HistoryField.RADAR_SAMPLE -> if (value in radarRegions) countryLabel(value) else ""
    HistoryField.DNS_RESPONSE -> if (value.isEmpty()) HistoryFilter.CONNECTIONS.title else DnsResponse.valueOf(value).title
    HistoryField.DIRECT_STATE -> DirectState.entries.find { it.name == value }?.title ?: "No direct activity"
    HistoryField.DIRECT_REASON -> DirectReason.entries.find { it.name == value }?.title ?: "No direct activity"
    HistoryField.DIRECT_IP -> value.ifEmpty { "No direct IP recorded" }
    HistoryField.DNS_SOURCE -> dnsSourceLabel(value)
    HistoryField.DNS_PATH -> dnsPathLabel(value)
    HistoryField.DNS_TRANSPORT -> dnsTransportLabel(value)
    HistoryField.DNS_RESOLVER -> value.ifEmpty { "No server recorded" }
    HistoryField.DNS_RULE -> value.ifEmpty { "No DNS rule recorded" }
    HistoryField.PROTECTION -> value.ifEmpty { "No route restricted" }
    HistoryField.DNS_ATTEMPT -> DnsAttempt.entries.find { it.name == value }?.title ?: "No lookup"
    HistoryField.TUNNEL -> activityRouteLabel(value)
    HistoryField.STATUS -> activityStatus(value)
    HistoryField.NETWORK -> activityNetworkLabel(value)
    HistoryField.PROTOCOL -> value.uppercase()
    else -> value
}.ifEmpty { "Unknown" }

internal fun TrafficSummary.domainStats(metric: HistoryOrder) = joinFields(
    if (metric != HistoryOrder.COUNT) requestCount(count) else "",
    if (metric != HistoryOrder.BYTES) trafficBytes(up + down) else "",
    when (lookups) {
        0 -> ""
        1 -> "1 DNS lookup"
        else -> "$lookups DNS lookups"
    },
    if (blocked > 0 && metric != HistoryOrder.BLOCKED) "$blocked blocked" else "",
    if (failed > 0 && metric != HistoryOrder.FAILED) "$failed failed" else "",
)

@Suppress("DEPRECATION")
internal fun PackageManager.labelForApp(name: String): String {
    if (name.isEmpty()) return "Unknown app"
    return try {
        getApplicationLabel(getApplicationInfo(name, 0)).toString().lineSequence().first().ifBlank { name }
    } catch (_: PackageManager.NameNotFoundException) {
        name
    } catch (_: SecurityException) {
        name
    }
}

@Composable
internal fun rememberAppNames(packages: Set<String>): Map<String, String> {
    val manager = LocalContext.current.packageManager
    val labels by produceState<Map<String, String>>(emptyMap(), manager, packages) {
        val previous = value
        value = withContext(Dispatchers.IO) {
            packages.associateWith { previous[it] ?: manager.labelForApp(it) }
        }
    }
    return labels
}

@Composable
internal fun appDisplayName(packageName: String): String =
    rememberAppNames(setOf(packageName))[packageName] ?: packageName.ifEmpty { "Unknown app" }
