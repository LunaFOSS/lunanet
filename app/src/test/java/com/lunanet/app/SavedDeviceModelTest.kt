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
internal class SavedDeviceModelTest {
    private val media = doc("id" to newId(), "name" to "Media", "protocol" to "tcp", "port" to 8096)
    private val device = doc("id" to newId(), "name" to "Storage", "ip" to "192.168.1.42",
        "hostname" to "NAS.Home.", "virtual" to "198.18.0.1", "route" to "lan", "services" to JSONArray(listOf(media)))
    private val home = doc("network" to "wifi", "ssid" to "Home", "lanRoutes" to JSONArray(listOf("192.168.1.0/24")))
    private val tail = doc("id" to newId(), "kind" to "tail", "name" to "Remote")
    private val remote = doc("route" to tail.id, "ip" to "100.64.0.2")
    private val local = doc("route" to "lan", "ip" to device.text("ip"), "wifi" to "Home")

    @Test fun savedDeviceUsesTheCurrentTrustedNetworkAndAnAppSpecificRuleCanStillBlockIt() {
        val evidence = doc("gateways" to JSONArray(listOf("192.168.1.1")))
        val trusted = networkDraft(home.change("wifiEvidence" to evidence)).normalizedNetwork()
        val path = local.change("wifi" to null, "trustedNetwork" to trusted.id)
        val both = device.withDevicePaths(listOf(path, remote))
        val cfg = initial().replace(TRUSTED, trusted).replace("connections", tail).saveDevice(both)
        val block = newRule().change("name" to "Block media", "route" to "block", "apps" to "example.player")
            .targetDevice(both, media)
        val profile = cfg.profiles.single().withDefault("direct").replace("rules", block)
        fun preview(gateway: String?, app: String = "example.files"): Doc {
            val readings = gateway?.let { doc("gateways" to JSONArray(listOf(it))) }
            val env = home.change("wifiEvidence" to readings).withRecognition(cfg)
            val packet = env.change("app" to app, "ip" to both.text("virtual"), "port" to 8096, "protocol" to "tcp")
            return Native.request("trace", doc("settings" to cfg.payload(profile, env), "packet" to packet))
        }
        val allowed = preview("192.168.1.1")
        assertEquals("Local network", allowed.devicePreviewTitle(cfg))
        assertTrue(allowed.rows("devicePaths").first().optBoolean("selected"))
        val blocked = preview("192.168.1.1", "example.player")
        assertEquals("Blocked", blocked.devicePreviewTitle(cfg))
        assertEquals("Block media", blocked.rows("devicePaths").first().text("rule"))
        val changed = preview("192.168.1.254")
        assertEquals("Outside trusted network", changed.rows("devicePaths").first().text("issue"))
        val hidden = preview(null)
        assertEquals("Trusted network unavailable", hidden.rows("devicePaths").first().text("issue"))
        assertEquals("Blocked", hidden.devicePreviewTitle(cfg))
    }

    @Test fun trustedDevicePathsKeepTheirRestrictionOnReorderAndTransfer() {
        val trusted = networkDraft(home).normalizedNetwork()
        val path = device.change("trustedNetwork" to trusted.id)
        val cfg = initial().replace(TRUSTED, trusted).saveDevice(path)
        val moved = path.withDevicePaths(listOf(remote, path))
        assertFalse(moved.has("trustedNetwork"))
        assertEquals(trusted.id, moved.rows("paths").single().text("trustedNetwork"))
        assertFalse(path.sameSavedDevice(device))
        assertNotNull(initial().deviceProblem(path))
        for (invalid in listOf(path.change("anyWifi" to true), path.change("wifi" to "Home"),
            path.change("trustedNetwork" to ""), path.change("route" to tail.id))) {
            assertNotNull(cfg.deviceProblem(invalid))
            assertThrows(IllegalArgumentException::class.java) { invalid.checkDeviceFields() }
        }
        val file = TransferCatalog(cfg)
        val selected = setOf(device.id)
        val restored = initial().restoreSettings(file, selected, replace = false)
        assertEquals(trusted.id, restored.rows("devices").single().text("trustedNetwork"))
        assertEquals(trusted.text("fingerprint"), restored.rows(TRUSTED).single().text("fingerprint"))
        val other = trusted.change("ssids" to JSONArray(listOf("Other"))).normalizedNetwork()
        assertThrows(InvalidSettings::class.java) {
            initial().replace(TRUSTED, other).restoreSettings(file, selected, replace = false)
        }
    }

