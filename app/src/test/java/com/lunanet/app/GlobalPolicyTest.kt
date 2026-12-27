package com.lunanet.app

import java.time.ZoneOffset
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
internal class GlobalPolicyTest {
    private val browser = "example.browser"
    private val guard = doc("id" to newId(), "name" to "Private browsing", "enabled" to true,
        "requirement" to "vpn", "apps" to browser)
    private val event = HistoryEntry("sample", 1_800_000_000_000L, app = browser, ip = "192.0.2.7",
        destPort = 443, protocol = "tcp", network = "wifi", status = "closed")

    @Test fun switchingProfilesAndRestoringSnapshotsCannotRemoveAProtection() = runBlocking {
        val original = initial().createAndSwitch("Travel", null)
        val saved = original.profiles.fold(original) { cfg, p -> cfg.withProfile(p.withDefault("direct")) }
        val protected = saved.replace("protections", guard)
        val plan = planRestore(protected, saved.snapshotNetwork(), RestoreTarget(RestoreKind.NETWORK))
        assertTrue(plan.blockers.isEmpty())
        for (p in saved.profiles) {
            val cfg = plan.proposed.switchProfile(p.id)
            val profile = cfg.profile(doc())
            val settings = cfg.payload(profile, doc())
            for (isDns in listOf(false, true)) {
                val packet = doc("app" to browser, "query" to isDns, "ip" to event.ip, "domain" to "test.example")
                val result = Native.request("trace", doc("settings" to settings, "packet" to packet))
                assertEquals("block", result.getJSONObject("decision").text("Route"))
                assertEquals(guard.name, result.getJSONObject("decision").text("Protection"))
            }
            assertFalse(profile.has("protections"))
            val preview = RulePreviewPlan(saved, p, cfg, Native.app.ipDatabases.value)
            val result = preview.previewRuleDetails(event)
            assertEquals("direct", result.getJSONObject("current").text("route"))
            assertEquals("block", result.getJSONObject("proposed").text("route"))
            assertEquals(guard.name, result.getJSONObject("proposed").text("protection"))
        }
    }

    @Test fun encryptedImportKeepsLocalProtectionsAndPinsNewOnesToFreshIdentities() {
        val client = doc("id" to newId(), "kind" to "tail", "name" to "Home")
        val source = initial().replace("connections", client)
            .replace("protections", guard.change("requirement" to client.id))
        val destination = initial().replace("protections", guard.change("id" to newId()))
        val password = "synthetic backup password"
        val catalog = TransferCatalog(source)
        assertEquals(setOf(client.id), catalog.required(setOf(guard.id)))
        val file = TransferCatalog.open(catalog.exportSettings(password), password)
        for (replace in listOf(false, true)) {
            val cfg = destination.restoreSettings(file, file.all, replace)
            val imported = cfg.connections.single()
            val protections = cfg.rows("protections")
            assertEquals(2, protections.size)
            assertSame(destination.rows("protections").single(), protections.first())
            assertNotEquals(client.id, imported.id)
            assertEquals(imported.id, protections.last().text("requirement"))
            assertNotEquals(guard.name, protections.last().name)
            assertEquals(imported.id, cfg.removeConnection(imported).rows("protections").last().text("requirement"))
        }
    }

    @Test fun replacingTheVpnUnderTheSameIdCannotTransferTrust() {
        val vpn = exampleServer().change("id" to newId(), "config" to "chosen")
        val local = initial().replace("connections", vpn)
            .replace("protections", guard.change("requirement" to vpn.id))
        val changed = local.replace("connections", vpn.change("config" to "different"))
            .withProfile(local.profiles.single().toggleLink(vpn.id, true).withDefault(vpn.id))
        val catalog = TransferCatalog(changed)
        val snapshot = planRestore(local, changed.snapshotNetwork(), RestoreTarget(RestoreKind.NETWORK))
        assertTrue(snapshot.blockers.isEmpty())
        for (cfg in listOf(snapshot.proposed, local.restoreSettings(catalog, catalog.network, replace = true))) {
            val id = cfg.connections.single().id
            assertNotEquals(vpn.id, id)
            assertEquals(id, cfg.profiles.single().internet)
            assertEquals(listOf(id), cfg.profiles.single().activeIds)
            assertEquals(vpn.id, cfg.rows("protections").single().text("requirement"))
        }
    }

    @Test fun activityShowsWhichProtectionBlockedOrRestrictedTheBackup() {
        val info = doc("protection" to guard.name, "restriction" to "vpn")
        val blocked = event.copy(status = "blocked", rule = "Split tunnel", reason = "Global protection",
            details = info.toString())
        val message = blocked.outcomeExplanation(blocked.detailFields())
        assertTrue(message.contains(guard.name) && message.contains("VPN"))
        val backup = event.copy(id = "backup", details = doc("protectedBackup" to guard.name).toString())
        val rows = listOf(blocked, backup, event.copy(id = "other"))
        val matches = groupSelector(HistoryField.PROTECTION, guard.name).run(rows, event.time + 1, ZoneOffset.UTC)
        assertEquals(2, requireNotNull(matches).total.count)
    }
}
