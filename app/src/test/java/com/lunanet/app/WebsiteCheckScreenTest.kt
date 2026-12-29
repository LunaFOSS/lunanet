package com.lunanet.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
internal class WebsiteCheckScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val first = "https://books.example.org/"
    private val second = "http://shop.example.org/catalog"
    private val server = "192.0.2.53"
    private val checks = CopyOnWriteArrayList<Doc>()

    private fun menu(url: String, id: String = "vpn", epoch: Int = 7) = doc(
        "URL" to url, "Host" to url.substringAfter("://").substringBefore('/'), "Epoch" to epoch,
        "Routes" to JSONArray(listOf(doc("ID" to id, "Name" to if (id == "direct") "Regular internet" else "Work VPN",
            "Servers" to JSONArray(listOf(server))))),
    )

    private fun open(
        options: (String) -> Doc = { menu(it) }, cancel: (String) -> Unit = {}, check: (Doc) -> Doc,
    ) {
        val profile = doc("route" to "vpn")
        val cfg = doc()
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                Sheet("Website check", {}) {
                    WebsiteCheckForm(cfg, profile, true, first, "", null, "wifi") { op, args ->
                        when (op) {
                            "websiteOptions" -> options(args.getJSONObject("website").text("url"))
                            "checkWebsite" -> check(args.getJSONObject("website").also { checks += it })
                            "cancelWebsite" -> doc().also { cancel(args.text("id")) }
                            else -> error(op)
                        }
                    }
                }
            }
        }
    }

    private fun tap(text: String) {
        ui.awaitText(text)
        ui.onNodeWithText(text).performScrollTo().performClick()
    }

    @Test fun redirectRequiresApprovalThenKeepsTheRouteAndDetectsALoop() {
        open { step ->
            val initial = step.text("url") == first
            doc("Host" to if (initial) "books.example.org" else "shop.example.org",
                "IP" to "192.0.2.43", "Status" to 302, "Reason" to "Found",
                "Protocol" to "HTTP/1.1", "TLS" to if (initial) "TLS 1.3" else "",
                "DNSUs" to 5_000, "TCPUs" to 21_000, "FirstByteUs" to 110_000, "TotalUs" to 112_000,
                "NextURL" to if (initial) second else first)
        }
        ui.awaitText("Work VPN")
        ui.preview("website-check", dialogWithText("Website check"))
        assertTrue(checks.isEmpty())
        tap("Check website")
        ui.awaitText("Follow redirect")
        ui.onNodeWithText(second).assertExists()
        ui.onNodeWithText("Switches from HTTPS to unencrypted HTTP.").assertExists()
        ui.preview("website-redirect", dialogWithText("Website results"))
        assertEquals(1, checks.size)
        tap("Follow redirect")
        ui.awaitText("Redirect loop.", substring = true)
        ui.onNodeWithText("Follow redirect").assertDoesNotExist()
        assertEquals(listOf(first, second), checks.map { it.text("url") })
        for (check in checks) {
            assertEquals("vpn", check.text("id"))
            assertEquals(server, check.text("server"))
            assertEquals(7, check.getInt("epoch"))
            assertFalse(check.getBoolean("certificateOnly"))
        }
        tap("Redirect chain")
        tap("1. 302 Found")
        ui.awaitText("Previous request")
        assertEquals(2, checks.size)
    }

    @Test fun unavailableRedirectPathNeverFallsBackToDirectAndResponseFieldsStayInspectable() {
        open(options = { if (it == first) menu(it) else menu(it, "direct") }) {
            doc("Host" to "books.example.org", "IP" to "192.0.2.43", "Status" to 301, "Reason" to "Moved Permanently",
                "Protocol" to "HTTP/2.0", "TLS" to "TLS 1.3", "NextURL" to second, "DNSUs" to 2000,
                "FirstByteUs" to 50_000, "DownloadUs" to 800, "TotalUs" to 51_000, "Headers" to JSONArray(listOf(
                    doc("Name" to "Server", "Value" to "Example"),
                    doc("Name" to "Set-Cookie", "Value" to "language=<hidden>"))))
        }
        tap("Check website")
        ui.awaitText("The original connection is unavailable", substring = true)
        ui.onNodeWithText("Follow redirect").assertDoesNotExist()
        ui.onNodeWithText("Follow without VPN").assertDoesNotExist()
        ui.onNodeWithText("Time to first byte").assertExists()
        ui.onNodeWithText("50 ms").assertExists()
        tap("Response headers")
        ui.onNodeWithText("Example").assertExists()
        tap("Cookies")
        ui.onNodeWithText("language=<hidden>").assertExists()
        assertEquals(1, checks.size)
    }

    @Test fun certificateOnlyNeverSilentlySwitchesToGetAndCanShowAFailedCertificate() {
        open {
            doc("Host" to "books.example.org", "IP" to "192.0.2.43", "Verified" to false,
                "Issue" to "Certificate expired.", "Certificates" to JSONArray(listOf(doc(
                    "Subject" to "CN=books.example.org", "Issuer" to "CN=Example CA", "NotBefore" to 1680000000000L,
                    "NotAfter" to 1690000000000L, "Names" to JSONArray(listOf("books.example.org")),
                    "Serial" to "1A", "Fingerprint" to "AA:BB:CC"))))
        }
        tap("Certificate only")
        ui.onNodeWithText("Website address").performTextReplacement(second)
        ui.awaitText("Use HTTPS or turn off", substring = true)
        ui.onNodeWithText("Check website").assertDoesNotExist()
        ui.onNodeWithText("Website address").performTextReplacement(first)
        tap("Check certificate")
        ui.awaitText("Certificate expired.")
        ui.onNodeWithText("CN=Example CA").assertExists()
        ui.onNodeWithText("SHA-256 fingerprint").assertExists()
        ui.onNodeWithText("Response headers").assertDoesNotExist()
        ui.preview("website-certificate", dialogWithText("Website results"))
        assertTrue(checks.single().getBoolean("certificateOnly"))
    }

    @Test fun directNeedsExplicitChoiceAndPauseCancelsInFlightWithoutResuming() {
        val cancelled = CountDownLatch(1)
        open(options = { menu(it, "direct") }, cancel = { if (it == checks.single().text("token")) cancelled.countDown() }) {
            check(cancelled.await(10, TimeUnit.SECONDS))
            throw InvalidSettings("Stopped")
        }
        ui.awaitText("Choose a connection")
        ui.onNodeWithText("Check without VPN").assertDoesNotExist()
        tap("Choose a connection")
        ui.onNodeWithText("Regular internet").performClick()
        assertTrue(checks.isEmpty())
        tap("Check without VPN")
        ui.waitUntil(5_000) { checks.isNotEmpty() }
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertEquals(0L, cancelled.count)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Check stopped.")
        assertEquals("direct", checks.single().text("id"))
    }
}