    @Test fun addingReorderingAndRemovingPathsKeepTheSameVirtualEndpointAndServices() {
        val base = initial().replace("connections", tail).saveDevice(device)
        val both = base.saveDevice(device.withDevicePaths(listOf(local, remote)))
        val ordered = both.rows("devices").single()
        val reversed = both.saveDevice(ordered.withDevicePaths(ordered.devicePaths().reversed()))
        val first = reversed.rows("devices").single()
        assertEquals(listOf(tail.id, "lan"), first.devicePaths().map { it.text("route") })
        assertFalse(first.has("wifi"))
        assertEquals("Home", first.rows("paths").single().text("wifi"))
        val peer = doc("IPs" to JSONArray(listOf("100.64.0.2")))
        assertSame(ordered, both.savedPeer(tail.id, peer))
        assertNull(both.savedPeer("other", peer))
        val rule = first.deviceRule(media)
        assertEquals("default", rule.text("route"))
        assertEquals("198.18.0.1", rule.text("ips"))
        assertEquals("8096", rule.text("ports"))
        val single = reversed.saveDevice(first.withDevicePaths(listOf(remote)))
        val after = single.rows("devices").single()
        assertFalse(after.has("paths"))
        assertEquals(device.id, after.id)
        assertEquals("198.18.0.1", after.text("virtual"))
        assertEquals(media.id, after.rows("services").single().id)
        assertTrue(single.values("retiredVirtual").isEmpty())
        assertThrows(InvalidSettings::class.java) { both.saveDevice(first.change("ip" to "100.64.0.3", "paths" to null)) }
    }

    @Test fun deviceOnlyRuleShowsOnlySavedPathsAndTheNativeTraceUsesTheWifiGate() {
        val both = device.withDevicePaths(listOf(local, remote))
        val cfg = initial().replace("connections", tail).saveDevice(both)
        val rule = both.deviceRule(media).change("apps" to "example.player")
        val targets = cfg.deviceTargets(rule)
        val routes = targets.flatMap { it.devicePaths() }.map { it.text("route") }.toSet()
        val choices = cfg.ruleChoices().forDeviceRoutes(routes, "default")
        assertEquals(DEVICE_ROUTES, choices["default"])
        assertTrue(choices.keys.containsAll(listOf("lan", tail.id, "block")))
        assertFalse(choices.containsKey("direct"))
        assertTrue(cfg.deviceTargets(rule.change("matchAnyTarget" to true)).isEmpty())
        assertTrue(cfg.deviceTargets(rule.change("ips" to "198.18.0.1,192.0.2.1")).isEmpty())

        val profile = doc("route" to "direct", "rules" to JSONArray(listOf(rule))).withProtections(cfg)
        fun trace(ssid: String): Doc {
            val packet = doc("network" to "wifi", "ssid" to ssid, "app" to "example.player",
                "ip" to both.text("virtual"), "port" to 8096, "protocol" to "tcp")
            return Native.request("trace", doc("settings" to doc("profile" to profile, "env" to home),
                "packet" to packet))
        }
        val allowed = trace("Home")
        assertEquals(2, allowed.optInt("devicePathCount"))
        assertEquals("lan", allowed.getJSONObject("decision").text("Route"))
        assertEquals("block", trace("Guest").getJSONObject("decision").text("Route"))
    }

