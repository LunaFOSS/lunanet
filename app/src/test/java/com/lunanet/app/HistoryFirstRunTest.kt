package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HistoryFirstRunTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun stoppedViewLinksHomeAndKeepsRecordingChoicesTogether() {
        ui.awaitText("Activity")
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Activity settings")
        ui.onNodeWithText("History").assertIsSelected()
        ui.onNodeWithContentDescription("Filters and sort").assertDoesNotExist()
        ui.onNodeWithContentDescription("Export activity").assertDoesNotExist()
        ui.onNodeWithText("Session only").assertIsDisplayed()
        ui.preview("activity-stopped")
        ui.onNodeWithText("Go to Home").performClick()
        ui.onNodeWithText("Data usage").assertDoesNotExist()
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.preview("activity-usage")
        ui.onNodeWithText("History").performClick()
        ui.onNodeWithText("Activity settings").performClick()
        ui.onNode(hasText("Save new activity") and hasAnyAncestor(isDialog())).assertIsOff()
        ui.onNodeWithText("Record live packets", substring = true).assertDoesNotExist()
        val limitHint = ui.onNodeWithText("Applies to new connections.", substring = true)
        limitHint.assertDoesNotExist()
        ui.onNodeWithText("Captures can include passwords", substring = true).assertIsDisplayed()
        ui.preview("activity-saving", isDialog())
        ui.onNodeWithText("How much to capture").performClick()
        limitHint.assertIsDisplayed()
        ui.onNodeWithText("First 512 KiB each way").performScrollTo().assertIsDisplayed()
    }

    @Test fun savedRowsAndUsageAreAvailableDuringStartupAndAfterStop() {
        ui.awaitText("Activity")
        val app = ui.activity.application as NetApplication
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60")
        val event = HistoryEntry("past", System.currentTimeMillis() - 60_000, app = pkg,
            status = "closed", domain = "saved.example", visibility = "tls", up = 1200)
        val loading = HistoryState(options = HistoryOptions(persistent = true), restoring = true,
            events = listOf(event), daily = listOf(event.copy(id = "usage", status = "total")))
        ui.runOnIdle {
            app.phase.value = Phase.STARTING
            app.history.testState.value = loading
        }
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("saved.example")
        ui.onNodeWithText("Loading older activity", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("History").performClick()
        ui.onNodeWithText("This session").performClick()
        ui.runOnIdle {
            app.phase.value = Phase.OFF
            app.history.testState.value = loading.copy(ready = true, restoring = false)
        }
        ui.awaitText("Show saved history")
        ui.onNodeWithText("Show saved history").performClick()
        ui.awaitText("saved.example")
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText("Reader")
    }

    @Test fun oneTimelineShowsPastEventsAndActiveConnectionsWithQuickFilters() {
        val app = ui.activity.application as NetApplication
        app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60")
        app.installSample("Weather", android.R.drawable.ic_menu_compass, "#305385")
        app.phase.value = Phase.ON
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val sample = HistoryEntry("open", now, app = "example.reader", network = "wifi", protocol = "tcp",
            destPort = 443, ip = "192.0.2.20", domain = "reader.example", visibility = "inferred",
            up = 75, down = 620, duration = 850, route = "direct", storedPayload = true)
        val lookup = sample.copy(id = "lookup", time = now - 500, ip = "10.111.0.2", protocol = "udp",
            destPort = 53, visibility = "query", domain = "api.reader.example", dns = true,
            status = "closed", duration = 22, up = 24, down = 43)
        val past = HistoryEntry("past", now - 86_400_000, app = "example.weather", network = "mobile",
            ip = "192.0.2.21", protocol = "tcp", destPort = 443, status = "blocked", route = "block")
        app.history.testState.value = HistoryState(
            options = HistoryOptions(persistent = true), ready = true, sessionStart = now - 5_000,
            events = listOf(past, lookup, sample),
        )
        (app.history.totals as MutableStateFlow<TrafficTotals>).value = TrafficTotals(
            active = 1, up = 99, down = 663, upSpeed = 23, downSpeed = 500)
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Saving history").assertIsDisplayed().performClick()
        ui.onNodeWithText("Save new activity").assertIsOn()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNode(hasText("DNS lookup") and hasText("api.reader.example")).assertIsDisplayed()
        ui.onNode(hasText("reader.example") and hasText("Active")).assertIsDisplayed()
        ui.onNode(hasText("reader.example") and hasContentDescription("Inferred name")).assertIsDisplayed()
        ui.onNode(hasText("api.reader.example") and hasContentDescription("Inferred name")).assertDoesNotExist()
        ui.onNode(hasText("192.0.2.21") and hasContentDescription("Inferred name")).assertDoesNotExist()
        ui.onNode(hasText("192.0.2.21") and hasText("Blocked")).assertIsDisplayed()
        ui.onNodeWithText("IP address").assertDoesNotExist()
        ui.onNodeWithText("Completed").assertDoesNotExist()
        ui.onNodeWithText("Data captured", substring = true).assertDoesNotExist()
        assertTrue(ui.onNodeWithText("reader.example").fetchSemanticsNode().boundsInRoot.top <
            ui.onNodeWithText("DNS lookup").fetchSemanticsNode().boundsInRoot.top)
        ui.preview("activity-live")
        ui.onNodeWithContentDescription("Session totals").performClick()
        ui.onNodeWithText("Session total", substring = true).assertIsDisplayed()
        ui.onNodeWithText("1 active", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("Session totals").performClick()
        ui.onNodeWithText("This session").performClick().assertIsSelected()
        ui.awaitText("api.reader.example")
        ui.onNodeWithText("192.0.2.21").assertDoesNotExist()
        ui.onNodeWithText("Active now").performClick().assertIsSelected()
        ui.awaitText("reader.example")
        ui.onNodeWithText("api.reader.example").assertDoesNotExist()
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Export activity").assertIsDisplayed()
        ui.onNodeWithText("Delete matching records").assertDoesNotExist()
        val activity = ui.activity
        ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Export activity").assertDoesNotExist()
        ui.preview("activity-history")
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("History").performClick()
        ui.onNodeWithText("Active now").assertIsSelected()
        ui.onNodeWithText("All time").performClick()
        ui.awaitText("192.0.2.21")
        val sliders = ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected()
        val position = sliders.fetchSemanticsNode().boundsInRoot
        sliders.performClick()
        assertEquals(position, ui.onNodeWithContentDescription("Close filters").fetchSemanticsNode().boundsInRoot)
        ui.preview("activity-live-filters")
        ui.onNodeWithText("Networks").performScrollTo().performClick()
        ui.onNodeWithText("Mobile data").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Close filters").assertIsDisplayed().assertIsSelected().performClick()
        ui.onNodeWithContentDescription("Close filters").assertDoesNotExist()
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected()
        ui.onNode(hasText("Mobile data") and hasContentDescription("Remove filter")).assertIsDisplayed()
        ui.awaitText("192.0.2.21")
        ui.onNodeWithText("api.reader.example").assertDoesNotExist()
        ui.onNodeWithText("This session").performClick()
        ui.awaitText("No matches")
        ui.onNodeWithText("Clear filters").performScrollTo().performClick()
        ui.awaitText("reader.example")
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h891dp")
    @Test fun failedLookupWithLargeTypeKeepsItsStatusAndOpensTheFullName() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.settings.value = initial().change("uiScale" to "1.2")
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60")
        val lookup = HistoryEntry("lookup", System.currentTimeMillis(), app = reader, dns = true,
            status = "failed", dnsCode = "SERVFAIL", domain = "a.very.long.service.name.reader.example",
            failure = "Direct DNS 192.168.1.1 · Android denied access.",
            visibility = "query", network = "wifi", route = "direct")
        app.history.testState.value = HistoryState(
            options = HistoryOptions(persistent = true), events = listOf(lookup), ready = true,
        )
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText(lookup.failure).assertDoesNotExist()
        ui.onNode(hasText("Reader") and hasText("DNS lookup") and hasText("Failed"))
            .performScrollTo().assertIsDisplayed().performClick()
        ui.onNode(hasText(lookup.domain) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(lookup.failure).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Server failed (SERVFAIL)").performScrollTo().assertIsDisplayed()
    }

    @Test fun failedLocalConnectionShowsTheExplanationOnlyOnTap() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60")
        val connection = HistoryEntry("local", System.currentTimeMillis(), app = reader, ip = "192.168.1.40",
            status = "failed", reason = "Default", network = "wifi", route = "direct",
            protocol = "tcp", destPort = 443, duration = 8000,
            failure = "The connection timed out. Luna Net didn’t have the Nearby devices permission for local network access.")
        app.history.testState.value = HistoryState(
            options = HistoryOptions(persistent = true), events = listOf(connection), ready = true,
        )
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText(connection.failure).assertDoesNotExist()
        ui.onNode(hasText("Reader") and hasText(connection.ip) and hasText("Failed")).performClick()
        ui.onNodeWithText(connection.failure).assertIsDisplayed()
        ui.onNodeWithText("Default").assertIsDisplayed()
        ui.preview("local-failure", isDialog())
    }

    @Test fun sessionsRespectTheirStartAndActiveRowsCanBeOlderThanARecentTimeFilter() {
        val now = 1_700_000_000_000L
        val past = HistoryEntry("past", now - 60 * 60_000, status = "closed")
        val active = HistoryEntry("active", now - 35 * 60_000)
        val lookup = HistoryEntry("lookup", now - 120_000, status = "closed", dns = true)
        val justFinished = HistoryEntry("recent", now - 40 * 60_000, duration = 39 * 60_000, status = "closed")
        val rows = listOf(past, active, lookup, justFinished)
        fun matches(query: HistoryQuery, start: Long = active.time) =
            requireNotNull(query.run(rows, now, ZoneOffset.UTC, sessionStart = start)).matching
        val session = HistoryQuery(period = HistoryPeriod.SESSION)
        assertEquals(listOf(lookup, active), matches(session))
        assertTrue(matches(session, 0).isEmpty())
        assertEquals(listOf(lookup), matches(HistoryQuery(period = HistoryPeriod.FIVE_MINUTES)))
        assertEquals(listOf(lookup, active, justFinished), matches(HistoryQuery(period = HistoryPeriod.RECENT)))
        assertEquals(listOf(active), matches(HistoryQuery(filters = setOf(HistoryFilter.ACTIVE))))
        assertTrue(matches(session.copy(filters = setOf(HistoryFilter.BLOCKED))).isEmpty())
    }

    @Test fun summaryShowsTheDecisiveBlockAndExpandsAllMatchesInEvaluationOrder() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val details = doc("matches" to org.json.JSONArray(listOf("Split tunnel", "Block tracker")),
            "stop" to "match", "stoppedBy" to "Block tracker")
        val entry = HistoryEntry("two", System.currentTimeMillis(), status = "blocked",
            ip = "192.0.2.10", network = "wifi", route = "block", protocol = "tcp", destPort = 443,
            rule = "Block tracker", reason = "Rule", details = details.toString())
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.ip)
        ui.onNodeWithText(entry.ip).performClick()
        val summary = ui.onNode(hasText("Rules (2)") and hasText("Blocked by Block tracker"))
        summary.assertIsDisplayed()
        ui.onNodeWithText("1. Split tunnel").assertDoesNotExist()
        summary.performClick()
        val first = ui.onNodeWithText("1. Split tunnel").assertIsDisplayed()
        val second = ui.onNodeWithText("2. Block tracker").assertIsDisplayed()
        assertTrue(first.fetchSemanticsNode().boundsInRoot.top < second.fetchSemanticsNode().boundsInRoot.top)
        ui.onNodeWithText("Skipped later rules", substring = true).assertIsDisplayed()
        ui.preview("connection-rule-summary", dialogWithText("Connection"))
        summary.performClick()
        first.assertDoesNotExist()
    }

    @Test fun websiteBlockShowsTheOuterNameUsedForRulesSeparatelyFromTheDnsHint() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val entry = requireNotNull(doc(
            "id" to "website", "time" to now, "status" to "blocked", "ip" to "192.0.2.17",
            "protocol" to "tcp", "destPort" to 443, "applicationProtocol" to "TLS",
            "domain" to "shop.example", "visibility" to "outer", "route" to "block",
            "reason" to "Rule", "rule" to "Block shopping",
            "details" to doc("websiteSource" to "outer", "dnsHint" to "shared.example", "lookupMultiple" to true),
        ).historyEntry())
        val query = HistoryQuery(filters = setOf(HistoryFilter.BLOCKED, HistoryFilter.OBSERVED))
        assertEquals(listOf(entry), query.run(listOf(entry), now, ZoneOffset.UTC)!!.matching)
        app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.domain)
        ui.onNodeWithContentDescription("Inferred name").assertDoesNotExist()
        ui.onNode(hasText(entry.domain) and hasText("Blocked")).performClick()
        ui.onNodeWithText("Outer TLS name").assertIsDisplayed()
        ui.onNodeWithText("Block shopping", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Routing and firewall").performScrollTo().performClick()
        ui.onNodeWithText("Name at rule check").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(joinFields(entry.domain, "Outer TLS name")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("DNS match").performScrollTo().performClick()
        ui.onNodeWithText("shared.example").performScrollTo().assertIsDisplayed()
    }

    @Test fun detailShowsRecordedIPAndLinksToMatchingDnsWithoutLosingTheConnection() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60")
        val now = System.currentTimeMillis()
        val ip = "192.0.2.22"
        val connection = HistoryEntry("test", now, app = pkg, status = "closed", duration = 1250,
            ip = ip, domain = "reader.example", visibility = "inferred", sourcePort = 51823, destPort = 443,
            network = "wifi", route = "a", tunnel = "Zürich", provider = "Example VPN", rule = "Reading",
            reason = "Rule", protocol = "tcp", up = 2400, down = 72140, storedPayload = true,
            details = doc("uid" to 10168, "sourceIp" to "10.111.0.1", "lookupId" to "original",
                "lookupTime" to now - 135, "lookupTtl" to 600, "lookupExpires" to now + 299865,
                "lookupScope" to "app", "kind" to "wg", "profile" to "Personal", "requestedName" to "Zürich",
                "websiteCheckMs" to 12, "openMs" to 65, "firstSentMs" to 70, "firstReceivedMs" to 110, "limitKiB" to 4).toString())
        val dns = HistoryEntry("original", now - 153, app = pkg, status = "closed", duration = 18, dns = true,
            domain = connection.domain, visibility = "query", ip = "10.111.0.2", dnsType = "A", dnsCode = "NOERROR",
            dnsAnswers = listOf(ip), network = "wifi", route = "a", tunnel = "Zürich", protocol = "udp", destPort = 53,
            details = doc("dnsId" to 28372, "dnsResolver" to "10.0.0.53", "dnsTransport" to "udp", "dnsPort" to 53,
                "dnsCount" to 1, "dnsFlags" to org.json.JSONArray(listOf("RD", "RA"))).toString())
        val events = listOf(dns, connection, connection.copy(id = "second", time = now - 2000, domain = "news.example"))
        app.history.testState.value =
            HistoryState(options = HistoryOptions(persistent = true), events = events, ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("news.example")
        ui.onNode(hasText(connection.domain) and hasContentDescription("Inferred name")).performClick()
        val title = ui.onNode(hasText(ip) and hasAnyAncestor(isDialog()))
        val inferred = ui.onNodeWithText("Inferred name")
        assertTrue(title.fetchSemanticsNode().boundsInRoot.top < inferred.fetchSemanticsNode().boundsInRoot.top)
        ui.onNodeWithText("Likely match from DNS.", substring = true).assertIsDisplayed()
        ui.preview("connection-details", isDialog())
        ui.onNodeWithText("DNS match").performScrollTo().performClick()
        ui.awaitText("Open original DNS lookup")
        ui.onNodeWithText("600 seconds").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open original DNS lookup").performScrollTo()
        val position = ui.onNodeWithText("Open original DNS lookup").fetchSemanticsNode().boundsInRoot.top
        ui.preview("match-evidence", isDialog())
        ui.onNodeWithText("Open original DNS lookup").performClick()
        ui.onNodeWithText("DNS records").performScrollTo().performClick()
        ui.onNodeWithText("10.0.0.53").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("RD, RA").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.awaitText("Open original DNS lookup")
        val restored = ui.onNodeWithText("Open original DNS lookup").assertIsDisplayed()
        assertEquals(position, restored.fetchSemanticsNode().boundsInRoot.top, 1f)
        ui.onNodeWithText("600 seconds").assertExists()
        ui.onNodeWithText("Routing and firewall").performScrollTo().performClick()
        ui.onNodeWithText("WireGuard").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Timing and data").performScrollTo().performClick()
        ui.onNodeWithText("Website check ended").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("12 ms").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("110 ms").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Technical details").performScrollTo().performClick()
        ui.onNodeWithText("10168").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("10.111.0.1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Related activity").performScrollTo().performClick()
        ui.awaitText("Names for this address · 2 distinct")
        ui.onNodeWithText("Same IP address").assertExists()
        ui.onNodeWithText("Last seen").performScrollTo()
        ui.preview("related-activity", isDialog())
        ui.onNodeWithText("2 distinct", substring = true).performScrollTo().assertIsDisplayed()
        assertEquals(2, DestinationSummary(connection, events).usage.count)
        assertEquals(1, DestinationSummary(connection, events).lookups)
    }

    @Test fun filtersCanFindCapturedDataOrAnAnswerWithoutSearchingRawPayloads() {
        val payload = requireNotNull(CapturedBytes.read(doc("sentPreview" to "c2VjcmV0")))
        val lookup = HistoryEntry("dns", 1, dns = true, dnsAnswers = listOf("192.0.2.12"),
            domain = "reader.example", visibility = "query", dnsType = "A", dnsCode = "NOERROR")
        val connection = HistoryEntry("ip", 2, ip = "192.0.2.13", payload = payload)
        fun matches(query: HistoryQuery) = requireNotNull(
            query.run(listOf(lookup, connection), 3, ZoneOffset.UTC)
        ).matching
        assertEquals(listOf(connection), matches(HistoryQuery(filters = setOf(HistoryFilter.CAPTURED))))
        assertEquals(listOf(lookup), matches(HistoryQuery(search = "dns 192.0.2.12 noerror")))
        assertTrue(matches(HistoryQuery(search = "c2VjcmV0")).isEmpty())
        assertTrue(matches(HistoryQuery(search = "secret")).isEmpty())
    }

    @Test fun savedActivityStartsCombinedWithOptionalTypeAndAppUsageFilters() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val now = System.currentTimeMillis()
        val daily = listOf(
            app.installSample("Music", android.R.drawable.ic_media_play, "#614C92"),
            app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60"),
            app.installSample("Weather", android.R.drawable.ic_menu_compass, "#305385"),
        ).mapIndexed { index, pkg ->
            HistoryEntry("total-$index", now, app = pkg, status = "total",
                network = if (index == 1) "mobile" else "wifi", route = "direct",
                up = 500_000L / (index + 1), down = 195_000_000L / (1 + 3 * index), count = 3 + index)
        }
        val lookup = HistoryEntry("dns", now - 5_000, app = "example.reader", dns = true, status = "closed",
            domain = "reader.example", visibility = "query", ip = "10.111.0.2", route = "direct", network = "mobile")
        val connection = HistoryEntry("ip", now, app = "example.music", status = "blocked", ip = "192.0.2.11",
            route = "block", network = "wifi", protocol = "tcp", destPort = 443)
        app.history.testState.value = HistoryState(
            options = HistoryOptions(persistent = true), ready = true,
            events = listOf(lookup, connection), daily = daily,
        )
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.onNodeWithText("History").performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("DNS lookups").assertDoesNotExist()
        assertTrue(ui.onNodeWithText("192.0.2.11").fetchSemanticsNode().boundsInRoot.top <
            ui.onNodeWithText("reader.example").fetchSemanticsNode().boundsInRoot.top)
        ui.preview("saved")
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected().performClick()
        ui.onNodeWithText("Type").performScrollTo().performClick()
        ui.onNodeWithText("DNS lookups").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Close filters").assertIsDisplayed().assertIsSelected().performClick()
        ui.onNodeWithContentDescription("Close filters").assertDoesNotExist()
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected()
        ui.awaitText("reader.example")
        ui.onNodeWithText("192.0.2.11").assertDoesNotExist()
        ui.onNode(hasText("DNS lookups") and hasContentDescription("Remove filter")).assertIsDisplayed().performClick()
        ui.awaitText("192.0.2.11")
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText("Weather")
        ui.onNode(hasText("Reader") and hasText(trafficBytes(daily[1].bytes))).assertIsDisplayed()
        ui.onNodeWithText("4 events", substring = true).assertDoesNotExist()
        ui.preview("totals")
        val sliders = ui.onNodeWithContentDescription("Filters and sort")
        val position = sliders.fetchSemanticsNode().boundsInRoot
        sliders.performClick()
        val close = ui.onNodeWithContentDescription("Close filters").assertIsSelected()
        assertEquals(position, close.fetchSemanticsNode().boundsInRoot)
        close.performClick()
        ui.onNodeWithText("Mobile data").performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Weather").assertDoesNotExist()
        ui.onNodeWithText("Reader").performClick()
        ui.awaitText("Records  ·  Most data used")
        ui.awaitText(trafficBytes(daily[1].bytes))
        ui.onNode(hasText("Reader") and hasText("Direct (no VPN)", substring = true)).performScrollTo().performClick()
        ui.onNodeWithText("Daily total").assertIsDisplayed()
        ui.onNode(hasText("4 events", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }
}
