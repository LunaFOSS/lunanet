package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class HistoryTest {
    private val zone = ZoneId.of("America/New_York")
    private fun time(wall: String): Long = LocalDateTime.parse(wall).atZone(zone).toInstant().toEpochMilli()
    private val now = time("2026-03-08T10:34")

    private fun entry(
        id: String,
        status: String = "closed",
        dns: Boolean = false,
        app: String = "app.browser",
        network: String = "wifi",
        ssid: String = "Home",
        at: Long = now,
        up: Long = 100,
        down: Long = 250,
    ) = HistoryEntry(
        id = id, time = at, duration = 1000, app = app, network = network, ssid = ssid,
        background = true, ip = "192.0.2.8", domain = "service.example", visibility = if (dns) "query" else "inferred",
        sourcePort = 51980, destPort = if (dns) 53 else 443, protocol = if (dns) "udp" else "tcp", route = "a",
        tunnel = "Private", provider = "Office", rule = "Filter", list = "Ads", reason = "Rule",
        status = status, dns = dns, up = up, down = down,
    )

    private fun HistoryBook.poll(vararg rows: HistoryEntry, elapsed: Long = 1000, wall: Long = now) =
        accept(rows.asSequence(), wall, elapsed, zone)

    @Test fun `QUIC traffic can be filtered by observed server name separately from DNS and IP only`() {
        val visible = entry("visible", "blocked").copy(protocol = "udp", applicationProtocol = "QUIC", visibility = "quic")
        val inferred = visible.copy(id = "inferred", visibility = "inferred")
        val unnamed = visible.copy(id = "address", domain = "", visibility = "unknown")
        val events = listOf(visible, inferred, unnamed)
        fun matches(filter: HistoryFilter) = requireNotNull(
            HistoryQuery(search = "quic", filters = setOf(filter)).run(events, now, zone)
        ).matching
        assertEquals(listOf(visible), matches(HistoryFilter.OBSERVED))
        assertEquals(listOf(inferred), matches(HistoryFilter.INFERRED))
        assertEquals(listOf(unnamed), matches(HistoryFilter.IP_ONLY))
        val query = HistoryQuery(exact = mapOf(HistoryField.NAME_SOURCE to "QUIC server name"))
        assertEquals(listOf(visible), requireNotNull(query.run(events, now, zone)).matching)
    }

    @Test fun `Tailscale system rule appears on historical connections including blocks and failures`() {
        val auto = HistoryEntry("auto", now, reason = "Tailnet", status = "closed")
        val expected = listOf("System rule" to TAIL_RULE_TITLE)
        assertEquals(expected, auto.decisionFields())
        val blocked = auto.copy(status = "blocked")
        assertEquals(expected, blocked.decisionFields())
        assertEquals("No single Tailscale network matched this destination.", blocked.outcomeExplanation())
        val failed = auto.copy(status = "failed", failure = "Timed out")
        assertEquals(expected, failed.decisionFields())
        assertEquals("Timed out", failed.outcomeExplanation())
    }

    @Test fun `Tailscale DNS decisions keep their own DNS rules and MagicDNS details`() {
        val auto = HistoryEntry("dns", now, reason = "Tailnet · MagicDNS", dns = true, status = "closed")
        val system = "System rule" to TAIL_RULE_TITLE
        assertEquals(listOf(system, "Decision" to "MagicDNS"), auto.decisionFields())
        val name = "Home · File server"
        val explicitDns = auto.copy(rule = name, reason = "Tailnet · DNS rule $name · MagicDNS")
        assertEquals(listOf(system, "DNS rule" to name, "Decision" to "MagicDNS"), explicitDns.decisionFields())
        assertEquals(listOf(system, "DNS rule" to name),
            explicitDns.copy(status = "blocked", reason = "Tailnet · DNS rule $name").decisionFields())
    }

    @Test fun `explicit Tailscale routes and other decisions never imply an automatic Tailscale rule`() {
        val user = HistoryEntry("user", now, reason = "Rule", rule = "Tailnet", tunnel = "Personal")
        assertEquals(listOf("Rule" to "Tailnet"), user.decisionFields())
        assertEquals(listOf("Decision" to "Default"), user.copy(rule = "", reason = "Default").decisionFields())
        val filtered = user.copy(reason = "Filter", list = "Work", status = "blocked")
        assertEquals(listOf("Rule" to "Tailnet"), filtered.decisionFields())
        assertEquals("Blocked by the filter list “Work”.", filtered.outcomeExplanation())
    }

    @Test fun `live transfers update by delta and all events are recorded`() {
        val book = HistoryBook()
        book.poll(entry("a", status = "active"))
        assertEquals("a", book.snapshot().events.single().id)
        book.poll(entry("a", up = 120, down = 450), entry("b", status = "blocked", dns = true, up = 0, down = 0),
            elapsed = 3000)
        assertEquals(TrafficTotals(120, 450, 10, 100, 1, 0, 0), book.totals)
        book.poll(entry("a", up = 120, down = 450), elapsed = 4000)
        assertEquals(TrafficTotals(120, 450, 0, 0, 1, 0, 0), book.totals)
        assertEquals(2, book.snapshot().events.size)
        assertEquals(2, book.snapshot().daily.single().count)
        book.reset()
        assertEquals(TrafficTotals(), book.totals)
    }

    @Test fun `a dropped final event never leaves a stale live flow`() {
        val book = HistoryBook()
        book.poll(entry("a", "active"), entry("b", "active"))
        book.poll(entry("b", "active", up = 180))
        assertEquals("b", book.snapshot().events.single().id)
        assertEquals(280L, book.totals.up)
        assertEquals(1, book.totals.active)
    }

    @Test fun `session includes all details and survives until stop`() {
        val book = HistoryBook()
        book.poll(entry("a"), entry("b", dns = true))
        val segment = book.snapshot().events.first().recordingSegment
        assertTrue(segment.isNotBlank())
        assertEquals(listOf(entry("a").copy(recordingSegment = segment, recordingIndex = 1),
            entry("b", dns = true).copy(recordingSegment = segment, recordingIndex = 2)), book.snapshot().events)
        assertEquals(2, book.snapshot().daily.single().count)
        assertFalse(book.options.persistent)
        book.reset()
        assertTrue(book.snapshot().events.isEmpty())
        assertTrue(book.snapshot().daily.isEmpty())
    }

    @Test fun `large sessions have no implicit record count cap`() {
        val book = HistoryBook()
        book.accept((1..2500).asSequence().map { entry("event$it") }, now, 1, zone)
        assertEquals(2500, book.snapshot().events.size)
        assertEquals(2500, book.snapshot().daily.single().count)
    }

    @Test fun `reports keep a stable timeline across rolling limits and selective cleanup`() {
        val book = HistoryBook(HistoryState(options = HistoryOptions(persistent = true, maxEvents = 1100)))
        fun finish(range: IntRange) = book.accept(range.asSequence().map { entry("event$it") }, now, 1, zone)
        finish(1..1100)
        val report = book.snapshot().events
        finish(1101..1500)
        val beforeDelete = book.snapshot().events
        val removed = (401..1500 step 3).mapTo(mutableSetOf()) { "event$it" }
        book.deleteCompleted(removed)
        val kept = book.snapshot().events
        finish(1501..1830)
        val after = book.snapshot().events
        assertEquals((1..1100).map { "event$it" }, report.map { it.id })
        assertEquals((401..1500).map { "event$it" }, beforeDelete.map { it.id })
        assertEquals(beforeDelete.filterNot { it.id in removed }, kept)
        assertEquals(kept.map { it.id } + (1501..1830).map { "event$it" }, after.map { it.id })
        for (row in after) assertSame(row, book.find(row.id))
        for (id in removed) assertNull(book.find(id))
        book.options = book.options.copy(persistent = false)
        book.poll(entry("session"), entry("open", "active"))
        val mixed = book.snapshot().events
        book.reset()
        assertEquals("open", mixed.first().id)
        assertEquals("session", mixed.last().id)
        assertEquals(after, book.snapshot().events)
    }

    @Test fun `capture expiration advances past holes without changing older snapshots`() {
        val book = HistoryBook(HistoryState(options = HistoryOptions(maxCaptureMiB = 1)))
        fun finish(range: IntRange) = book.accept(range.asSequence().map { index ->
            val bytes = if (index % 5 == 0) 8192L else 0L
            entry("event$index").copy(captureSize = bytes, diskSize = bytes + 100, storedPayload = bytes > 0)
        }, now, 1, zone)
        finish(1..1000)
        val report = book.snapshot().events
        book.deleteCompleted((1..1000 step 2).mapTo(mutableSetOf()) { "event$it" })
        val reduced = book.snapshot().events
        finish(1001..1450)
        val final = book.snapshot().events
        fun List<HistoryEntry>.captured() = filter { it.hasPayload }.map { it.id }
        assertEquals((365..1000 step 5).map { "event$it" }, report.captured())
        assertEquals((370..1000 step 10).map { "event$it" }, reduced.captured())
        assertEquals(((630..1000 step 10) + (1005..1450 step 5)).map { "event$it" }, final.captured())
        assertTrue(book.find("event620")!!.captureRemoved)
    }

    @Test fun `recording boundaries separate saved and paused activity even across late deliveries`() {
        val book = HistoryBook(HistoryState(options = HistoryOptions(persistent = true, days = 0)))
        val start = System.currentTimeMillis() - 10_000
        book.poll(entry("before", at = start))
        val first = book.find("before")!!.recordingSegment
        book.options = book.options.copy(persistent = false)
        book.poll(entry("paused", "active", at = start + 1))
        val paused = book.find("paused")!!.recordingSegment
        book.options = book.options.copy(persistent = true)
        book.poll(entry("paused", at = start + 1), entry("queued", at = start + 2),
            entry("resumed", at = System.currentTimeMillis() + 1))
        val resumed = book.find("resumed")!!
        assertEquals(paused, book.find("paused")!!.recordingSegment)
        assertEquals(3, setOf(first, paused, resumed.recordingSegment).size)
        assertNotEquals(resumed.recordingSegment, book.find("queued")!!.recordingSegment)
        assertEquals(1L, resumed.recordingIndex)
        val beforeStop = book.snapshot().removalRevision
        book.reset()
        assertTrue(book.snapshot().removalRevision > beforeStop)
        assertNull(book.find("paused"))
        assertNull(book.find("queued"))
        book.poll(entry("restarted"))
        assertNotEquals(resumed.recordingSegment, book.find("restarted")!!.recordingSegment)
    }

    @Test fun `removing events leaves gaps without advancing the revision for new rows`() {
        val book = HistoryBook(HistoryState(options = HistoryOptions(maxEvents = 2)))
        book.poll(entry("a"))
        val initial = book.snapshot().removalRevision
        book.poll(entry("b", "active"), entry("a"))
        assertEquals(initial, book.snapshot().removalRevision)
        book.poll(entry("b"), entry("c"))
        val trimmed = book.snapshot()
        assertTrue(trimmed.removalRevision > initial)
        assertEquals(listOf(2L, 3L), trimmed.events.map { it.recordingIndex })
        book.deleteCompleted(setOf("b"))
        assertTrue(book.snapshot().removalRevision > trimmed.removalRevision)
        assertEquals(3L, book.find("c")!!.recordingIndex)
        val recovered = book.reload(book.snapshot())
        recovered.poll(entry("d"))
        assertNotEquals(recovered.find("c")!!.recordingSegment, recovered.find("d")!!.recordingSegment)
    }

    @Test fun `pages form one poll and only count additional bytes on long lived sessions`() {
        val book = HistoryBook()
        book.poll(entry("a", status = "active"), entry("b", status = "active"))
        book.accept(sequenceOf(entry("a", up = 400)), now, 2000, zone, moreEvents = true)
        book.poll(entry("c", dns = true), entry("b", status = "active", up = 300), elapsed = 2000)
        assertEquals(800L, book.totals.up)
        assertEquals(750L, book.totals.down)
        assertEquals(600L, book.totals.upSpeed)
        assertEquals(1, book.totals.active)
        assertEquals(3, book.snapshot().daily.single().count)
    }

    @Test fun `whole event limit preserves active connections and totals`() {
        val book = HistoryBook()
        book.options = HistoryOptions(maxEvents = 2)
        book.poll(entry("a"), entry("b"), entry("c"), entry("d", status = "active"))
        assertEquals(setOf("b","c","d"), book.snapshot().events.map { it.id }.toSet())
        assertEquals(4, book.snapshot().daily.single().count)
    }

    @Test fun `history distinguishes lookups from connections and preserves other filters`() {
        val rows = listOf(entry("a", network = "mobile"), entry("b", network = "mobile", dns = true),
            entry("c", dns = true))
        val base = HistoryQuery(filters = setOf(HistoryFilter.MOBILE))
        val dns = base.withKind(HistoryFilter.DNS)
        val connections = dns.withKind(HistoryFilter.CONNECTIONS)
        assertEquals("a", connections.run(rows, now, zone)?.matching?.single()?.id)
        assertEquals("b", dns.run(rows, now, zone)?.matching?.single()?.id)
        val both = requireNotNull(connections.withKind(null).run(rows, now, zone))
        assertEquals(2, both.total.count)
        assertEquals(1, both.total.lookups)
    }

    @Test fun `selected apps match exact packages across DNS and connections alongside other filters`() {
        val rows = listOf(
            entry("web"), entry("dns", app = "app.mail", dns = true), entry("other", app = "app.browser.beta"),
            entry("mobile", network = "mobile"), entry("unknown", app = ""), entry("other-site").copy(domain = "other.example"),
        )
        val labels = mapOf("app.browser" to "Web", "app.browser.beta" to "Web")
        val base = HistoryQuery(search = "service.example", filters = setOf(HistoryFilter.WIFI))
        val selected = setOf("app.browser", "app.mail")
        fun matches(query: HistoryQuery) = requireNotNull(query.run(rows, now, zone, labels)).matching.map { it.id }
        assertEquals(listOf("web", "dns"), matches(base.withApps(selected)))
        assertEquals(listOf("other", "unknown"), matches(base.withApps(selected, exclude = true)))
        assertEquals(listOf("unknown"), matches(base.withApps(setOf(""))))
        assertEquals(listOf("web", "dns", "other"), matches(base.withApps(setOf(""), exclude = true)))
        assertEquals(base, base.withApps(selected).withApps(emptySet(), exclude = true))
    }

    @Test fun `app filtering applies to usage groups and both comparison periods before drill down`() {
        val yesterday = time("2026-03-07T23:55")
        val rows = listOf(
            entry("today").copy(count = 3), entry("previous", at = yesterday).copy(count = 4),
            entry("mail", app = "app.mail", at = yesterday), entry("excluded", app = "app.games"),
            entry("excluded-past", app = "app.games", at = yesterday),
        )
        val query = HistoryQuery(HistoryPeriod.TODAY, group = HistoryField.APP, compare = true)
            .withApps(setOf("app.games"), exclude = true)
        val result = requireNotNull(query.run(rows, now, zone))
        assertEquals(3, result.total.count)
        assertEquals(5, result.prior?.count)
        assertEquals(setOf("app.browser", "app.mail"), result.groups.map { it.name }.toSet())
        val browser = query.drillDown("app.browser")
        assertEquals(setOf("app.browser"), browser.selectedApps)
        assertFalse(browser.excludingApps)
        assertEquals(4, browser.run(rows, now, zone)?.prior?.count)
    }

    @Test fun `related app selection can be changed or cleared without losing other exact filters`() {
        val ip = mapOf(HistoryField.IP to "192.0.2.8")
        val related = HistoryQuery(exact = ip + (HistoryField.APP to "app.browser"),
            apps = setOf("app.browser"), excludeApps = true)
        val rows = listOf(entry("web"), entry("mail", app = "app.mail"), entry("elsewhere", app = "app.mail").copy(ip = "192.0.2.9"))
        assertEquals(setOf("app.browser"), related.selectedApps)
        assertFalse(related.excludingApps)
        assertEquals("web", related.run(rows, now, zone)?.matching?.single()?.id)
        val changed = related.withApps(setOf("app.mail"))
        assertEquals("mail", changed.run(rows, now, zone)?.matching?.single()?.id)
        assertEquals(HistoryQuery(exact = ip), changed.withApps(emptySet()))
    }

    @Test fun `usage splits deltas at local midnight without keeping destinations`() {
        val book = HistoryBook()
        val yesterday = time("2026-03-07T23:55")
        book.poll(entry("a", "active", at = yesterday), wall = yesterday)
        book.poll(entry("a", at = yesterday, up = 1100), entry("b", "failed", dns = true, up = 0, down = 0))
        val state = book.snapshot()
        assertEquals(2, state.events.size)
        assertEquals(listOf(100L, 1000L), state.daily.map { it.up })
        assertEquals(listOf(1, 1), state.daily.map { it.count })
        assertEquals(1, state.daily.last().failed)
        for (row in state.daily) {
            assertTrue(listOf(row.ip, row.domain, row.ssid, row.rule, row.reason, row.list).all(String::isEmpty))
            assertEquals(0, row.destPort)
            assertEquals("app.browser", row.app)
        }
    }

    @Test fun `retention expires local days through the spring clock change and selective deletion keeps other rows`() {
        val book = HistoryBook()
        book.options = HistoryOptions(days = 3)
        val yesterday = time("2026-03-07T23:55")
        book.poll(entry("old", at = yesterday), wall = yesterday)
        book.poll(entry("a"), entry("b"))
        book.options = book.options.copy(days = 2)
        book.trim(time("2026-03-09T00:02"), zone)
        book.deleteCompleted(setOf("a"))
        assertEquals("b", book.snapshot().events.single().id)
        assertEquals(2, book.snapshot().daily.single().count)
        book.deleteCompleted(null)
        assertTrue(book.snapshot().daily.isEmpty())
        assertTrue(book.snapshot().events.isEmpty())
    }

    @Test fun `groups preserve filters and compare with the preceding period`() {
        val yesterday = time("2026-03-07T23:55")
        val rows = listOf(
            entry("a", "blocked", network = "mobile", up = 0, down = 0),
            entry("b", "blocked", app = "test.social", network = "mobile"),
            entry("c", "blocked", network = "mobile", at = yesterday),
            entry("d", "blocked", network = "wifi"),
            entry("e", network = "mobile"),
        )
        val query = HistoryQuery(HistoryPeriod.TODAY, search = "OFFICE service.ex",
            filters = setOf(HistoryFilter.MOBILE, HistoryFilter.BACKGROUND, HistoryFilter.BLOCKED),
            group = HistoryField.APP, order = HistoryOrder.BYTES, compare = true)
        val result = requireNotNull(query.run(rows, now, zone))
        assertEquals(listOf("test.social", "app.browser"), result.groups.map { it.name })
        assertEquals(2, result.total.blocked)
        assertEquals(1, result.prior?.blocked)
        assertEquals(1, result.groups.last().previous?.count)
        val related = query.drillDown("app.browser")
        assertEquals("a", related.run(rows, now, zone)?.matching?.single()?.id)
    }

    @Test fun `display names search alongside package IDs and alternative filters within a category`() {
        val rows = listOf(
            entry("a", "blocked", network = "mobile"),
            entry("b", "failed", network = "wifi"),
            entry("c", "closed", network = "mobile"),
            entry("d", "blocked", network = "ethernet"),
            entry("e", "failed", app = "app.other"),
        )
        val query = HistoryQuery(search = "Luna WEB browser", filters = setOf(
            HistoryFilter.MOBILE, HistoryFilter.WIFI, HistoryFilter.BLOCKED, HistoryFilter.FAILED,
        ))
        val view = requireNotNull(query.run(rows, now, zone, mapOf("app.browser" to "Luna Web")))
        assertEquals(listOf("a", "b"), view.matching.map { it.id })
        assertEquals(1, view.total.blocked)
        assertEquals(1, view.total.failed)
    }

    @Test fun `drilling into an app within a destination preserves the destination for selective deletion`() {
        val rows = listOf(entry("target"), entry("other-ip").copy(ip = "192.0.2.9"), entry("other-app", app = "app.social"))
        val byIp = HistoryQuery(group = HistoryField.IP).drillDown("192.0.2.8")
        val byApp = byIp.copy(group = HistoryField.APP).drillDown("app.browser")
        assertEquals("target", byApp.run(rows, now, zone)?.matching?.single()?.id)
    }

    @Test fun `date ranges include the selected last date and reject impossible dates`() {
        val query = HistoryQuery(HistoryPeriod.CUSTOM, "2026-03-07", "2026-03-08")
        val rows = listOf(entry("a", at = time("2026-03-08T23:59")), entry("b", at = time("2026-03-09T00:00")))
        assertEquals("a", query.run(rows, now, zone)?.matching?.single()?.id)
        assertNull(query.copy(through = "2026-02-30").window(now, zone))
        assertNull(query.copy(through = "2026-03-06").window(now, zone))
    }
}
