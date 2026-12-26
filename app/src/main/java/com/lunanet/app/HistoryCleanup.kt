package com.lunanet.app

import java.time.Instant
import java.time.ZoneId

internal fun cleanupCutoff(now: Long, zone: ZoneId, days: Int): Long =
    Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays(days - 1L)
        .atStartOfDay(zone).toInstant().toEpochMilli()

// Keep a day's small aggregate until its last detailed event is gone.
internal fun retireDailyFirst(day: Long, event: HistoryEntry?, zone: ZoneId) = event == null ||
    Instant.ofEpochMilli(day).atZone(zone).plusDays(1).toInstant().toEpochMilli() <= event.time + event.duration

internal enum class RetentionLimit(val title: String, val capturesOnly: Boolean = false) {
    DAYS("Keep history for"),
    STORAGE("History size"),
    COUNT("Number of events"),
    CAPTURE_DAYS("Keep captures for", true),
    CAPTURE_STORAGE("Capture storage", true);

    fun current(options: HistoryOptions) = when (this) {
        DAYS -> options.days
        STORAGE -> options.maxMiB
        COUNT -> options.maxEvents
        CAPTURE_DAYS -> options.captureDays
        CAPTURE_STORAGE -> options.maxCaptureMiB
    }
}

internal data class CleanupChange(val limit: RetentionLimit, val value: Int) {
    fun applyTo(options: HistoryOptions) = when (limit) {
        RetentionLimit.DAYS -> options.copy(days = value,
            captureDays = if (value > 0 && options.captureDays > value) 0 else options.captureDays)
        RetentionLimit.STORAGE -> options.copy(maxMiB = value)
        RetentionLimit.COUNT -> options.copy(maxEvents = value)
        RetentionLimit.CAPTURE_DAYS -> options.copy(captureDays = value)
        RetentionLimit.CAPTURE_STORAGE -> options.copy(maxCaptureMiB = value)
    }

    fun tighterThan(options: HistoryOptions): Boolean {
        val old = limit.current(options)
        return value > 0 && (old == 0 || value < old)
    }

    // Preview and Apply use the same selection, each on its own immutable snapshot.
    // Iterate existing rows without fetching bytes or building a second index.
    fun rows(state: HistoryState, now: Long, zone: ZoneId): Sequence<HistoryEntry> {
        if (!tighterThan(state.options)) return emptySequence()
        val events = state.events.asSequence().filter { it.status != "active" }
        val daily = state.daily.asSequence()
        if (limit == RetentionLimit.DAYS || limit == RetentionLimit.CAPTURE_DAYS) {
            val cutoff = cleanupCutoff(now, zone, value)
            val candidates = if (limit.capturesOnly) events.filter { it.captureSize > 0 } else events + daily
            return candidates.filter { it.time + it.duration < cutoff }
        }
        return sequence {
            var excess = when (limit) {
                RetentionLimit.COUNT -> state.completedCount.toLong() - value
                RetentionLimit.CAPTURE_STORAGE -> state.completedCaptureBytes - value * 1_048_576L
                else -> state.historyBytes - value * 1_048_576L
            }
            if (excess <= 0) return@sequence
            for (temporary in listOf(true, false)) {
                val group = events.filter { it.sessionOnly == temporary }
                val ordered = when (limit) {
                    RetentionLimit.STORAGE -> byAge(group, daily.filter { it.sessionOnly == temporary }, zone)
                    RetentionLimit.CAPTURE_STORAGE -> group.filter { it.captureSize > 0 }
                    else -> group
                }
                for (row in ordered) {
                    yield(row)
                    excess -= when (limit) {
                        RetentionLimit.COUNT -> 1L
                        RetentionLimit.CAPTURE_STORAGE -> row.captureSize
                        else -> row.historySize
                    }
                    if (excess <= 0) return@sequence
                }
            }
        }
    }

    private fun byAge(events: Sequence<HistoryEntry>, totals: Sequence<HistoryEntry>, zone: ZoneId) = sequence {
        val days = totals.iterator()
        var day = if (days.hasNext()) days.next() else null
        for (event in events) {
            while (day != null && retireDailyFirst(day.time, event, zone)) {
                yield(day)
                day = if (days.hasNext()) days.next() else null
            }
            yield(event)
        }
        if (day != null) yield(day)
        yieldAll(days)
    }

    fun preview(state: HistoryState, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): CleanupImpact {
        var events = 0
        var captures = 0
        var totals = 0
        var bytes = 0L
        for (row in rows(state, now, zone)) {
            if (row.captureSize > 0) captures++
            if (!limit.capturesOnly) {
                if (row.status == "total") totals++ else events++
            }
            bytes += if (limit.capturesOnly) row.captureSize else row.diskSize
        }
        return CleanupImpact(events, captures, totals, bytes)
    }
}

internal data class CleanupImpact(val events: Int, val captures: Int, val totals: Int, val bytes: Long)
