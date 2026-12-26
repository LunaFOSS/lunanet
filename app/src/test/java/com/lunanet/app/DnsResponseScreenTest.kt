package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DnsResponseScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun showHistory() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#33665C")
        val now = System.currentTimeMillis()
        val lookup = HistoryEntry("one", now, app = reader, status = "closed", domain = "images.example",
            dnsType = "A", dns = true, dnsCode = "NOERROR", dnsResult = "NOERROR", network = "wifi")
        val events = listOf(
            lookup,
            lookup.copy(id = "two", time = now - 1, domain = "empty.example", dnsResult = "NODATA"),
            lookup.copy(id = "three", time = now - 2, domain = "gone.example", dnsCode = "NXDOMAIN", dnsResult = "NXDOMAIN"),
            lookup.copy(id = "four", time = now - 3, domain = "blocked.example", status = "blocked", blocked = 1,
                dnsCode = "REFUSED", dnsResult = "REFUSED", details = doc("dnsLocalReply" to true).toString()),
            lookup.copy(id = "five", time = now - 4, domain = "slow.example", status = "failed", failed = 1,
                dnsCode = "SERVFAIL", dnsResult = "TIMEOUT", details = doc("dnsLocalReply" to true).toString()),
            HistoryEntry("other", now - 5, app = reader, domain = "page.example", visibility = "tls", status = "closed"),
            lookup.copy(id = "six", time = now - 6, domain = "server.example", dnsCode = "REFUSED", dnsResult = "REFUSED"),
        )
        app.history.testState.value = HistoryState(events = events, ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("images.example")
    }

    @Test fun inlineResponsesUpdateLiveAndUndoOneAtATime() {
        ui.onNode(hasText("empty.example") and hasContentDescription("No records of this type (NODATA)")).assertIsDisplayed()
        ui.onNode(hasText("blocked.example") and hasText("Blocked") and hasContentDescription("Request refused (REFUSED)"))
            .assertIsDisplayed()
        ui.preview("dns-responses")
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("DNS response").performScrollTo().performClick()
        ui.onNodeWithText("NODATA").performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.onNodeWithText("images.example").assertDoesNotExist()
        ui.onNodeWithText("NXDOMAIN").performScrollTo().performClick()
        ui.awaitText("2 events")
        ui.onNodeWithText("gone.example").assertIsDisplayed()
        ui.preview("dns-responses-inline")
        val activity = ui.activity
        ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitText("1 event")
        ui.onNodeWithText("gone.example").assertDoesNotExist()
        ui.onNodeWithContentDescription("Close filters").performClick()
        ui.onNode(hasText("DNS  ·  NODATA") and hasContentDescription("Remove filter")).performClick()
        ui.awaitText("7 events")
    }

    @Test fun localAndUpstreamRefusalsKeepDistinctExplanations() {
        ui.onNodeWithText("blocked.example").performClick()
        ui.onNodeWithText("Luna Net refused the request (REFUSED)").assertIsDisplayed()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("server.example").performScrollTo().performClick()
        ui.onNodeWithText("Request refused (REFUSED)").assertIsDisplayed()
        ui.onNodeWithText("Luna Net refused the request (REFUSED)").assertDoesNotExist()
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h750dp-night")
    fun fullEditorAndDetailDistinguishATimeoutFromTheLocalFailureReply() {
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("All filters").performClick()
        val dialog = dialogWithText("All filters")
        fun inPage(label: String) = ui.onNode(hasText(label) and hasAnyAncestor(dialog))
        inPage("DNS response").performScrollTo().performClick()
        inPage("NODATA").performScrollTo().performClick()
        inPage("REFUSED").performScrollTo().assertIsDisplayed()
        ui.preview("dns-responses-all", dialog)
        inPage("TIMEOUT").performScrollTo().performClick()
        inPage("Apply").performClick()
        ui.awaitText("2 events")
        ui.onNodeWithText("slow.example").performScrollTo().performClick()
        ui.onNodeWithText("No reply in time (TIMEOUT)").assertIsDisplayed()
        ui.onNodeWithText("Luna Net reply").assertIsDisplayed()
        ui.onNodeWithText("SERVFAIL").assertIsDisplayed()
        ui.preview("dns-responses-timeout", dialogWithText("Luna Net reply"))
    }
}
