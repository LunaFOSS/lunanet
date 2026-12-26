package com.lunanet.app

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

internal class AlertEvaluatorTest {
    private val now = 500_000_000L
    private val sample = HistoryEntry("one", now, app = "example.reader", ip = "192.0.2.1", domain = "reader.example",
        network = "wifi", protocol = "tcp", destPort = 443)
    private val evaluator = AlertEvaluator()

    private fun watch(
        kind: AlertKind, query: HistoryQuery = HistoryQuery(), threshold: Long = 1, perApp: Boolean = false,
        cooldown: Int = 0,
    ) = SavedActivityView(kind.name, "Watch", HistorySource.EVENTS, query,
        alert = ActivityAlert(kind, threshold, perApp, cooldown))

    private fun update(
        view: SavedActivityView, vararg live: HistoryEntry, kept: List<HistoryEntry> = emptyList(),
        removed: Set<String> = emptySet(), at: Long = now,
    ) = evaluator.update(listOf(view), HistoryState(events = kept + live, sessionStart = now - 10_000, ready = true),
        live.toList(), removed, at, ZoneOffset.UTC)

    @Test fun editsAndRepeatedPollsNeverReplayExistingMatches() {
        val view = watch(AlertKind.MATCH)
        assertTrue(update(view, kept = listOf(sample)).isEmpty())
        val other = sample.copy(id = "two", diskId = -2)
        val hits = update(view, sample.copy(down = 300), other, other.copy(down = 20))
        assertEquals(1, hits.size)
        assertEquals(20L, hits.single().event.down)
        assertTrue(hits.single().event.sessionOnly)
        assertTrue(update(view.copy(name = "Renamed", pinned = true), other.copy(status = "closed")).isEmpty())
        val changed = view.copy(query = HistoryQuery(filters = setOf(HistoryFilter.WIFI)))
        assertTrue(update(changed, kept = listOf(other)).isEmpty())
        assertTrue(update(changed, other, sample.copy(id = "mobile", network = "mobile")).isEmpty())
        assertTrue(update(view.copy(alert = view.alert!!.copy(enabled = false)), sample).isEmpty())
        assertTrue(update(view, kept = listOf(sample)).isEmpty())
        assertTrue(update(view, sample).isEmpty())
    }

    @Test fun firstEncounterUsesOnlyEligibleRowsAndForgetsExpiredAndDeletedValues() {
        val view = watch(AlertKind.DOMAIN, HistoryQuery(HistoryPeriod.HOUR, filters = setOf(HistoryFilter.WIFI)))
        val earlier = sample.copy(id = "before", time = now - 3_600_000, status = "closed", domain = "Before.Example.")
        val excluded = sample.copy(id = "mobile", network = "mobile")
        val hits = update(view, sample, kept = listOf(earlier, excluded))
        assertEquals(sample.domain, hits.single().value)
        assertEquals(1, hits.single().compared)
        assertEquals(earlier.time, hits.single().since)
        val fresh = earlier.copy(id = "next", time = now, domain = "before.example")
        assertTrue(update(view, fresh, sample.copy(id = "unknown", domain = "")).isEmpty())
        val repeat = fresh.copy(id = "after")
        assertTrue(update(view, repeat, at = now + 1).isEmpty())
        assertTrue(update(view, removed = setOf(fresh.id, repeat.id), at = now + 1).isEmpty())
        assertEquals("before.example", update(view, repeat.copy(id = "afterDelete"), at = now + 1).single().value)
        evaluator.reset()
        assertEquals(0, update(view, sample).single().compared)
    }

    @Test fun recentFirstMatchDoesNotRepeatWhenTheConnectionCloses() {
        val view = watch(AlertKind.IP, HistoryQuery(HistoryPeriod.RECENT))
        val old = sample.copy(time = now - 3_600_000)
        assertEquals(old.ip, update(view, old).single().value)
        assertTrue(update(view, old.copy(status = "closed", duration = 3_600_001), at = now + 1).isEmpty())
        assertTrue(update(view, sample.copy(id = "also"), at = now + 300_001).isEmpty())
        assertTrue(update(view, sample.copy(id = "dns", dns = true, ip = "10.111.0.2"), at = now + 300_002).isEmpty())
    }

