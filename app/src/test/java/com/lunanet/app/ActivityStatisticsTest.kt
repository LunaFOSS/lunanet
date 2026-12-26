package com.lunanet.app

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

internal class ActivityStatisticsTest {
    private val now = Instant.parse("2026-11-01T12:00:00Z").toEpochMilli()
    private val sample = HistoryEntry("event", now, app = "example.music", network = "wifi", status = "closed",
        ip = "192.0.2.5", domain = "music.example", visibility = "tls", down = 20, up = 5)

    private fun report(
        query: HistoryQuery, rows: List<HistoryEntry>, source: HistorySource = HistorySource.EVENTS,
        order: HistoryOrder = HistoryOrder.BYTES, zone: ZoneId = ZoneOffset.UTC, session: Long = 0,
    ): ActivityStatistics {
        val grouped = query.copy(group = HistoryField.APP)
        val result = requireNotNull(grouped.run(rows, now, zone, sessionStart = session))
        return result.statistics(grouped, source, order, zone, session)
    }

    @Test fun timeBoundariesAndRankingsRetainOnlySelectedTraffic() {
        val query = HistoryQuery(period = HistoryPeriod.FIVE_MINUTES, compare = true,
            filters = setOf(HistoryFilter.WIFI), apps = setOf("excluded"), excludeApps = true)
        val rows = listOf(sample, sample.copy(id = "earliest", time = now - 300_000, visibility = "inferred"),
            sample.copy(id = "dns", time = now - 250_000, dns = true, up = 0, down = 0),
            sample.copy(id = "unrelated", network = "mobile"), sample.copy(id = "excluded", app = "excluded"),
            sample.copy(id = "prior", time = now - 300_001), sample.copy(id = "before", time = now - 600_001))
        val stats = report(query, rows)
        assertEquals(3, stats.total.count)
        assertEquals(1, stats.previous?.count)
        assertEquals(10, stats.timeline.size)
        assertEquals(1, stats.timeline.first().summary.count)
        assertEquals(1, stats.timeline.last().summary.count)
        assertEquals(stats.total.up, stats.timeline.sumOf { it.summary.up })
        assertEquals(stats.total.down, stats.timeline.sumOf { it.summary.down })
        assertEquals(stats.total, stats.apps.single().summary)
        assertEquals(stats.previous, stats.apps.single().previous)
        val destination = stats.destinations.single()
        assertEquals("music.example", destination.name)
        assertEquals(1, destination.summary.lookups)
        assertEquals(1, destination.summary.inferred)
        assertEquals(stats.total, destination.summary)
    }

    @Test fun recentUsesCompletionTimeAndPlacesLongLivedActivityInTheLastBar() {
        val start = now - 12 * 3_600_000
        val rows = listOf(sample.copy(time = start, status = "active"),
            sample.copy(id = "finished", time = start, duration = now - start - 299_000),
            sample.copy(id = "past", time = start, duration = now - start - 300_001))
        val stats = report(HistoryQuery(period = HistoryPeriod.RECENT), rows)
        assertEquals(2, stats.total.count)
        assertEquals(1, stats.timeline.first().summary.count)
        assertEquals(1, stats.timeline.last().summary.count)
        assertNull(stats.previous)
    }

    @Test fun repeatedLocalHourIsDistinctAndLongDateRangesStayBounded() {
        val zone = ZoneId.of("America/New_York")
        val first = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val rows = listOf(sample.copy(time = first), sample.copy(id = "second", time = first + 3_600_000))
        val stats = report(HistoryQuery(period = HistoryPeriod.TODAY), rows, zone = zone)
        assertEquals(25, stats.timeline.size)
        assertEquals(2, stats.timeline.filter { it.summary.count == 1 }.map { it.label }.distinct().size)
        val spring = HistoryQuery(period = HistoryPeriod.CUSTOM, from = "2026-03-08", through = "2026-03-08")
        val march = sample.copy(time = Instant.parse("2026-03-08T10:00:00Z").toEpochMilli())
        assertEquals(23, report(spring, listOf(march), zone = zone).timeline.size)
        val years = report(spring.copy(from = "2000-01-01", through = "2100-01-01"), rows)
        assertTrue(years.timeline.size in 1..31)
        assertEquals(2, years.timeline.sumOf { it.summary.count })
    }

    @Test fun rerankingChangesLeadersAndKeepsTopFiveAndAnEmptyPeriodCanStillBeCompared() {
        val query = HistoryQuery(period = HistoryPeriod.HOUR, compare = true)
        val rows = (1..20).map { sample.copy(id = "sample-$it", app = "example.app$it", domain = "$it.example",
            down = it * 10L, up = 21L - it) }
        val stats = report(query, rows)
        assertEquals(5, stats.apps.size)
        assertEquals("example.app20", stats.apps.first().name)
        val upload = report(query, rows, order = HistoryOrder.SENT)
        assertEquals((1..5).map { "$it.example" }, upload.destinations.map { it.name })
        assertEquals("example.app1", upload.apps.first().name)
        val empty = report(query, listOf(sample.copy(time = now - 3_600_001)))
        assertTrue(empty.timeline.isEmpty() && empty.apps.isEmpty())
        assertEquals(1, empty.previous?.count)
    }

    @Test fun dailyCountsCarryOverBytesWithoutInventingEventsOrDestinations() {
        val rows = listOf(HistoryEntry("day", now, status = "total", count = 12, blocked = 4,
            app = sample.app, tunnel = "Private VPN", up = 21),
            HistoryEntry("ongoing", now, status = "total", count = 0, app = "", route = "direct", down = 55))
        val stats = report(HistoryQuery(period = HistoryPeriod.WEEK), rows, HistorySource.DAILY)
        assertEquals(7, stats.timeline.size)
        assertEquals(12, stats.total.count)
        assertEquals(4, stats.total.blocked)
        assertEquals(55L, stats.timeline.last().summary.down)
        assertEquals("", stats.apps.first().name)
        assertEquals(listOf("direct", "Private VPN"), stats.destinations.map { it.name })
    }

    @Test fun sessionMustExistAndCancelledChartsStopProcessing() {
        val session = HistoryQuery(period = HistoryPeriod.SESSION, group = HistoryField.APP)
        assertTrue(report(session, listOf(sample)).timeline.isEmpty())
        val rows = listOf(sample, sample.copy(id = "before", time = now - 999_999))
        val stats = report(session, rows, session = now - 75_000)
        assertEquals(1, stats.total.count)
        assertEquals(10, stats.timeline.size)
        val result = requireNotNull(session.run(rows, now, ZoneOffset.UTC, sessionStart = now - 75_000))
        try {
            result.statistics(session, HistorySource.EVENTS, HistoryOrder.BYTES, ZoneOffset.UTC, now - 75_000) {
                throw CancellationException()
            }
            fail("Cancelled chart should stop")
        } catch (_: CancellationException) {}
    }
}
