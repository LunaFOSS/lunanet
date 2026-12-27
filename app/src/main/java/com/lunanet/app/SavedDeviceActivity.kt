package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private fun TrafficSummary.deviceCounts() = joinFields(requestCount(count),
    if (blocked > 0) "$blocked blocked" else "", if (failed > 0) "$failed failed" else "")

@Composable
internal fun CurrentDeviceActivity(app: NetApplication, device: Doc, profile: Doc) = key(device.id) {
    val state by app.history.state.collectAsStateWithLifecycle()
    val latest by rememberUpdatedState((state.events as? LiveHistoryRows)?.open.orEmpty())
    val active by produceState(emptyMap<String, ActiveDevicePath>()) {
        val rates = DeviceRates(device.id)
        snapshotFlow { latest }.collect { rows ->
            value = withContext(Dispatchers.Default) { rates.sample(rows) }
        }
    }
    var request by rememberMenuState<ReportRequest?>(null)
    if (active.isNotEmpty()) {
        val order = remember(device) { device.devicePaths().map { it.text("route") } }
        Section("Active now")
        Panel {
            for ((key, path) in active.entries.sortedBy { order.indexOf(it.value.routeId) }) {
                val count = if (path.count == 1) "1 connection" else "${path.count} connections"
                val services = path.services.sorted().joinToString(limit = 3, truncated = "…")
                val speed = if (path.sampled) joinFields("↓ ${trafficBytes(path.downSpeed)}/s",
                    "↑ ${trafficBytes(path.upSpeed)}/s") else ""
                Line(path.title, joinFields(count, services), description = speed, onClick = {
                    val query = groupSelector(HistoryField.DEVICE_PATH, key)
                        .copy(filters = setOf(HistoryFilter.ACTIVE, HistoryFilter.CONNECTIONS))
                    request = ReportRequest(null, query, mapOf(deviceLabelKey(key) to path.title),
                        recordsTitle = "Active connections")
                })
            }
        }
    }
    request?.let { StandaloneReport(app, profile, it) { request = null } }
}

@Composable
internal fun SavedServiceActivity(app: NetApplication, device: Doc, service: Doc, profile: Doc) {
    var show by rememberMenuState(false, device.id to service.id)
    Line("Service report", "Activity, apps and routes", Icons.Outlined.Assessment, { show = true })
    if (show) {
        val request = retain(device.id, service.id) {
            val key = deviceServiceKey(device.id, service.id)
            val title = joinFields(service.name, device.name, device.text("virtual"))
            ReportRequest(ReportSubject(HistoryField.DEVICE_SERVICE, key), HistoryQuery(),
                mapOf(deviceLabelKey(key) to title))
        }
        StandaloneReport(app, profile, request) { show = false }
    }
}

@Composable
internal fun SavedDeviceActivity(app: NetApplication, device: Doc, profile: Doc) = key(device.id) {
    val state by app.history.state.collectAsStateWithLifecycle()
    val latest by rememberUpdatedState(state.events)
    val totals by produceState<DeviceTraffic?>(null) {
        val history = DeviceHistory(device.id)
        snapshotFlow { latest }.collect { rows ->
            value = withContext(Dispatchers.Default) { history.update(rows) { ensureActive() } }
        }
    }
    var request by rememberMenuState<ReportRequest?>(null)
    Section("Activity")
    val stats = totals
    if (state.error != null) Caption(requireNotNull(state.error))
    if (!state.ready && state.error == null) HistoryProgress(state)
    if (stats == null) {
        if (state.ready) LinearProgressIndicator(Modifier.fillMaxWidth())
    } else if (stats.connections.count + stats.lookups.count == 0) {
        if (state.ready) Caption("No activity for this device in History.")
    } else {
        val subject = ReportSubject(HistoryField.DEVICE, device.id)
        fun open(title: String, query: HistoryQuery) {
            request = ReportRequest(null, query, stats.labels, recordsTitle = title)
        }
        Panel {
            val transfers = stats.connections
            if (transfers.count > 0) {
                Line("Connections", transfers.deviceCounts(), Icons.Outlined.History,
                    { open("Connections", subject.query.withKind(HistoryFilter.CONNECTIONS)) })
                DetailField("Downloaded", trafficBytes(transfers.down))
                DetailField("Uploaded", trafficBytes(transfers.up))
            }
            if (stats.lookups.count > 0) Line("DNS lookups", stats.lookups.deviceCounts(), onClick = {
                open("DNS lookups", subject.query.withKind(HistoryFilter.DNS))
            })
            HorizontalDivider()
            Line("Device report", "Trends, apps and routes", Icons.Outlined.Assessment, {
                request = ReportRequest(subject, HistoryQuery(), stats.labels)
            })
        }
        val namedServices = stats.services.keys.any { it.isNotEmpty() }
        val multiple = remember(device) { device.devicePaths().size > 1 }
        val showPaths = stats.paths.isNotEmpty() && (multiple || stats.paths.size > 1)
        if (stats.observations.isNotEmpty() || namedServices || showPaths) DisclosureGroup {
            @Composable
            fun Breakdown(title: String, field: HistoryField, groups: Map<String, DeviceTraffic.Group>, other: String) {
                Disclosure(title, trafficBytes(stats.connections.up + stats.connections.down)) {
                    val sorted = groups.entries.sortedByDescending { it.value.summary.run { up + down } }
                    for ((key, group) in sorted) {
                        val label = group.name.ifBlank { other }
                        val summary = group.summary
                        Line(label, summary.deviceCounts(), description = joinFields(
                            "↓ ${trafficBytes(summary.down)}", "↑ ${trafficBytes(summary.up)}"), onClick = {
                            val filter = groupSelector(field, key).withKind(HistoryFilter.CONNECTIONS)
                            open(label, if (key.isEmpty()) subject.scope(filter) else filter)
                        })
                    }
                }
            }
            if (showPaths) Breakdown("Traffic by path", HistoryField.DEVICE_PATH, stats.paths, "No path used")
            if (namedServices) Breakdown("Traffic by service", HistoryField.DEVICE_SERVICE, stats.services, "Other connections")
            if (stats.observations.isNotEmpty()) {
                val recent = stats.observations.entries.sortedByDescending { it.value }
                Disclosure("Observed responses", recent.first().key.title) {
                    Caption("Latest observations in History. A failed attempt may reflect a network problem.")
                    for ((observation, time) in recent) {
                        Line(observation.title, timestamp(time), onClick = {
                            open(observation.title, subject.scope(groupSelector(HistoryField.DEVICE_RESULT, observation.name)))
                        })
                    }
                }
            }
        }
    }
    request?.let { StandaloneReport(app, profile, it) { request = null } }
}
