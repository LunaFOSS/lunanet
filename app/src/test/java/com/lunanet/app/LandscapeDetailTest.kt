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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w920dp-h400dp-land-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class LandscapeDetailTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun evidenceOpensBesideTheSummaryAndCapturesSpanBothColumns() {
        val app = ui.activity.application as NetApplication
        ui.waitUntil(10_000) { app.history.state.value.ready && app.settings.value != null }
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val now = System.currentTimeMillis()
        val entry = HistoryEntry("event", now, app = pkg, ip = "192.0.2.7", domain = "reader.example",
            visibility = "inferred", status = "closed", duration = 830, network = "wifi", route = "direct",
            destPort = 443, protocol = "tcp", up = 242, down = 3860, storedPayload = true,
            details = doc("kind" to "direct", "lookupId" to "dns", "lookupTime" to now - 500,
                "lookupScope" to "app", "lookupTtl" to 600, "lookupExpires" to now + 599500).toString())
        val dns = HistoryEntry("dns", now - 550, app = pkg, ip = "10.111.0.2", domain = entry.domain,
            dns = true, dnsType = "A", dnsCode = "NOERROR", dnsAnswers = listOf(entry.ip), status = "closed",
            protocol = "udp", destPort = 53, details = doc("dnsResolver" to "192.0.2.53").toString())
        app.history.testState.value = HistoryState(ready = true, events = listOf(entry, dns))
        ui.onNode((hasText("Activity") or hasContentDescription("Activity")) and hasClickAction()).performClick()
        ui.awaitText(entry.domain)
        ui.onNode(hasText(entry.domain) and hasContentDescription("Inferred name")).performScrollTo().performClick()
        val sheet = dialogWithText("Connection")
        val width = ui.onNode(sheet).fetchSemanticsNode().boundsInRoot.width
        val title = ui.onNode(hasText(entry.ip) and hasAnyAncestor(sheet)).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val evidence = ui.onNodeWithText("DNS match").assertIsDisplayed()
        val panel = evidence.fetchSemanticsNode().boundsInRoot
        assertTrue(title.left < width * .1f && title.right < panel.left && panel.right > width * .9f)
        ui.preview("connection-landscape", sheet)
        evidence.performClick()
        ui.awaitText("Open original DNS lookup")
        val link = ui.onNodeWithText("Open original DNS lookup").performScrollTo()
        val position = link.fetchSemanticsNode().boundsInRoot.top
        link.performClick()
        val response = ui.onNodeWithText("DNS response").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val records = ui.onNodeWithText("DNS records").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(response.right < records.left)
        ui.onNodeWithContentDescription("Close").performClick()
        ui.awaitText("Open original DNS lookup")
        assertEquals(position, link.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        val bytes = ui.onNodeWithText("Request and response data").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue(bytes.width > width * .9f)
    }
}
