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
internal class AutomationSessionTest {
    private val session = AutomationSession()
    private val tail = doc("id" to newId(), "kind" to "tail", "name" to "Lab")
    private val vpn = doc("id" to newId(), "kind" to "wg", "name" to "Travel",
        "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")))
    private val setup = initial().change("automatic" to true).replace("connections", tail)
    private val base = setup.profiles.single()
    private val home = doc("id" to newId(), "name" to "Home", "ssids" to JSONArray(listOf("Loft"))).normalizedNetwork()
    private val wifi = doc("network" to "wifi", "ssid" to "Loft")
    private val mobile = doc("network" to "mobile")
    private val open = wifi.change("foreground" to JSONArray(listOf("example.video")))
    private val closed = wifi.change("backgroundApps" to JSONArray(listOf("example.video")))

    private fun action(kind: String, target: Doc? = null) = doc("id" to newId(), "enabled" to true,
        "name" to "Test $kind", "action" to kind, "target" to target?.id, "trigger" to "wifi")

    private fun Doc.actions(vararg items: Doc) = change(AUTOMATIONS to JSONArray(items.toList()))

    @Test fun temporaryVpnActionsNeverOverwriteTheSavedIdlePreference() {
        val saved = base.toggleLink(vpn.id, true).withIdleMinutes(vpn.id, 12)
        val cfg = setup.replace("connections", vpn).withProfile(saved)
        for (kind in listOf("connect", "default", "disconnect")) {
            val automated = cfg.actions(action(kind, vpn))
            val session = AutomationSession()
            val active = session.evaluate(automated, wifi, 0)
            assertSame(saved, active.base)
            assertEquals(kind != "disconnect", vpn.id in active.effective.activeIds)
            assertEquals(0, active.effective.onDemandMinutes(vpn.id))
            assertEquals(12, session.evaluate(automated, mobile, 1000).effective.onDemandMinutes(vpn.id))
        }
    }

    @Test fun delayedStartRequiresAnObservedMatchAndClosingDelayIsCancellable() {
        val item = action("connect", tail).change("foreground" to "example.video", "delay" to 5, "hold" to 300)
        val cfg = setup.actions(item)
        fun sample(seconds: Long, env: Doc) = session.evaluate(cfg, env, seconds * 1000).effective
        assertSame(base, sample(0, open))
        assertSame(base, sample(5, closed))
        assertSame(base, sample(10, open))
        val withTail = sample(15, open)
        assertEquals(listOf(tail.id), withTail.activeIds)
        assertSame(withTail, sample(20, closed))
        assertSame(withTail, sample(310, open))
        assertSame(withTail, sample(312, closed))
        assertSame(withTail, sample(611, closed))
        assertSame(base, sample(612, closed))
        sample(620, open)
        assertEquals(withTail.activeIds.single(), sample(625, open).activeIds.single())
        assertSame(base, sample(626, wifi)) // Usage access lost.
        assertSame(base, sample(627, open))
    }

    @Test fun winningProfileIsResolvedBeforeRuleAndLinkActionsAndAllChangesAreTemporary() {
        val rule = newRule().change("name" to "Video", "enabled" to false, "route" to "block", "domains" to "video.example")
        val work = base.copyProfile("Work").replace("rules", rule).change("noDirect" to true)
        val toggle = action("enable", rule).change("profileId" to work.id)
        val select = action("profile", work)
        val lower = action("profile", base)
        val stop = action("disconnect", vpn)
        val block = doc("id" to newId(), "requirement" to "block")
        val cfg = setup.withProfile(work).replace("connections", vpn).replace("protections", block)
            .actions(toggle, select, lower, action("default", vpn), stop, action("connect", tail), action("mute"))
        val now = session.evaluate(cfg, wifi, 0)
        assertSame(work, now.base)
        assertTrue(now.muted)
        assertEquals(vpn.id, now.effective.internet)
        assertEquals(setOf(vpn.id, tail.id), now.effective.activeIds.toSet())
        assertTrue(now.effective.rows("rules").single().getBoolean("enabled"))
        assertTrue(now.effective.getBoolean("noDirect"))
        assertSame(block, cfg.payload(now.effective, wifi).getJSONObject("profile").rows("protections").single())
        assertFalse(rule.getBoolean("enabled"))
        assertFalse(now.decisions.getValue(lower.id).applied)
        assertTrue(now.decisions.getValue(stop.id).reason.contains("Higher priority"))
        assertSame(now.effective, session.evaluate(cfg, wifi, 1000).effective)
        val paused = session.evaluate(cfg.switchProfile(base.id), wifi, 2000)
        assertSame(base, paused.effective)
        assertFalse(paused.muted)
        assertSame(base, session.evaluate(cfg, mobile, 3000).effective)
        assertEquals(vpn.id, cfg.startProfile(wifi).internet)
    }

    @Test fun durationStartsOnWinningAndDoesNotRenewOnNetworkRename() {
        val work = base.copyProfile("Work")
        val scoped = action("connect", tail).change("duration" to 5, "profileId" to work.id, "trustedNetwork" to home.id)
        val cfg = setup.withProfile(work).replace(TRUSTED, home).actions(
            action("profile", work).change("charging" to "yes"),
            action("disconnect", tail).change("locked" to "yes"), scoped)
        val match = wifi.withRecognition(cfg)
        val charging = match.change("charging" to true)
        assertSame(base, session.evaluate(cfg, match, 0).effective)
        assertSame(work, session.evaluate(cfg, charging.change("locked" to true), 8000).effective)
        assertEquals(listOf(tail.id), session.evaluate(cfg, charging, 16000).effective.activeIds)
        assertSame(work, session.evaluate(cfg, charging, 21000).effective)
        val renamed = cfg.replace(TRUSTED, home.change("name" to "Apartment"))
        assertSame(work, session.evaluate(renamed, charging, 22000).effective)
        session.evaluate(renamed, mobile.withRecognition(renamed), 23000)
        assertEquals(listOf(tail.id), session.evaluate(renamed, charging, 24000).effective.activeIds)
    }

    @Test fun unrecognizedWifiIncludesRedactionButLeavingHomeRequiresEvidence() {
        val away = action("connect", tail).change("trigger" to "", "trustedNetwork" to home.id, "exceptTrustedNetwork" to true)
        val safe = action("mute").change("trigger" to "unknownWifi")
        val cfg = setup.replace(TRUSTED, home).actions(away, safe)
        fun run(env: Doc) = session.evaluate(cfg, env.withRecognition(cfg), 0)
        val unknown = run(doc("network" to "wifi"))
        assertTrue(unknown.muted)
        assertSame(base, unknown.effective)
        assertTrue(unknown.decisions.getValue(away.id).reason.contains("verify"))
        assertFalse(run(wifi).muted)
        assertEquals(listOf(tail.id), run(mobile).effective.activeIds)
        assertFalse(run(mobile).muted)
        assertSame(base, run(doc()).effective)
    }

    @Test fun scheduleUsesWallTimeWhileHistoryOnlyRecordsDecisionChanges() {
        val item = action("mute").change("hours" to "23:00-04:00", "delay" to 10, "screenOn" to "no")
        val cfg = setup.actions(item)
        val monitor = AutomationMonitor()
        fun step(second: Long, hour: Int, env: Doc = wifi.change("screenOn" to false)) {
            monitor.publish(session.evaluate(cfg, env, second * 1000, LocalTime.of(hour, 0)))
        }
        step(0, 23, wifi)
        step(1, 23)
        step(5, 0)
        step(11, 0)
        step(15, 4)
        val history = monitor.history.value.map { it.decision }.filter { it.label == item.name }
        assertEquals(4, history.size)
        assertEquals(listOf(false, true, false, false), history.map { it.applied })
        assertTrue(history[1].conditions.contains("23:00-04:00"))
        monitor.reset()
        assertTrue(monitor.history.value.isEmpty())
        assertNull(monitor.result.value)
    }

    @Test fun fullSetupRemapsTailAndKeepsImplicitTrustWhileCopiesLeaveAutomationAlone() {
        val cfg = setup.replace(TRUSTED, home).actions(action("connect", tail).change("trigger" to "unknownWifi"))
        val export = TransferCatalog(cfg)
        val selection = setOf(tail.id, base.id)
        assertTrue(home.id in export.required(selection))
        val password = "test automation backup"
        val backup = TransferCatalog.open(export.exportSettings(password, selection), password)
        val restored = initial().restoreSettings(backup, backup.all, replace = true)
        val newId = restored.connections.single().id
        assertNotEquals(tail.id, newId)
        assertEquals(newId, restored.rows(AUTOMATIONS).single().targetId)
        assertTrue(restored.startProfile(wifi.withRecognition(restored)).activeIds.isEmpty())
        assertEquals(listOf(newId), restored.startProfile(wifi.change("ssid" to "Train").withRecognition(restored)).activeIds)
        assertFalse(initial().restoreSettings(backup, backup.all, replace = false).has(AUTOMATIONS))
        val plan = planRestore(initial(), cfg, RestoreTarget(RestoreKind.NETWORK))
        assertTrue(plan.blockers.toString(), plan.blockers.isEmpty())
        assertEquals(plan.proposed.connections.single().id, plan.proposed.rows(AUTOMATIONS).single().targetId)
    }

    @Test fun partialRestoreWarnsBeforeApplyingARuleToDifferentChecks() {
        val old = setup.replace(TRUSTED, home).withProfile(base.replace("rules",
            newRule().change("trustedNetwork" to home.id, "domains" to "video.example", "name" to "Only home")))
        val edited = home.change("name" to "Apartment", "ssids" to JSONArray(listOf("Annex"))).normalizedNetwork()
        val current = setup.replace(TRUSTED, edited)
        val rule = old.profiles.single().rows("rules").single()
        val target = RestoreTarget(RestoreKind.RULE, base.id, rule.id)
        val plan = planRestore(current, old, target)
        assertTrue(plan.blockers.toString(), plan.blockers.isEmpty())
        assertTrue(plan.warnings.any { "Apartment" in it })
        assertSame(edited, plan.proposed.rows(TRUSTED).single())
        assertFalse(planRestore(setup, old, target).blockers.isEmpty())
    }

    @Test fun savingProfileConditionsPreservesConcurrentRuleEdits() {
        val edited = base.change("name" to "Updated", "trustedNetwork" to home.id)
        val rule = newRule()
        val cfg = setup.replace(TRUSTED, home).withProfile(base.replace("rules", rule))
        assertSame(rule, cfg.saveProfileDetails(base, edited).profiles.single().rows("rules").single())
        assertThrows(InvalidSettings::class.java) {
            cfg.withProfile(base.change("trigger" to "mobile")).saveProfileDetails(base, edited)
        }
    }
}
