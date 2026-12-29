package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ResolverComparisonTest {
    @get:Rule val ui = createComposeRule()
    private val configured = "192.0.2.53#dns.example"
    private val custom = "192.0.2.52"
    private fun menu(epoch: Int) = doc("Epoch" to epoch, "Default" to "vpn", "Routes" to JSONArray(listOf(
        doc("ID" to "vpn", "Name" to "Home VPN", "Custom" to true, "Servers" to JSONArray(listOf(configured)),
            "BackupServers" to JSONArray(listOf(configured))),
        doc("ID" to "direct", "Name" to "No VPN", "Servers" to JSONArray(listOf("192.0.2.1"))),
        doc("ID" to "tail", "Name" to "Tailnet", "Servers" to JSONArray(listOf("MagicDNS"))),
    )))

    private fun reply(type: String, vararg values: String, ttl: Int = 60, truncated: Boolean = false) =
        doc("answers" to JSONArray(listOf(doc(
            "Type" to type, "Code" to "NOERROR", "Duration" to 23, "Truncated" to truncated,
            "Records" to JSONArray(values.map { doc("Type" to type, "Name" to "reader.example.", "Value" to it, "TTL" to ttl) })
        ))))

    @Test fun onlyExplicitComparisonContactsTheSelectedServersAndInputChangesClearResults() {
        val requests = CopyOnWriteArrayList<Doc>()
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                Surface {
                    Page {
                        ResolverForm("reader.example", "A", null, null) { op, args ->
                            if (op == "lookupOptions") menu(4) else {
                                assertEquals("lookupDNS", op)
                                requests += args
                                reply("A", if (args.text("server") == custom) "192.0.2.8" else "192.0.2.7")
                            }
                        }
                    }
                }
            }
        }
        ui.awaitText("Add DNS server")
        ui.onNodeWithText("Add DNS server").performScrollTo().performClick()
        ui.onNodeWithText("Backup DNS").assertIsDisplayed()
        ui.onNodeWithText(configured.resolverLabel()).performScrollTo().performClick()
        ui.onNodeWithText("Compare answers").assertIsNotEnabled()
        ui.onNodeWithText("Add DNS server").performScrollTo().performClick()
        ui.onNodeWithText("Custom server").performScrollTo().performClick()
        ui.onNodeWithText("DNS server IP address").performScrollTo().performTextInput(custom)
        ui.onNodeWithText("Add server").performScrollTo().performClick()
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Compare answers").performScrollTo().performClick()
        ui.awaitText("Answers differ")
        assertEquals(listOf(configured, custom), requests.map { it.text("server") })
        assertEquals(listOf(false, true), requests.map { it.optBoolean("custom") })
        assertTrue(requests.all { it.text("id") == "vpn" && it.getLong("epoch") == 4L &&
            it.text("record") == "A" && it.text("text") == "reader.example" })
        ui.onNodeWithText("Domain or IP address").performScrollTo().performTextReplacement("192.0.2.12")
        ui.awaitText("Host name (PTR)")
        ui.onNodeWithText("Answers differ").assertDoesNotExist()
        ui.awaitText("Compare answers")
        ui.onNodeWithText("Compare answers").assertIsNotEnabled()
        assertEquals(2, requests.size)
    }

    @Test fun changedRouteStopsRemainingChecksAndNeverUsesMagicDnsAsAnExternalServer() {
        val options = runBlocking { resolverMenu("reader.example") { _, _ -> menu(4) } }
        assertEquals(listOf("vpn", "direct"), options.routes.map { it.id })
        val selected = options.routes.map { ResolverChoice(it, it.servers.single()) }
        val routes = mutableListOf<String>()
        assertThrows(InvalidSettings::class.java) {
            runBlocking {
                compareResolvers("reader.example", "A", options, selected, { op, args ->
                    if (op == "lookupOptions") menu(5) else {
                        routes.add(args.text("id"))
                        throw InvalidSettings("Changed")
                    }
                }) {}
            }
        }
        assertEquals(listOf("vpn"), routes)
    }

    @Test fun cancellingDuringARequestLeavesRemainingServersUntouched() = runBlocking {
        val options = resolverMenu("reader.example") { _, _ -> menu(4) }
        val selected = options.routes.map { ResolverChoice(it, it.servers.single()) }
        val contacted = mutableListOf<String>()
        launch {
            val visit = coroutineContext.job
            compareResolvers("reader.example", "A", options, selected, { op, args ->
                assertEquals("lookupDNS", op)
                contacted.add(args.text("id"))
                visit.cancel()
                reply("A", "192.0.2.9")
            }) {}
        }.join()
        assertEquals(listOf("vpn"), contacted)
    }

    @Test fun orderAndTtlAreIgnoredButTextCaseAndMissingFamiliesAreSignificant() {
        val a = reply("A", "192.0.2.2", "192.0.2.3")
        val b = reply("A", "192.0.2.3", "192.0.2.2", ttl = 300)
        assertEquals(mapOf("A" to AnswerComparison.MATCH, "AAAA" to AnswerComparison.INCOMPLETE),
            compareAnswers("addresses", listOf(a, b)))
        assertEquals(AnswerComparison.DIFFERENT, compareAnswers("TXT", listOf(reply("TXT", "Ab"), reply("TXT", "ab")))["TXT"])
        val partial = reply("TXT", "Ab", truncated = true)
        assertEquals(AnswerComparison.INCOMPLETE, compareAnswers("TXT", listOf(partial, partial))["TXT"])
    }

    private fun round(at: Long, vararg replies: Doc?) =
        ResolverRound(at, replies.map { ResolverReply(it, at) })

    @Test fun timelineTracksCompleteAnswersThroughFailuresAndAgesEachFamilySeparately() {
        val original = reply("A", "192.0.2.3", "192.0.2.4")
        val reordered = reply("A", "192.0.2.4", "192.0.2.3", ttl = 45)
        val next = reply("A", "192.0.2.5", ttl = 12)
        val combined = doc("answers" to JSONArray(listOf(
            next.rows("answers").single(), reply("AAAA", "2001:db8::1", ttl = 35)
                .rows("answers").single().change("Duration" to 2_500),
        )))
        val rounds = listOf(round(10_000, original, next), round(20_000, reordered, null),
            round(30_000, null, next), round(40_000, combined, next))
        val snapshots = resolverTimeline("A", rounds)
        assertEquals(listOf(AnswerComparison.DIFFERENT, AnswerComparison.INCOMPLETE,
            AnswerComparison.INCOMPLETE, AnswerComparison.MATCH), snapshots.map { it.result })
        assertFalse(snapshots[1].samples.first().changed)
        assertNull(snapshots[2].samples.first().group)
        assertTrue(snapshots.last().converged)
        assertTrue(snapshots.last().samples.first().changed)
        assertFalse(snapshots.last().samples.last().changed)
        assertEquals(7L, snapshots.last().samples.first().remaining(43_000))
        assertEquals(9L, snapshots.last().samples.last().remaining(43_000))
        val ipv6 = resolverTimeline("AAAA", rounds).last()
        assertEquals(AnswerComparison.INCOMPLETE, ipv6.result)
        assertFalse(ipv6.converged)
        assertEquals(32L, ipv6.samples.first().remaining(43_000))
        assertEquals(0L, ipv6.samples.first().remaining(79_000))
    }

    @Test fun inspectAnEarlierRoundAndReturnToTheLatestCompleteComparison() {
        val options = runBlocking { resolverMenu("reader.example") { _, _ -> menu(4) } }
        val selected = options.routes.map { ResolverChoice(it, it.servers.single()) }
        val a = reply("A", "192.0.2.2", ttl = 30)
        val b = reply("A", "192.0.2.3", ttl = 90)
        val rounds = listOf(round(10_000, a, b), round(20_000, reply("A", "192.0.2.2", ttl = 20), null),
            round(30_000, b, b))
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                Surface { Page { ResolverTimeline("A", selected, rounds) } }
            }
        }
        ui.onNodeWithText("Servers now agree").assertIsDisplayed()
        ui.preview("dns-timeline")
        ui.onNodeWithText("30s").performClick()
        ui.onNodeWithText("Check 1 ·", substring = true).assertExists()
        ui.onNodeWithText("192.0.2.2", substring = true).assertExists()
        ui.onNodeWithText("Return to latest").performClick()
        ui.onNodeWithText("Check 3 ·", substring = true).assertExists()
        ui.onNodeWithText("192.0.2.2", substring = true).assertDoesNotExist()
    }

    @Test fun stoppingATimelineCancelsTheActiveRequestAndAllRemainingQueries() {
        val requests = CopyOnWriteArrayList<Doc>()
        val cancelled = CountDownLatch(1)
        val localMenu = menu(4)
        localMenu.rows("Routes").first().put("Servers", JSONArray(listOf(configured, custom)))
        ui.setContent {
            LunaTheme(emptyMap()) {
                Surface {
                    Page {
                        ResolverForm("reader.example", "A", null, null) { op, args ->
                            when (op) {
                                "lookupOptions" -> localMenu
                                "lookupDNS" -> {
                                    requests += args
                                    if (requests.size == 3) check(cancelled.await(10, TimeUnit.SECONDS))
                                    reply("A", "192.0.2.7")
                                }
                                "cancelLookup" -> {
                                    if (args.id == requests.last().text("token")) cancelled.countDown()
                                    doc()
                                }
                                else -> error(op)
                            }
                        }
                    }
                }
            }
        }
        ui.awaitText("Add DNS server")
        for (server in listOf(configured, custom)) {
            ui.onNodeWithText("Add DNS server").performScrollTo().performClick()
            ui.onNodeWithText(server.resolverLabel()).performScrollTo().performClick()
        }
        ui.onNodeWithText("Once").performScrollTo().performClick()
        ui.onNodeWithText("5 checks").performClick()
        ui.onNodeWithText("30 seconds").performScrollTo().performClick()
        ui.onNodeWithText("10 seconds").performClick()
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Track changes").performScrollTo().performClick()
        ui.awaitText("1 of 5 checks", substring = true)
        assertEquals(2, requests.size)
        ui.mainClock.advanceTimeBy(10_100)
        ui.waitUntil(5_000) { requests.size == 3 }
        ui.onNodeWithText("Stop").performClick()
        ui.awaitText("Stopped", substring = true)
        assertEquals(0L, cancelled.count)
        ui.mainClock.advanceTimeBy(20_000)
        assertEquals(listOf(configured, custom, configured), requests.map { it.text("server") })
        assertEquals(3, requests.map { it.text("token") }.distinct().size)
    }
}