    @Test fun newAppUsesOneBaselineAndCooldownAndSkipsUnknownPackages() {
        val view = watch(AlertKind.APP, perApp = true, cooldown = 15)
        val unknown = sample.copy(id = "unknown", app = "")
        val oldApp = sample.copy(id = "another")
        val fresh = sample.copy(id = "new", app = "example.mail", dns = true)
        val next = sample.copy(id = "next", app = "example.music")
        val hit = update(view, unknown, oldApp, fresh, next, kept = listOf(sample)).single()
        assertEquals(fresh.app, hit.value)
        assertEquals(2, hit.compared)
        assertTrue(update(view, next.copy(id = "again"), at = now + 900_001).isEmpty())
    }

    @Test fun perAppCooldownDoesNotSuppressOtherAppsOrDeferOldNotifications() {
        val view = watch(AlertKind.DOMAIN, perApp = true, cooldown = 5)
        val suppressed = sample.copy(id = "two", domain = "private.example")
        val other = sample.copy(id = "other", app = "example.mail")
        assertEquals(listOf(sample.id, other.id), update(view, sample, suppressed, other).map { it.event.id })
        assertTrue(update(view, suppressed, at = now + 300_000).isEmpty())
        assertEquals(sample.app, update(view, sample.copy(id = "new", domain = "new.example"),
            at = now + 300_000).single().event.app)
    }

    @Test fun restoreHonorsRecentAlertReferencesOutsideTheViewWindowAndSeparatesApps() {
        val old = sample.copy(id = "old", status = "closed", time = now - 3_600_000)
        val other = sample.copy(id = "other", app = "example.mail")
        val view = watch(AlertKind.MATCH, HistoryQuery(HistoryPeriod.FIVE_MINUTES), perApp = true, cooldown = 15)
        val prior = AlertRecord("record", view.id, old.id, AlertKind.MATCH, now - 60_000, true)
        val state = HistoryState(events = listOf(sample, other, old))
        fun restart(records: List<AlertRecord>) = AlertEvaluator().update(listOf(view), state,
            listOf(sample, other), now = now, recent = records).map { it.event.id }
        assertEquals(listOf(other.id), restart(listOf(prior)))
        assertEquals(listOf(sample.id, other.id), restart(listOf(
            prior.copy(time = now - 900_000), prior.copy(kind = AlertKind.DIRECT), prior.copy(viewId = "different"),
        )))
        val global = watch(AlertKind.MATCH, cooldown = 15)
        assertTrue(evaluator.update(listOf(global), state, listOf(sample, other), now = now,
            recent = listOf(prior)).isEmpty())
    }

    @Test fun aRefreshDuringAPollReseedsOldConnectionsAndStillProcessesNewOnes() {
        val view = watch(AlertKind.MATCH, HistoryQuery(filters = setOf(HistoryFilter.MOBILE)))
        update(view, kept = listOf(sample))
        val edited = watch(AlertKind.MATCH)
        val next = sample.copy(id = "new")
        val changed = sample.copy(down = 256)
        assertEquals(next, update(edited, changed, next).single().event)
        val batch = listOf(changed.copy(status = "closed"), next.copy(down = 512), sample.copy(id = "last"))
        val hits = evaluator.update(listOf(edited), HistoryState(events = batch, sessionStart = now - 10_000),
            batch, now = now + 1, zone = ZoneOffset.UTC, revision = 1)
        assertEquals("last", hits.single().event.id)
    }

    @Test fun dailyViewsUseIndividualEventsAndIgnoreAggregates() {
        val view = watch(AlertKind.BLOCKED, HistorySource.DAILY.defaultQuery, threshold = 2)
            .copy(source = HistorySource.DAILY)
        val daily = sample.copy(id = "total", blocked = 50, status = "total")
        val first = sample.copy(id = "first", blocked = 1, status = "blocked")
        val second = first.copy(id = "second")
        assertTrue(update(view, daily, first).isEmpty())
        val hit = update(view, first, second, daily).single()
        assertEquals(2L, hit.amount)
        assertEquals(second.id, hit.event.id)
    }

    @Test fun perAppThresholdsUseCumulativeCountersAndRearmAfterEviction() {
        val view = watch(AlertKind.UPLOAD, threshold = 100, perApp = true)
        val earlier = sample.copy(id = "existing", time = now - 100, status = "closed", up = 50)
        val other = sample.copy(id = "mail", app = "example.mail", up = 90)
        assertTrue(update(view, sample.copy(up = 40, down = 8000), other, kept = listOf(earlier)).isEmpty())
        assertTrue(update(view, sample.copy(up = 45), other).isEmpty())
        val hits = update(view, sample.copy(up = 80), other.copy(up = 101))
        assertEquals(listOf(130L, 101L), hits.map { it.amount })
        assertTrue(update(view, sample.copy(up = 90), other.copy(up = 120)).isEmpty())
        assertTrue(update(view, removed = setOf(earlier.id)).isEmpty())
        assertEquals(110L, update(view, sample.copy(up = 110, status = "closed")).single().amount)
    }

