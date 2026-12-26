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
        ui.awaitText("Recurring traffic")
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
