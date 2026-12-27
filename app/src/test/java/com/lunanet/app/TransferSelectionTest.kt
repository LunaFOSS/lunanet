package com.lunanet.app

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
internal class TransferSelectionTest {
    private val password = "synthetic backup password"
    private fun tail(name: String) = doc("id" to newId(), "name" to name, "kind" to "tail", "exit" to "test-exit")
    private fun vpn(name: String) = exampleServer().change("id" to newId(), "name" to name)
    private fun device(route: String, name: String, alias: String) = doc(
        "id" to newId(), "name" to name, "ip" to "192.168.1.42", "virtual" to alias,
        "route" to route, "hostname" to "${name.lowercase()}.home",
    )

    @Test fun rulesCarryTheirDeviceAndItsOwnTailnetAndRemapServiceFilters() {
        val network = tail("Media")
        val work = tail("Work")
        val web = doc("id" to newId(), "name" to "HTTPS", "port" to 443, "protocol" to "tcp")
        val nas = device(network.id, "Storage", "198.18.0.1").replace("services", web)
        val pc = device(work.id, "Other", "198.18.0.2")
        val cfg = initial().replace("connections", network).replace("connections", work)
            .saveDevice(nas).saveDevice(pc).change("retiredVirtual" to JSONArray(listOf("198.18.0.3")))
        val source = cfg.profiles.single().replace("rules", newRule().change("domains" to "=Storage.Home.", "route" to "block"))
        val service = deviceServiceKey(nas.id, web.id)
        val view = SavedActivityView(newId(), "Storage activity", HistorySource.EVENTS, HistoryQuery(
            exact = mapOf(HistoryField.DEVICE to nas.id, HistoryField.DEVICE_SERVICE to service)))
        val catalog = TransferCatalog(cfg.withProfile(source).replace("activityViews", view.encode()))
        val pick = setOf(source.id, view.id)
        assertEquals(setOf(nas.id, network.id), catalog.required(pick))
        assertFalse(catalog.selected(setOf(COLORS)).has("retiredVirtual"))
        val file = TransferCatalog.open(catalog.exportSettings(password, pick), password)
        assertEquals(nas.id, file.devices.single().id)
        assertEquals(network.id, file.links.single().id)
        val local = initial().replace("connections", network)
            .change("retiredVirtual" to JSONArray(listOf("198.18.0.4")))
        val merged = local.restoreSettings(file, pick, replace = false)
        val saved = merged.rows("devices").single()
        assertNotEquals(nas.id, saved.id)
        assertNotEquals(network.id, saved.text("route"))
        assertEquals(merged.connections.last().id, saved.text("route"))
        assertEquals(listOf("198.18.0.4", "198.18.0.3"), merged.values("retiredVirtual"))
        val filters = merged.activityViews().single().query.exact
        assertEquals(saved.id, filters[HistoryField.DEVICE])
        assertEquals(deviceServiceKey(saved.id, web.id), filters[HistoryField.DEVICE_SERVICE])
        val replaced = local.restoreSettings(catalog, catalog.all, replace = true)
        assertEquals(2, replaced.rows("devices").size)
        for (target in replaced.rows("devices")) {
            val route = requireNotNull(replaced.connection(target.text("route")))
            assertEquals(if (target.name == "Storage") "Media" else "Work", route.name)
            assertTrue(route.id != network.id && route.id != work.id)
        }
    }

    @Test fun deviceExportPreservesPathOrderWifiAndTheSelectedActivityPath() {
        val first = tail("Media")
        val other = tail("Backups")
        val nas = device("lan", "Storage", "198.18.0.1").withDeviceWifiNames(listOf("Home", "Office")).change("paths" to JSONArray(listOf(
            doc("route" to first.id, "ip" to "100.100.0.1"),
            doc("route" to other.id, "ip" to "100.100.0.2"),
        )))
        val path = devicePathKey(nas.id, other.id, "100.100.0.2")
        val view = SavedActivityView(newId(), "Backup traffic", HistorySource.EVENTS, HistoryQuery(
            exact = mapOf(HistoryField.DEVICE_PATH to path)))
        val setup = initial().replace("connections", other).replace("connections", first)
            .replace("connections", tail("Unrelated")).saveDevice(nas).replace("activityViews", view.encode())
        val catalog = TransferCatalog(setup)
        val pick = setOf(nas.id, view.id)
        assertEquals(setOf(first.id, other.id), catalog.required(pick))
        val file = TransferCatalog.open(catalog.exportSettings(password, pick), password)
        val restored = initial().restoreSettings(file, pick, replace = false)
        val copy = restored.rows("devices").single()
        val paths = copy.devicePaths()
        assertEquals(listOf("Home", "Office"), paths.first().deviceWifiNames())
        assertEquals(listOf("lan", "Media", "Backups"), paths.map { restored.connection(it.text("route"))?.name ?: it.text("route") })
        assertEquals(devicePathKey(copy.id, paths.last().text("route"), "100.100.0.2"),
            restored.activityViews().single().query.exact[HistoryField.DEVICE_PATH])
        assertTrue(restored.connections.none { it.id == first.id || it.id == other.id })

        val original = nas.devicePaths()
        for (changed in listOf(nas.change("wifi" to "home"), nas.change("otherWifi" to null),
            nas.change("wifi" to null, "otherWifi" to null, "anyWifi" to true), nas.withDevicePaths(original.reversed()),
            nas.withDevicePaths(original.dropLast(1)))) {
            assertThrows(InvalidSettings::class.java) { setup.saveDevice(changed).restoreSettings(file, pick, false) }
        }
        val forged = nas.change("paths" to JSONArray(listOf(original.last().change("Route" to first.id))))
        assertThrows(IllegalArgumentException::class.java) { setup.replace("devices", forged).checkStructure() }
        for (bad in listOf(nas.change("otherWifi" to JSONArray(listOf(123))), nas.change("otherWifi" to "Studio"),
            nas.change("anyWifi" to "false"), nas.change("anyWifi" to true))) {
            assertThrows(IllegalArgumentException::class.java) { setup.replace("devices", bad).checkStructure() }
        }
    }