    @Test fun movingWindowAndActiveFiltersReleaseCounters() {
        val query = HistoryQuery(HistoryPeriod.FIVE_MINUTES, filters = setOf(HistoryFilter.ACTIVE))
        val view = watch(AlertKind.BYTES, query, threshold = 100)
        val first = sample.copy(time = now - 300_000, up = 75, down = 35)
        assertEquals(110L, update(view, first).single().amount)
        val second = sample.copy(id = "next", down = 80)
        assertTrue(update(view, second, at = now + 1).isEmpty())
        assertEquals(101L, update(view, second.copy(down = 101), at = now + 2).single().amount)
        val third = sample.copy(id = "third", up = 150)
        val next = update(view, third, second.copy(status = "closed", down = 101), at = now + 3)
        assertEquals(150L, next.single().amount)
    }

    @Test fun aSurgeNeedsAnEarlierSampleAndBothMinimumAndRelativeIncrease() {
        val query = HistoryQuery(HistoryPeriod.HOUR)
        val view = watch(AlertKind.SPIKE, query, threshold = 3)
        fun blocks(n: Int, offset: Long = 0) = List(n) { i ->
            sample.copy(id = "blocked-$offset-$i", time = now - offset, blocked = 1, status = "blocked")
        }
        assertTrue(update(view, *blocks(5).toTypedArray()).isEmpty())
        evaluator.reset()
        val past = blocks(2, 4_000_000)
        val hits = update(view, *blocks(6).toTypedArray(), kept = past)
        assertEquals(4L, hits.single().amount)
        assertEquals(2L, hits.single().prior)
        val more = blocks(12).map { it.copy(id = "later-" + it.id, time = now + 3_600_001) }
        val next = update(view, *more.toTypedArray(), at = now + 3_600_001)
        assertEquals(12L, next.single().amount)
        assertEquals(6L, next.single().prior)
        evaluator.reset()
        val zero = listOf(sample.copy(id = "priorAllowed", status = "closed", time = now - 4_000_000))
        assertEquals(3L, update(view, *blocks(3).toTypedArray(), kept = zero).single().amount)
        assertFalse(view.alert!!.supports(HistoryQuery(HistoryPeriod.SESSION)))
    }

    @Test fun countryFiltersAndFirstCountryAlertsShareOneResultAcrossViews() {
        val query = HistoryQuery(countries = setOf("GB"))
        val views = listOf(watch(AlertKind.MATCH, query), watch(AlertKind.COUNTRY, query))
        var resolutions = 0
        val country = HistoryCountries {
            resolutions++
            "GB"
        }
        val rows = listOf(sample, sample.copy(id = "dns", dns = true))
        val hits = evaluator.update(views, HistoryState(events = rows), rows, now = now, countries = country)
        assertEquals(listOf(sample.id, sample.id), hits.map { it.event.id })
        assertEquals("GB", hits.last().value)
        assertEquals(1, resolutions)
    }

    @Test fun stableWatchesReadOnlyTheChangedBatch() {
        val views = listOf(watch(AlertKind.MATCH), watch(AlertKind.DOWNLOAD), watch(AlertKind.COUNTRY))
        val rows = List(1000) { sample.copy(id = "saved-$it", status = "closed", ip = "192.0.2.2") }
        val country = HistoryCountries { if (it == sample.ip) "GB" else "US" }
        var reads = 0
        val counted = object : AbstractList<HistoryEntry>() {
            override val size = rows.size
            override fun get(index: Int) = rows[index].also { reads++ }
        }
        val state = HistoryState(events = counted, completedCount = rows.size)
        evaluator.update(views, state, now = now, countries = country)
        assertTrue(reads >= rows.size)
        reads = 0
        val hits = evaluator.update(views, state, listOf(sample.copy(down = 15)), now = now + 1, countries = country)
        assertEquals(0, reads)
        assertEquals(3, hits.size)
        assertEquals("GB", hits.last().value)
        assertEquals(rows.size, hits.last().compared)
    }
}