    @Test fun eachAccessPathHasAnUnambiguousPrivateDestination() {
        val cfg = initial().replace("connections", tail)
        fun problem(first: Doc, second: Doc) = cfg.deviceProblem(device.withDevicePaths(listOf(first, second)))
        assertNull(problem(local, remote))
        for (name in listOf("", " ", "<unknown ssid>", "é".repeat(17))) {
            assertNotNull(problem(remote, local.change("wifi" to name)))
        }
        assertNull(problem(local.change("wifi" to "é".repeat(16)), remote))
        for (extra in listOf("Home", "", " ", "<unknown ssid>", "Guest\nHome", "é".repeat(17))) {
            assertNotNull(problem(local.withDeviceWifiNames(listOf("Home", extra)), remote))
        }
        assertNotNull(problem(local.change("anyWifi" to true), remote))
        assertNotNull(problem(local.change("wifi" to null, "otherWifi" to JSONArray(listOf("Guest"))), remote))
        assertNotNull(problem(local, remote.change("anyWifi" to true)))
        assertNotNull(problem(local, remote.change("wifi" to "Home")))
        assertNotNull(problem(local, remote.change("ip" to "fd00::2")))
        assertNotNull(problem(local, remote.change("ip" to "1.1.1.1")))
        assertNotNull(problem(local, remote.change("route" to "gone")))
        assertNotNull(problem(remote, remote.change("ip" to "100.64.0.3")))
        val saved = cfg.saveDevice(device.withDevicePaths(listOf(local, remote)))
        val other = device.change("id" to newId(), "name" to "Other", "hostname" to null, "virtual" to "198.18.0.2")
        assertNotNull(saved.deviceProblem(other.withDevicePaths(listOf(remote))))
        assertNotNull(saved.deviceProblem(other.withDevicePaths(listOf(local.change("wifi" to "Somewhere else")))))
        val wg = List(8) { doc("id" to newId(), "kind" to "wg") }
        val many = wg.fold(cfg) { result, network -> result.replace("connections", network) }
        val routes = wg.map { remote.change("route" to it.id) }
        assertNull(many.deviceProblem(device.withDevicePaths(routes)))
        assertNotNull(many.deviceProblem(device.withDevicePaths(routes + remote)))
    }

    @Test fun namedAndAnyWifiStatusTracksTheNativeRouteWithHiddenNamesAndUnrelatedNetworks() {
        val base = initial().replace("connections", tail)
        val named = local.withDeviceWifiNames(listOf("Home", "Studio, 5 GHz"))
        val any = local.change("wifi" to null, "anyWifi" to true)
        fun check(path: Doc, env: Doc, available: Boolean) {
            val both = device.withDevicePaths(listOf(path, remote))
            val cfg = base.saveDevice(both)
            val status = cfg.devicePathStatuses(both, env, emptyList()).getValue("lan")
            assertEquals(available, status.issue == null)
            val profile = doc("route" to "direct").withProtections(cfg)
            val packet = doc("network" to env.text("network"), "ssid" to env.text("ssid"),
                "ip" to both.text("virtual"), "port" to 445, "protocol" to "tcp")
            val result = Native.request("trace", doc("settings" to doc("profile" to profile, "env" to env), "packet" to packet))
            assertEquals(if (available) "lan" else "block", result.getJSONObject("decision").text("Route"))
        }
        check(named, home.change("ssid" to "Studio, 5 GHz"), true)
        check(named, home.change("ssid" to "studio, 5 GHz"), false)
        check(named, home.change("ssid" to ""), false)
        check(any, home.change("ssid" to ""), true)
        check(any, home.change("network" to "ethernet"), false)
        check(any, home.change("lanRoutes" to JSONArray(listOf("0.0.0.0/0"))), false)
    }

