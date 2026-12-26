package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RuleListValidationTest {
    @Test fun everyFormatShownInHelpIsAcceptedByTheRouter() = runBlocking {
        for (kind in RuleList.entries) {
            val values = kind.examples.map { it.first }
            assertTrue(values.isNotEmpty())
            assertEquals(values, ruleItems(values.joinToString(",\n")))
            assertNull(kind.title, validateRuleList(kind.field, values))
        }
        assertNotNull(validateRuleList("ips", listOf("192.168.*.*")))
    }

    @Test fun subnetAndKeywordExamplesMatchTheirIntendedDestinations() {
        val rules = listOf("192.168.0.0/16", "local", "public").map {
            newRule().change("name" to it, "ips" to it, "route" to "direct")
        }
        val profile = doc("route" to "block", "rules" to org.json.JSONArray(rules))
        fun matched(ip: String) = Native.request("trace", doc("settings" to doc("profile" to profile),
            "packet" to doc("ip" to ip, "port" to 443, "protocol" to "tcp"))).getJSONObject("decision").text("Rule")
        assertEquals("192.168.0.0/16", matched("192.168.0.0"))
        assertEquals("192.168.0.0/16", matched("192.168.255.255"))
        assertEquals("local", matched("10.1.2.3"))
        assertEquals("local", matched("fe80::1"))
        assertEquals("public", matched("192.169.1.1"))
        assertEquals("", matched("100.64.0.1"))
    }

    @Test fun identifiesTheFirstInvalidEntryInALargePaste() = runBlocking {
        val values = MutableList(3001) { "site$it.example.org" }
        values[2154] = "bad..example.org"
        values[2155] = "another..example.org"
        val error = requireNotNull(validateRuleList("domains", values))
        assertTrue(error.contains("item 2155"))
        assertTrue(error.contains("bad..example.org"))
        assertFalse(error.contains("another..example.org"))
    }

    @Test fun catchesErrorsAtBothEndsAndInSingleEntries() = runBlocking {
        val address = requireNotNull(validateRuleList("ips", listOf("192.0.2.0/33", "local")))
        assertTrue(address.contains("192.0.2.0/33"))
        assertTrue(address.contains("subnet"))
        assertNull(validateRuleList("ports", emptyList()))
        assertNull(validateRuleList("ports", listOf("1", "65535")))
        val port = requireNotNull(validateRuleList("ports", listOf("80", "443", "9000-8000")))
        assertTrue(port.contains("9000-8000"))
        assertTrue(port.contains("range"))
        assertTrue(requireNotNull(validateRuleList("ports", listOf("65536"))).contains("65536"))
    }
}
