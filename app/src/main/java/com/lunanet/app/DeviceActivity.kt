package com.lunanet.app

import java.time.ZoneId

internal class DeviceTraffic(base: DeviceTraffic? = null) {
    data class Group(val name: String, val summary: TrafficSummary = TrafficSummary())

    val connections: TrafficSummary = base?.connections?.copy() ?: TrafficSummary()
    val lookups: TrafficSummary = base?.lookups?.copy() ?: TrafficSummary()
    val services: MutableMap<String, Group> = base?.services.copyGroups()
    val paths: MutableMap<String, Group> = base?.paths.copyGroups()
    val labels: MutableMap<String, String> = base?.labels.orEmpty().toMutableMap()
    val observations: MutableMap<DeviceObservation, Long> = base?.observations.orEmpty().toMutableMap()

    private fun Map<String, Group>?.copyGroups() = orEmpty().mapValuesTo(linkedMapOf()) { (_, group) ->
        group.copy(summary = group.summary.copy())
    }

    fun add(row: HistoryEntry) {
        val device = requireNotNull(row.device)
        device.addLabels(labels)
        if (row.dns) {
            lookups.add(row)
            return
        }
        connections.add(row)
        services.getOrPut(device.serviceKey) { Group(device.service) }.summary.add(row)
        paths.getOrPut(device.pathKey) { Group(device.pathTitle) }.summary.add(row)
        val result = row.deviceObservation ?: return
        val delay = when (result) {
            DeviceObservation.REPLY -> device.firstReceivedMs
            DeviceObservation.TCP -> device.openMs
            DeviceObservation.FAILURE -> row.duration
        }
        if (delay >= 0) observations[result] = maxOf(observations[result] ?: 0L, row.time + delay)
    }
}

internal fun deviceTraffic(id: String, rows: List<HistoryEntry>, checkActive: (() -> Unit)? = null): DeviceTraffic {
    val query = HistoryQuery(exact = mapOf(HistoryField.DEVICE to id))
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val totals = DeviceTraffic()
    query.forEachMatch(rows, HistoryScan(now, zone), requireNotNull(query.window(now, zone)), checkActive, totals::add)
    return totals
}

// The archive is immutable between completions. Live counters must replace
// the previous poll, never accumulate into the retained traffic totals.
internal class DeviceHistory(private val id: String) {
    private var archive: List<HistoryEntry>? = null
    private var completed = DeviceTraffic()

    fun update(rows: List<HistoryEntry>, checkActive: () -> Unit): DeviceTraffic {
        val closed = (rows as? LiveHistoryRows)?.closed ?: rows
        if (closed !== archive) {
            completed = deviceTraffic(id, closed, checkActive)
            archive = closed
        }
        if (rows !is LiveHistoryRows) return completed
        var result: DeviceTraffic? = null
        for (row in rows.open) {
            if (row.device?.id != id) continue
            if (result == null) result = DeviceTraffic(completed)
            result.add(row)
        }
        return result ?: completed
    }
}

internal class ActiveDevicePath(val routeId: String, val title: String) {
    val services = linkedSetOf<String>()
    var count = 0
    var sampled = false
    var downSpeed = 0L
    var upSpeed = 0L
}

internal class DeviceRates(private val id: String) {
    private class Sample(val duration: Long, val up: Long, val down: Long)
    private var previous = emptyMap<String, Sample>()

    // Sample individual flows. A stream closing or a new one opening must
    // never subtract its lifetime total from another connection's speed.
    fun sample(open: List<HistoryEntry>): Map<String, ActiveDevicePath> {
        val paths = linkedMapOf<String, ActiveDevicePath>()
        val next = mutableMapOf<String, Sample>()
        for (row in open) {
            val device = row.device ?: continue
            if (device.id != id || row.dns || row.status != "active" || row.activeSnapshot) continue
            val key = device.pathKey
            if (key.isEmpty()) continue
            val path = paths.getOrPut(key) { ActiveDevicePath(device.routeId, device.pathTitle) }
            path.count++
            path.services += device.service.ifBlank { "${row.protocol.uppercase()} ${row.destPort}" }
            next[row.id] = Sample(row.duration, row.up, row.down)
            val last = previous[row.id] ?: continue
            val elapsed = row.duration - last.duration
            if (elapsed <= 0 || row.up < last.up || row.down < last.down) continue
            path.sampled = true
            path.downSpeed += ((row.down - last.down) * 1000.0 / elapsed).toLong()
            path.upSpeed += ((row.up - last.up) * 1000.0 / elapsed).toLong()
        }
        previous = next
        return paths
    }
}
