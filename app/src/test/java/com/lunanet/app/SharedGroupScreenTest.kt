package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SharedGroupScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Before fun openRules() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        app.settings.value = initial()
        ui.onNodeWithText("Rules").performClick()
    }

    private fun startRule(type: String, name: String) {
        ui.onNodeWithText("Add rule").performClick()
        ui.onNode(hasText(type) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        ui.onNodeWithText("Rule name (optional)").performTextInput(name)
        ui.onNodeWithText("App group").performScrollTo().performClick()
    }

    private fun savedProfile() = Doc(requireNotNull(app.vault.read("settings"))).profiles.single()

    @Test fun saveAConditionThatAppliesOnlyOutsideATrustedNetwork() {
        val site = doc("id" to newId(), "name" to "Workshop", "ssids" to org.json.JSONArray(listOf("Workshop Wi-Fi")),
            "gateways" to org.json.JSONArray(listOf("192.168.50.1"))).normalizedNetwork()
        app.settings.value = app.settings.value!!.replace(TRUSTED, site)
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Custom rule").performScrollTo().performClick()
        ui.onNodeWithText("Conditions").performScrollTo().performClick()
        ui.onNodeWithText("Trusted network").performScrollTo().performClick()
        ui.onNodeWithText("Workshop").performClick()
        ui.onNodeWithText("Match trusted network").performScrollTo().performClick()
        ui.onNodeWithText("Outside this network").performClick()
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val rule = savedProfile().rows("rules").single()
        assertEquals(site.id, rule.text("trustedNetwork"))
        assertTrue(rule.getBoolean("exceptTrustedNetwork"))
        assertTrue(rule.name.contains("Outside network “Workshop”"))
    }

    @Test fun creatingAnAppGroupInsideARuleKeepsTheDraftAndReusesTheSameGroup() {
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        val player = app.installSample("Player", android.R.drawable.ic_media_play)
        startRule("Block an app", "Pause media")
        ui.onNodeWithText("New app group").performClick()
        ui.onNodeWithText("Group name").performTextInput("Media")
        ui.onNodeWithText("Save group").assertIsNotEnabled()
        ui.onNode(hasText("Choose apps") and hasAnyAncestor(dialogWithText("Group name"))).performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Reader").performClick()
        ui.onNodeWithText("Player").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.onNodeWithText("Save group").performScrollTo().performClick()
        val selected = hasText("App group") and hasText("Media")
        ui.waitUntil(10_000) { ui.onAllNodes(selected).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("Rule name (optional)").assertTextContains("Pause media")
        assertTrue(savedProfile().rows("rules").isEmpty())
        val group = savedProfile().rows("appGroups").single()
        assertEquals(setOf(reader, player), group.packages().toSet())
        ui.preview("rule-with-app-group", dialogWithText("Save rule"))
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()

        startRule("Custom rule", "Media updates")
        ui.onNode(hasText("Media") and hasAnyAncestor(dialogWithText("New app group"))).performClick()
        ui.onNode(selected).assertExists()
        ui.onNodeWithText("Website names").performScrollTo().performTextInput("updates.example")
        ui.onNodeWithText("Save rule").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val rules = savedProfile().rows("rules")
        assertEquals(listOf("Media updates", "Pause media"), rules.map { it.name })
        assertEquals("updates.example", rules.first().text("domains"))
        assertTrue(rules.all { it.text("appGroup") == group.id && it.packages().isEmpty() })
    }

    @Test fun combineServiceAndOutsideNetworkGroupsWithDeviceConditions() {
        val cfg = app.settings.value!!
        val services = doc("id" to newId(), "name" to "Web", "services" to org.json.JSONArray()
            .put(doc("protocol" to "tcp", "ports" to "443")))
        val wifi = doc("id" to newId(), "name" to "Trusted", "ssids" to org.json.JSONArray(listOf("Lab")))
        app.settings.value = cfg.withProfile(cfg.profiles.single()
            .saveSharedGroup(SharedGroup.SERVICES, null, services)
            .saveSharedGroup(SharedGroup.NETWORKS, null, wifi))
        fun tap(label: String) {
            val entry = ui.onNodeWithText(label)
            if (!entry.isDisplayed()) entry.performScrollTo()
            entry.performClick()
        }
        tap("Add rule")
        tap("Custom rule")
        tap("Conditions")
        tap("Service group")
        tap("Web")
        tap("Wi-Fi group")
        tap("Trusted")
        tap("Apply")
        tap("Outside these Wi-Fi networks")
        tap("Device and connection")
        ui.onNodeWithText("Maximum battery (%)").performScrollTo().performTextInput("19")
        tap("Network cost")
        tap("Metered")
        ui.preview("grouped-rule-conditions", dialogWithText("Save rule"))
        tap("Save rule")
        ui.awaitDialogsClosed()
        val rule = savedProfile().rows("rules").single()
        assertEquals(services.id, rule.text("serviceGroup"))
        assertEquals(wifi.id, rule.text("networkGroup"))
        assertTrue(rule.optBoolean("exceptNetworkGroup"))
        assertEquals("19", rule.text("batteryMax"))
        assertEquals("yes", rule.text("metered"))
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp")
    fun aWeekendOvernightScheduleKeepsItsStartingDaysAndRejectsEqualTimes() {
        ui.onNodeWithText("Lists & groups").performClick()
        ui.onNodeWithText("Schedules").performScrollTo().performClick()
        ui.onNodeWithText("New schedule").performClick()
        ui.onNodeWithText("Schedule name").performTextInput("Late weekends")
        ui.onNodeWithText("Weekend").performScrollTo().performClick()
        ui.onNodeWithText("Sat").assertIsSelected()
        ui.onNodeWithText("Sun").assertIsSelected()
        ui.onNodeWithText("Mon").assertIsNotSelected()
        val hours = ui.onNodeWithText("Time of day")
        hours.performScrollTo().performTextInput("22:00-22:00")
        ui.onNodeWithText("Save schedule").assertIsNotEnabled()
        hours.performTextReplacement("22:00-06:00")
        ui.onNodeWithText("ends the next morning at 06:00", substring = true).performScrollTo().assertIsDisplayed()
        ui.preview("schedule-overnight", dialogWithText("Save schedule"))
        ui.onNodeWithText("Save schedule").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Schedule name").fetchSemanticsNodes().isEmpty() }
        ui.onNode(hasText("Late weekends") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val window = savedProfile().rows("schedules").single().rows("windows").single()
        assertEquals(setOf(6, 7), window.days())
        assertEquals("22:00-06:00", window.text("hours"))
    }
}
