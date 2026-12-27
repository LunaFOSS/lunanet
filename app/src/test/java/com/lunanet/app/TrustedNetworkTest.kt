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
@Config(sdk = [35])
internal class TrustedNetworkTest {
    private fun entries(vararg values: String) = JSONArray(values.toList())
    private val points = entries("02:11:22:33:44:aa", "02:11:22:33:44:bb")
    private val evidence = doc("bssids" to entries("02:11:22:33:44:bb"),
        "gateways" to entries("fe80::1", "192.168.50.1"),
        "subnets" to entries("fe80::/64", "2001:db8:20::/64", "192.168.50.0/24"))
    private val wifi = doc("network" to "wifi", "ssid" to "Studio", "wifiEvidence" to evidence)

    @Test fun currentNetworkDraftPrefersOneIpv4GatewayAndSubnetAndSkipsLinkLocalPrefixes() {
        val saved = networkDraft(wifi).normalizedNetwork()
        assertEquals(listOf("192.168.50.1"), saved.values("gateways"))
        assertEquals(listOf("192.168.50.0/24"), saved.values("subnets"))
        assertEquals("match", saved.recognize(wifi).status)
        val onlyLinkLocal = wifi.change("wifiEvidence" to doc("subnets" to entries("fe80::/64")))
        assertTrue(networkDraft(onlyLinkLocal).values("subnets").isEmpty())
        val hidden = networkDraft(wifi.change("ssid" to UNKNOWN_WIFI_NAME))
        assertTrue(hidden.name.isEmpty())
        assertThrows(InvalidSettings::class.java) { hidden.normalizedNetwork() }
    }

    @Test fun everyUsedCheckNeedsAMatchAndAKnownMismatchSettlesAnOtherwiseMissingReading() {
        val saved = networkDraft(wifi).change("ssids" to entries("Annex", "Studio"), "bssids" to points).normalizedNetwork()
        fun reading(ssid: String = "Studio", observed: Doc = evidence) =
            saved.recognize(wifi.change("ssid" to ssid, "wifiEvidence" to observed))
        assertEquals("match", reading("Annex").status)
        assertEquals("away", reading("studio").status)
        assertEquals("unknown", reading(UNKNOWN_WIFI_NAME).status)
        assertEquals("unknown", reading(observed = evidence.change("gateways" to null)).status)
        val guest = evidence.change("bssids" to null, "subnets" to entries("192.168.80.0/24"))
        val verdict = reading("", guest)
        assertEquals("away", verdict.status)
        assertTrue(verdict.reason.contains("subnet"))
        for (kind in listOf("mobile", "ethernet")) assertEquals("away", saved.recognize(doc("network" to kind)).status)
        for (kind in listOf("offline", "other")) assertEquals("unknown", saved.recognize(doc("network" to kind)).status)
    }

    @Test fun equivalentCriteriaKeepHistoryEvidenceButEditingACheckInvalidatesIt() {
        val original = networkDraft(wifi).change("bssids" to points, "gateways" to entries("2001:db8::1")).normalizedNetwork()
        val renamed = original.change("name" to "Workshop", "bssids" to entries("02:11:22:33:44:BB", "02:11:22:33:44:AA"),
            "gateways" to entries("2001:db8:0:0:0:0:0:1")).normalizedNetwork()
        assertEquals(original.text("fingerprint"), renamed.text("fingerprint"))
        val edited = renamed.change("bssids" to null)
        assertNotEquals(original.text("fingerprint"), edited.normalizedNetwork().text("fingerprint"))
        assertThrows(IllegalArgumentException::class.java) { initial().replace(TRUSTED, edited).checkTrustedNetworks() }
    }

    @Test fun invalidOrAmbiguousChecksCannotBecomeNetworkIdentifiers() {
        val draft = networkDraft(wifi)
        for ((field, value) in listOf(
            "ssids" to entries("é".repeat(17)), "ssids" to JSONArray().put(42),
            "bssids" to entries("02:00:00:00:00:00"), "bssids" to entries("01:11:22:33:44:55"),
            "bssids" to entries("02:11:22:33:44:aa", "02:11:22:33:44:AA"),
            "subnets" to entries("192.168.50.42/24"), "subnets" to entries("2001:db8::1/63"),
            "gateways" to entries("router.example"),
        )) assertThrows(InvalidSettings::class.java) { draft.change(field to value).normalizedNetwork() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TrustedNetworkScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun aClearedOptionalCheckCanBeLeftBlankAndTheDraftSurvivesRecreation() {
        ui.awaitText("Activity")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        app.settings.value = initial()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Trusted networks").performScrollTo().performClick()
        ui.onNodeWithText("Add manually").performScrollTo().performClick()
        ui.onNodeWithText("Network label").performTextInput("Workshop")
        ui.onNode(hasSetTextAction() and hasText("Wi-Fi name")).performScrollTo().performTextInput("Studio")
        ui.onNodeWithText("Gateway").performScrollTo().performClick()
        val gateway = ui.onNode(hasSetTextAction() and hasText("Gateway"))
        gateway.performScrollTo().performTextInput("192.168.50.1")
        gateway.performTextClearance()
        ui.activityRule.scenario.recreate()
        ui.awaitText("Save network")
        ui.onNodeWithText("Save network").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.rows(TRUSTED).isNotEmpty() }
        val saved = app.settings.value!!.rows(TRUSTED).single()
        assertEquals("Workshop", saved.name)
        assertEquals(listOf("Studio"), saved.values("ssids"))
        assertTrue(saved.values("gateways").isEmpty())
    }

    @Test fun editingChecksUsedByAProfileRequiresConfirmationAndPreventsDeletion() {
        ui.awaitText("Activity")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val network = networkDraft(doc("network" to "wifi", "ssid" to "Studio")).change("name" to "Workshop").normalizedNetwork()
        val base = initial().replace(TRUSTED, network)
        app.settings.value = base.withProfile(base.profiles.single().withTrustedCondition(network.id))
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Trusted networks").performScrollTo().performClick()
        ui.onNodeWithText("Workshop").performScrollTo().performClick()
        ui.onNodeWithText("Remove network").assertDoesNotExist()
        ui.onNode(hasSetTextAction() and hasText("Studio")).performScrollTo().performTextReplacement("Annex")
        ui.onNodeWithText("Save network").performScrollTo().performClick()
        ui.onNodeWithText("Change network checks?").assertExists()
        ui.onNodeWithText("Cancel").performClick()
        fun names() = app.settings.value!!.rows(TRUSTED).single().values("ssids")
        assertEquals(listOf("Studio"), names())
        ui.onNodeWithText("Save network").performScrollTo().performClick()
        ui.onNodeWithText("Apply").performClick()
        ui.waitUntil(10_000) { names() == listOf("Annex") }
        assertEquals(network.id, app.settings.value!!.profiles.single().text("trustedNetwork"))
    }
}
