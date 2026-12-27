package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NetworkReportScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun start() {
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.settings.value = initial()
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#33665C")
        val now = System.currentTimeMillis()
        val base = HistoryEntry("first", now - 1_000, app = pkg, network = "wifi", ip = "192.0.2.1",
            domain = "news.example", visibility = "tls", protocol = "tcp", destPort = 443, route = "vpn",
            tunnel = "Home", background = true, status = "closed", up = 300, down = 1500, appBuild = 3)
        val visits = List(6) { index -> base.copy(id = "event-$index", time = base.time - 30_000 * index) }
        app.history.testState.value = HistoryState(ready = true, events = visits + listOf(
            base.copy(id = "other", app = "example.notes", domain = "notes.example"),
            base.copy(id = "previous", time = now - 3_600_000, domain = "books.example", background = false)))
        ui.onAllNodesWithText("Activity").onFirst().performClick()
        ui.awaitText("Reader")
    }

    private fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    private fun chartCount(count: Int) = hasContentDescription("Show all events") and
        hasText(requestCount(count), substring = true)

    @Test fun connectionReportOpensDuringRestoreAndKeepsTheSelectedEventsUntilBack() {
        start()
        val history = app.history.testState
        val complete = history.value
        val page = HistoryState(restoring = true, events = complete.events.take(6),
            progress = RestoreProgress(6, complete.events.size.toLong()))
        ui.runOnIdle { history.value = page }
        ui.onAllNodesWithText("news.example").onFirst().performClick()
        ui.awaitText("Connection")
        val heading = hasContentDescription("Network report for Reader") and hasAnyAncestor(dialogWithText("Connection"))
        val before = ShadowDialog.getShownDialogs().size
        ui.onNode(heading).performClick()
        ui.awaitText("App report")
        ui.awaitText("Partial results", substring = true)
        ui.onNode(hasText("6 of 8 records", substring = true) and hasAnyAncestor(dialogWithText("App report"))).assertIsDisplayed()
        ui.waitUntil(10_000) { ui.onAllNodes(chartCount(6)).fetchSemanticsNodes().size == 1 }
        ui.preview("partial-report", dialogWithText("App report"))
        assertEquals(before + 1, ShadowDialog.getShownDialogs().size)
        ui.onNodeWithText("Network reports").assertDoesNotExist()
        ui.onNodeWithText("Compare activity").assertDoesNotExist()
        ui.onNodeWithText("Recurring traffic").assertDoesNotExist()
        ui.onNode(chartCount(6)).performScrollTo().performClick()
        ui.awaitText("Watch traffic")
        val records = hasAnyAncestor(dialogWithText("All events"))
        ui.runOnIdle { history.value = complete }
        ui.awaitText("Updating reports", substring = true)
        ui.onNode(records and hasText("6 events", substring = true)).assertExists()
        ui.onNode(records and hasText("books.example")).assertDoesNotExist()
        back()
        ui.awaitText("1 pattern")
        ui.onNode(chartCount(7)).assertExists()
        ui.onNodeWithText("Partial results", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Compare activity").assertExists()
        back()
        ui.onNode(heading).assertIsDisplayed()
    }

    @Test fun reportSearchCanRefreshDuringRestoreAndFinishInsideTheSelectedApp() {
        start()
        val history = app.history.testState
        val complete = history.value
        ui.runOnIdle { history.value = HistoryState(restoring = true, events = complete.events.take(3)) }
        ui.onNodeWithContentDescription("Network reports").performClick()
        ui.awaitText("Search apps")
        ui.onNodeWithText("Search apps").performTextInput("Rea")
        val index = hasAnyAncestor(dialogWithText("Network reports"))
        fun reader(count: Int) = index and hasText("Reader") and hasText(requestCount(count), substring = true)
        ui.waitUntil(10_000) { ui.onAllNodes(reader(3)).fetchSemanticsNodes().size == 1 }
        ui.runOnIdle { history.value = HistoryState(restoring = true, events = complete.events.take(6)) }
        ui.onNode(reader(3)).assertExists()
        ui.onNodeWithContentDescription("Refresh reports").performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(reader(6)).fetchSemanticsNodes().size == 1 }
        ui.onNode(reader(6)).performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(chartCount(6)).fetchSemanticsNodes().size == 1 }
        ui.runOnIdle { history.value = complete }
        ui.waitUntil(10_000) { ui.onAllNodes(chartCount(7)).fetchSemanticsNodes().size == 1 }
        back()
        ui.onNode(index and hasText("Rea")).assertExists()
        ui.onNode(reader(7)).assertExists()
        ui.onNode(index and hasText("example.notes")).assertDoesNotExist()
    }

    @Test fun stoppingDropsTemporaryEvidenceEvenWhileOlderEventsAreStillLoading() {
        start()
        val history = app.history.testState
        val temporary = history.value.events.first().copy(diskId = -1)
        val stopped = HistoryState(restoring = true, removalRevision = 1)
        ui.runOnIdle {
            history.value = HistoryState(restoring = true, sessionStart = temporary.time, events = listOf(temporary))
        }
        ui.onAllNodesWithContentDescription("Network report for Reader").onFirst().performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(chartCount(1)).fetchSemanticsNodes().size == 1 }
        ui.onNode(chartCount(1)).performScrollTo().performClick()
        ui.awaitText("Watch traffic")
        ui.runOnIdle { history.value = stopped }
        ui.awaitText("No matches in the events loaded so far.")
        ui.onNodeWithText("Watch traffic").assertDoesNotExist()
        ui.onNodeWithText(temporary.domain).assertDoesNotExist()
        val saved = temporary.copy(id = "older", diskId = 1, domain = "saved.example")
        ui.runOnIdle { history.value = HistoryState(restoring = true, events = listOf(saved), removalRevision = 1) }
        ui.waitUntil(10_000) { ui.onAllNodes(chartCount(1)).fetchSemanticsNodes().size == 1 }
        ui.onNode(chartCount(1)).performScrollTo().performClick()
        ui.awaitText("Watch traffic")
        ui.onNode(hasAnyAncestor(dialogWithText("All events")) and hasText(saved.domain)).assertExists()
    }

    @Test fun dnsRoutesLinkToAttemptsAndKeepTheSameScopeInAlerts() {
        start()
        val lookup = app.history.state.value.events.first().copy(dns = true, ip = "10.111.0.2",
            dnsType = "A", dnsCode = "NOERROR", dnsResult = "NOERROR", rule = "Private services",
            protocol = "udp", destPort = 53, visibility = "query", tunnel = "Work / West",
            details = """{"profile":"Work","dnsSource":"rule","dnsRule":"Private services","dnsResolver":"10.2.0.2",
                "attempts":2,"backupUsed":true,"dnsBackupRoute":true,"dnsTransport":"udp","requestedName":"East",
                "dnsPrevious":[{"name":"East","server":"10.1.0.1","result":"TIMEOUT","ms":3000}]}""")
        val local = lookup.copy(id = "local", status = "blocked", route = "block", tunnel = "",
            domain = "blocked.example", details = """{"dnsTransport":"local","dnsSource":"block"}""")
        val rows = listOf(lookup, local, lookup.copy(id = "other", dns = false))
        app.history.testState.value = HistoryState(ready = true, events = rows)
        ui.onNodeWithContentDescription("Network reports").performClick()
        ui.awaitText("DNS routes")
        ui.onNodeWithText("DNS routes").performClick()
        ui.awaitText("No upstream request")
        ui.preview("dns-routes", dialogWithText("Group by"))
        ui.onNode(hasText("Work / West", substring = true) and hasText("10.2.0.2", substring = true)).performClick()
        ui.awaitText("Watch traffic")
        val finding = hasAnyAncestor(dialogWithText("Watch traffic"))
        ui.onNode(finding and hasText("blocked.example")).assertDoesNotExist()
        ui.onNode(finding and hasText("news.example") and hasText("Private services", substring = true)).performClick()
        ui.awaitText("DNS records")
        ui.onNodeWithText("DNS records").performScrollTo().performClick()
        ui.onNodeWithText("Earlier DNS attempts").performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("10.1.0.1", substring = true) and hasText("Timed out", substring = true)).assertExists()
        back()
        ui.onNodeWithText("Watch traffic").performClick()
        ui.onNodeWithText("Save view and alert").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().size == 1 }
        val saved = app.settings.value!!.activityViews().single()
        assertEquals(listOf(lookup), saved.query.run(rows, System.currentTimeMillis(),
            java.time.ZoneId.systemDefault())!!.matching)
        back()
        ui.onNodeWithText("No upstream request").assertIsDisplayed()
    }

    @Test fun directReportShowsTheDecidingRuleAndKeepsAttemptsSeparate() {
        start()
        val row = app.history.state.value.events.first().copy(route = "direct", tunnel = "",
            rule = "Office", ip = "8.8.8.8", details = """{"routePinned":true}""")
        app.history.testState.value = HistoryState(ready = true, events = listOf(row,
            row.copy(id = "local", ip = "192.168.1.1"),
            row.copy(id = "failed", status = "failed", domain = "failed.example",
                details = """{"attempts":1,"directBackupAttempt":true}""")))
        ui.onNodeWithContentDescription("Network reports").performClick()
        ui.awaitText("Outside the VPN")
        ui.onNodeWithText("Outside the VPN").performClick()
        ui.awaitText("Public IP · routing rule")
        ui.preview("direct-traffic", dialogWithText("VPN skipped"))
        ui.onNodeWithText("Public IP · routing rule").performClick()
        ui.awaitText("Watch traffic")
        ui.onNode(hasAnyAncestor(dialogWithText("Watch traffic")) and hasText("Office", substring = true)
            and hasText("news.example")).assertIsDisplayed()
        back()
        ui.onNodeWithText("Attempts only").performClick()
        ui.awaitText("Public IP · direct backup")
        ui.onNodeWithText("Public IP · routing rule").assertDoesNotExist()
        ui.onNodeWithText("Public IP · direct backup").performClick()
        ui.awaitText("Watch traffic")
        ui.onNode(hasAnyAncestor(dialogWithText("Watch traffic")) and hasText("failed.example")).assertIsDisplayed()
    }

    @Test fun appIconToFindingToAlertAndBackFromConnection() {
        start()
        val before = ShadowDialog.getShownDialogs().size
        ui.onAllNodesWithContentDescription("Network report for Reader").onFirst().performClick()
        ui.awaitText("1 pattern")
        assertEquals(before + 1, ShadowDialog.getShownDialogs().size)
        ui.onNodeWithText("App report").assertIsDisplayed()
        ui.onNodeWithText("Network reports").assertDoesNotExist()
        ui.preview("app-network-report", dialogWithText("App report"))
        ui.onNodeWithText("Recurring traffic").performScrollTo().performClick()
        ui.awaitText("Timing and data")
        ui.onNode(hasText("news.example") and hasAnyAncestor(dialogWithText("Timing and data"))).performClick()
        ui.awaitText("Watch traffic")
        ui.preview("report-evidence", dialogWithText("Watch traffic"))
        ui.onNodeWithText("Watch traffic").performClick()
        ui.awaitText("Save view and alert")
        ui.onNodeWithText("Save view and alert").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().size == 1 }
        val saved = app.settings.value!!.activityViews().single()
        assertEquals(AlertKind.MATCH, saved.alert?.kind)
        assertEquals(setOf("example.reader"), saved.query.selectedApps)
        assertEquals("news.example", saved.query.exact[HistoryField.DOMAIN])
        assertEquals("443", saved.query.exact[HistoryField.PORT])
        ui.onAllNodes(hasText("Reader") and hasAnyAncestor(dialogWithText("Watch traffic"))).onFirst().performClick()
        ui.awaitText("Connection")
        back()
        ui.onNodeWithText("Watch traffic").assertIsDisplayed()
        ui.onNodeWithText("Create rule").performClick()
        ui.awaitText("Website names")
        ui.onNodeWithText("=news.example").assertExists()
        back()
        ui.awaitText("Watch traffic")
        back()
        ui.onNodeWithText("Timing and data").assertIsDisplayed()
        back()
        ui.onNodeWithText("Recurring traffic").assertIsDisplayed()
        back()
        ui.awaitDialogsClosed()
    }

    @Test fun appHeadingOpensTheReportAndReturnsToTheOriginalConnection() {
        start()
        ui.onAllNodesWithText("news.example").onFirst().performClick()
        ui.awaitText("Connection")
        val heading = hasText("Reader") and hasContentDescription("Network report for Reader") and
            hasAnyAncestor(dialogWithText("Connection"))
        ui.onNode(heading).assertHasClickAction().performClick()
        ui.awaitText("App report")
        back()
        ui.onNode(heading).assertIsDisplayed()
    }

    @Test fun browseReportsSearchAndInspectOnlyThisAppsBackgroundTraffic() {
        start()
        val before = ShadowDialog.getShownDialogs().size
        ui.onNodeWithContentDescription("Network reports").assertIsDisplayed().performClick()
        ui.awaitText("Search apps")
        ui.onNodeWithText("Search apps").performTextInput("Rea")
        ui.onNodeWithText("Search apps").performTextInput("der")
        val result = hasText("Reader") and hasText("7 events", substring = true) and hasAnyAncestor(dialogWithText("Network reports"))
        ui.waitUntil(10_000) { ui.onAllNodes(result).fetchSemanticsNodes().size == 1 }
        assertEquals(before + 1, ShadowDialog.getShownDialogs().size)
        ui.onNode(result).performClick()
        ui.awaitText("Highlights")
        ui.onNodeWithText("Background").performScrollTo().performClick()
        ui.awaitText("Watch traffic")
        ui.onNode(hasText("6 events", substring = true) and hasAnyAncestor(dialogWithText("Watch traffic"))).assertExists()
        ui.onNode(hasText("books.example") and hasAnyAncestor(dialogWithText("Watch traffic"))).assertDoesNotExist()
        back()
        ui.onNodeWithText("Background").assertIsDisplayed()
        back()
        ui.onNodeWithText("Search apps").assertIsDisplayed()
    }

    @Test fun refreshUpdatesTheOpenReportAndKeepsItsSearch() {
        start()
        ui.onNodeWithContentDescription("Network reports").assertIsDisplayed().performClick()
        ui.awaitText("Search apps")
        ui.onNodeWithText("Search apps").performTextInput("Rea")
        val index = hasAnyAncestor(dialogWithText("Network reports"))
        fun waitForCount(count: Int) {
            val match = index and hasText("Reader") and hasText("$count events", substring = true)
            ui.waitUntil(10_000) { ui.onAllNodes(match).fetchSemanticsNodes().size == 1 }
        }
        waitForCount(7)
        val sheet = requireNotNull(ShadowDialog.getLatestDialog())
        val count = ShadowDialog.getShownDialogs().size
        val history = app.history.testState.value
        app.history.testState.value = history.copy(events = listOf(history.events.first().copy(id = "extra")) + history.events)
        ui.onNodeWithContentDescription("Refresh reports").performClick()
        waitForCount(8)
        ui.onNode(index and hasText("Rea")).assertExists()
        ui.onNode(index and hasText("example.notes")).assertDoesNotExist()
        assertTrue(sheet.isShowing)
        assertSame(sheet, ShadowDialog.getLatestDialog())
        assertEquals(count, ShadowDialog.getShownDialogs().size)
    }

    @Test fun chartIntervalDraftAsksForADestinationAndAnAction() {
        start()
        ui.onAllNodesWithContentDescription("Network report for Reader").onFirst().performClick()
        ui.awaitText("1 pattern")
        val before = ShadowDialog.getShownDialogs().size
        ui.onNodeWithContentDescription("Show events in this interval").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("Create rule") and isEnabled()).fetchSemanticsNodes().size == 1 }
        assertEquals(before + 1, ShadowDialog.getShownDialogs().size)
        ui.onNode(hasText("6 events") and hasAnyAncestor(dialogWithText("Create rule"))).assertExists()
        ui.onNodeWithText("Create rule").performClick()
        ui.awaitText("Choose a destination")
        ui.awaitText("Choose which destination", substring = true)
        val host = hasText("news.example") and hasAnyAncestor(dialogWithText("Choose a destination"))
        ui.waitUntil(10_000) { ui.onAllNodes(host).fetchSemanticsNodes().size == 1 }
        ui.onNode(host).performClick()
        ui.awaitText("Website names")
        ui.onNodeWithText("=news.example").assertExists()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        assertTrue(app.settings.value!!.profiles.single().rows("rules").isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w850dp-h420dp-land")
    fun companyReportLinksTwoAppsAndPreservesItsScopeOnAWatch() {
        start()
        val owner = DomainCatalog.bundled.entries("advertising", "").first { it.companyId.isNotEmpty() }
        val latest = app.history.state.value.events.first().copy(domain = owner.domain)
        val other = latest.copy(id = "another", app = "example.notes", visibility = "inferred")
        app.history.testState.value = HistoryState(ready = true, events = listOf(latest, other,
            other.copy(id = "outside", domain = "notes.example")))
        ui.onNodeWithContentDescription("Network reports").assertIsDisplayed().performClick()
        ui.awaitText("Show reports for")
        ui.onNodeWithText("Show reports for").performClick()
        ui.onNodeWithText("Companies").performClick()
        ui.awaitText(owner.company, substring = true)
        ui.onNodeWithText("≈ ${owner.company}").performScrollTo().performClick()
        ui.awaitText("Organization report")
        ui.awaitText("All apps")
        ui.preview("organization-report", dialogWithText("Organization report"))
        val parent = hasAnyAncestor(dialogWithText("Organization report"))
        ui.onNode(hasText("2 events", substring = true) and parent and hasClickAction() and hasText("3.5 KiB"))
            .assertExists()
        ui.onNode(hasText("Reader") and parent).performScrollTo().performClick()
        ui.awaitText("Watch traffic")
        ui.onNode(hasText("1 event", substring = true) and hasAnyAncestor(dialogWithText("Watch traffic"))).assertExists()
        ui.onNodeWithText("Watch traffic").performClick()
        ui.onNodeWithText("Save view and alert").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().size == 1 }
        val saved = app.settings.value!!.activityViews().single().query
        assertEquals(owner.company, saved.exact[HistoryField.COMPANY])
        assertEquals(setOf(latest.app), saved.selectedApps)
        assertEquals(listOf(latest), saved.run(app.history.state.value.events,
            System.currentTimeMillis(), java.time.ZoneId.systemDefault())!!.matching)
    }
}
