package com.lunanet.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectivityCheckTest {
    @get:Rule val ui = createComposeRule()
    private val sent = CopyOnWriteArrayList<Doc>()
    private val network = mutableStateOf("first")

    private fun show(default: String) {
        val cfg = initial().replace("connections", doc("id" to "test", "kind" to "wg", "name" to "Test VPN"))
        val profile = cfg.profiles.single().toggleLink("test", true).withIdleMinutes("test", 5).change("route" to default)
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                CheckConnectivity(cfg, profile, network.value, true, {}, {}) { op, args ->
                    when (op) {
                        "connectivityOptions" -> doc("epoch" to 1, "servers" to JSONArray(listOf("10.0.0.1")))
                        "checkConnectivity" -> {
                            val plan = args.getJSONObject("check")
                            sent.add(plan)
                            val rows = if (plan.text("url").isEmpty()) listOf(
                                doc("Kind" to "https4", "IP" to "192.0.2.1"),
                                doc("Kind" to "https6", "Issue" to "timeout"),
                                doc("Kind" to "dns", "IP" to "198.51.100.10", "Transport" to "UDP"),
                            ) else listOf(doc("Kind" to "website", "IP" to "2001:db8::1"))
                            doc("results" to JSONArray(rows))
                        }
                        else -> error("Unexpected operation")
                    }
                }
            }
        }
    }

    @Test fun comparisonRequiresSeparateExplicitRequestsOnTheSameNetwork() {
        show("direct")
        ui.awaitText("Check without VPN")
        assertTrue(sent.isEmpty())
        ui.onNodeWithText("Check without VPN").performScrollTo().performClick()
        ui.awaitText("Results")
        ui.onNodeWithText("Connection").performScrollTo().performClick()
        ui.onNodeWithText("Test VPN").performClick()
        ui.awaitText("Run checks")
        ui.onNodeWithText("starts this VPN", substring = true).assertExists()
        ui.onNodeWithText("Results").assertDoesNotExist()
        assertEquals(listOf("direct"), sent.map { it.id })
        ui.preview("connectivity-form", dialogWithText("Check public IP"))
        ui.onNodeWithText("Run checks").performScrollTo().performClick()
        ui.awaitText("Possible exposure", substring = true)
        ui.onNodeWithText("Same resolver as regular internet", substring = true).assertExists()
        ui.onNodeWithText("Inconclusive · Timed out").performScrollTo()
        ui.preview("connectivity-results", dialogWithText("Check public IP"))
        assertEquals(listOf("direct", "test"), sent.map { it.id })
        ui.onNodeWithText("Connection").performScrollTo().performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.awaitText("Same public IP as Test VPN", substring = true)
        ui.runOnIdle { network.value = "second" }
        ui.awaitText("Check without VPN")
        ui.onNodeWithText("Results").assertDoesNotExist()
        assertEquals(2, sent.size)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h680dp")
    fun customSiteReplacesDefaultProbesAndExpectedAddressStaysLocal() {
        show("test")
        ui.awaitText("Run checks")
        ui.onNodeWithText("starts this VPN", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Custom IP website (optional)").performTextInput("https://ip.example/")
        ui.onNodeWithText("Identify DNS resolver").assertDoesNotExist()
        ui.onNodeWithText("Expected addresses").performScrollTo().performClick()
        val input = ui.onNodeWithText("Expected public IPs")
        input.performScrollTo().performTextInput("not-an-address")
        ui.onNodeWithText("Run checks").assertIsNotEnabled()
        input.performTextReplacement("2001:db8:0:0::1")
        ui.onNodeWithText("Run checks").performScrollTo().performClick()
        ui.awaitText("Matches expected IP")
        val plan = sent.single()
        assertEquals("https://ip.example/", plan.text("url"))
        assertFalse(plan.toString().contains("2001:db8"))
        assertTrue(plan.getBoolean("https"))
        assertFalse(plan.getBoolean("udp"))
        assertFalse(plan.getBoolean("dns"))
        input.performScrollTo().performTextReplacement("2001:db8::2")
        ui.awaitText("Unexpected IP", substring = true)
        assertEquals(1, sent.size)
    }
}
