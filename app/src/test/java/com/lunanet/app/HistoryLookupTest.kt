package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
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
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HistoryLookupTest {
    @get:Rule val ui = createComposeRule()
    private val entry = HistoryEntry("demo", 30_000, domain = "reader.example", ip = "192.0.2.10",
        visibility = "inferred", route = "home", protocol = "tcp", destPort = 443)
    private val requests = CopyOnWriteArrayList<String>()

    @Test fun connectionChecksUseTheRecordedIpAndPreserveVirtualDeviceOwnership() {
        val cfg = initial().replace("connections", doc("id" to "home", "kind" to "tail"))
        val ordinary = requireNotNull(entry.connectionTarget(cfg))
        assertEquals(entry.ip, ordinary.host)
        assertEquals("home", ordinary.routeId)
        assertEquals("", entry.copy(route = "direct").connectionTarget(cfg)?.routeId)
        assertEquals("", entry.copy(route = "deleted").connectionTarget(cfg)?.routeId)
        assertNull(entry.copy(protocol = "udp").connectionTarget(cfg))
        assertNull(entry.copy(dns = true, destPort = 53).connectionTarget(cfg))

        val device = doc("id" to "store", "virtual" to "fd91:7573:2::2")
        val saved = cfg.replace("devices", device)
        val alias = entry.copy(ip = "fd91:7573:2:0:0:0:0:2", details = doc("deviceId" to "store",
            "deviceVirtual" to "fd91:7573:2::2", "deviceIP" to "100.64.0.42").toString())
        assertEquals("store", alias.connectionTarget(saved)?.deviceId)
        assertNull(alias.connectionTarget(cfg))
        assertNull(alias.connectionTarget(cfg.replace("devices", device.change("id" to "different"))))
        assertEquals("", alias.copy(ip = "100.64.0.42").connectionTarget(saved)?.deviceId)
    }

    private fun showLookup(row: HistoryEntry, request: (String, Doc) -> Doc) {
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                Surface {
                    Page {
                        Section("Connection")
                        DisclosureGroup {
                            Disclosure("DNS and WHOIS") { HistoryLookup(row, request) }
                            Disclosure("Packets") { Caption("Packet data") }
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("DNS").assertDoesNotExist()
        ui.onNodeWithText("DNS and WHOIS").performClick()
        ui.onNode(isDialog()).assertDoesNotExist()
    }

    private fun fake(op: String, args: Doc): Doc {
        val target = args.getString("text")
        if (op == "lookupOptions") {
            return doc("Epoch" to 7, "Registration" to target, "Default" to "direct", "Routes" to JSONArray(listOf(
                doc("ID" to "home", "Name" to "Home VPN", "Servers" to JSONArray(listOf("10.0.0.1")),
                    "RegistryServers" to JSONArray(listOf("10.0.0.1")), "Registration" to true),
                doc("ID" to "direct", "Name" to "Regular internet", "Servers" to JSONArray(listOf("192.168.1.1", "192.0.2.53#quic://backup.test")),
                    "RegistryServers" to JSONArray(listOf("192.168.1.1")), "Registration" to true)
            )))
        }
        assertEquals("home", args.text("id"))
        assertEquals(7, args.getInt("epoch"))
        requests += "$op $target"
        if (op == "registration") return doc("target" to target, "server" to "registry.example",
            "fields" to JSONArray(listOf(doc("label" to "Network", "value" to "Sample network"))), "raw" to "{}")
        assertEquals("lookupDNS", op)
        assertEquals("10.0.0.1", args.text("server"))
        val reverse = args.text("record") == "PTR"
        val rec = doc("Type" to if (reverse) "PTR" else "A", "TTL" to 300, "Name" to target,
            "Value" to if (reverse) "reader.example." else entry.ip)
        return doc("server" to args.text("server"), "answers" to JSONArray(listOf(
            doc("Question" to target, "Type" to rec.text("Type"), "Code" to "NOERROR",
                "Duration" to 11, "Transport" to "UDP", "Records" to JSONArray(listOf(rec)))
        )))
    }

    @Test fun manualTargetsAcceptNamesAddressesAndServiceRecordsOnly() {
        assertEquals(LookupTarget("reader.example", false), parseLookupTarget("  Reader.Example.  "))
        assertEquals(LookupTarget("nas", false), parseLookupTarget("nas"))
        assertEquals(LookupTarget("_https._tcp.example.org", false), parseLookupTarget("_https._tcp.example.org"))
        assertEquals(LookupTarget("xn--bcher-kva.example", false), parseLookupTarget("bücher.example"))
        assertEquals(LookupTarget("192.0.2.1", true), parseLookupTarget("192.0.2.1"))
        assertEquals(LookupTarget("2001:db8::1", true), parseLookupTarget("[2001:db8::1]"))
        for (bad in listOf("", "https://reader.example", "reader.example:443", "name with spaces", "a..b",
            "192.0.2.1/24", "192.0.2.999", "fe80::1%eth0", "[2001:db8::1]:443", "x".repeat(64) + ".org")) {
            assertNull(bad, parseLookupTarget(bad))
        }
    }

    @Test fun standaloneChecksUseTheChosenRouteAndClearResultsWhenInputChanges() {
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                Surface {
                    Page {
                        StandaloneLookup(true, {}, ::fake)
                    }
                }
            }
        }
        val field = ui.onNodeWithText("Domain or IP address")
        field.performTextInput("https://reader.example")
        ui.onNodeWithText("Run DNS lookup").assertDoesNotExist()
        field.performTextReplacement("Reader.Example.")
        ui.awaitText("Run DNS lookup", substring = true)
        ui.onNodeWithText("Regular internet").performClick()
        ui.onNodeWithText("Home VPN").performClick()
        ui.onNodeWithText("Home VPN").assertIsDisplayed()
        ui.onNodeWithText("IP addresses (A + AAAA)").assertIsDisplayed()
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Run DNS lookup").performClick()
        ui.awaitText("A · Answered", substring = true)
        ui.onNodeWithText("Matches the recorded IP").assertDoesNotExist()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.preview("standalone-lookup")
        field.performTextReplacement("192.0.2.10")
        ui.awaitText("Host name (PTR)", substring = true)
        ui.onNodeWithText("A · Answered").assertDoesNotExist()
        ui.onNodeWithText("Run DNS lookup").performClick()
        ui.awaitText("PTR · Answered", substring = true)
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("Run WHOIS lookup").performClick()
        ui.awaitText("Sample network", substring = true)
        assertEquals(listOf("lookupDNS reader.example", "lookupDNS 192.0.2.10", "registration 192.0.2.10"), requests)
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.preview("standalone-whois")
    }

    @Test fun checksRequireATapAndKeepTheOriginalRouteAndTarget() {
        showLookup(entry, ::fake)
        ui.awaitText("Run DNS lookup", substring = true)
        ui.onNodeWithText("Home VPN").assertIsDisplayed()
        ui.onNodeWithText("Host name (PTR)").assertIsDisplayed()
        ui.onNodeWithText("Reload routes and DNS servers").assertIsDisplayed()
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("Run WHOIS lookup").assertIsEnabled()
        assertTrue(requests.isEmpty())
        ui.onNodeWithText("Run WHOIS lookup").performClick()
        ui.awaitText("Sample network", substring = true)
        ui.onNodeWithText("Repeat WHOIS lookup").assertIsEnabled()
        ui.onNodeWithText("Sample network").performScrollTo().assertIsDisplayed()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.preview("registration")
        ui.onNodeWithText("DNS").performScrollTo().performClick()
        ui.onNodeWithText("Run DNS lookup").performClick()
        ui.awaitText("Matches the inferred name", substring = true)
        ui.onNodeWithText("Name or IP").performScrollTo().performClick()
        ui.onNode(hasText("reader.example · Inferred name") and hasClickAction()).performClick()
        ui.awaitText("Run DNS lookup", substring = true)
        assertEquals(listOf("registration 192.0.2.10", "lookupDNS 192.0.2.10"), requests)
        ui.onNodeWithText("Run DNS lookup").performScrollTo().performClick()
        ui.awaitText("Matches the recorded IP", substring = true)
        ui.onNodeWithText("Matches the recorded IP").performScrollTo().assertIsDisplayed()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.preview("lookup")
        ui.onNodeWithText("DNS and WHOIS").performScrollTo().performClick()
        ui.onNodeWithText("Matches the recorded IP").assertDoesNotExist()
        ui.onNodeWithText("Packets").assertIsDisplayed()
        assertEquals("lookupDNS reader.example", requests.last())
        assertEquals(3, requests.size)
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h740dp")
    fun reloadUpdatesTheMenuWhileRepeatSendsAnotherQuery() {
        var revision = 0
        showLookup(entry) { op, args ->
            if (op == "lookupOptions") {
                revision++
                doc("Epoch" to 7, "Routes" to JSONArray(listOf(doc(
                    "ID" to "home", "Name" to "Home VPN $revision",
                    "Servers" to JSONArray(listOf("10.0.0.$revision"))))))
            } else fake(op, args)
        }
        ui.awaitText("Home VPN 1", substring = true)
        ui.onNodeWithText("Reload routes and DNS servers").assertIsDisplayed()
        ui.onNodeWithText("Run DNS lookup").assertIsDisplayed()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.preview("lookup-compact")
        ui.onNodeWithText("Run DNS lookup").performClick()
        ui.awaitText("Matches the inferred name", substring = true)
        ui.onNodeWithText("Repeat DNS lookup").performScrollTo().performClick()
        ui.awaitText("Matches the inferred name", substring = true)
        ui.onNodeWithText("Reload routes and DNS servers").performScrollTo().performClick()
        ui.awaitText("Home VPN 2", substring = true)
        ui.onNodeWithText("10.0.0.2", substring = true).assertExists()
        ui.onNodeWithText("Matches the inferred name").assertDoesNotExist()
        ui.onNodeWithText("Run DNS lookup").assertIsEnabled()
        assertEquals(listOf("lookupDNS 192.0.2.10", "lookupDNS 192.0.2.10"), requests)
    }

    @Test fun missingTunnelNeverDefaultsToDirectAndDnsTargetsSkipTheVirtualAddress() {
        val menu = doc("Default" to "direct")
        assertEquals("", entry.preferredLookupRoute(menu, setOf("direct")))
        assertEquals("direct", entry.copy(route = "direct").preferredLookupRoute(menu, setOf("direct")))
        val lookup = entry.copy(dns = true, ip = "10.111.0.2", dnsAnswers = listOf("192.0.2.1", "192.0.2.1", "2001:db8::1"))
        assertEquals(listOf("reader.example", "192.0.2.1", "2001:db8::1"), lookup.lookupTargets().keys.toList())
    }

    @Test fun returningShowsTheOriginalReplyWithoutAnotherRequestUnlessTheNetworkChanged() {
        val visit = SheetVisit()
        val showing = mutableStateOf(true)
        var epoch = 7
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                if (showing.value) CompositionLocalProvider(LocalSaveableStateRegistry provides visit.registry) {
                    Page {
                        HistoryLookup(entry) { op, args ->
                            if (op == "lookupOptions") fake(op, args).change("Epoch" to epoch)
                            else fake(op, args)
                        }
                    }
                }
            }
        }
        fun roundTrip() {
            ui.runOnIdle { visit.leave(); showing.value = false }
            ui.runOnIdle { showing.value = true }
        }
        ui.awaitText("Run DNS lookup", substring = true)
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("Run WHOIS lookup").performClick()
        ui.awaitText("Sample network", substring = true)
        roundTrip()
        ui.awaitText("Repeat WHOIS lookup", substring = true)
        ui.onNodeWithText("Sample network").assertExists()
        epoch++
        roundTrip()
        ui.awaitText("Run WHOIS lookup", substring = true)
        ui.onNodeWithText("Sample network").assertDoesNotExist()
        assertEquals(listOf("registration 192.0.2.10"), requests)
    }

    @Test fun registryPreviewShowsThePublicDomainAndRequiresExplicitDirectSelection() {
        val event = entry.copy(dns = true, domain = "news.reader.example")
        showLookup(event) { op, args ->
            assertEquals("lookupOptions", op)
            assertEquals(event.domain, args.text("text"))
            doc("Epoch" to 2, "Registration" to "reader.example", "Default" to "direct",
                "Routes" to JSONArray(listOf(doc("ID" to "direct", "Name" to "Regular internet · no VPN",
                    "Servers" to JSONArray(listOf("192.168.1.1", "192.0.2.53#quic://backup.test")),
                    "RegistryServers" to JSONArray(listOf("192.168.1.1")), "Registration" to true))))
        }
        ui.awaitText("Choose a route", substring = true)
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("Run WHOIS lookup").assertDoesNotExist()
        ui.onNodeWithText("Choose a route").performClick()
        ui.onNodeWithText("Regular internet · no VPN").performClick()
        ui.onNodeWithText("reader.example").assertIsDisplayed()
        ui.onNodeWithText("192.168.1.1".resolverLabel()).assertExists()
        ui.onNodeWithText("backup.test", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Run WHOIS lookup").assertIsEnabled()
    }

    @Test fun offlinePreviewAndPrivateTargetsDoNotOpenAConnection() {
        showLookup(entry.copy(ip = "192.168.1.50")) { op, _ ->
            assertEquals("lookupOptions", op)
            doc("Routes" to JSONArray(), "Registration" to "")
        }
        ui.awaitText("No available route with DNS", substring = true)
        ui.onNodeWithText("Reload routes and DNS servers").assertIsEnabled()
        ui.onNodeWithText("Run DNS lookup").assertDoesNotExist()
        ui.onNodeWithText("WHOIS").performClick()
        ui.onNodeWithText("No public registry", substring = true).assertExists()
        ui.onNodeWithText("Run WHOIS lookup").assertDoesNotExist()
    }
}