    @Test fun localAvailabilityRequiresTheExactWifiAndSubnetWhilePeerStatusUsesItsOwnTailnet() {
        val cfg = initial().replace("connections", tail)
        val both = device.withDevicePaths(listOf(local, remote))
        val peer = doc("IPs" to JSONArray(listOf("100.64.0.2")), "Online" to true)
        val link = doc("ID" to tail.id, "State" to "Running",
            "Tail" to doc("State" to "Running", "Peers" to JSONArray(listOf(peer))))
        val checks = cfg.devicePathStatuses(both, home, listOf(link))
        assertNull(checks.getValue("lan").issue)
        assertSame(peer, checks.getValue(tail.id).peer)
        for (env in listOf(home.change("ssid" to ""), home.change("ssid" to "home"),
            home.change("network" to "mobile"), home.change("lanRoutes" to JSONArray(listOf("192.168.2.0/24"))))) {
            val away = cfg.devicePathStatuses(both, env, listOf(link))
            assertNotNull(away.getValue("lan").issue)
            assertNull(away.getValue(tail.id).issue)
        }
        val wrong = cfg.devicePathStatuses(both, home, listOf(link.change("ID" to "other")))
        assertNotNull(wrong.getValue(tail.id).issue)
    }

    @Test fun addressesStayReservedThroughRenamesEditsProfilesAndRemoval() {
        val base = initial().saveDevice(device)
        val old = base.rows("devices").single()
        val renamed = base.saveDevice(old.change("name" to "Media server"))
        assertEquals(old.id, renamed.rows("devices").single().id)
        assertEquals("nas.home", old.text("hostname"))
        val newTarget = old.change("ip" to "192.168.1.11")
        assertThrows(InvalidSettings::class.java) { base.saveDevice(newTarget) }
        val revised = base.saveDevice(newTarget.change("virtual" to "198.18.0.2"))
        val current = revised.rows("devices").single()
        assertNotEquals(old.id, current.id)
        val deleted = revised.removeDevice(current.id)
        assertEquals("198.18.0.3", deleted.suggestVirtual(old.text("ip"), home))
        assertThrows(InvalidSettings::class.java) { deleted.saveDevice(old) }
        val profile = doc("route" to "direct").withProtections(deleted)
        for (ip in listOf("198.18.0.1", "198.18.0.2")) {
            val res = Native.request("trace", doc("settings" to doc("profile" to profile),
                "packet" to doc("ip" to ip, "protocol" to "tcp", "port" to 443)))
            assertEquals("Retired virtual address", res.getJSONObject("decision").text("Reason"))
        }
    }

    @Test fun allocatorSkipsAdvertisedRoutesWithoutMistakingAnExitForASubnet() {
        val peer = doc("Routes" to JSONArray(listOf("0.0.0.0/0", "198.18.0.0/16", "fd91:7573:2::/120")))
        val links = listOf(doc("Tail" to doc("State" to "Running", "Peers" to JSONArray(listOf(peer)))))
        val env = doc("lanRoutes" to JSONArray(listOf("198.19.0.0/24")))
        val wg = doc("id" to newId(), "kind" to "wg", "allowed" to JSONArray(listOf("198.19.1.0/24", "::/0")))
        val base = initial().replace("connections", wg)
        val cfg = base.withProfile(base.profiles.single().toggleLink(wg.id, true))
        assertEquals("198.19.2.0", cfg.suggestVirtual("192.168.1.42", env, links))
        assertEquals("fd91:7573:2::100", cfg.suggestVirtual("fd00::22", env, links))
        val firstHalf = doc("lanRoutes" to JSONArray(listOf("fd91:7573:2::/65")))
        assertEquals("fd91:7573:2::8000:0:0:0", cfg.suggestVirtual("fd00::22", firstHalf))
        val both = doc("lanRoutes" to JSONArray(listOf("fd91:7573:2::/65", "fd91:7573:2::8000:0:0:0/65")))
        assertEquals("", cfg.suggestVirtual("fd00::22", both))
        assertNotNull(cfg.deviceProblem(device, env, links))
        val ipv6 = device.change("ip" to "fd00::1", "virtual" to "fd91:7573:2::20")
        val saved = cfg.saveDevice(ipv6)
        val expanded = ipv6.change("name" to "Other", "id" to newId(), "ip" to "fd00::2",
            "hostname" to "other.home", "virtual" to "fd91:7573:2:0:0:0:0:20")
        assertThrows(InvalidSettings::class.java) { saved.saveDevice(expanded) }
    }