    @Test fun missingAlternateNetworkDoesNotReuseAnExistingClientOnImport() {
        val home = tail("Home")
        val device = device("lan", "Storage", "198.18.0.1").change("wifi" to "Home", "paths" to JSONArray(listOf(
            doc("route" to home.id, "ip" to "100.100.0.1"))))
        val phone = initial().replace("connections", home)
        val file = TransferCatalog(phone.saveDevice(device).removeConnection(home))
        val restored = phone.restoreSettings(file, setOf(device.id), replace = false)
        val alternate = restored.rows("devices").single().devicePaths().last()
        assertNull(restored.connection(alternate.text("route")))
        assertSame(home, restored.connection(home.id))
    }

    @Test fun virtualAddressesCannotSilentlySwitchDevicesOnImport() {
        val local = device("lan", "NAS", "fd91:7573:2::9").change("ip" to "fd00::10")
        val phone = initial().saveDevice(local)
        val alias = "fd91:7573:2:0:0:0:0:9"
        val remote = local.change("id" to newId(), "name" to "Media", "ip" to "fd00::42", "virtual" to alias)
        val protected = initial().saveDevice(remote)
        val rule = newRule().change("ips" to alias, "route" to "lan")
        val withRule = protected.withProfile(protected.profiles.single().replace("rules", rule))
        val file = TransferCatalog(withRule)
        assertEquals(setOf(remote.id), file.required(setOf(withRule.profiles.single().id)))
        for (replace in listOf(false, true)) {
            assertThrows(InvalidSettings::class.java) { phone.restoreSettings(file, file.all, replace) }
            assertThrows(InvalidSettings::class.java) { phone.removeDevice(local.id).restoreSettings(file, file.all, replace) }
            val orphaned = TransferCatalog(withRule.change("devices" to null))
            assertThrows(InvalidSettings::class.java) { phone.restoreSettings(orphaned, orphaned.all, replace) }
        }
        val duplicate = TransferCatalog(phone)
        val restored = phone.restoreSettings(duplicate, setOf(local.id), false)
        assertSame(phone.rows("devices").single(), restored.rows("devices").single())
    }

    @Test fun replacementAndSnapshotRestoreKeepExistingDevicesPinnedToTheOriginalVpn() {
        val client = vpn("Office").change("config" to "original")
        val device = device("lan", "NAS", "198.18.0.4").change("wifi" to "Home", "paths" to JSONArray(listOf(
            doc("route" to client.id, "ip" to "10.10.0.1"))))
        val original = initial().replace("connections", client).saveDevice(device)
        val replacement = initial().replace("connections", client.change("config" to "changed"))
        val file = TransferCatalog(replacement)
        val suggested = planRestore(original, replacement.snapshotNetwork(), RestoreTarget(RestoreKind.NETWORK))
        assertTrue(suggested.blockers.isEmpty())
        for (next in listOf(original.restoreSettings(file, file.all, replace = true), suggested.proposed)) {
            assertNotEquals(client.id, next.connections.single().id)
            assertEquals(listOf("lan", client.id), next.rows("devices").single().devicePaths().map { it.text("route") })
            assertNull(next.connection(client.id))
        }
    }

    @Test fun importingOurOwnTailnetKeepsTheOriginalDeviceAndNeverTrustsANewSignIn() {
        val home = tail("Home")
        val phone = initial().replace("connections", home).saveDevice(device(home.id, "NAS", "198.18.0.1"))
        val original = phone.rows("devices").single()
        val file = TransferCatalog.open(TransferCatalog(phone).exportSettings(password), password)
        assertEquals(setOf(original.id), TransferReview(file, phone, importing = true).keptDevices)
        val merged = phone.restoreSettings(file, file.all, replace = false)
        assertSame(original, merged.rows("devices").single())
        assertSame(home, merged.connection(original.text("route")))
        val restored = phone.restoreSettings(file, file.all, replace = true)
        assertSame(original, restored.rows("devices").single())
        assertNull(restored.connection(original.text("route")))
        assertNotEquals(home.id, restored.connections.single().id)
        val service = doc("id" to newId(), "name" to "Web", "port" to 443, "protocol" to "tcp")
        for (changed in listOf(original.change("id" to newId()), original.change("route" to "lan"),
            original.change("virtual" to "198.18.0.2"), original.replace("services", service))) {
            val other = phone.change("devices" to JSONArray(listOf(changed)))
            assertThrows(InvalidSettings::class.java) { other.restoreSettings(file, file.all, replace = false) }
        }
    }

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
