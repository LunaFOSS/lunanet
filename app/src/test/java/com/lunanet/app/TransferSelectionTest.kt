package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class TransferSelectionTest {
    private val password = "synthetic backup password"
    private fun tail(name: String) = doc("id" to newId(), "name" to name, "kind" to "tail", "exit" to "test-exit")
    private fun vpn(name: String) = exampleServer().change("id" to newId(), "name" to name)

    @Test fun oneProfileTravelsWithItsDependenciesAndCannotReplaceTheWholeLibrary() {
        val active = tail("Active")
        val routed = tail("Rule target")
        val custom = tail("Saved plan")
        val updates = tail("List downloads")
        val required = listOf(active, routed, custom, updates)
        val other = tail("Unrelated")
        val cfg = initial().createAndSwitch("Travel", null)
            .change("connections" to JSONArray(required + other), "automatic" to true)
        val profile = cfg.profiles.first().toggleLink(active.id, true)
            .change("customPlan" to doc("dns" to custom.id), "trigger" to "mobile")
            .replace("rules", newRule().change("route" to routed.id, "ips" to "192.0.2.1"))
            .replace("lists", doc("id" to newId(), "via" to updates.id, "auto" to true))
        val catalog = TransferCatalog(cfg.withProfile(profile))
        val pick = setOf(profile.id)
        assertEquals(required.map { it.id }.toSet(), catalog.required(pick))
        val file = TransferCatalog.open(catalog.exportSettings(password, pick), password)
        assertEquals(profile.id, file.profiles.single().id)
        assertEquals(required.map { it.id }, file.links.map { it.id })
        assertFalse(file.complete(file.all))
        assertFalse(file.data.optBoolean("automatic"))
        val dest = initial()
        assertThrows(IllegalArgumentException::class.java) { dest.restoreSettings(file, file.all, replace = true) }

        val merged = dest.restoreSettings(file, pick, replace = false)
        assertSame(dest.profiles.single(), merged.profile(doc()))
        val copy = merged.profiles.last()
        assertNotEquals(profile.id, copy.id)
        assertFalse(copy.hasConditions())
        assertTrue(copy.activeIds.isEmpty())
        assertEquals(required.map { it.name }, merged.connections.map { it.name })
        assertTrue(merged.connections.all { it.text("exit").isEmpty() && it.id !in file.network })
        fun copiedId(original: Doc) = merged.connections.single { it.name == original.name }.id
        assertEquals(copiedId(custom), copy.getJSONObject("customPlan").text("dns"))
        assertEquals(copiedId(routed), copy.rows("rules").single().internet)
        val list = copy.rows("lists").single()
        assertEquals(copiedId(updates), list.text("via"))
        assertFalse(list.getBoolean("auto"))
    }

    @Test fun mergingKeepsTheCurrentPlanWhileReplacementRestoresTheSavedNetwork() {
        val server = vpn("Tunnel")
        val source = initial().createAndSwitch("Office", null).replace("connections", server)
            .change("automatic" to true, "theme" to "DARK", "readWifi" to true)
        val office = source.profiles.last().toggleLink(server.id, true).withDefault(server.id)
            .change("trigger" to "wifi")
        val catalog = TransferCatalog(source.withProfile(office))
        val local = vpn("Tunnel")
        val dest = initial().replace("connections", local).change("theme" to "LIGHT",
            "readWifi" to false, "importance" to true, "lock" to true, "blockScreenshots" to true)

        val merged = dest.restoreSettings(catalog, catalog.network, replace = false)
        assertFalse(merged.optBoolean("automatic"))
        assertSame(dest.profiles.single(), merged.profile(doc("network" to "wifi")))
        assertSame(local, merged.connection(local.id))
        val duplicate = merged.connections.last()
        assertEquals("Tunnel (2)", duplicate.name)
        assertNotEquals(server.id, duplicate.id)
        assertEquals(duplicate.id, merged.profiles.last().internet)
        assertEquals(listOf(duplicate.id), merged.profiles.last().activeIds)
        assertFalse(merged.profiles.last().hasConditions())

        val restored = dest.restoreSettings(catalog, catalog.network, replace = true)
        assertNull(restored.connection(local.id))
        assertEquals("Tunnel", restored.connections.single().name)
        assertEquals("Office", restored.profile(doc()).name)
        assertTrue(restored.getBoolean("automatic"))
        assertEquals("wifi", restored.profile(doc()).text("trigger"))
        assertEquals(restored.connections.single().id, restored.profile(doc()).internet)
        assertEquals("LIGHT", restored.text("theme"))
        assertFalse(restored.getBoolean("readWifi"))
        assertTrue(restored.getBoolean("importance"))
        assertTrue(restored.getBoolean("lock"))
        assertTrue(restored.getBoolean("blockScreenshots"))
    }

    @Test fun replacingTheSameSetupRequiresANewTailnetSignInAndListConsent() {
        val home = tail("Home")
        val cfg = initial().replace("connections", home)
        val profile = cfg.profiles.single().toggleLink(home.id, true)
            .change("route" to home.id, "dns" to home.id)
            .replace("rules", newRule().change("fallback" to home.id))
            .replace("lists", doc("id" to newId(), "auto" to true, "via" to home.id))
        val local = cfg.withProfile(profile)
        val catalog = TransferCatalog(local)

        val restored = local.restoreSettings(catalog, catalog.network, replace = true)
        val node = restored.connections.single()
        val after = restored.profiles.single()
        assertNotEquals(home.id, node.id)
        assertEquals("", node.text("exit"))
        assertTrue(after.activeIds.isEmpty())
        assertEquals(node.id, after.text("dns"))
        assertEquals(node.id, after.internet)
        assertEquals(node.id, after.rows("rules").single().text("fallback"))
        assertEquals(node.id, after.rows("lists").single().text("via"))
        assertFalse(after.rows("lists").single().getBoolean("auto"))
    }

    @Test fun mergingRemapsFolderRoutesInRulesDnsAndSavedPlansWithoutChangingLocalRoutes() {
        val local = vpn("Home").change("group" to "west")
        val dest = initial().createVpnFolder("west").createVpnFolder("West (2)")
            .replace("connections", local)
        val original = dest.profiles.single().toggleLink(local.id, true).withDefault("group:west")
        val saved = vpn("Work").change("group" to "West")
        val cfg = initial().createVpnFolder("West").createVpnFolder("Unused").createAndSwitch("Work", null)
            .replace("connections", saved)
        val profile = cfg.profiles.last().toggleLink(saved.id, true).withDefault("group:West")
            .change("dnsFallback" to "group:West", "lastVpn" to saved.id,
                "customPlan" to doc("route" to "group:West", "enabled" to JSONArray(listOf(saved.id))))
            .replace("rules", newRule().change("route" to saved.id, "fallback" to "group:West", "dns" to "group:West"))
        val merged = dest.withProfile(original).restoreSettings(TransferCatalog(cfg.withProfile(profile)),
            setOf(profile.id), replace = false)
        assertEquals("group:west", merged.profile(doc()).internet)
        assertEquals("west", merged.connection(local.id)?.vpnGroup)
        assertEquals(setOf("west", "West (2)", "West (3)"), merged.values("vpnFolders").toSet())
        val server = merged.connections.last()
        assertEquals("West (3)", server.vpnGroup)
        val expected = "group:${server.vpnGroup}"
        val copy = merged.profiles.last()
        assertEquals(expected, copy.internet)
        assertEquals(expected, copy.text("dnsFallback"))
        assertEquals(server.id, copy.text("lastVpn"))
        assertEquals(expected, copy.getJSONObject("customPlan").internet)
        assertEquals(listOf(server.id), copy.getJSONObject("customPlan").activeIds)
        val rule = copy.rows("rules").single()
        assertTrue(rule.getBoolean("enabled"))
        assertEquals(server.id, rule.internet)
        assertEquals(expected, rule.text("fallback"))
        assertEquals(expected, rule.text("dns"))
    }

    @Test fun copyingAPolicyWithARemovedTargetDoesNotReattachItToTheOriginalClient() {
        val server = vpn("Former")
        val dest = initial().replace("connections", server).createVpnFolder("Private")
        val profile = dest.profiles.single().toggleLink(server.id, true).withDefault(server.id)
            .replace("rules", newRule().change("fallback" to server.id, "dns" to "group:Private"))
        val file = TransferCatalog(dest.withProfile(profile).removeConnection(server).change("vpnFolders" to null))
        val merged = dest.restoreSettings(file, file.all, replace = false)
        val copy = merged.profiles.last()
        assertTrue(copy.activeIds.isEmpty())
        assertNull(merged.connection(copy.internet))
        assertEquals(copy.internet, copy.rows("rules").single().text("fallback"))
        assertEquals("group:Private (2)", copy.rows("rules").single().text("dns"))
        assertEquals(listOf("Private"), merged.values("vpnFolders"))
    }

    @Test fun appearanceOnlyOmitsNetworkSecretsAndRestoresColorsAndSizeIndependently() {
        val secret = "synthetic-key-material"
        val server = vpn("Private").change("config" to secret)
        val source = initial().replace("connections", server).change(
            "theme" to "CUSTOM", "themeBackground" to "#173849", "uiScale" to "1.35",
            "readWifi" to true, "importance" to true)
        val bytes = TransferCatalog(source).exportSettings(password, setOf(COLORS, SIZE))
        val file = TransferCatalog.open(bytes, password)
        assertTrue(file.network.isEmpty())
        assertFalse(file.data.toString().contains(secret))
        assertFalse(file.data.has("readWifi"))
        assertFalse(file.data.has("importance"))
        val dest = initial().change("theme" to "LIGHT", "uiScale" to "0.9", "readWifi" to false,
            "importance" to false, "lock" to true, "lockTimeoutSeconds" to 45, "blockScreenshots" to true)
        val colors = dest.restoreSettings(file, setOf(COLORS), replace = false)
        assertEquals("CUSTOM", colors.text("theme"))
        assertEquals("#173849", colors.text("themeBackground"))
        assertEquals("0.9", colors.text("uiScale"))
        assertFalse(colors.getBoolean("readWifi"))
        assertFalse(colors.getBoolean("importance"))
        assertTrue(colors.getBoolean("lock"))
        assertEquals(45, colors.getInt("lockTimeoutSeconds"))
        assertTrue(colors.getBoolean("blockScreenshots"))
        assertSame(dest.profiles.single(), colors.profiles.single())
        val size = dest.restoreSettings(file, setOf(SIZE), replace = false)
        assertEquals("1.35", size.text("uiScale"))
        assertEquals("LIGHT", size.text("theme"))
        assertFalse(size.has("themeBackground"))
    }
}
