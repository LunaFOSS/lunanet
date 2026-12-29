package com.lunanet.app

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.PriorityQueue

internal class ActivityBucket(
    val label: String, val summary: TrafficSummary = TrafficSummary(),
    val start: Long = Long.MIN_VALUE, val end: Long = Long.MAX_VALUE,
)

internal class ActivityStatistics(
    val total: TrafficSummary,
    val previous: TrafficSummary?,
    val timeline: List<ActivityBucket>,
    val apps: List<HistoryGroup>,
    val destinations: List<HistoryGroup>,
    val order: HistoryOrder,
)

// Calendar periods follow local midnights, including short and long days.
// Keep the graph bounded even for a custom range spanning many years.
private fun HistoryQuery.chartEdges(
    source: HistorySource, entries: List<HistoryEntry>, now: Long, zone: ZoneId, sessionStart: Long,
): LongArray {
    val window = requireNotNull(window(now, zone, sessionStart))
    fun slices(start: Long, end: Long, count: Int) = LongArray(count + 1) { start + (end - start) * it / count }
    when (period) {
        HistoryPeriod.FIVE_MINUTES, HistoryPeriod.RECENT -> return slices(window.start, window.end, 10)
        HistoryPeriod.HOUR -> return slices(window.start, window.end, 12)
        else -> Unit
    }

    val start = when (period) {
        HistoryPeriod.ALL -> entries.minOf { it.time }
        else -> window.start
    }
    val last = when (period) {
        HistoryPeriod.ALL -> entries.maxOf { it.time }
        HistoryPeriod.SESSION -> maxOf(start, now)
        else -> window.end - 1
    }
    if (period in setOf(HistoryPeriod.ALL, HistoryPeriod.SESSION) && source == HistorySource.EVENTS &&
        last - start in 60_000L until 3_600_000L) return slices(start, last + 1, 10)

    val from = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
    val through = Instant.ofEpochMilli(last).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(from, through) + 1
    fun midnight(delta: Long) = from.plusDays(delta).atStartOfDay(zone).toInstant().toEpochMilli()
    if (days == 1L && source == HistorySource.EVENTS) {
        val first = midnight(0)
        val end = midnight(1)
        val hours = ((end - first + 3_599_999) / 3_600_000).toInt()
        return LongArray(hours + 1) { minOf(first + it * 3_600_000L, end) }
    }
    val step = (days + 30) / 31
    val bars = ((days + step - 1) / step).toInt()
    return LongArray(bars + 1) { midnight(minOf(days, it * step)) }
}

private fun LongArray.labels(zone: ZoneId): List<ActivityBucket> {
    val times = map { Instant.ofEpochMilli(it).atZone(zone) }
    val pattern = when {
        this[1] - first() < 60_000 -> "HH:mm:ss"
        this[1] - first() <= 3_600_000 -> "HH:mm"
        times.first().year != times.last().minusNanos(1).year -> "MMM d, yyyy"
        else -> "MMM d"
    }
    val formatter = DateTimeFormatter.ofPattern(pattern)
    val labels = times.dropLast(1).mapIndexed { index, start ->
        val end = times[index + 1].minusNanos(1)
        val label = start.format(formatter)
        if (start.toLocalDate() == end.toLocalDate()) label else "$label – ${end.format(formatter)}"
    }
    // The same local hour can occur twice during the fall clock change.
    val repeated = labels.groupingBy { it }.eachCount()
    return labels.mapIndexed { index, label ->
        ActivityBucket(if (repeated.getValue(label) > 1) "$label ${times[index].offset}" else label,
            start = this[index], end = this[index + 1])
    }
}

private const val TOP_GROUPS = 5

internal fun Sequence<HistoryGroup>.leaders(order: HistoryOrder, checkActive: () -> Unit): List<HistoryGroup> {
    val ranking = compareBy<HistoryGroup> { it.summary.metric(order) }.thenBy { it.summary.count }
        .thenBy { it.summary.up + it.summary.down }.thenByDescending { it.name }
    val top = PriorityQueue(TOP_GROUPS, ranking)
    for ((i, item) in withIndex()) {
        if (i % 256 == 0) checkActive()
        if (item.summary.count == 0 && item.summary.up + item.summary.down == 0L &&
            item.summary.blocked == 0 && item.summary.failed == 0) continue
        if (top.size == TOP_GROUPS && ranking.compare(item, top.peek()) <= 0) continue
        if (top.size == TOP_GROUPS) top.poll()
        top.add(item)
    }
    return top.sortedWith(ranking.reversed())
}

// HistoryQuery already applied the app, destination, DNS and database filters
// and collected app groups. Derive the chart and second ranking in one pass.
// Data usage contains route totals, with no per-destination evidence.
internal fun HistoryResult.statistics(
    query: HistoryQuery, source: HistorySource, order: HistoryOrder, zone: ZoneId, sessionStart: Long,
    checkActive: () -> Unit = {},
): ActivityStatistics {
    if (matching.isEmpty()) return ActivityStatistics(total, prior, emptyList(), emptyList(), emptyList(), order)
    val edges = query.chartEdges(source, matching, now, zone, sessionStart)
    val bars = edges.labels(zone)
    val destinations = HashMap<String, TrafficSummary>()
    for ((index, row) in matching.withIndex()) {
        if (index % 256 == 0) checkActive()
        val time = query.period.timestamp(row, now)
        val found = edges.binarySearch(time)
        val slot = if (found < 0) -found - 2 else found
        bars[slot.coerceIn(bars.indices)].summary.add(row)
        val key = if (source == HistorySource.DAILY) row.connection else row.destination
        destinations.getOrPut(key) { TrafficSummary() }.add(row)
    }
    val other = destinations.asSequence().map { HistoryGroup(it.key, it.value, null) }
    return ActivityStatistics(total, prior, bars, groups.asSequence().leaders(order, checkActive),
        other.leaders(order, checkActive), order)
}
