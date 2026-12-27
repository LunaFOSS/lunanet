package com.lunanet.app

import android.graphics.Canvas
import android.graphics.drawable.DrawableWrapper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RuleScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun startRule(label: String) {
        ui.awaitText("Rules")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").assertIsDisplayed().performClick()
        if (label == "Block a website") ui.preview("rule-choices", isDialog())
        ui.onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h500dp-night")
    fun ruleChoicesAndEditorShareAWindowButKeepSeparateScrollPositions() {
        ui.awaitText("Rules")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").assertIsDisplayed().performClick()
        val custom = ui.onNodeWithText("Custom rule")
        custom.performScrollTo().assertIsDisplayed()
        val sheet = requireNotNull(ShadowDialog.getLatestDialog())
        val count = ShadowDialog.getShownDialogs().size
        fun sameWindow() {
            assertTrue(sheet.isShowing)
            assertSame(sheet, ShadowDialog.getLatestDialog())
            assertEquals(count, ShadowDialog.getShownDialogs().size)
        }
        custom.performClick()
        val name = ui.onNodeWithText("Rule name (optional)")
        name.assertIsDisplayed().performTextInput("Discard this")
        sameWindow()
        ui.onNodeWithText("Save rule").performScrollTo()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        custom.assertIsDisplayed()
        sameWindow()
        ui.onNodeWithText("Block a website").performScrollTo().performClick()
        name.assertIsDisplayed()
        ui.onNodeWithText("Discard this").assertDoesNotExist()
        ui.onNodeWithText("Website names").assertExists()
        sameWindow()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Block an app").assertExists()
        sameWindow()
        ui.onNodeWithContentDescription("Close").performClick()
        ui.awaitDialogsClosed()
    }

    @Test fun appPickerReadsTheInstalledIconAndShowsPackageNamesOnRequest() {
        val pkg = "example.lunanet.camera"
        val label = "Camera"
        ui.activity.application.installSample(label, pkg = pkg)
        val pm = shadowOf(ui.activity.application.packageManager)
        val drewIcon = AtomicBoolean()
        val icon = requireNotNull(ui.activity.getDrawable(android.R.drawable.ic_menu_camera)).mutate()
        icon.setTint(0xff4158a4.toInt())
        pm.setApplicationIcon(pkg, object : DrawableWrapper(icon) {
            override fun draw(canvas: Canvas) {
                super.draw(canvas)
                drewIcon.set(true)
            }
        })

        startRule("Block an app")
        ui.onNodeWithText("Choose apps").performClick()
        ui.awaitText(label)
        ui.onNodeWithText(label).assertIsDisplayed()
        ui.waitUntil(5_000) {
            ui.waitForIdle()
            drewIcon.get()
        }
        ui.onNodeWithText(pkg).assertDoesNotExist()
        ui.onNodeWithText("Show package names").performClick()
        ui.onNodeWithText(pkg).assertIsDisplayed()
        ui.onNodeWithText(label).performClick()
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("Block connections from Camera.")
        ui.onNodeWithContentDescription("Remove $pkg").assertExists()
        ui.preview("app-rule", isDialog())
    }

    @Test fun dnsHelpPreservesProviderAndCustomResolverChoices() {
        val tab = hasText("Network") and hasClickAction()
        ui.waitUntil(10_000) { ui.onAllNodes(tab).fetchSemanticsNodes().isNotEmpty() }
        val app = ui.activity.application as NetApplication
        val cfg = initial()
        val selected = cfg.profiles.single().toggleLink("vpn", true).change("route" to "vpn")
        app.settings.value = cfg.replace("connections", exampleServer()).withProfile(selected)
        val network = ui.onNode(tab)
        network.performClick()
        ui.onNode(hasText("DNS") and hasClickAction()).performScrollTo().performClick()
        ui.onNodeWithText("Website lookups (DNS)").assertIsDisplayed()
        ui.onNodeWithText("Use the requesting app’s connection").assertIsDisplayed()
        ui.onNodeWithText("through Zürich to Proton VPN", substring = true).assertExists()
        val help = ui.onNodeWithContentDescription("How DNS rules work")
        val title = ui.onNodeWithText("How DNS rules work")
        help.assertIsDisplayed()
        title.assertDoesNotExist()
        ui.preview("dns", isDialog())
        help.performClick()
        title.assertIsDisplayed()
        ui.onNodeWithText("then open the site through Mullvad", substring = true).assertIsDisplayed()
        ui.preview("dns-help", dialogWithText("How DNS rules work"))
        ui.onNodeWithText("DNS rules only affect lookups", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("without sending extra requests", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
        title.assertDoesNotExist()
        ui.onNodeWithText("DNS servers and backup").performScrollTo().performClick()
        val server = ui.onNodeWithText("DNS server IP address")
        server.performScrollTo().performTextInput("192.0.2.8")
        help.performClick()
        title.assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        title.assertDoesNotExist()
        server.assertTextContains("192.0.2.8")
        ui.onNodeWithText("If the DNS servers fail").performScrollTo().assertExists()
        ui.onNodeWithContentDescription("Close").performClick()
        network.assertIsSelected()
        assertEquals("route", app.settings.value!!.profiles.single().text("dns"))
        assertEquals("", app.settings.value!!.profiles.single().text("resolver"))
    }

    @Test fun siteBlockingNeedsOnlyAWebsiteAndClosingDiscardsTheDraft() {
        startRule("Block a website")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Website names").performTextInput("example.org")
        ui.onNodeWithText("Save rule").assertIsEnabled()
        ui.onNodeWithText("Block connections from all apps to example.org.").assertExists()
        ui.preview("new-rule", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.waitForIdle()
        val p = (ui.activity.application as NetApplication).settings.value!!.profiles.single()
        assertTrue(p.rows("rules").isEmpty())
    }

    @Test fun aWebsiteShortcutCanMatchAnAlternativeAddressWithOneConditionForBoth() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val base = initial()
        app.settings.value = base.withProfile(base.profiles.single().change("route" to "direct"))
        startRule("Block a website")
        ui.onNodeWithText("Website names").performTextInput("news.example")
        val targets = ui.onNodeWithText("More targets")
        targets.performClick()
        ui.onNodeWithText("IP addresses or ranges").performScrollTo().performTextInput("192.0.2.7")
        targets.performScrollTo().performClick()
        ui.onNode(hasText("More targets") and hasText("192.0.2.7")).assertExists()
        ui.onNodeWithText("Any list (OR)").performScrollTo().performClick()
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        ui.onNodeWithText("Protocol").performScrollTo().performClick()
        ui.onNodeWithText("TCP").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val saved = app.settings.value!!
        fun route(ip: String, domain: String, protocol: String): String {
            val packet = doc("ip" to ip, "domain" to domain, "port" to 443, "protocol" to protocol)
            return Native.request("trace", doc("settings" to saved.payload(saved.profiles.single(), doc()), "packet" to packet))
                .getJSONObject("decision").text("Route")
        }
        assertEquals("block", route("192.0.2.7", "", "tcp"))
        assertEquals("block", route("192.0.2.8", "news.example", "tcp"))
        assertEquals("direct", route("192.0.2.7", "news.example", "udp"))
    }

    @Test fun queuedRuleSaveUsesTheScopeReviewedAtSubmission() {
        startRule("Block a website")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val field = ui.onNodeWithText("Website names")
        field.performTextInput("selected.example")
        val release = CountDownLatch(1)
        app.work { check(release.await(10, TimeUnit.SECONDS)) }
        try {
            ui.onNodeWithText("Save rule").performScrollTo().performClick()
            field.performScrollTo().performTextReplacement("later.example")
        } finally {
            release.countDown()
        }
        ui.awaitDialogsClosed()
        val rule = requireNotNull(app.settings.value).profiles.single().rows("rules").single()
        assertEquals("selected.example", rule.text("domains"))
    }

    @Test fun savingAnOpenListCannotUndoARefresh() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val base = initial()
        val item = doc("id" to newId(), "name" to "News", "enabled" to true, "text" to "old.example")
        fun settings(list: Doc) = base.withProfile(base.profiles.single().replace("lists", list))
        app.settings.value = settings(item)
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.preview("lists-and-groups")
        ui.onNodeWithText("News").performClick()
        ui.onNodeWithText("List name").performTextReplacement("Headlines")

        val refreshed = settings(item.change("text" to "fresh.example", "updated" to 123L))
        app.settings.value = refreshed
        ui.onNodeWithText("Save list").performScrollTo().performClick()
        ui.awaitText("This list changed", substring = true)
        assertSame(refreshed, app.settings.value)
        ui.onNodeWithText("List name").assertTextContains("Headlines")
    }

    @Test fun ruleNameAndDescriptionCanBeSavedEditedAndCleared() {
        startRule("Block a website")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val name = ui.onNodeWithText("Rule name (optional)")
        val description = ui.onNodeWithText("Description (optional)")
        val note = "Blocks usage reports.\nKeep this on when traveling."
        fun save() {
            ui.onNodeWithText("Save rule").performScrollTo().performClick()
            ui.awaitDialogsClosed()
        }
        fun saved() = Doc(requireNotNull(app.vault.read("settings"))).profiles.single().rows("rules").single()
        name.assertIsDisplayed().performTextInput("Usage reports")
        val details = ui.onNodeWithText("Description, icon and folder")
        details.performClick()
        description.assertIsDisplayed().performTextInput(note)
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Website names").performTextInput("metrics.example.org")
        ui.preview("rule-name", isDialog())
        save()
        val original = saved()
        assertEquals("Usage reports", original.name)
        assertEquals(note, original.text("description"))
        assertFalse(original.optBoolean("generatedName"))
        ui.onNodeWithText(note).assertIsDisplayed()
        ui.preview("rule-list")
        ui.onNodeWithText("Usage reports").performClick()
        name.assertTextContains("Usage reports").performTextReplacement("Telemetry")
        details.performClick()
        description.assertTextContains(note).performTextReplacement("Disabled during testing")
        save()
        assertEquals(original.id, saved().id)
        assertEquals("Disabled during testing", saved().text("description"))
        ui.onNodeWithText("Telemetry").performClick()
        name.performTextClearance()
        details.performClick()
        description.performTextClearance()
        save()
        val automatic = saved()
        assertEquals("Block metrics.example.org", automatic.name)
        assertTrue(automatic.optBoolean("generatedName"))
        assertFalse(automatic.has("description"))
        assertEquals(original.text("route"), automatic.text("route"))
        assertEquals(original.text("domains"), automatic.text("domains"))
        ui.onNodeWithText("Disabled during testing").assertDoesNotExist()
    }

    @Test fun existingGlobalRulesCanBeRenamedWithoutResettingTheirScope() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        val cfg = initial()
        val global = newRule().change("name" to "All traffic")
        app.settings.value = cfg.withProfile(cfg.profiles.single().replace("rules", global))
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("All traffic").performClick()
        ui.onNodeWithText("Rule name (optional)").performTextReplacement("Travel lockdown")
        ui.onNodeWithText("Apply to all traffic").assertIsOn()
        ui.onNodeWithText("Save rule").assertIsEnabled()
    }

    @Test fun routeEitherSelectedAppsOrAnyAppToTheListedAddresses() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val cfg = initial()
        val base = cfg.afterImport(cfg.profiles.single(), listOf(exampleServer()), true)
        app.settings.value = base.change("connections" to JSONArray(base.connections + (1..30).map {
            exampleServer().change("id" to "extra$it", "name" to "Server $it")
        }))
        val icons = listOf(android.R.drawable.ic_menu_agenda, android.R.drawable.ic_menu_save,
            android.R.drawable.ic_media_play, android.R.drawable.ic_menu_send, android.R.drawable.ic_menu_today)
        for ((index, item) in listOf("Books", "Bank", "Music", "Mail", "News").withIndex()) {
            app.installSample(item, icons[index], "#2D6E91")
        }
        startRule("Choose a connection")
        ui.onNodeWithText("Rule name (optional)").performTextInput("Outside the VPN")
        ui.onNodeWithText("Choose apps").performClick()
        ui.awaitText("Books")
        ui.onNodeWithText("Search apps").performTextInput("example.")
        ui.onNodeWithText("Select matches").performClick()
        ui.onNodeWithText("Selected (5)").assertExists()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("5 apps").assertIsDisplayed()
        ui.onNodeWithContentDescription("Edit ip addresses or ranges").performScrollTo().performClick()
        val input = ui.onNodeWithText("Type or paste entries")
        input.performTextInput("192.0.2.4, 10.0.0.0/8\n2001:db8::4 192.0.2.4")
        ui.onNodeWithText("Add").performClick()
        ui.awaitText("3 entries")
        input.performTextInput("192.0.2.5-192.0.2.9")
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("4 IP entries")
        ui.onNodeWithText("All lists (AND)").assertIsSelected()
        ui.onNodeWithText("Any list (OR)").performClick().assertIsSelected()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("What should happen?").performScrollTo().performClick()
        ui.onNodeWithText("Use the default connection").assertIsDisplayed()
        ui.onNodeWithText("Regular internet · no VPN").assertIsDisplayed()
        ui.onNodeWithText("Local network only").assertIsDisplayed()
        ui.onNodeWithText("Change DNS only").assertIsDisplayed()
        ui.preview("rule-routes", dialogWithText("Local network only"))
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.preview("split-tunneling", isDialog())
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val saved = Doc(requireNotNull(app.vault.read("settings")))
        val p = saved.profiles.single()
        val rule = p.rows("rules").single()
        assertTrue(rule.optBoolean("matchAnyTarget"))
        assertEquals(5, rule.packages().size)
        assertEquals(4, ruleItems(rule.text("ips")).size)
        fun route(pkg: String, ip: String): String {
            val sample = doc("app" to pkg, "ip" to ip, "port" to 443, "protocol" to "tcp")
            return Native.request("trace", doc("settings" to saved.payload(p, doc()), "packet" to sample))
                .getJSONObject("decision").text("Route")
        }
        assertEquals("direct", route("example.music", "203.0.113.1"))
        assertEquals("direct", route("other.browser", "192.0.2.4"))
        assertEquals("direct", route("other.browser", "10.1.2.3"))
        assertEquals("direct", route("other.browser", "2001:db8::4"))
        assertEquals("vpn", route("other.browser", "203.0.113.1"))
        ui.onNodeWithText("Outside the VPN").performClick()
        ui.onNodeWithText("Any list (OR)").assertIsSelected()
        ui.onNodeWithContentDescription("Edit apps").performClick()
        ui.onNodeWithText("Selected (5)").performClick()
        ui.onNodeWithText("Bank").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("4 apps").assertExists()
        ui.onNodeWithContentDescription("Edit ip addresses or ranges").performClick()
        ui.onNodeWithContentDescription("Remove 192.0.2.4").performClick()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("4 IP entries").assertExists()
    }

    @Test fun ipHelpWorksInTheFieldAndListWithoutChangingTheDraft() {
        startRule("Choose a connection")
        val formats = "IP address formats"
        val field = ui.onNodeWithText("IP addresses or ranges")
        val info = ui.onNodeWithContentDescription(formats)
        val helpDialog = dialogWithText(formats)
        ui.onNodeWithText(formats).assertDoesNotExist()
        info.assertIsDisplayed()
        ui.preview("rule-fields", isDialog())
        field.performTextInput("192.168.0.0/16")
        info.performClick()
        ui.onNodeWithText("192.168.*.*", substring = true).assertIsDisplayed()
        ui.onNodeWithText("local").assertIsDisplayed()
        ui.preview("rule-ip-help", helpDialog)
        ui.onNodeWithText("2001:db8:1::/48").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText(formats).assertDoesNotExist()
        field.assertTextContains("192.168.0.0/16")
        ui.onNodeWithContentDescription("Edit ip addresses or ranges").performClick()
        val list = dialogWithText("Type or paste entries")
        val input = ui.onNodeWithText("Type or paste entries")
        input.performTextInput("10.0.0.0/8")
        ui.onNode(hasContentDescription(formats) and hasAnyAncestor(list)).performClick()
        ui.onNodeWithText("public").performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("Done") and hasAnyAncestor(helpDialog)).performClick()
        input.assertTextContains("10.0.0.0/8")
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("2 IP entries")
        info.performClick()
        ui.onNodeWithText(formats).assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("2 IP entries").assertExists()
    }

    @Test fun destinationGroupAndOwnerCanBeAddedWithoutLosingAnOpenRule() {
        startRule("Custom rule")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.onNodeWithText("Rule name (optional)").performTextInput("Work services")
        ui.onNodeWithText("More targets").performScrollTo().performClick()
        ui.onNodeWithText("Destination group").performScrollTo().performClick()
        ui.onNodeWithText("New destination group").performClick()
        ui.onNodeWithText("Group name").performTextInput("Office")
        val group = dialogWithText("Save group")
        ui.onNode(hasText("Website names") and hasAnyAncestor(group)).performTextInput("*.example.test")
        ui.onNode(hasText("IP addresses or ranges") and hasAnyAncestor(group)).performTextInput("192.0.2.0/24")
        ui.onNodeWithText("Save group").performScrollTo().performClick()
        ui.awaitText("Office")
        ui.onNodeWithText("Rule name (optional)").assertTextContains("Work services")
        ui.onNodeWithText("Destination network operator").performScrollTo().performClick()
        val field = ui.onNodeWithText("AS numbers")
        field.performScrollTo().performTextInput("AS4294967296")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        field.performTextReplacement("AS123, AS456")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val profile = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
        val rule = profile.rows("rules").single()
        assertEquals("Work services", rule.name)
        assertEquals("123,456", rule.text("asns"))
        val saved = requireNotNull(profile.sharedGroup(SharedGroup.DESTINATIONS, rule.text("destinationGroup")))
        assertEquals("*.example.test", saved.text("domains"))
        assertEquals("192.0.2.0/24", saved.text("ips"))
    }

    @Test fun ruleFieldsExplainOnlyTheirOwnFormats() {
        startRule("Custom rule")
        fun checkHelp(title: String, example: String) {
            ui.onNodeWithContentDescription(title).performScrollTo().performClick()
            ui.onNodeWithText(title).assertIsDisplayed()
            ui.onNodeWithText(example).assertIsDisplayed()
            ui.onNodeWithText("Done").performClick()
            ui.onNodeWithText(title).assertDoesNotExist()
        }
        checkHelp("Website name formats", "*.example.org")
        ui.onNodeWithText("Enter package names").performClick()
        checkHelp("App package formats", "?")
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        checkHelp("Port formats", "8000-8080")
        checkHelp("Time format", "22:00-07:00")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp")
    fun filterFormatHelpScrollsOnSmallScreensAndPreservesTheList() {
        ui.awaitText("Rules")
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("Create a list").performClick()
        val field = ui.onNodeWithText("Sites or IP addresses")
        field.performScrollTo().performTextInput("news.example.org")
        ui.onNodeWithContentDescription("Filter list formats").performScrollTo().performClick()
        ui.onNodeWithText("Use one entry per line.").assertIsDisplayed()
        ui.onNodeWithText("0.0.0.0 example.org").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("2001:db8:1::/48").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Done").assertIsDisplayed().performClick()
        field.assertTextContains("news.example.org")
    }

    @Test fun websiteListsSupportSearchFixesAndRemoval() {
        startRule("Block a website")
        ui.onNodeWithContentDescription("Edit website names").performClick()
        val input = ui.onNodeWithText("Type or paste entries")
        input.performTextInput("news.example\nbad..domain\n*.ads.example")
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("Check item 2", substring = true)
        input.performTextReplacement("news.example\nvideo.example\n*.ads.example\nmedia.example")
        ui.onNodeWithText("Add").performClick()
        ui.awaitText("4 entries")
        ui.preview("rule-websites", dialogWithText("4 entries"))
        ui.onNodeWithContentDescription("Search list").performClick()
        ui.onNodeWithText("Search list").performTextInput("video")
        ui.onNodeWithText("news.example").assertDoesNotExist()
        ui.onNodeWithText("video.example").performClick()
        ui.onNodeWithText("Edit entry").performTextReplacement("stream.example")
        ui.onNodeWithText("Update").performClick()
        ui.awaitText("stream.example")
        ui.onNodeWithContentDescription("Remove news.example").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.awaitText("3 websites")
        ui.onNodeWithText("Block connections from all apps to 3 websites.").assertExists()
    }

    @Test fun localAnswerShortcutSavesAnExactNameWithItsNetworkAndRoute() {
        startRule("Local DNS answer")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.onNodeWithText("Hostnames").performScrollTo().performTextInput("nas.home")
        val addresses = ui.onNodeWithText("IP addresses to return")
        addresses.performScrollTo().performTextInput("10.111.0.2")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        addresses.performTextReplacement("192.168.1.40, fd00::40")
        ui.onNodeWithText("Route for connections").performScrollTo().performClick()
        ui.onNodeWithText("Local network only").performClick()
        ui.preview("local-dns-rule", isDialog())
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        ui.onNodeWithText("Wi-Fi name").performScrollTo().performTextInput("Home")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val rule = requireNotNull(app.settings.value).profiles.single().rows("rules").single()
        assertEquals("=nas.home", rule.text("domains"))
        assertEquals("192.168.1.40, fd00::40", rule.text("answer"))
        assertEquals("lan", rule.text("route"))
        assertEquals("Home", rule.text("ssid"))
    }

    @Test fun dnsShortcutSavesOnlyTheResolverChoiceAndKeepsTheProfileRoute() {
        startRule("Change DNS only")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val route = requireNotNull(app.settings.value).profiles.single().internet
        ui.onNodeWithText("Website names").performScrollTo().performTextInput("example.org")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Where DNS lookups go").performScrollTo().performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("Custom DNS server").performScrollTo().performClick()
        ui.onNodeWithText("DNS server IP address").performScrollTo().performTextInput("192.0.2.53")
        ui.onNodeWithText("Use profile DNS backup").performScrollTo().assertIsOn().performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val profile = requireNotNull(app.settings.value).profiles.single()
        assertEquals(route, profile.internet)
        val rule = profile.rows("rules").single()
        assertEquals("", rule.getString("route"))
        assertEquals("direct", rule.getString("dns"))
        assertEquals("192.0.2.53", rule.getString("resolver"))
        assertTrue(rule.getBoolean("dnsNoFallback"))
        assertEquals("example.org", rule.getString("domains"))
    }

    @Test fun choosingDnsOnlyInANewRoutingRuleOpensDnsAndRequiresAChoice() {
        startRule("Choose a connection")
        ui.onNodeWithText("Website names").performTextInput("example.org")
        ui.onNodeWithText("What should happen?").performScrollTo().performClick()
        ui.onNodeWithText("Change DNS only").performClick()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Where DNS lookups go").performScrollTo().performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("Save rule").assertIsEnabled()
        ui.onNodeWithText("Change only DNS lookups for connections from all apps to example.org.").assertExists()
    }

    @Test fun startingACustomRuleRequiresAnExplicitScope() {
        startRule("Custom rule")
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
        ui.onNodeWithText("Apply to all traffic").assertIsOff().performScrollTo().performClick()
        ui.onNodeWithText("Save rule").assertIsEnabled()
        ui.onNodeWithText("Website names").performScrollTo().performTextInput("example.org")
        ui.onNodeWithText("Apply to all traffic").assertDoesNotExist()
        ui.onNodeWithText("Website names").performTextClearance()
        ui.onNodeWithText("Apply to all traffic").assertIsOff()
        ui.onNodeWithText("Save rule").assertIsNotEnabled()
    }
}
