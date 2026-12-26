package com.lunanet.app

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class HistoryCleanupTest {
    private val zone = ZoneId.of("America/New_York")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private val now = at("2026-03-09T00:01")
    private val mib = 1024L * 1024

    private fun event(
        id: Int, capture: Long = 0, time: Long = now, history: Long = 1024, duration: Long = 0,
    ) = HistoryEntry("event$id", time, status = "closed", duration = duration, diskId = id.toLong(),
        diskSize = history + capture, captureSize = capture, storedPayload = capture > 0)

    private fun state(
        events: List<HistoryEntry>, totals: List<HistoryEntry> = emptyList(),
        options: HistoryOptions = HistoryOptions(persistent = true, maxCaptureMiB = 0),
    ) = HistoryState(options, events, totals,
        storageBytes = (events + totals).sumOf { it.diskSize },
        completedCaptureBytes = events.sumOf { it.captureSize })

    // The preview and interactive batches must agree with the periodic cleanup path.
    private fun verify(before: HistoryState, change: CleanupChange): HistoryState {
        val next = change.applyTo(before.options)
        val book = HistoryBook(before)
        book.options = next
        for (batch in change.rows(before, now, zone).chunked(17)) book.applyBatch(batch, change.limit.capturesOnly)
        val actual = book.snapshot()
        val periodic = HistoryBook(before.copy(options = next))
        periodic.trim(now, zone)
        assertEquals(periodic.snapshot(), actual)
        assertEquals(change.preview(before, now, zone).bytes, before.completedBytes - actual.completedBytes)
        assertEquals(actual.events.sumOf { it.captureSize }, actual.completedCaptureBytes)
        assertEquals((actual.events + actual.daily).sumOf { it.diskSize }, actual.completedBytes)
        return actual
    }

    @Test fun reducingSixGiBToFourDiscardsOnlyTheOldestTwoGiBOfCaptures() {
        val before = state((1..1536).map { event(it, capture = 4 * mib) })
        val change = CleanupChange(RetentionLimit.CAPTURE_STORAGE, 4096)
        assertEquals(CleanupImpact(0, 512, 0, 2048 * mib), change.preview(before, now, zone))
        val after = verify(before, change)
        assertEquals(4096 * mib, after.captureBytes)
        assertEquals(before.historyBytes, after.historyBytes)
        assertEquals(before.events.size, after.events.size)
        assertTrue(after.events.take(512).all { it.captureRemoved })
        assertEquals(before.events.drop(512), after.events.drop(512))
    }

    @Test fun captureAgeUsesLocalCompletionDayAcrossTheShortDayAndIncludesLateArrivals() {
        val previous = at("2026-03-07T23:59")
        val midnight = at("2026-03-08T00:00")
        val before = state(listOf(event(1, 42, previous), event(2, 31, previous, duration = 60_000),
            event(3, 10, midnight), event(4, 0, previous)))
        val after = verify(before, CleanupChange(RetentionLimit.CAPTURE_DAYS, 2))
        assertEquals(listOf("event1"), after.events.filter { it.captureRemoved }.map { it.id })
        assertEquals(41L, after.captureBytes)
        val book = HistoryBook(after)
        book.trim(now, zone)
        book.accept(sequenceOf(event(5, 22, previous)), now, 0, zone)
        assertTrue(book.find("event5")!!.captureRemoved)
        assertEquals(41L, book.captureBytes)
    }

    @Test fun temporaryActivityGoesFirstAndHistoryCleanupAlsoRemovesItsCaptures() {
        val before = state(listOf(event(1, mib), event(-2, mib)))
        val after = verify(before, CleanupChange(RetentionLimit.CAPTURE_STORAGE, 1))
        assertTrue(after.events.first().hasPayload)
        assertTrue(after.events.last().captureRemoved)
        val count = verify(before, CleanupChange(RetentionLimit.COUNT, 1))
        assertEquals(before.events.take(1), count.events)
        assertEquals(mib, count.captureBytes)
    }

    @Test fun historySizeCountsMetadataAndTotalsOnlyAndLeavesCurrentDayUsage() {
        val yesterday = at("2026-03-08T00:00")
        val totals = listOf(event(11, time = yesterday), event(12, time = now)).map { it.copy(status = "total") }
        val before = state(listOf(event(1, 8 * mib, yesterday, history = mib / 2),
            event(2, 8 * mib, history = mib - 1024)), totals)
        val after = verify(before, CleanupChange(RetentionLimit.STORAGE, 1))
        assertEquals(mib, after.historyBytes)
        assertEquals(totals.takeLast(1), after.daily)
        assertEquals(8 * mib, after.captureBytes)
        assertEquals(before.events.takeLast(1), after.events)
    }

    @Test fun historyAgeIncludesAttachedCapturesAndShortensCaptureRetention() {
        val yesterday = at("2026-03-08T00:00")
        val before = state(listOf(event(1, mib, yesterday), event(2, mib, now)),
            options = HistoryOptions(persistent = true, captureDays = 3))
        val after = verify(before, CleanupChange(RetentionLimit.DAYS, 1))
        assertEquals(0, after.options.captureDays)
        assertEquals(listOf(before.events.last()), after.events)
        assertEquals(mib, after.captureBytes)
    }
}
