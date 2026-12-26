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
import org.robolectric.shadows.ShadowApplication
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DomainInfoTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val app get() = ui.activity.application as NetApplication

    @Test fun offlineDirectoryUsesMostSpecificValidLabelAndChecksCurrentLists() {
        val catalog = DomainCatalog.bundled
        val match = requireNotNull(catalog.lookup("Test.FCM.GoogleApis.COM."))
        assertEquals("Firebase", match.service)
        assertEquals("Google", match.company)
        assertTrue("google" in catalog.companies(match.category.key))
        assertFalse("google" in catalog.companies("nonexistent"))
        assertTrue("mobile_analytics" in catalog.categories("google"))
        assertFalse("mobile_analytics" in catalog.categories("mixpanel"))
        assertEquals("google_analytics", catalog.lookup("google-analytics.com")?.trackerPage)
        assertEquals("mobile_analytics", match.category.key)
        assertEquals("cdn", catalog.lookup("test.googleapis.com")?.category?.key)
        for (other in listOf("a..googleapis.com", "bad-.googleapis.com", "notgoogleapis.com",
            "googleapis.com.example", "https://googleapis.com", "192.0.2.1")) assertNull(catalog.lookup(other))

        val lists = JSONArray().put(doc("enabled" to true, "name" to "Analytics", "text" to "||metrics.example^"))
            .put(doc("enabled" to false, "name" to "Disabled", "text" to "metrics.example"))
            .put(doc("enabled" to true, "name" to "Exceptions", "allow" to true, "text" to "=ok.metrics.example"))
        val event = HistoryEntry("one", 1000, app = "example.reader", domain = "ok.metrics.example")
        val report = domainReport(event.domain, doc("lists" to lists), listOf(event, event.copy(id = "two", dns = true),
            event.copy(id = "three", domain = "other.example")))
        assertEquals(listOf("Analytics"), report.blocks)
        assertEquals(listOf("Exceptions"), report.allows)
        assertEquals(listOf("example.reader" to 2), report.apps)
        assertTrue(report.inferred)
        assertTrue(report.publicDomain.isEmpty())
    }

    @Test fun offlineToolSendsNothingUntilOpeningTheBrowserAndDropsPrivateSubdomains() {
        ui.awaitText("Tools")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        val intents: ShadowApplication = shadowOf(app)
        intents.clearNextStartedActivities()
        ui.onNodeWithText("Overview").performClick()
        val field = ui.onNodeWithText("Domain or IP address")
        field.performTextInput("device.home.ts.net")
        ui.awaitText("No match in AdGuard", substring = true)
        ui.onNodeWithText("Netify").assertDoesNotExist()
        field.performTextReplacement("sub.google-analytics.com")
        ui.awaitText("Netify")
        ui.onNodeWithText("WhoTracks.Me").performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("Google Analytics") and !hasClickAction()).assertExists()
        ui.preview("domain-info", isDialog())
        field.performTextReplacement("sub.app-measurement.com")
        ui.awaitText("Firebase")
        ui.onNodeWithText("WhoTracks.Me").assertDoesNotExist()
        ui.awaitText("Netify")
        assertNull(intents.nextStartedActivity)
        ui.onNodeWithText("Netify").performScrollTo().performClick()
        assertEquals("https://www.netify.ai/resources/domains/app-measurement.com",
            intents.nextStartedActivity.dataString)
    }

    @Test fun inferredActivityCanOpenRelatedRecordsAndDraftAnAppScopedCompanyRule() {
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val pkg = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val event = HistoryEntry("first", 1000, app = pkg, domain = "app-measurement.com", ip = "192.0.2.1",
            visibility = "inferred", status = "closed")
        val other = event.copy(id = "second", domain = "google-analytics.com", visibility = "tls")
        app.history.testState.value = HistoryState(ready = true, events = listOf(event, other))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(event.domain)
        ui.onNodeWithText(event.domain).performClick()
        ui.awaitText("≈ Firebase", substring = true)
        ui.onNodeWithText("About this domain").performScrollTo().performClick()
        ui.awaitText("Apps in history")
        ui.onNodeWithText("≈ Inferred name").assertExists()
        ui.onNodeWithText("Apps in history").performScrollTo().performClick()
        ui.onNodeWithText("1 event").performScrollTo().assertIsDisplayed()
        ui.preview("domain-history", isDialog())
        ui.onNodeWithText("Related activity").performScrollTo().performClick()
        ui.onNodeWithText("Same company").performScrollTo().performClick()
        ui.awaitText(other.domain)
        ui.onNodeWithText("Company  ·  Google").assertExists()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitText("Apps in history")
        ui.awaitText("1 event")
        ui.onNodeWithText("Create a rule").performScrollTo().performClick()
        ui.onNodeWithText("Only this app").performScrollTo().performClick()
        ui.onNodeWithText("Category and company rules").performScrollTo().performClick()
        ui.onNodeWithText("Block Google").performScrollTo().performClick()
        ui.awaitText("Block connections from Reader to Google domains.")
        ui.onNodeWithText("Save rule").assertIsEnabled()
    }

    @Test fun categoryAndCompanyCanBeCombinedAndExceptionsOnlyAffectThisRule() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        val cfg = initial()
        app.settings.value = cfg.withProfile(cfg.profiles.single().withDefault("direct"))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Block a category or company").performScrollTo().performClick()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.awaitText("Domain category")
        ui.onNodeWithText("Domain category").performScrollTo().performClick()
        ui.onNodeWithText("Mobile analytics").performClick()
        ui.awaitText("Company")
        ui.onNodeWithText("Company").performScrollTo().performClick()
        ui.onNodeWithText("Search").performTextInput("Google")
        ui.onNode(hasText("Google") and !hasSetTextAction()).performClick()
        ui.awaitText("View domains")
        ui.onNodeWithText("View domains").performScrollTo().performClick()
        ui.onNodeWithText("Search domains and services").performTextInput("app-measurement")
        ui.onNodeWithText("app-measurement.com").assertIsDisplayed()
        ui.onNode(hasContentDescription("Close") and hasAnyAncestor(dialogWithText("Domain directory"))).performClick()
        ui.onNodeWithText("Except these domains").performScrollTo().performTextInput("fcm.googleapis.com")
        ui.preview("category-rule", isDialog())
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val profile = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
        val saved = profile.rows("rules").single()
        assertEquals("google", saved.text("company"))
        assertEquals("mobile_analytics", saved.text("category"))
        assertEquals("fcm.googleapis.com", saved.text("exceptDomains"))
        fun route(host: String) = Native.request("trace", doc("settings" to doc("profile" to profile),
            "packet" to doc("domain" to host, "query" to true))).getJSONObject("decision").text("Route")
        assertEquals("block", route("app-measurement.com"))
        assertEquals("direct", route("fcm.googleapis.com"))
        assertEquals("direct", route("google-analytics.com"))
        assertEquals("direct", route("adjust.com"))
        assertEquals("direct", route("unrelated.example"))
    }
}
