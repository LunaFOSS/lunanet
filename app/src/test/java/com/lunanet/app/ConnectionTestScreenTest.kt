package com.lunanet.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h760dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConnectionTestScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun open(target: ConnectionTarget, request: (String, Doc) -> Doc) {
        val profile = doc("route" to "vpn")
        val cfg = doc()
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                Sheet("Test connection", {}) { ConnectionTestForm(cfg, profile, true, target, null, "wifi", request) }
            }
        }
    }

    @Test fun resolvesBothFamiliesOnlyOnRequestAndKeepsMissingAddressSeparateFromRefusal() {
        val started = AtomicReference<Doc>()
        open(ConnectionTarget("books.example.org", 8443, "vpn")) { op, args ->
            when (op) {
                "serviceOptions" -> doc("Epoch" to 7, "Routes" to JSONArray(listOf(
                    doc("ID" to "vpn", "Name" to "Work VPN", "Servers" to JSONArray(listOf("192.0.2.53"))))))
                "startServiceTest" -> args.getJSONObject("service").also { started.set(it) }
                "serviceRound" -> doc("done" to true, "results" to JSONArray(listOf(
                    doc("Family" to 4, "IP" to "192.0.2.4", "DNSUs" to 13000, "ElapsedUs" to 9500, "Failure" to "Connection refused"),
                    doc("Family" to 6, "DNSUs" to 12200, "Issue" to "No address for this IP version."))))
                "stopServiceTest" -> doc()
                else -> error(op)
            }
        }
        ui.awaitText("Work VPN")
        ui.onNodeWithText("Compare IPv4 and IPv6").assertExists()
        ui.preview("service-check", dialogWithText("Test connection"))
        assertNull(started.get())
        ui.onNodeWithText("Start test").performScrollTo().performClick()
        ui.awaitText("No address for this IP version.")
        ui.onNodeWithText("Connection refused", substring = true).assertExists()
        ui.onNodeWithText("TCP setup").assertExists()
        ui.preview("service-results", dialogWithText("TCP results"))
        with(started.get()) {
            assertEquals("books.example.org", text("host"))
            assertEquals(8443, getInt("port"))
            assertEquals("vpn", text("id"))
            assertEquals("192.0.2.53", text("server"))
            assertEquals(7, getLong("epoch"))
            assertEquals(0, getInt("family"))
        }
    }

    @Test fun aRepeatedComparisonShowsIndependentTimingsAndKeepsAnUnreachableFamilyVisible() {
        val calls = AtomicInteger()
        open(ConnectionTarget()) { op, args ->
            when (op) {
                "serviceOptions" -> doc("Epoch" to 1, "Routes" to JSONArray(listOf(
                    doc("ID" to "vpn", "Name" to "Work VPN", "Servers" to JSONArray(listOf("192.0.2.53"))))))
                "startServiceTest" -> {
                    assertEquals(5, args.getJSONObject("service").getInt("count"))
                    doc()
                }
                "serviceRound" -> {
                    val round = calls.incrementAndGet()
                    doc("done" to (round == 5), "results" to JSONArray(listOf(
                        doc("Family" to 4, "DNSUs" to 14000, "IP" to "192.0.2.5", "ElapsedUs" to 10000 + round * 1000),
                        doc("Family" to 6, "DNSUs" to 12000, "IP" to "2001:db8::5", "Issue" to "No IPv6 route."))))
                }
                "stopServiceTest" -> doc()
                else -> error(op)
            }
        }
        ui.onNodeWithText("Host or IP address").performTextInput("books.example.org")
        ui.awaitText("Work VPN")
        ui.onNodeWithText("Once").performScrollTo().performClick()
        ui.onNodeWithText("5 times").performClick()
        ui.onNodeWithText("Start test").performScrollTo().performClick()
        ui.awaitText("Test again")
        assertEquals(5, calls.get())
        ui.onNodeWithText("Median 13 ms", substring = true).assertExists()
        ui.onNodeWithText("No IPv6 route.").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithText("TCP connection time").assertCountEquals(1)
    }

    @Test fun directNeedsAnExplicitChoiceAndStopCancelsTheSelectedSession() {
        val started = AtomicReference<Doc>()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        open(ConnectionTarget("192.0.2.5", routeId = "gone")) { op, args ->
            when (op) {
                "serviceOptions" -> doc("Epoch" to 9, "Routes" to JSONArray(listOf(
                    doc("ID" to "direct", "Name" to "Regular internet · no VPN", "IP" to "192.0.2.5"))))
                "startServiceTest" -> args.getJSONObject("service").also { started.set(it) }
                "serviceRound" -> {
                    entered.countDown()
                    check(cancelled.await(10, TimeUnit.SECONDS))
                    throw InvalidSettings("Visit closed")
                }
                "stopServiceTest" -> {
                    if (args.text("id") == started.get().text("token")) cancelled.countDown()
                    doc()
                }
                else -> error(op)
            }
        }
        ui.awaitText("Choose a connection")
        ui.onNodeWithText("Test without VPN").assertDoesNotExist()
        ui.onNodeWithText("Choose a connection").performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("IP version").assertDoesNotExist()
        ui.onNodeWithText("Once").performClick()
        ui.onNodeWithText("10 times").performClick()
        assertNull(started.get())
        ui.onNodeWithText("Test without VPN").performScrollTo().performClick()
        ui.waitUntil(5_000) { entered.count == 0L }
        ui.onNodeWithText("Stop").performClick()
        ui.awaitText("Stopped")
        assertEquals(0L, cancelled.count)
        assertEquals("direct", started.get().text("id"))
        assertEquals(10, started.get().getInt("count"))
        assertEquals("", started.get().text("server"))
    }

    @Test fun pausingStopsTheTestAndReturningDoesNotDialAgain() {
        val started = AtomicInteger()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        open(ConnectionTarget("192.0.2.5", routeId = "vpn")) { op, _ ->
            when (op) {
                "serviceOptions" -> doc("Epoch" to 3, "Routes" to JSONArray(listOf(
                    doc("ID" to "vpn", "Name" to "Work VPN", "IP" to "192.0.2.5"))))
                "startServiceTest" -> doc().also { started.incrementAndGet() }
                "serviceRound" -> {
                    entered.countDown()
                    check(cancelled.await(10, TimeUnit.SECONDS))
                    throw InvalidSettings("Visit closed")
                }
                "stopServiceTest" -> doc().also { cancelled.countDown() }
                else -> error(op)
            }
        }
        ui.awaitText("Start test")
        ui.onNodeWithText("Start test").performScrollTo().performClick()
        ui.waitUntil(5_000) { entered.count == 0L }
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertEquals(0L, cancelled.count)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Stopped")
        assertEquals(1, started.get())
    }
}
