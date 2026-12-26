package com.lunanet.app

import java.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Match the UI tests that open lookup options. The host JNI library can
// only be loaded by one Robolectric sandbox classloader in this process.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BridgeTest {
    @Test fun allCapturePresetsCrossTheNativeBridgeAndChunksKeepTheirOrder() = runBlocking {
        withTimeout(10_000) {
            val history = Native.app.history
            history.beginSession()
            try {
                for (size in captureSizes) Native.request("preview", doc("limitKiB" to size))
                val page = ByteArray(STREAM_CHUNK_BYTES) { it.toByte() }
                assertTrue(Native.captureChunk("bridge", "sent", 0, page))
                assertFalse(Native.captureChunk("bridge", "sent", 2, page))
                assertTrue(Native.captureChunk("bridge", "sent", 1, page))
                val row = doc("id" to "bridge", "time" to System.currentTimeMillis(), "status" to "closed",
                    "up" to page.size * 2 + 3, "hasPayload" to true, "sentPreview" to "AQID",
                    "details" to doc("limitKiB" to UNLIMITED_CAPTURE, "sentChunks" to 2))
                history.drain(eventPage(row))
                val entry = history.state.first { it.events.any { event -> event.id == "bridge" } }
                    .events.single { it.id == "bridge" }
                val capture = requireNotNull(history.captureParts(entry))
                val out = ByteArrayOutputStream()
                capture.writeStream("sent", out)
                assertArrayEquals(page + page + byteArrayOf(1, 2, 3), out.toByteArray())
            } finally {
                Native.request("preview", doc("limitKiB" to DEFAULT_CAPTURE_KIB))
                history.endSession()
            }
        }
    }

    @Test fun lookupPreviewIsLocalEvenWhenStopped() {
        val menu = Native.request("lookupOptions", doc("text" to "192.168.1.50"))
        assertTrue(menu.rows("Routes").isEmpty())
        assertEquals("", menu.text("Registration"))
        assertEquals("iana.org", Native.request("lookupOptions", doc("text" to "data.iana.org")).text("Registration"))
        assertThrows(InvalidSettings::class.java) {
            Native.request("lookupDNS", doc("id" to "direct", "text" to "192.168.1.50",
                "record" to "PTR", "server" to "192.168.1.1", "epoch" to menu.getLong("Epoch")))
        }
    }

    @Test fun traceProtectsEncryptedDestinationsOfADisabledTailnet() = runBlocking {
        val app = Native.app
        val original = withTimeout(10_000) { app.settings.filterNotNull().first() }
        app.vault.useTestKey()
        val id = newId()
        val cfg = initial().replace("connections", doc("id" to id, "kind" to "tail", "name" to "Home"))
        val profile = cfg.profiles.single().change("route" to "direct", "tailRoutes" to true)
        assertTrue(profile.activeIds.isEmpty())
        app.settings.value = cfg.withProfile(profile)
        val key = "lunanet-private-destinations"
        val name = "private-archive"
        val zone = "lab.ts.net"
        val subnet = "192.168.73.0/24"
        val records = doc("Names" to JSONArray(listOf(name, "$name.$zone")), "Suffixes" to JSONArray(listOf(zone)),
            "Routes" to JSONArray(listOf(subnet, "fd00:73::/64")))
        val data = Base64.getEncoder().encodeToString(records.toString().toByteArray())
        try {
            app.identities.access(doc("op" to "write", "id" to id, "key" to key, "data" to data))
            val stored = File(app.noBackupFilesDir, "vault/node$id").readText(Charsets.ISO_8859_1)
            for (text in listOf(key, name, zone, subnet, data)) assertFalse(stored.contains(text))
            assertEquals(data, Doc(requireNotNull(app.vault.read("node$id"))).getString(key))

            // Test a rule must restore account boundaries even with the service stopped.
            val settings = cfg.payload(profile, doc()).put("dir", app.noBackupFilesDir.absolutePath)
            fun trace(packet: Doc) = Native.request("trace", doc("settings" to settings, "packet" to packet))
            fun lookup(host: String) = trace(doc("query" to true, "domain" to host, "port" to 53, "protocol" to "udp"))
            fun connect(ip: String) = trace(doc("ip" to ip, "port" to 443, "protocol" to "tcp"))
            fun assertReserved(result: Doc) {
                assertEquals("unavailable", result.text("tailBlock"))
                assertEquals("block", result.getJSONObject("decision").text("Route"))
                assertTrue(result.values("available").isEmpty())
            }
            for (host in listOf(name, "$name.$zone", "unlisted.$zone")) {
                val result = lookup(host)
                assertReserved(result)
                assertEquals("block", result.text("dnsRoute"))
            }
            assertReserved(connect("192.168.73.5"))
            assertReserved(connect("fd00:73::5"))
            assertEquals("direct", lookup("www.example.org").text("dnsRoute"))
            val ordinary = connect("192.0.2.10")
            assertEquals("direct", ordinary.getJSONObject("decision").text("Route"))
            assertEquals(listOf("direct"), ordinary.values("available"))
        } finally {
            app.vault.delete("node$id")
            app.settings.value = original
        }
    }

    @Test fun traceShowsTheStoppingRuleWithoutCountingAnUnmetConditionAsAMatch() {
        val cfg = initial()
        val app = "example.reader"
        val ip = "192.0.2.8"
        val rules = listOf(
            newRule().change("name" to "Split", "apps" to app, "route" to "direct"),
            newRule().change("name" to "Wi-Fi DNS", "apps" to app, "route" to "", "dns" to "direct",
                "network" to "wifi", "stop" to "miss"),
            newRule().change("name" to "Restricted", "apps" to app, "ips" to ip, "stop" to "match"),
            newRule().change("name" to "Later", "apps" to app),
        )
        val p = cfg.profiles.single().change("rules" to JSONArray(rules))
        fun trace(network: String) = Native.request("trace", doc("settings" to cfg.payload(p, doc()),
            "packet" to doc("app" to app, "ip" to ip, "port" to 443, "protocol" to "tcp", "network" to network)))

        val mobile = trace("mobile")
        assertEquals("direct", mobile.getJSONObject("decision").text("Route"))
        assertEquals("Split", mobile.ruleTraceFields().first().second)
        assertTrue(mobile.ruleTraceFields()[1].second.contains("Wi-Fi DNS"))

        val wifi = trace("wifi")
        assertEquals("Restricted", wifi.getJSONObject("decision").text("Rule"))
        assertEquals("Split → Wi-Fi DNS → Restricted", wifi.ruleTraceFields().first().second)
        assertTrue(wifi.ruleTraceFields()[1].second.contains("Restricted"))
        val details = doc("matches" to wifi.getJSONArray("matches"), "stoppedBy" to wifi.text("stoppedBy"),
            "stop" to wifi.text("stop"))
        val row = requireNotNull(doc("status" to "blocked", "details" to details).historyEntry())
        assertEquals(wifi.ruleTraceFields(), row.metadata().getJSONObject("details").ruleTraceFields())
    }

    @Test fun traceExplainsWhenAConnectionNeedsTheOpeningMessage() {
        val cfg = initial()
        val rules = listOf(
            newRule().change("name" to "Home", "ips" to "192.0.2.8", "ports" to "22",
                "route" to "default", "stop" to "match"),
            newRule().change("name" to "Sites", "domains" to "news.example"),
        )
        val profile = cfg.profiles.single().change("rules" to JSONArray(rules))
        val settings = cfg.payload(profile, doc())
        fun trace(port: Int, query: Boolean = false) = Native.request("trace", doc("settings" to settings,
            "packet" to doc("ip" to "192.0.2.8", "port" to port, "protocol" to "tcp", "query" to query)))
        assertFalse(trace(22).getBoolean("websiteCheck"))
        val web = trace(443)
        assertTrue(web.getBoolean("websiteCheck"))
        assertEquals("Sites", web.text("websiteRule"))
        assertFalse(trace(53, query = true).has("websiteCheck"))
    }

    @Test fun countryRulesUseTheSameOfflineLookupAsActivityAndIgnorePrivateAddresses() {
        val cfg = initial()
        val rule = newRule().change("name" to "Region", "countries" to "US,CA", "route" to "block")
        val p = cfg.profiles.single().withDefault("direct").change("rules" to JSONArray(listOf(rule)))
        fun trace(ip: String) = Native.request("trace", doc("settings" to cfg.payload(p, doc()),
            "packet" to doc("ip" to ip, "port" to 443, "protocol" to "tcp")))
        // Verified against the packaged files with mmdblookup. Different
        // addresses for one service need not have the same location.
        for ((ip, code) in mapOf("8.8.8.8" to "US", "2001:4860:4860::8888" to "CA")) {
            val result = trace(ip)
            assertEquals(code, Native.app.ipDatabases.value.country(ip))
            assertEquals(code, result.text("country"))
            assertEquals("Region", result.getJSONObject("decision").text("Rule"))
            assertEquals("block", result.getJSONObject("decision").text("Route"))
            assertEquals("Destination country" to countryLabel(code), result.ruleTraceFields().first())
        }
        for (ip in listOf("192.168.1.1", "100.64.0.1", "2001:db8::1", "fd00::a")) {
            val result = trace(ip)
            assertEquals(NON_PUBLIC, Native.app.ipDatabases.value.country(ip))
            assertEquals("", result.text("country"))
            assertEquals("direct", result.getJSONObject("decision").text("Route"))
        }
    }

    @Test fun importAndTraceWithTheNativeRouter() {
        fun key(seed: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })
        val input = """
            [Interface]
            PrivateKey = ${key(1)}
            Address = 10.0.0.2/32
            DNS = 10.0.0.1
            [Peer]
            PublicKey = ${key(2)}
            Endpoint = 192.0.2.1:51820
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()
        val info = Native.request("parse", doc("text" to input))
        assertEquals(listOf("10.0.0.1"), info.values("dns"))
        assertFalse(info.toString().contains(key(1)))
        val c = imported("CH · Zürich", input, info)
        val blank = initial()
        val prepared = blank.afterImport(blank.profiles.single(), listOf(c), true)
        assertEquals(c.id, prepared.profiles.single().internet)
        assertNull(prepared.planWarning(prepared.profiles.single()))
        val cfg = blank.replace("connections", c)
        val rule = newRule().change("name" to "Home 🌙", "description" to "Private note about my network",
            "apps" to "test.app", "ips" to "10.2.3.0/24", "route" to c.id)
        val p = cfg.profiles.single().change("rules" to JSONArray(listOf(rule)), "fallback" to "direct")
        val payload = doc("settings" to cfg.payload(p, doc("network" to "wifi")))
        Native.request("validate", payload)
        val sample = doc("ip" to "10.2.3.4", "app" to "test.app", "port" to 443)
        val trace = Native.request("trace", payload.change("packet" to sample))
        val decision = trace.getJSONObject("decision")
        assertEquals(rule.name, decision.text("Rule"))
        assertFalse(trace.toString().contains(rule.text("description")))
        assertEquals(c.id, decision.text("Route"))
        assertEquals("", decision.text("Fallback"))
        assertTrue(trace.values("available").isEmpty())
        assertThrows(InvalidSettings::class.java) { Native.request("parse", doc("text" to "PrivateKey = ${key(1)}")) }
    }
}