    @Test fun inactiveVpnReservesNewAddressesButOnlyLiveRoutesInterruptAnExistingDevice() {
        val wg = doc("id" to newId(), "kind" to "wg", "allowed" to JSONArray(listOf("198.18.0.0/24")))
        val base = initial().saveDevice(device).replace("connections", wg)
        val cfg = base.withProfile(base.profiles.single().copyProfile("Travel").toggleLink(wg.id, true))
        val rename = device.change("name" to "Home NAS")
        val live = listOf(doc("ID" to wg.id, "State" to "Starting"))

        assertNull(cfg.devicePathStatuses(device, home, emptyList()).getValue("lan").issue)
        assertNull(cfg.deviceProblem(rename, home))
        assertNotNull(cfg.devicePathStatuses(device, home, live).getValue("lan").issue)
        assertNotNull(cfg.deviceProblem(rename, home, live))
        assertNotNull(cfg.deviceProblem(device.change("virtual" to "198.18.0.2"), home))
        assertEquals("198.18.1.0", cfg.suggestVirtual("192.168.1.11", home))
        // A VPN chosen in the editor can be enabled in the same save.
        assertEquals("198.18.1.0", base.suggestVirtual("192.168.1.11", home, targets = listOf(wg.id)))
    }

    @Test fun switchingTheDefaultKeepsASelectedDeviceTunnelUntilExplicitlyDisabled() {
        val wg = doc("id" to newId(), "name" to "Home", "kind" to "wg")
        val other = wg.change("id" to newId(), "name" to "Travel")
        val base = initial().replace("connections", wg).replace("connections", other)
        val profile = base.profiles.single().toggleLink(wg.id, true).withDefault(wg.id)
        val setup = base.withProfile(profile)
        val saved = setup.saveDevice(device.change("route" to wg.id))
        assertTrue(wg.id in saved.chooseServer(profile.id, other.id, false).profiles.single().activeIds)
        assertTrue(saved.disconnectWarning(profile, wg, true).orEmpty().contains("Saved devices"))
        assertFalse(wg.id in setup.chooseServer(profile.id, other.id, false).profiles.single().activeIds)
    }

    @Test fun testRuleFollowsAliasAndEvaluatesServiceBeforeOpeningALanRoute() {
        val cfg = initial().saveDevice(device)
        val rule = newRule().change("route" to "block", "name" to "Block media").targetDevice(device, media)
        val profile = cfg.profiles.first().change("route" to "direct", "rules" to JSONArray(listOf(rule)))
        fun test(port: Int, network: String): Doc {
            val result = Native.request("trace", doc("settings" to cfg.payload(profile, home),
                "packet" to doc("domain" to "nas.home", "query" to true, "port" to 53, "protocol" to "udp",
                    "network" to network, "ssid" to "Home", "followPort" to port, "followProtocol" to "tcp")))
            assertEquals("answer", result.text("dnsRoute"))
            assertEquals(listOf("198.18.0.1"), result.values("answers"))
            return result.rows("connections").single().getJSONObject("result")
        }
        val mediaResult = test(8096, "wifi")
        assertEquals("Block media", mediaResult.getJSONObject("decision").text("Rule"))
        assertEquals("Media", mediaResult.recordedDevice()?.service)
        assertEquals("lan", test(443, "wifi").getJSONObject("decision").text("Route"))
        assertEquals("block", test(443, "mobile").getJSONObject("decision").text("Route"))
    }
}
