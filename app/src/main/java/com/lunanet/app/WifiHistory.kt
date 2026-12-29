package com.lunanet.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

private const val WINDOW_MS = 15 * 60_000L
private const val GAP_MS = 8_000L

internal data class SignalReading(val at: Long, val dbm: Int, val continuous: Boolean = false)
internal data class WifiChange(val at: Long, val title: String, val fields: NetworkFields = emptyList())

// The analyzer owns these observations for one visit. Scan timestamps and
// link samples share Android's elapsed-realtime clock, even after a pause.
internal class WifiHistory {
    private val link = ArrayDeque<SignalReading>()
    private val scans = mutableMapOf<String, ArrayDeque<SignalReading>>()
    private val events = ArrayDeque<WifiChange>()
    private var previous: CurrentNetwork? = null
    private var lastMs = -1L
    private var discardThrough = -1L
    private var paused = false
    var revision by mutableIntStateOf(0)
        private set

    fun clear(nowMs: Long = lastMs) {
        link.clear()
        scans.clear()
        events.clear()
        previous = null
        discardThrough = maxOf(lastMs, nowMs)
        paused = false
        revision++
    }

    fun pause(nowMs: Long) {
        if (paused || previous == null) return
        events.add(WifiChange(nowMs, "Monitoring paused"))
        previous = null
        lastMs = nowMs
        paused = true
        revision++
    }

    fun record(nowMs: Long, network: CurrentNetwork, points: List<WifiAccessPoint>) {
        if (nowMs < lastMs) return
        val since = nowMs - WINDOW_MS
        val before = previous
        val gap = paused || before != null && nowMs - lastMs > GAP_MS
        val change = when {
            gap -> WifiChange(nowMs, "Monitoring resumed")
            before != null -> network.changeSince(before, nowMs)
            else -> null
        }
        if (change != null) events.add(change)
        while (events.isNotEmpty() && (events.first().at < since || events.size > 150)) events.removeFirst()

        // Never bridge an interruption, handoff or missing signal with a line.
        val active = network.wifi
        val prior = before?.wifi
        val level = active?.level
        val replaced = if (link.lastOrNull()?.at == nowMs) link.removeLast() else null
        if (level != null && level in -126..-1) {
            val continuous = !gap && replaced?.continuous != false && prior?.level != null && prior.level in -126..-1 &&
                prior.bssid == active.bssid && prior.ssid == active.ssid && prior.frequency == active.frequency
            link.add(SignalReading(nowMs, level, continuous))
        }
        link.trim(since, 900)

        // A cached scan can be returned many times. Plot each access point
        // only at its measurement time and never resurrect a cleared sample.
        if (gap) discardThrough = nowMs - 1
        for (point in points) {
            if (point.seenMs !in maxOf(since, discardThrough + 1)..nowMs || point.level !in -126..-1) continue
            val series = scans.getOrPut(point.bssid) { ArrayDeque() }
            if (series.isEmpty() || point.seenMs > series.last().at)
                series.add(SignalReading(point.seenMs, point.level))
        }
        scans.values.removeAll { readings ->
            readings.trim(since, 120)
            readings.isEmpty()
        }
        if (scans.size > 256) {
            for (row in scans.entries.sortedBy { it.value.last().at }.take(scans.size - 256)) scans.remove(row.key)
        }
        previous = network
        lastMs = nowMs
        paused = false
        revision++
    }

    private fun ArrayDeque<SignalReading>.trim(since: Long, limit: Int) {
        while (isNotEmpty() && (first().at < since || size > limit)) removeFirst()
    }

    fun changes(since: Long) = events.filter { it.at >= since }

    fun readings(since: Long, bssid: String? = null): List<SignalReading> {
        val series = if (bssid == null) link else scans[bssid] ?: return emptyList()
        return series.filter { it.at >= since }
    }
}

private fun CurrentNetwork.changeSince(old: CurrentNetwork, now: Long): WifiChange? {
    val fields = mutableListOf<Pair<String, String>>()
    fun compare(name: String, before: String?, after: String?) {
        if (before != after) fields.add(name to "${before ?: "Unavailable"} → ${after ?: "Unavailable"}")
    }
    val from = old.wifi
    val to = wifi
    val names = !from?.ssid.isNullOrEmpty() && !to?.ssid.isNullOrEmpty()
    val radios = from?.bssid != null && to?.bssid != null
    val channels = (from?.frequency ?: 0) > 0 && (to?.frequency ?: 0) > 0
    compare("Network", old.type.title, type.title)
    if (names || old.type != type) compare("Wi-Fi name", from?.ssid?.ifBlank { null }, to?.ssid?.ifBlank { null })
    if (radios || old.type != type) compare("Access point", from?.bssid, to?.bssid)
    if (channels || old.type != type) compare("Channel", from?.channelLabel(), to?.channelLabel())
    compare("Connection", old.status.ifEmpty { null }, status.ifEmpty { null })
    compare("Interface", old.interfaceName.ifEmpty { null }, interfaceName.ifEmpty { null })
    fun compareFields(before: NetworkFields, after: NetworkFields, addresses: Boolean) {
        fun value(text: String?) = if (addresses) text?.lines()?.sorted()?.joinToString("\n") else text
        val first = before.toMap()
        val last = after.toMap()
        for (key in first.keys + last.keys)
            compare(if (key == "Servers") "DNS servers" else key, value(first[key]), value(last[key]))
    }
    compareFields(old.addresses, addresses, true)
    compareFields(old.dns, dns, false)
    if (fields.isEmpty()) return null
    val title = when {
        old.type != type -> "${old.type.title} → ${type.title}"
        names && from?.ssid != to?.ssid -> "Wi-Fi network changed"
        radios && from?.bssid != to?.bssid -> if (names) "Roamed on ${to?.ssid}" else "Access point changed"
        channels && from != null && to != null && wifiBand(from.frequency) != wifiBand(to.frequency) -> "Band changed"
        channels && from?.frequency != to?.frequency -> "Channel changed"
        old.status != status -> "Connection status changed"
        fields.size == 1 -> "${fields.first().first} changed"
        else -> "Network settings changed"
    }
    // Attach the signal at a transition without making RSSI fluctuations events.
    compare("Signal", from?.level?.let { "$it dBm" }, to?.level?.let { "$it dBm" })
    return WifiChange(now, title, fields)
}

private fun WifiLink.channelLabel(): String? {
    if (frequency <= 0) return null
    val channel = wifiChannel(frequency) ?: return "$frequency MHz"
    return "${wifiBand(frequency).title} · Ch $channel"
}
