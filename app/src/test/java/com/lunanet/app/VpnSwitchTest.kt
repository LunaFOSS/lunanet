package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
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
internal class VpnSwitchTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val current = doc("id" to "ch", "name" to "Zürich", "provider" to "Proton VPN", "kind" to "wg",
        "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
        "dns" to JSONArray(listOf("10.0.0.1")))
    private val other = current.change("id" to "nl", "name" to "Amsterdam", "provider" to "Mullvad")
    private val tail = doc("id" to "tail", "name" to "Home network", "kind" to "tail")
    private val picker = dialogWithText("Switch VPN")
    private val switchButton = hasText("Switch VPN") and hasClickAction()

    @Before fun setup() {
        ui.awaitText("Import VPN file")
        app.vault.useTestKey()
    }

    private fun running(target: Doc = other, more: List<Doc> = emptyList(), rule: Doc? = null) {
        val base = initial().change("connections" to JSONArray(listOf(current, target, tail) + more), "theme" to "DARK")
        val plan = base.planFor(base.profiles.single(), ModeChoice(NetMode.BOTH, current.id, listOf(tail.id)))
        val profile = if (rule == null) plan else plan.replace("rules", rule)
        app.settings.value = base.withProfile(profile)
        app.applyTestProfile(profile)
        app.environment.value = doc("network" to "wifi")
        app.phase.value = Phase.ON
        app.links.value = listOf(doc("ID" to current.id, "State" to "Handshake", "Quality" to doc("LatencyMs" to 23)),
            doc("ID" to tail.id, "State" to "Running"))
        ui.waitUntil(5_000) { ui.onAllNodes(switchButton).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openPicker() {
        ui.onNode(switchButton).performScrollTo().performClick()
        ui.onNode(picker).assertExists()
    }

    private fun row(name: String) = ui.onNode(hasText(name) and hasClickAction() and !hasSetTextAction() and hasAnyAncestor(picker))

    private fun saved(keepPrevious: Boolean): Doc {
        ui.waitUntil(5_000) {
            app.settings.value!!.profiles.single().internet == other.id && ui.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        val cfg = Doc(requireNotNull(app.vault.read("settings")))
        val profile = cfg.profiles.single()
        val expected = setOf(other.id, tail.id) + if (keepPrevious) setOf(current.id) else emptySet()
        assertEquals(other.id, profile.internet)
        assertEquals(expected, profile.activeIds.toSet())
        assertTrue(profile.optBoolean("tailRoutes"))
        assertEquals("route", profile.text("dns"))
        assertTrue(cfg.connection(other.id)!!.optLong("recent") > 0)
        assertEquals(Phase.ON, app.phase.value)
        return profile
    }

    @Test fun homeFindsFavoritesAndRecentVpnsAndSwitchesWithoutInterruptingTailscale() {
        val favorite = current.change("id" to "se", "name" to "Stockholm", "favorite" to true)
        val recent = current.change("id" to "at", "name" to "Vienna", "recent" to System.currentTimeMillis() - 60_000)
        running(more = listOf(recent, favorite))
        ui.onNode(switchButton).assertIsDisplayed()
        ui.preview("switch-home")
        openPicker()
        ui.onNodeWithText("Keep Zürich on").assertIsOff()
        row(current.name).assertDoesNotExist()
        row(tail.name).assertDoesNotExist()
        fun position(server: Doc) = row(server.name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        assertTrue(position(favorite) < position(recent))
        assertTrue(position(recent) < position(other))
        ui.preview("vpn-switcher", picker)
        ui.onNodeWithText("Search VPNs").performTextInput("Amsterdam mullvad")
        row(favorite.name).assertDoesNotExist()
        row(recent.name).assertDoesNotExist()
        row(other.name).performClick()
        saved(keepPrevious = false)
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun switchingInALargeCollectionCombinesFiltersAndSearchWithoutLosingKeepChoice() {
        val favorite = other.change("favorite" to true, "recent" to 1L)
        val more = List(12) { i -> current.change("id" to "ch-$i", "name" to "Lausanne $i", "recent" to 100L + i) }
        running(target = favorite, more = more)
        openPicker()
        ui.onNodeWithText("Keep Zürich on").performClick()
        ui.onNodeWithContentDescription("Recent").performClick()
        row("Lausanne 11").assertIsDisplayed()
        ui.onNodeWithText("Search VPNs").performTextInput("mullvad")
        ui.onNodeWithContentDescription("Favorites").performClick()
        ui.onNodeWithText("Search VPNs").assertTextContains("mullvad")
        row("Lausanne 11").assertDoesNotExist()
        row(favorite.name).performClick()
        saved(keepPrevious = true)
    }

    @Config(qualifiers = "en-rUS-w852dp-h360dp-land")
    @Test fun landscapeSwitchingKeepsSearchAndChoicesAvailableTogether() {
        running()
        openPicker()
        ui.onNodeWithText("Search VPNs").performTextInput("Amsterdam")
        ui.onNodeWithText("Keep Zürich on").performScrollTo().assertIsDisplayed()
        row(other.name).assertIsDisplayed().performClick()
        saved(keepPrevious = false)
    }

    @Test fun switchHereOnAnInactiveServerUsesTheExistingDnsAndPreservesItsVpn() {
        running()
        val cfg = app.settings.value!!
        app.settings.value = cfg.withProfile(cfg.profiles.single().change("dns" to current.id))
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Switch here"))
        ui.onNodeWithText("Switch here").performClick()
        ui.waitUntil(5_000) { app.settings.value!!.profiles.single().internet == other.id }
        val p = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()
        assertEquals(setOf(other.id, tail.id, current.id), p.activeIds.toSet())
        assertEquals(current.id, p.text("dns"))
        ui.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun vpnLibraryCanKeepPreviousVpnOnExplicitly() {
        running()
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        openPicker()
        ui.onNodeWithText("Keep Zürich on").assertIsOff().performClick().assertIsOn()
        row(other.name).performClick()
        saved(keepPrevious = true)
        ui.onNode(hasText("Network") and hasClickAction()).assertIsSelected()
    }

    @Test fun switchingWhileStoppedSavesTheChoiceWithoutStartingAnything() {
        running()
        app.phase.value = Phase.OFF
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        openPicker()
        row(other.name).performClick()
        ui.waitUntil(5_000) { app.settings.value!!.profiles.single().internet == other.id }
        assertEquals(Phase.OFF, app.phase.value)
        assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedService)
    }

    @Test fun existingRuleKeepsItsVpnEvenWhenTheDefaultChanges() {
        val rule = newRule().change("name" to "Browser", "apps" to "org.mozilla.firefox", "route" to current.id)
        running(rule = rule)
        openPicker()
        ui.onNodeWithText("Zürich stays on for your existing settings.").assertIsDisplayed()
        ui.onNodeWithText("Keep Zürich on").assertDoesNotExist()
        row(other.name).performClick()
        val profile = saved(keepPrevious = true)
        assertEquals(rule.toString(), profile.rows("rules").single().toString())
    }

    private fun requiresReview(target: Doc, warning: String) {
        running(target)
        openPicker()
        row(target.name).assertTextContains("Review settings", substring = true).performClick()
        ui.onNodeWithText("Use ${target.name} as default?").assertIsDisplayed()
        ui.onNodeWithText(warning, substring = true).assertIsDisplayed()
        assertEquals(current.id, app.settings.value!!.profiles.single().internet)
        assertEquals(setOf(current.id, tail.id), app.settings.value!!.profiles.single().activeIds.toSet())
        ui.onNodeWithText("Set as default").performScrollTo().performClick()
        saved(keepPrevious = false)
    }

    @Test fun splitRoutesRequireReview() {
        requiresReview(other.change("allowed" to JSONArray(listOf("192.168.0.0/16"))), "only covers some addresses")
    }

    @Test fun missingProviderDnsRequiresReview() {
        requiresReview(other.change("dns" to JSONArray()), "No DNS server. Choose one")
    }
}
