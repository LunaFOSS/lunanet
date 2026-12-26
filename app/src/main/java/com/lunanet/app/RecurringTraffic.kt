package com.lunanet.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

private const val VISIT_WINDOW_MS = 2_000L
private const val MIN_INTERVAL_MS = 10_000L
private const val MIN_INTERVALS = 4

internal class RecurringTraffic(
    val events: List<HistoryEntry>,
    val visits: Int,
    val interval: Long,
    val shortest: Long,
    val longest: Long,
) {
    val latest = events.first()
    val total = TrafficSummary()
    var background = 0
        private set
    var knownActivity = 0
        private set
    var screenOff = 0
        private set
    var knownScreen = 0
        private set

    init {
        for (event in events) {
            total.add(event)
            if (event.background != null) knownActivity++
            if (event.background == true) background++
            if (event.screenOn != null) knownScreen++
            if (event.screenOn == false) screenOff++
        }
    }

    // The evidence is the exact run. The reusable filter follows this service across runs.
    fun query() = with(latest) {
        HistoryQuery(
            filters = buildSet {
                add(if (dns) HistoryFilter.DNS else HistoryFilter.CONNECTIONS)
                if (domain.isEmpty()) add(HistoryFilter.IP_ONLY)
            },
            exact = buildMap {
                put(HistoryField.APP, app)
                put(if (domain.isEmpty()) HistoryField.IP else HistoryField.DOMAIN, destination)
                if (protocol.isNotEmpty()) put(HistoryField.PROTOCOL, protocol)
                if (destPort != 0) put(HistoryField.PORT, destPort.toString())
            },
        )
    }
}

private data class Endpoint(
    val app: String, val domain: String, val address: String, val dns: Boolean,
    val protocol: String, val port: Int, val segment: String,
)

internal suspend fun recurringTraffic(events: List<HistoryEntry>): List<RecurringTraffic> {
    val context = currentCoroutineContext()
    val groups = HashMap<Endpoint, ArrayList<HistoryEntry>>()
    for ((index, event) in events.withIndex()) {
        if (index % 256 == 0) context.ensureActive()
        if (event.app.isBlank() || event.destination.isBlank() || !HistoryFilter.ALLOWED.matches(event)) continue
        if (event.status == "active" && event.bytes == 0L) continue
        if (event.dns && event.dnsResponse != DnsResponse.NOERROR && event.dnsResponse != DnsResponse.NODATA) continue
        val key = Endpoint(event.app, event.domain, if (event.domain.isEmpty()) event.ip else "",
            event.dns, event.protocol, event.destPort, event.recordingSegment)
        groups.getOrPut(key) { ArrayList(1) }.add(event)
    }
    val patterns = mutableListOf<RecurringTraffic>()
    for (group in groups.values) {
        context.ensureActive()
        if (group.size <= MIN_INTERVALS) continue
        group.sortBy { it.time }
        collectPatterns(group, patterns, context)
    }
    return patterns.sortedWith(compareByDescending<RecurringTraffic> { it.visits }
        .thenByDescending { it.latest.time }.thenBy { it.latest.app }.thenBy { it.latest.destination })
}

private fun collectPatterns(
    rows: List<HistoryEntry>, patterns: MutableList<RecurringTraffic>, context: CoroutineContext,
) {
    // Group parallel connections and DNS record types at the start of a visit.
    // Anchor the window at the first event so continuous traffic can't create long visits.
    val starts = IntArray(rows.size)
    var visits = 0
    for (i in rows.indices) {
        if (i % 256 == 0) context.ensureActive()
        if (visits == 0 || rows[i].time - rows[starts[visits - 1]].time > VISIT_WINDOW_MS) starts[visits++] = i
    }
    fun time(index: Int) = rows[starts[index]].time
    var first = 0
    while (first + MIN_INTERVALS < visits) {
        context.ensureActive()
        // Keep the baseline fixed so a gradually drifting schedule can't carry
        // the detector into a different interval. Each failed start costs at most four checks.
        val baseline = (time(first + MIN_INTERVALS) - time(first)) / MIN_INTERVALS
        var last = first
        var shortest = Long.MAX_VALUE
        var longest = 0L
        while (last + 1 < visits) {
            if (last % 256 == 0) context.ensureActive()
            val gap = time(last + 1) - time(last)
            if (gap < MIN_INTERVAL_MS || abs(gap - baseline) > baseline / 10) break
            shortest = minOf(shortest, gap)
            longest = maxOf(longest, gap)
            last++
        }
        if (last - first < MIN_INTERVALS) {
            first++
            continue
        }
        val end = if (last + 1 == visits) rows.size else starts[last + 1]
        val evidence = rows.subList(starts[first], end).reversed()
        patterns.add(RecurringTraffic(evidence, last - first + 1,
            (time(last) - time(first)) / (last - first), shortest, longest))
        first = last + 1
    }
}
