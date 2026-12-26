package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StateConditionsTest {
    @Test fun simulatedNetworkNeverInheritsHomeCostOrRoaming() {
        val device = doc("screenOn" to true, "locked" to true, "charging" to false, "battery" to 90)
        val home = doc("network" to "wifi", "ssid" to "Home", "metered" to false, "roaming" to false)
        val current = home.withTestState(device, home)
        assertFalse(current.getBoolean("metered"))
        assertTrue(current.getBoolean("locked"))
        val mobile = home.change("network" to "mobile", "ssid" to "")
        assertFalse(mobile.withTestState(device, home).has("roaming"))
        val other = home.change("ssid" to "Guest", "test_battery" to "0", "test_roaming" to "yes",
            "test_screenOn" to "unknown", "test_locked" to "no").withTestState(device, home)
        assertFalse(other.has("metered"))
        assertTrue(other.getBoolean("roaming"))
        assertFalse(other.has("screenOn"))
        assertEquals(0, other.getInt("battery"))
        assertFalse(other.getBoolean("locked"))
        assertTrue(other.stateDetails().contains("Battery" to "0%"))
        assertFalse(other.has("test_battery"))
    }

    @Test fun traceAndPreviewUseTheSameConditionalRule() = runBlocking {
        val cfg = initial()
        val profile = cfg.profiles.single().withDefault("direct")
        val original = cfg.withProfile(profile)
        val rule = newRule().change("name" to "Save battery", "batteryMax" to "20",
            "locked" to "yes", "screenOn" to "yes", "metered" to "yes", "charging" to "no")
        assertNull(rule.stateConditionProblem())
        assertNotNull(rule.change("batteryMin" to "21").stateConditionProblem())
        assertNotNull(rule.change("batteryMax" to "101").stateConditionProblem())
        val proposed = profile.change("rules" to JSONArray().put(rule))
        val event = HistoryEntry("first", 1_800_000_000_000L, app = "example.reader", ip = "192.0.2.1",
            protocol = "tcp", destPort = 443, network = "mobile", screenOn = true, status = "closed")
        val packet = doc("app" to event.app, "protocol" to event.protocol, "port" to event.destPort,
            "ip" to event.ip, "network" to event.network, "screenOn" to true)
        val plan = RulePreviewPlan(original, profile, original.withProfile(proposed), Native.app.ipDatabases.value)
        fun run(state: Doc) = Native.request("trace", doc("settings" to cfg.payload(proposed, doc()), "packet" to state))
            .getJSONObject("decision")
        val match = packet.change("locked" to true, "battery" to 20, "metered" to true, "charging" to false)
        val miss = match.change("locked" to false)
        val missing = match.change("battery" to null)
        assertEquals("block", run(match).text("Route"))
        assertEquals("direct", run(miss).text("Route"))
        assertEquals("Battery level unavailable", run(missing).text("Reason"))
        val rows = plan.previewRules(listOf(event.copy(details = match.toString()),
            event.copy(id = "miss", details = miss.toString()),
            event.copy(id = "missing", details = missing.toString()))).associateBy { it.event.id }
        assertTrue("blocked" in rows.getValue("first").changes)
        assertTrue(rows.getValue("miss").changes.isEmpty())
        assertTrue(rows.getValue("missing").unknown.orEmpty().contains("Battery"))
    }
}
