package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DnsProtectionScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun protectAnswersAndSaveOneTemporaryAliasWithoutDiscardingTheDraft() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Rules")
        ui.runOnIdle { app.settings.value = initial().change("uiScale" to "1.2") }
        fun profile() = requireNotNull(app.settings.value).profiles.single()
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("DNS answer protection").performScrollTo().performClick()
        ui.onNodeWithText("CNAME aliases").performScrollTo().performClick()
        ui.onNodeWithText("Block").performClick()
        ui.onNodeWithText("DNS exceptions").performScrollTo().performClick()
        ui.onNodeWithText("Add DNS exception").performClick()
        ui.onNodeWithText("Skip this check").performScrollTo().performClick()
        ui.onNodeWithText("Filter list · CNAME alias").performClick()
        ui.onNodeWithText("Requested name").performScrollTo().performTextReplacement("NEWS.example.")
        ui.onNodeWithText("CNAME target").performScrollTo().performTextReplacement("*.example")
        ui.onNodeWithText("Save exception").assertIsNotEnabled()
        ui.onNodeWithText("CNAME target").performScrollTo().performTextReplacement("images.example")
        val before = System.currentTimeMillis()
        ui.onNodeWithText("Save exception").performScrollTo().performClick()
        ui.awaitText("news.example → images.example")
        val item = profile().rows(DNS_EXCEPTIONS).single()
        assertTrue(item.getLong("expires") in (before + 900_000)..(System.currentTimeMillis() + 900_000))
        assertEquals("off", profile().dnsCheck("cnamePolicy"))
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Save DNS protection").performScrollTo().performClick()
        ui.waitUntil(10_000) { profile().dnsCheck("cnamePolicy") == "block" }
        assertSame(item, profile().rows(DNS_EXCEPTIONS).single())
    }

    @Test fun refusedAnswerOpensAnExceptionForJustTheOriginalAppAndAlias() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val reader = app.installSample("Reader")
        val cfg = initial()
        val profile = cfg.profiles.single().change("cnamePolicy" to "block", "route" to "direct")
        val check = doc("kind" to "alias", "alias" to "cdn.example", "action" to "block", "list" to "Tracking")
        val info = doc("profile" to profile.name, "dnsProfile" to profile.id, "dnsResolver" to "192.0.2.1",
            "dnsTransport" to "udp", "dnsLocalReply" to true, "dnsChecks" to JSONArray(listOf(check)))
        val entry = HistoryEntry("lookup", System.currentTimeMillis(), app = reader, domain = "images.example",
            dns = true, dnsType = "A", dnsCode = "REFUSED", dnsResult = "REFUSED", status = "blocked",
            route = "direct", reason = "DNS answer protection · DNS 192.0.2.1", details = info.toString())
        ui.runOnIdle {
            app.settings.value = cfg.change("profiles" to JSONArray(listOf(profile)))
            app.history.testState.value = HistoryState(events = listOf(entry), ready = true)
        }
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("images.example")
        ui.onNodeWithText("images.example").performClick()
        ui.awaitText("Answer refused")
        ui.onNodeWithText("Add DNS exception for this app").performScrollTo().performClick()
        ui.onNodeWithText("Save exception").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value?.profiles?.single()?.has(DNS_EXCEPTIONS) == true }
        val saved = requireNotNull(app.settings.value).profiles.single().rows(DNS_EXCEPTIONS).single()
        assertEquals(reader, saved.text("app"))
        assertEquals("images.example", saved.text("domain"))
        assertEquals("cdn.example", saved.text("alias"))
        assertTrue(saved.getLong("expires") > System.currentTimeMillis())
    }
}
