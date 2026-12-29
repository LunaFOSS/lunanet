package com.lunanet.app

import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import java.time.Duration
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val network get() = ui.onNode(hasText("Network") and hasClickAction())

    @Before fun startOnHome() {
        ui.awaitText("Activity")
        ui.onNodeWithText("Home").assertIsSelected()
    }

    // Each Compose dialog has its own dispatcher. A dismissed picker can still
    // be the latest dialog Robolectric created while the sheet underneath is open.
    private fun back() {
        ui.waitForIdle()
        val activity = ui.activity
        ui.runOnUiThread {
            val window = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing }
            val dispatcher = if (window == null) activity.onBackPressedDispatcher
                else (window as ComponentDialog).onBackPressedDispatcher
            dispatcher.onBackPressed()
        }
        ui.waitForIdle()
    }

    // performClick() waits for composition, which hides the gap between a tap
    // and the new page's first frame. Send Back to the window that got the tap.
    private fun tapAndBack(node: SemanticsNodeInteraction) {
        val tap = requireNotNull(node.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val activity = ui.activity
        ui.runOnUiThread {
            val window = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
            val dispatcher = window?.onBackPressedDispatcher ?: activity.onBackPressedDispatcher
            assertTrue(tap())
            assertTrue("Back would leave Luna Net", dispatcher.hasEnabledCallbacks())
            dispatcher.onBackPressed()
            assertFalse(activity.isFinishing)
        }
        ui.waitForIdle()
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    @Test fun settingsSearchOpensTheControlAndKeepsResultsOnBack() {
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithContentDescription("Search Luna Net").performClick()
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("capture storage")
        ui.onNodeWithText("Appearance").assertDoesNotExist()
        ui.preview("settings-search")
        ui.onNodeWithText("Capture storage").performClick()
        ui.onNode(hasText("Capture storage") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        ui.preview("settings-search-match", dialogWithText("Capture storage"))
        back()
        field.assertTextContains("capture storage")
        field.performTextReplacement("kill switch")
        ui.onNodeWithText("Block connections without VPN").performClick()
        ui.onNodeWithText("Open Android VPN settings").assertIsDisplayed()
        back()
        field.performTextReplacement("nonexistent")
        ui.onNodeWithText("No matching features or settings").assertIsDisplayed()
        back()
        ui.onNodeWithText("Appearance").performScrollTo().assertIsDisplayed()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun lookupShortcutsOpenWithTheTargetAndReturnToTheOfflineLookup() {
        ui.onNode(hasText("Tools") and hasClickAction()).performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        val lookup = hasAnyAncestor(dialogWithText("Domain & IP lookup"))
        val field = ui.onNode(lookup and hasSetTextAction())
        field.performTextReplacement("192.0.2.42")
        ui.onNode(lookup and hasText("IP and ASN explorer")).performScrollTo().performClick()
        ui.onNodeWithText("IP address, ASN or operator").assertTextContains("192.0.2.42")
        back()
        field.assertTextContains("192.0.2.42")
        val url = "https://reader.example/news"
        field.performTextReplacement(url)
        ui.onNode(lookup and hasText("Website check")).performScrollTo().performClick()
        ui.awaitText("Start Luna Net to check a website.")
        ui.onNodeWithText("Website address").assertTextContains(url)
        back()
        field.assertTextContains(url)
    }

    @Test fun homeSearchOpensFeaturesInTheirTabsAndDoesNotLeaveSettingsBehind() {
        fun search(query: String, result: String) {
            ui.onNodeWithContentDescription("Search Luna Net").performClick()
            ui.onNode(hasSetTextAction()).performTextReplacement(query)
            ui.onNodeWithText(result).performClick()
        }
        search("home lan", "Saved devices")
        ui.onNode(dialogWithText("Saved devices")).assertIsDisplayed()
        back()
        network.assertIsSelected()
        back()
        search("whois", "Domain & IP lookup")
        ui.onNode(dialogWithText("Domain & IP lookup")).assertIsDisplayed()
        back()
        ui.onNode(hasText("Tools") and hasClickAction()).assertIsSelected()
        back()
        search("split tunneling", "Add rule")
        ui.onNodeWithText("Block a website").assertExists()
        back()
        ui.onNodeWithText("Your rules").assertIsSelected()
        back()
        search("reports", "Network reports")
        ui.awaitText("Network reports")
        ui.onNode(dialogWithText("Network reports")).assertIsDisplayed()
        back()
        ui.onNode(hasText("Activity") and hasClickAction()).assertIsSelected()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
        tapAndBack(ui.onNodeWithContentDescription("Search Luna Net"))
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun exitNodeSearchGoesToTheChosenTailnetWithoutChangingIt() {
        val app = ui.activity.application as NetApplication
        val first = doc("id" to "one", "name" to "Office", "kind" to "tail", "host" to "test-office")
        val second = doc("id" to "two", "name" to "Lab", "kind" to "tail", "host" to "test-lab")
        val cfg = initial().replace("connections", first).replace("connections", second)
        app.settings.value = cfg
        ui.onNodeWithContentDescription("Search Luna Net").performClick()
        ui.preview("feature-index")
        ui.onNode(hasSetTextAction()).performTextReplacement("exit node")
        ui.onNodeWithText("Tailscale settings · Lab").performClick()
        ui.onNode(hasText("Lab") and hasAnyAncestor(dialogWithText("Tailscale"))).assertIsDisplayed()
        back()
        network.assertIsSelected()
        assertTrue(app.settings.value === cfg)
    }

    @Test fun sessionSummaryOpensCurrentTrafficWithoutLosingThePreviousActivityVisit() {
        val app = ui.activity.application as NetApplication
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("Home").performClick()
        val cfg = initial()
        val active = cfg.commitMode(cfg.profiles.single(), ModeChoice(NetMode.FIREWALL))
        ui.runOnIdle {
            app.settings.value = active
            app.applyTestProfile(active.profiles.single())
            app.phase.value = Phase.ON
        }
        ui.onNodeWithText("Activity since start").performClick()
        ui.awaitText("This session")
        ui.onNodeWithText("This session").assertIsSelected()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").assertIsSelected()
    }

    @Test fun immediateBackWhenEnteringSettingsReturnsToHome() {
        repeat(3) {
            tapAndBack(ui.onNodeWithContentDescription("Settings"))
            ui.onNodeWithText("Home").assertIsSelected()
        }
        val dispatcher = ui.activity.onBackPressedDispatcher
        ui.runOnIdle { assertFalse(dispatcher.hasEnabledCallbacks()) }
    }

    @Test fun immediateBackFromASettingsPageLeavesSettingsOpen() {
        ui.onNodeWithContentDescription("Settings").performClick()
        for (page in listOf("Appearance", "Stay protected", "Activity settings", "Export and import")) {
            tapAndBack(ui.onNodeWithText(page).performScrollTo())
            ui.onNodeWithContentDescription("Close settings").assertIsDisplayed()
            ui.onNode(isDialog()).assertDoesNotExist()
        }
        back()
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun immediateBackFromNestedSettingsKeepsTheParentPage() {
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        tapAndBack(ui.onNodeWithContentDescription("Custom accent"))
        ui.onNodeWithText("Hex").assertDoesNotExist()
        ui.onNodeWithText("Accent color").assertIsDisplayed()
        back()
        ui.onNodeWithText("Export and import").performScrollTo().performClick()
        tapAndBack(ui.onNodeWithText("Export settings"))
        ui.onNodeWithText("Continue").assertDoesNotExist()
        ui.onNodeWithText("Export settings").assertIsDisplayed()
    }

    @Test fun notificationSettingsReturnConsumesOnlyTheTrailingBack() {
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Connection notification").performScrollTo().performClick()
        val scenario = ui.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithContentDescription("Close settings").assertIsDisplayed()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        back()
        ui.onNodeWithText("Your rules").assertIsDisplayed()
    }

    @Test fun returningFromNotificationSettingsAfterRecreationRestoresSettings() {
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Connection notification").performScrollTo().performClick()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithContentDescription("Close settings").assertIsDisplayed()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        back()
        ui.onNodeWithText("Data usage").assertIsSelected()
    }

    @Test fun backRetracesTheVisitedTabs() {
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("History").assertIsSelected()
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Your rules").assertIsDisplayed()

        back()
        ui.onNodeWithText("History").assertIsSelected()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun activityDispatchAlsoClosesOneWindowAtATime() {
        fun activityBack() {
            ui.waitForIdle()
            val activity = ui.activity
            ui.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
            ui.waitForIdle()
        }
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Custom accent").performClick()
        ui.onNodeWithText("Hex").assertIsDisplayed()
        activityBack()
        ui.onNodeWithText("Hex").assertDoesNotExist()
        ui.onNodeWithText("Accent color").assertIsDisplayed()
        activityBack()
        ui.onNodeWithText("Accent color").assertDoesNotExist()
        ui.onNodeWithText("Appearance").assertIsDisplayed()
        activityBack()
        ui.onNodeWithText("History").assertIsSelected()
    }

    @Test fun backFromHomeShortcutsSkipsPagesThatWereNeverOpened() {
        ui.onNodeWithText("Edit defaults").performScrollTo().performClick()
        ui.onNodeWithText("Internet access").assertIsDisplayed()
        ui.onNodeWithText("Default connection").assertIsDisplayed()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Export and import").performScrollTo().performClick()
        ui.onNodeWithText("Export settings").performClick()
        ui.awaitText("Continue")
        ui.onNodeWithText("Continue").assertIsDisplayed()
        back()
        ui.onNodeWithText("Export settings").assertIsDisplayed()
        back()
        ui.onNodeWithText("Appearance").assertExists()
        back()
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun backFromConnectionEditorsRestoresOptionsAndAddMenus() {
        val app = ui.activity.application as NetApplication
        val server = doc("id" to "ch", "kind" to "wg", "name" to "Zürich", "provider" to "Example")
        app.settings.value = initial().replace("connections", server)
        network.performClick()
        ui.onNodeWithContentDescription("Options for Zürich").performScrollTo().performClick()
        ui.onNodeWithText("VPN details").performClick()
        ui.onNodeWithText("Organize this VPN").assertExists()
        back()
        ui.onNodeWithText("Organize this VPN").assertDoesNotExist()
        ui.onNodeWithText("VPN details").assertIsDisplayed()
        ui.onNodeWithText("Route apps through Zürich").performClick()
        ui.onNodeWithText("Connection for these apps").assertIsDisplayed()
        ui.onNode(hasText("Zürich") and hasText("Connection for these apps")).assertExists()
        back()
        ui.onNodeWithText("VPN details").assertIsDisplayed()
        back()
        ui.onNodeWithText("Add").performScrollTo().performClick()
        ui.onNodeWithText("Add Tailscale").performClick()
        ui.onNodeWithText("Connect to Tailscale").assertIsDisplayed()
        back()
        ui.onNodeWithText("Add to Network").assertIsDisplayed()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
        network.assertIsSelected()
    }

    @Test fun backAcrossTabsAndSettingsKeepsExpandedSections() {
        val app = ui.activity.application as NetApplication
        val servers = (1..20).map {
            doc("id" to "ch-$it", "kind" to "wg", "name" to "Zürich $it", "provider" to "Example", "group" to "Travel")
        }
        app.settings.value = initial().createVpnFolder("Travel").change("connections" to JSONArray(servers))
        network.performClick()
        ui.onNodeWithText("Using multiple VPNs").assertDoesNotExist()
        ui.onNodeWithText("Add").performClick()
        ui.onNodeWithContentDescription("Using multiple VPNs").performClick()
        ui.onNodeWithText("Assign apps or destinations in Rules.").assertIsDisplayed()
        back()
        ui.onNodeWithText("Using multiple VPNs").assertDoesNotExist()
        ui.onNodeWithText("Add to Network").assertIsDisplayed()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
        network.assertIsSelected()
        ui.onNodeWithText("Travel").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Zürich 15"))
        val row = ui.onNodeWithText("Zürich 15")
        val top = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        ui.onNodeWithContentDescription("Settings").performClick()
        back()
        network.assertIsSelected()
        assertEquals(top, row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        ui.onNodeWithText("Rules").performClick()
        back()
        network.assertIsSelected()
        assertEquals(top, row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    private fun openRecordedConnection(withLookup: Boolean = false): HistoryEntry {
        val history = (ui.activity.application as NetApplication).history
        ui.waitUntil(10_000) { history.state.value.ready }
        val entry = HistoryEntry("sample", System.currentTimeMillis(), app = "example.reader",
            ip = "192.0.2.17", domain = "notes.example", visibility = "inferred", status = "closed",
            details = if (withLookup) doc("lookupId" to "lookup", "lookupTtl" to 120).toString() else "")
        val rows = mutableListOf(entry)
        if (withLookup) rows.add(HistoryEntry("lookup", entry.time - 75, dns = true, status = "closed",
            domain = entry.domain, dnsType = "A", dnsAnswers = listOf(entry.ip)))
        history.testState.value = HistoryState(events = rows, ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(entry.domain)
        ui.onNode(hasText(entry.domain) and hasContentDescription("Inferred name")).performClick()
        return entry
    }

    @Test fun backFromOriginalLookupKeepsBothDnsSectionsOpen() {
        openRecordedConnection(withLookup = true)
        ui.onNodeWithText("DNS match").performScrollTo().performClick()
        ui.awaitText("Open original DNS lookup")
        ui.onNodeWithText("DNS and WHOIS").performScrollTo().performClick()
        ui.onNodeWithText("WHOIS").performScrollTo().performClick()
        val original = ui.onNodeWithText("Open original DNS lookup")
        original.performScrollTo().performClick()
        ui.onNodeWithText("Asked for").assertExists()
        back()
        ui.awaitText("Open original DNS lookup")
        original.assertIsDisplayed()
        ui.onNodeWithText("120 seconds").assertExists()
        ui.onNodeWithText("WHOIS").assertIsSelected()
    }

    @Test fun toolsOpenIndependentlyAndCloseToTheSamePage() {
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("Create a list").assertIsDisplayed()
        ui.preview("filter-lists")
        ui.onNodeWithText("Tools").performClick()
        ui.preview("tools")
        ui.onNodeWithText("Check public IP").performClick()
        ui.onNodeWithText("Custom IP website (optional)").assertIsDisplayed()
        back()
        ui.onNodeWithText("Test a rule").performScrollTo().performClick()
        ui.onNodeWithText("DNS lookup").assertIsDisplayed()
        back()
        ui.onNodeWithText("Domain & IP lookup").performScrollTo().performClick()
        ui.onNodeWithText("Overview").assertIsSelected()
        ui.onNodeWithText("DNS").performClick()
        ui.onNodeWithText("Go to Home").performClick()
        ui.onNodeWithText("Home").assertIsSelected()
        back()
        ui.onNode(hasText("Tools") and hasClickAction()).assertIsSelected()
        ui.onNode(isDialog()).assertDoesNotExist()
        back()
        ui.onNodeWithText("Lists & groups").assertIsSelected()
        back()
        ui.onNodeWithText("Your rules").assertIsSelected()
    }

    @Test fun switchingRuleSectionsPreservesExpandedFoldersAndListPosition() {
        val app = ui.activity.application as NetApplication
        val cfg = initial()
        val rules = (1..100).map {
            newRule().change("name" to "Server $it", "ips" to "192.168.1.$it").withRuleGroup("Servers")
        }
        app.settings.value = cfg.withProfile(cfg.profiles.single().createRuleFolder("Servers").change("rules" to JSONArray(rules)))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Servers").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(70)
        val row = ui.onNodeWithText("70. Server 70")
        val top = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        ui.onNodeWithText("Folders").performClick()
        ui.onNodeWithText("Move rules").assertIsDisplayed()
        back()
        ui.onNodeWithText("Move rules").assertDoesNotExist()
        row.assertIsDisplayed()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("Create a list").performClick()
        back()
        ui.onNodeWithText("Lists & groups").assertIsSelected()
        back()
        ui.onNodeWithText("Your rules").assertIsSelected()
        assertEquals(top, row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        network.performClick()
        ui.onNode(hasText("DNS") and hasClickAction()).performClick()
        ui.onNodeWithText("Website lookups (DNS)").assertIsDisplayed()
        back()
        network.assertIsSelected()
        back()
        ui.onNodeWithText("Your rules").assertIsSelected()
        assertEquals(top, row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    @Test fun compactRulesAndToolsWithEnlargedText() {
        val app = ui.activity.application as NetApplication
        val cfg = initial().change("uiScale" to "1.2", "theme" to "DARK")
        val rules = (1..20).map { newRule().change("name" to "Server $it", "ips" to "192.168.1.$it") }
        app.settings.value = cfg.withProfile(cfg.profiles.single().change("rules" to JSONArray(rules)))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("1. Server 1").assertIsDisplayed()
        ui.onNodeWithText("Add rule").assertIsDisplayed()
        ui.onNodeWithContentDescription("Search rules").assertIsDisplayed()
        val organize = ui.onNodeWithText("Folders")
        organize.assertIsDisplayed()
        val height = ui.onNodeWithText("Add rule").fetchSemanticsNode().boundsInRoot.height
        check(height <= 1.25f * organize.fetchSemanticsNode().boundsInRoot.height) { "Add rule wrapped onto multiple lines" }
        ui.onNodeWithContentDescription("Reorder rules").assertIsDisplayed()
        ui.preview("rules-compact")
        organize.performClick()
        ui.onNodeWithText("New folder").assertIsDisplayed()
        ui.onNodeWithText("Move rules").assertIsDisplayed()
        back()
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Check public IP").assertIsDisplayed()
        ui.onNodeWithText("Current network").assertIsDisplayed()
        ui.preview("tools-compact")
    }

    @Test fun standaloneLookupDoesNotNeedAnEventAndBackPreservesTheActivityTab() {
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("Domain & IP lookup").assertDoesNotExist()
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        ui.onNode(dialogWithText("Domain & IP lookup")).assertIsDisplayed()
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("Start Luna Net to use your configured routes and DNS servers.").assertIsDisplayed()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNode(hasText("Tools") and hasClickAction()).assertIsSelected()
        back()
        ui.onNodeWithText("Data usage").assertIsSelected()
    }

    @Test fun backAndPreviousReturnToTheScrolledPageOfHttpRequests() {
        val history = (ui.activity.application as NetApplication).history
        ui.waitUntil(10_000) { history.state.value.ready }
        val sent = (1..101).joinToString("") { "GET /$it HTTP/1.1\r\nHost: notes.example\r\n\r\n" }
        val data = java.util.Base64.getEncoder().encodeToString(sent.encodeToByteArray())
        val entry = HistoryEntry("http", System.currentTimeMillis(), ip = "192.0.2.44", domain = "notes.example",
            applicationProtocol = "HTTP", protocol = "tcp", status = "closed", up = sent.length.toLong(),
            payload = requireNotNull(CapturedBytes.read(doc("sentPreview" to data), limitKiB = 16)))
        history.testState.value = HistoryState(events = listOf(entry), ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("notes.example")
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.awaitText("Browse HTTP")
        ui.onNodeWithText("Browse HTTP").performClick()
        ui.awaitText("Page 1")
        val results = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        results.performScrollToIndex(65)
        val hit = ui.onNodeWithText("GET notes.example/66")
        hit.assertIsDisplayed()
        for (systemBack in listOf(true, false)) {
            ui.onNodeWithContentDescription("Next page").performClick()
            ui.awaitText("GET notes.example/101")
            if (systemBack) back() else ui.onNodeWithContentDescription("Previous page").performClick()
            ui.awaitText("GET notes.example/66")
            hit.assertIsDisplayed()
        }
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun cancelAndRelatedActivityReturnToTheSameEventWithoutDeletingIt() {
        val entry = openRecordedConnection()
        ui.onNodeWithText("Delete record").performScrollTo().performClick()
        ui.onNodeWithText("Delete this event and its captured data?").assertIsDisplayed()
        back()
        ui.onNodeWithText("Delete record").assertExists()
        ui.onNodeWithText("Create a rule").performScrollTo().performClick()
        ui.onNodeWithText("Block IP").performScrollTo().performClick()
        ui.onNodeWithText("New rule").assertExists()
        back()
        ui.onNodeWithText("Related activity").performScrollTo().performClick()
        ui.onNodeWithText("Same IP address").performScrollTo().performClick()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.awaitText("IP  ·  ${entry.ip}")
        back()
        ui.onNodeWithText("Inferred name").assertExists()
        ui.onNodeWithText("Same IP address").assertIsDisplayed()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithText("IP  ·  ${entry.ip}").assertDoesNotExist()
        ui.awaitText(entry.domain)
    }

    @Test fun backFromSameDomainRestoresTheOriginalVisitAndScrollPosition() {
        val entry = openRecordedConnection()
        ui.onNodeWithText("Technical details").performScrollTo().performClick()
        ui.onNodeWithText("Timing and data").performScrollTo().performClick()
        ui.onNodeWithText("Related activity").performScrollTo().performClick()
        ui.awaitText("Matching lookups")
        ui.onNodeWithText("Matching lookups").performScrollTo()
        val shortcut = ui.onNodeWithText("Same domain")
        val top = shortcut.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        shortcut.performClick()
        ui.awaitText("Domain  ·  ${entry.domain}")

        // The same record opened from the results is a separate visit.
        ui.awaitText(entry.domain)
        ui.onNodeWithText(entry.domain).performClick()
        ui.onNodeWithText("Inferred name").assertIsDisplayed()
        shortcut.assertDoesNotExist()
        ui.onNodeWithText("Event metadata").assertDoesNotExist()
        back()
        ui.onNodeWithText("Domain  ·  ${entry.domain}").assertExists()
        back()

        ui.onNodeWithText("Event metadata").assertExists()
        ui.onNodeWithText("Sent by app").assertExists()
        ui.awaitText("Matching lookups")
        assertEquals(top, shortcut.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)

        // The lower links are added only after the history scan completes.
        val name = ui.onNode(hasText(entry.domain) and hasClickAction() and hasAnyAncestor(isDialog()))
        val nameTop = name.performScrollTo().fetchSemanticsNode().boundsInRoot.top
        name.performClick()
        ui.awaitText("Domain  ·  ${entry.domain}")
        back()
        ui.awaitText("Names for this address · 1 distinct")
        assertEquals(nameTop, name.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun backClosesThePickerThenAppearanceThenSettingsAndRestoresDataUsage() {
        ui.onNodeWithText("Activity").performClick()
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Custom accent").performClick()
        ui.onNodeWithText("Hex").assertIsDisplayed()

        back()
        ui.onNodeWithText("Hex").assertDoesNotExist()
        ui.onNodeWithText("Accent color").assertIsDisplayed()
        back()
        ui.onNodeWithText("Accent color").assertDoesNotExist()
        ui.onNodeWithText("Appearance").assertIsDisplayed()
        back()
        ui.onNodeWithText("Data usage").assertIsSelected()
        back()
        ui.onNodeWithText("History").assertIsSelected()
    }

    @Test fun backFromTheAppPickerReturnsToTheEditorThenTheAddRuleMenu() {
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").assertIsDisplayed().performClick()
        ui.onNodeWithText("Block an app").performScrollTo().performClick()
        ui.onNodeWithText("Choose apps").performClick()
        ui.onNodeWithText("Search apps").assertIsDisplayed()

        back()
        ui.onNodeWithText("Search apps").assertDoesNotExist()
        ui.onNodeWithText("Choose apps").assertIsDisplayed()
        back()
        ui.onNodeWithText("Choose apps").assertDoesNotExist()
        ui.onNodeWithText("Block a website").assertIsDisplayed()
        back()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithText("Your rules").assertIsDisplayed()
    }

    @Test fun backClosesSearchAndStepsOutOfAnAppGroupBeforeLeavingDataUsage() {
        val history = (ui.activity.application as NetApplication).history
        ui.waitUntil(10_000) { history.state.value.ready }
        val pkg = "example.reader"
        val ip = "192.0.2.8"
        history.recordEvent(doc(
            "id" to "flow", "time" to System.currentTimeMillis(), "status" to "active",
            "app" to pkg, "ip" to ip, "route" to "direct", "network" to "wifi", "down" to 256,
        ))
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(ip)
        ui.onNodeWithContentDescription("Search activity").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("unmatched")
        ui.awaitText("No matches")

        back()
        ui.onNodeWithContentDescription("Close search").assertDoesNotExist()
        ui.awaitText(ip)
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText(pkg)
        ui.onNodeWithText(pkg).performScrollTo().performClick()
        ui.awaitText("Records  ·  Most data used")

        back()
        ui.onNodeWithText("Data usage").assertIsSelected()
        ui.onNodeWithText("Records  ·  Most data used").assertDoesNotExist()
        ui.awaitText(pkg)
        back()
        ui.onNodeWithText("History").assertIsSelected()
        ui.awaitText(ip)
    }
}
