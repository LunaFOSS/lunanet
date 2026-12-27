package com.lunanet.app

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class ActivitySearchTest {
    private val zone = ZoneOffset.UTC
    private val now = 3 * 86_400_000L + 8 * 3_600_000L
    private val cache = ActivitySearch()
    private val archive = List(2_048) { i ->
        HistoryEntry("event-$i", now - i * 60_000L, app = if (i % 3 == 0) "reader" else "chat",
            status = if (i % 4 == 0) "blocked" else "closed", network = if (i % 5 == 0) "mobile" else "wifi",
            domain = if (i % 101 == 0) "news.example" else "other.example", up = i.toLong())
    }

    @Test fun refiningSearchAndChangingFiltersDoNotRevisitTheEntireArchive() {
        val rows = object : AbstractList<HistoryEntry>() {
            var reads = 0
            override val size = archive.size
            override fun get(index: Int) = archive[index].also { reads++ }
        }
        val query = HistoryQuery(search = "news")
        query.run(rows, now, zone, searchCache = cache)
        rows.reads = 0
        val narrow = query.copy(search = "news.ex READER", filters = setOf(HistoryFilter.MOBILE))
        val result = narrow.run(rows, now, zone, searchCache = cache)
        assertEquals(narrow.run(archive, now, zone), result)
        assertTrue(rows.reads < rows.size / 2)
    }

    @Test fun removingRestrictionsAndAddingAlternativesBringBackMatchesIncludingPriorPeriods() {
        val query = HistoryQuery(search = "example", period = HistoryPeriod.TODAY,
            filters = setOf(HistoryFilter.MOBILE, HistoryFilter.BLOCKED), apps = setOf("chat"))
        for (choice in listOf(
            query, query.withApps(setOf("chat", "reader")), query.copy(filters = query.filters + HistoryFilter.WIFI),
            query.copy(filters = setOf(HistoryFilter.WIFI)), query.withApps(setOf("chat"), exclude = true),
            query.copy(compare = true, group = HistoryField.NETWORK), query.copy(search = "e"),
        )) {
            assertEquals(choice.run(archive, now, zone), choice.run(archive, now, zone, searchCache = cache))
        }
        val today = query.copy(apps = emptySet(), filters = emptySet())
        today.run(archive, now, zone, countOnly = true, searchCache = cache)
        val comparison = today.copy(compare = true, group = HistoryField.APP)
        assertEquals(comparison.run(archive, now, zone), comparison.run(archive, now, zone, searchCache = cache))
    }

    @Test fun liveChangesDeletionsAndSameIdReplacementsRecheckTheAffectedRows() {
        val query = HistoryQuery(search = "news")
        val active = archive.first().copy(id = "now", status = "active")
        val incoming = active.copy(id = "new", status = "closed")
        val updated = archive.toMutableList().apply {
            this[0] = first().copy(domain = "other.example")
            this[1] = get(1).copy(domain = "news.example")
            add(incoming)
        }
        for (rows in listOf(
            LiveHistoryRows(listOf(active), archive),
            LiveHistoryRows(listOf(active.copy(domain = "other.example"), active.copy(id = "another")), archive),
            updated, updated.drop(51), updated.reversed(),
        )) {
            assertEquals(query.run(rows, now, zone), query.run(rows, now, zone, searchCache = cache))
        }
    }

    @Test fun asynchronouslyResolvedAppLabelsAndNewlyVisibleTimesInvalidateMisses() {
        val query = HistoryQuery(search = "books", period = HistoryPeriod.FIVE_MINUTES)
        val names = mapOf("reader" to "Books")
        val later = archive + archive.first().copy(id = "new", time = now + 10_000)
        assertTrue(requireNotNull(query.run(later, now, zone, searchCache = cache)).matching.isEmpty())
        assertEquals(query.run(later, now, zone, names), query.run(later, now, zone, names, searchCache = cache))
        assertEquals("new", query.run(later, now + 10_000, zone, names, searchCache = cache)?.matching?.first()?.id)
    }
}
