package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class GeoScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val first = HistoryEntry("a", 1000, status = "closed", ip = "8.8.8.8",
        domain = "sample.example", visibility = "tls", down = 1000)
    private val dns = first.copy(id = "dns", dns = true, ip = "9.9.9.9",
        dnsAnswers = listOf(first.ip, "1.1.1.1"), down = 42)
    private val local = first.copy(id = "private", ip = "192.168.1.1", domain = "local.example")

    @Test fun groupingDoesNotCountDnsAnswersAsTrafficAndSkipsUnneededLookups() {
        val rows = listOf(first, first.copy(id = "second"), dns, local)
        val calls = mutableListOf<String>()
        val countries = HistoryCountries {
            calls.add(it)
            app.ipDatabases.value.country(it)
        }
        fun run(q: HistoryQuery) = requireNotNull(q.run(rows, 2000, ZoneOffset.UTC, countries = countries))
        assertEquals(4, run(HistoryQuery()).total.count)
        assertTrue(calls.isEmpty())
        val q = HistoryQuery(group = HistoryField.COUNTRY)
        val result = run(q)
        val groups = result.groups.associate { it.name to it.summary.down }
        assertEquals(mapOf("US" to 2000L, DNS_ONLY to 42L, NON_PUBLIC to 1000L), groups)
        assertEquals(listOf(first.ip, local.ip), calls)
        val refreshed = q.run(listOf(first.copy(down = 2000), first.copy(id = "third", ip = "1.1.1.1")),
            3000, ZoneOffset.UTC, countries = countries)!!
        assertEquals(3000L, refreshed.total.down)
        assertEquals(listOf(first.ip, local.ip, "1.1.1.1"), calls)
        q.run(emptyList(), 4000, ZoneOffset.UTC, countries = countries)
        run(q)
        assertEquals(5, calls.size)
        assertEquals(2, run(q.drillDown("US")).total.count)
        assertEquals(3, run(q.withCountries(setOf("US", NON_PUBLIC))).total.count)
        assertEquals(listOf(dns), run(q.drillDown(DNS_ONLY)).matching)
        val report = domainReport(first.domain, doc(), rows)
        assertEquals(listOf(first.ip), report.connections)
        assertEquals(dns.dnsAnswers, report.answers)
    }

    @Test fun liveRefreshReusesCountryLookupsAcrossLargeHistories() {
        val query = HistoryQuery(group = HistoryField.COUNTRY, order = HistoryOrder.BYTES)
        var lookups = 0
        val resolver = HistoryCountries { lookups++; if (it.endsWith(".1")) "DE" else "FR" }
        val records = List(20_000) { first.copy(id = "row$it", ip = "10.0.${it / 256}.${it % 256}") }
        repeat(4) { tick ->
            val active = first.copy(id = "live", ip = "10.0.0.1", down = tick.toLong())
            val result = query.run(listOf(active) + records, 3000L + tick, ZoneOffset.UTC, countries = resolver)!!
            assertEquals(20_000, lookups)
            assertEquals(20_000_000L + tick, result.total.down)
        }
    }

    @Test fun countryActivityOpensOnlyMatchingConnections() {
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.history.testState.value = HistoryState(ready = true, events = listOf(first, local, dns))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(local.domain)
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Traffic by country").performClick()
        ui.awaitText(countryLabel("US"))
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Traffic map").fetchSemanticsNodes().isNotEmpty() }
        ui.preview("country-activity")
        ui.onNodeWithContentDescription("Zoom in").performClick()
        ui.onNodeWithText(countryLabel("US")).performScrollTo().performClick()
        ui.awaitText(first.domain)
        ui.onNodeWithText(local.domain).assertDoesNotExist()
        ui.onAllNodesWithText(first.domain).assertCountEquals(1)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Traffic map").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Reset map").assertIsEnabled()
    }

    @Test fun offlineInfoSeparatesAddressesInHistoryFromPrivateAndUnknownNames() {
        ui.awaitText("Tools")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.history.testState.value = HistoryState(ready = true, events = listOf(first, dns))
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        ui.onNodeWithText("Overview").performClick()
        val field = ui.onNodeWithText("Domain or IP address")
        field.performTextInput(first.ip)
        ui.awaitText(countryLabel("US"))
        ui.awaitText("AS15169", substring = true)
        field.performTextReplacement(local.ip)
        ui.awaitText("Private and reserved", substring = true)
        ui.onNodeWithText(countryLabel("US")).assertDoesNotExist()
        field.performTextReplacement(first.domain)
        ui.awaitText("Connections in history")
        ui.awaitText("DNS answers in history")
        ui.preview("country-domain", isDialog())
        ui.onNodeWithText("Connections in history").performClick()
        ui.awaitText(first.ip)
    }

    @Test fun countryListScrollsPastTheMapAndBackDuringLiveChanges() {
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        // Resolve synthetic literals only against the packaged file.
        val rows = (1..200).map { index ->
            first.copy(id = "item$index", ip = "$index.1.1.1", down = index * 1000L)
        }
        app.history.testState.value = HistoryState(ready = true, events = rows)
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Traffic by country").performClick()
        val map = ui.onNodeWithContentDescription("Traffic map")
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Traffic map").fetchSemanticsNodes().isNotEmpty() }
        val list = ui.onNode(hasScrollToIndexAction())
        ui.preview("country-list-top")
        list.performScrollToIndex(15)
        map.assertDoesNotExist()
        app.history.testState.value = HistoryState(ready = true, events = rows + first)
        ui.waitForIdle()
        map.assertDoesNotExist()
        ui.preview("country-list-scrolled")
        list.performScrollToIndex(0)
        map.assertIsDisplayed()
    }

    @Test fun countryChipsFilterLiveWithoutOpeningThePicker() {
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.history.testState.value = HistoryState(ready = true, events = listOf(first, local))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(local.domain)
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("Country").performClick()
        ui.awaitText(countryLabel("US"))
        ui.onNodeWithText(countryLabel("US")).performClick()
        ui.awaitText(first.domain)
        ui.onNodeWithText(local.domain).assertDoesNotExist()
        ui.onNodeWithText(countryLabel("US")).performClick()
        ui.awaitText(local.domain)
    }

    @Test fun countryPickerSavesAFirewallRule() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        val cfg = initial()
        app.settings.value = cfg.withProfile(cfg.profiles.single().withDefault("direct"))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Block by country").performScrollTo().performClick()
        ui.onNodeWithText("Destination countries").performScrollTo().performClick()
        ui.onNodeWithText("Search by country or code").performTextInput("United States")
        ui.onNodeWithText(countryLabel("US")).performClick()
        ui.onNodeWithText("Done").performClick()
        ui.preview("country-rule", isDialog())
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val stored = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().rows("rules").single()
        assertEquals("US", stored.text("countries"))
        assertEquals("block", stored.text("route"))
    }
}
