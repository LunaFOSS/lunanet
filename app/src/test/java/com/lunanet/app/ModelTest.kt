package com.lunanet.app

import java.time.LocalTime
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelTest {
    @Test fun appliedPolicyTracksSharedNetworkEditsEvenWhenTheSelectedProfileIsUnchanged() {
        val cfg = initial()
        val profile = cfg.profiles.single()
        val policy = AppliedPolicy(cfg, profile)
        assertTrue(policy.matches(cfg.change("theme" to "DARK"), profile))
        assertFalse(policy.matches(cfg, profile.withDefault("direct")))
        val updated = cfg.replace("devices", doc("id" to newId()))
        assertFalse(policy.matches(updated, profile))
        assertFalse(policy.matches(cfg.replace("connections", exampleServer()), profile))
        assertFalse(policy.matches(cfg.change("retiredVirtual" to JSONArray(listOf("198.18.0.2"))), profile))
    }

    @Test fun profilesSwitchAcrossMidnightAndRestoreManualSelection() {
        val start = initial()
        val p = start.profiles.single()
        val copy = p.change("name" to "Work", "id" to newId(), "trigger" to "wifi", "wifi" to "Office", "hours" to "22:00-06:30")
        val cfg = Doc(start.withProfile(copy).change("automatic" to true).toString())
        val wifi = doc("network" to "wifi", "ssid" to "Office")
        assertEquals(copy.id, cfg.profile(wifi, LocalTime.of(22, 0)).id)
        assertEquals(copy.id, cfg.profile(wifi, LocalTime.MIDNIGHT).id)
        assertEquals(p.id, cfg.profile(wifi, LocalTime.of(6, 30)).id)
        assertEquals(p.id, cfg.profile(wifi.change("ssid" to ""), LocalTime.MIDNIGHT).id)
        assertEquals(p.id, cfg.change("automatic" to false).profile(wifi, LocalTime.MIDNIGHT).id)
    }

    @Test fun vpnLocationCodesAreDisplayedWithoutGuessingTheirMeaning() {
        val proton = imported("Proton-CA-42", "", doc())
        assertEquals("Proton VPN · CA", proton.infoLine())
        val mullvad = imported("nl-ams-wg-01", "", doc())
        assertEquals("Mullvad · NL · ams", mullvad.infoLine())
        assertEquals("Proton VPN · California · Oakland",
            proton.change("country" to "California", "city" to "Oakland").infoLine())
    }

    @Test fun pendingSwitchesRespectRefreshesAndRemovals() {
        val original = doc("id" to "ads", "enabled" to true, "text" to "old.example")
        val refreshed = original.change("text" to "new.example", "updated" to 123L)
        val latest = doc().replace("lists", refreshed)
        val disabled = latest.withPolicyEnabled("lists", original.id, false).rows("lists").single()
        assertEquals("new.example", disabled.text("text"))
        assertEquals(123L, disabled.optLong("updated"))
        assertFalse(disabled.optBoolean("enabled"))
        assertTrue(refreshed.optBoolean("enabled"))

        val rule = newRule()
        val removed = latest.replace("rules", rule).removeRule(rule.id)
        assertThrows(InvalidSettings::class.java) { removed.withPolicyEnabled("rules", rule.id, true) }
    }

    @Test fun simultaneousSelectionAndMetadataPreserveOtherRoutes() {
        val wg = imported("nl-ams-wg-01", "sensitive", doc("dns" to JSONArray(listOf("10.0.0.1"))))
        val settings = initial().replace("connections", wg)
        val p = settings.profiles.single()
        val enabled = p.toggleLink(wg.id, true).toggleLink("other", true).toggleLink(wg.id, true)
        val after = Doc(settings.withProfile(enabled.toggleLink("other", false)).toString())
        assertEquals(listOf(wg.id), after.profile(Doc()).activeIds)
        assertEquals(listOf(wg.id, "other"), enabled.activeIds)
        assertEquals("Mullvad", after.connections.single().text("provider"))
        assertEquals(listOf("10.0.0.1"), after.connections.single().values("dns"))
        assertFalse(after.routes().values.any { "sensitive" in it })
    }
}
