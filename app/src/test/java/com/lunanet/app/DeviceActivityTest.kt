package com.lunanet.app

import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class DeviceActivityTest {
    private val sharedIp = "192.168.1.20"
    private val home = doc("deviceId" to "one", "deviceName" to "Storage", "deviceIP" to sharedIp,
        "deviceVirtual" to "198.18.0.10", "deviceRoute" to "personal", "deviceRouteName" to "Personal",
        "deviceService" to "Files", "deviceServiceId" to "files", "openMs" to 3, "firstReceivedMs" to 14)
    private val storage = HistoryEntry("initial", 100, ip = home.text("deviceVirtual"), protocol = "tcp",
        destPort = 443, status = "closed", details = home.toString(), down = 60, up = 12)
    private val work = storage.copy(id = "work", ip = "198.18.0.11", details = home.change(
        "deviceId" to "two", "deviceRoute" to "work", "deviceRouteName" to "Office",
        "deviceVirtual" to "198.18.0.11").toString())

    @Test fun overlappingHostsAndServiceNamesKeepSeparateReportsAndSavedFilters() = runBlocking {
        val renamed = storage.copy(id = "later", time = 500, ip = sharedIp,
            details = home.change("deviceName" to "Archive").toString())
        val rows = listOf(renamed, work, storage, storage.copy(id = "unknown", ip = sharedIp, details = ""))
        val byDevice = HistoryQuery(group = HistoryField.DEVICE)
        val groups = requireNotNull(byDevice.run(rows, 900, ZoneOffset.UTC)).groups
        assertEquals(2, groups.single { it.name == "one" }.summary.count)
        assertEquals(1, groups.single { it.name == "two" }.summary.count)
        assertEquals(1, groups.single { it.name.isEmpty() }.summary.count)
        val choices = HistoryField.DEVICE_SERVICE.recordedValues(rows, emptyMap(), null)
        val files = choices.single { it.title.contains("Personal") }
        assertEquals(2, files.count)
        assertTrue(files.title.contains("Archive"))
        val service = groupSelector(HistoryField.DEVICE_SERVICE, files.raw)
        val watch = SavedActivityView(newId(), "Storage traffic", HistorySource.EVENTS, service, alert = ActivityAlert())
        val saved = initial().withActivityView(watch).activityViews().single()
        assertEquals(listOf(renamed, storage), requireNotNull(saved.query.run(rows, 900, ZoneOffset.UTC)).matching)
        val alerts = AlertEvaluator()
        alerts.update(listOf(saved), HistoryState(), now = 50L)
        val batch = listOf(storage, work)
        assertEquals(storage, alerts.update(listOf(saved), HistoryState(events = batch), changed = batch, now = 200L).single().event)
    }

    @Test fun reportRulesScopeASavedServiceToTheRecordedVirtualEndpointOrAskForATarget() = runBlocking {
        val service = groupSelector(HistoryField.DEVICE_SERVICE, "one/files").withApps(setOf("test.app"))
        val rule = requireNotNull(service.reportRule(listOf(storage), emptyMap()))
        assertEquals(storage.ip, rule.text("ips"))
        assertEquals("443", rule.text("ports"))
        assertEquals("tcp", rule.text("protocol"))
        assertEquals("test.app", rule.text("apps"))
        assertNull(service.reportRule(listOf(storage.copy(ip = sharedIp)), emptyMap()))
        assertNull(service.reportRule(listOf(storage, storage.copy(destPort = 8443)), emptyMap()))
        assertNull(service.reportRule(listOf(storage, work), emptyMap()))
        val device = groupSelector(HistoryField.DEVICE, "one")
        assertNull(device.reportRule(listOf(storage.copy(dns = true, route = LOCAL_ANSWER)), emptyMap()))
    }

    @Test fun observationsRequireAnActualResponseOrTcpHandshakeAndIgnoreLocalDns() {
        val noResponse = home.change("firstReceivedMs" to null)
        val tcp = storage.copy(id = "tcp", details = noResponse.toString(), down = 0)
        val udp = tcp.copy(id = "udp", protocol = "udp", time = 700)
        val lookup = storage.copy(id = "alias", dns = true, time = 1000, route = LOCAL_ANSWER)
        val denied = storage.copy(id = "blocked", status = "blocked", time = 500, down = 0, up = 0)
        val failed = tcp.copy(id = "failed", duration = 250, status = "failed", up = 0,
            details = noResponse.change("openMs" to null, "attempts" to 1).toString())
        val rows = listOf(storage, tcp, udp, lookup, denied, failed, work)
        val device = deviceTraffic("one", rows)
        assertEquals(5, device.connections.count)
        assertEquals(60L, device.connections.down)
        assertEquals(1, device.lookups.count)
        assertEquals(mapOf(DeviceObservation.REPLY to 114L, DeviceObservation.TCP to 103L,
            DeviceObservation.FAILURE to 350L), device.observations)
        val observation = groupSelector(HistoryField.DEVICE_RESULT, DeviceObservation.REPLY.name)
        val scoped = ReportSubject(HistoryField.DEVICE, "one").scope(observation)
        assertEquals(listOf(storage), requireNotNull(scoped.run(rows, 2000, ZoneOffset.UTC)).matching)
        assertTrue(deviceTraffic("one", listOf(udp, lookup, denied, work)).observations.isEmpty())
    }

    @Test fun localRouteAuditUsesPhysicalAddressWhileHistoryRetainsTheVirtualTarget() {
        val row = storage.copy(route = "lan", reason = "Saved device", details = home.change(
            "deviceRoute" to "lan", "deviceRouteName" to null).toString())
        val restored = requireNotNull(row.metadata(forStorage = true).historyEntry())
        assertEquals(row.device, restored.device)
        assertEquals(sharedIp, RouteEvidence().value(restored, HistoryField.DIRECT_IP))
        assertEquals(DirectReason.LOCAL_DEVICE.name, RouteEvidence().value(restored, HistoryField.DIRECT_REASON))
        val explicit = restored.copy(reason = "Rule", rule = "Only local")
        assertEquals(DirectReason.LOCAL.name, RouteEvidence().value(explicit, HistoryField.DIRECT_REASON))
        assertTrue(explicit.routeNote().contains("Only local"))
        assertFalse(explicit.routedByDevice)
        assertTrue(HistoryFilter.LAN.matches(restored))
        assertFalse(HistoryFilter.DIRECT_PUBLIC.matches(restored))
        assertEquals(row.ip, HistoryField.IP.value(restored, ZoneOffset.UTC))
        val query = groupSelector(HistoryField.DEVICE_IP, sharedIp).copy(group = HistoryField.VIRTUAL_IP)
        val entries = requireNotNull(query.drillDown(row.ip).run(listOf(work, restored), 200, ZoneOffset.UTC))
        assertEquals(restored, entries.matching.single())
    }

    private val lanDetails = home.change("kind" to "lan", "deviceRoute" to "lan", "deviceRouteName" to null,
        "devicePrimaryRoute" to "lan", "devicePrimaryIP" to sharedIp, "devicePathCount" to 2,
        "devicePathAttempted" to true, "attempts" to 1)
    private val remoteDetails = lanDetails.change("kind" to "tail", "deviceIP" to "100.64.3.17",
        "deviceRoute" to "personal", "deviceRouteName" to "Personal", "devicePathReason" to "Selected Wi-Fi unavailable")
    private val local = storage.copy(id = "lan", route = "lan", reason = "Saved device", details = lanDetails.toString())
    private val remote = storage.copy(id = "tail", route = "personal", reason = "Saved device", details = remoteDetails.toString())

    @Test fun previewReusesAnOpenVirtualConnectionWithoutCopyingItsOriginalNetworkOrPath() {
        val device = doc("id" to "one", "virtual" to remote.ip, "services" to JSONArray(listOf(
            doc("name" to "Web", "protocol" to "tcp", "port" to 8443))))
        val sample = remote.copy(status = "active", app = "example.files", destPort = 445, network = "mobile",
            background = true, down = 512L)
        val bypass = sample.copy(id = "raw", ip = sharedIp, destPort = 22, down = 4096L)
        val other = work.copy(status = "active", down = 8192L)
        val stale = sample.copy(id = "old", status = "closed", destPort = 80, down = 8192L)
        val rows = listOf(other, bypass, stale, sample.copy(dns = true, down = 8192L))
        assertEquals(TraceTarget(ip = remote.ip, port = 8443, background = null), device.previewTarget(rows))
        assertEquals(TraceTarget(ip = remote.ip, port = 445, app = "example.files", background = true),
            device.previewTarget(rows + sample))
    }

    @Test fun skippedLocalPathsDistinguishAnUnreadableNameFromTheWrongNetwork() {
        val hidden = remote.copy(network = "wifi", status = "active")
        val different = hidden.copy(ssid = "Guest")
        val mobile = hidden.copy(network = "mobile")
        val cases = listOf(hidden to "name unavailable at start", different to "name didn’t match", mobile to "Mobile data")
        for ((row, evidence) in cases) {
            val note = row.routeNote()
            assertTrue(note.startsWith("Tailscale"))
            assertTrue(note.contains("Skipped local path"))
            assertTrue(note.contains(evidence))
            val saved = requireNotNull(row.metadata(forStorage = true).historyEntry())
            val fields = saved.decisionFields(info = saved.detailFields()).toMap()
            assertTrue(fields.getValue("Path selection").contains(evidence))
            val blocked = row.copy(status = "blocked", reason = "Device Wi-Fi unavailable", route = "block")
            assertTrue(blocked.outcomeExplanation().contains(evidence))
        }
        assertFalse(local.copy(network = "wifi").routeNote().contains("Skipped"))
    }

    @Test fun deviceAndServiceReportsFollowAllPathsWhilePathFiltersStaySpecific() = runBlocking {
        val dns = local.copy(id = "dns", dns = true, route = LOCAL_ANSWER,
            details = lanDetails.change("deviceService" to null, "deviceServiceId" to null).toString())
        val blocked = local.copy(id = "blocked", status = "blocked", route = "block", down = 0, up = 0,
            blocked = 1, details = lanDetails.change("attempts" to null, "devicePathAttempted" to false).toString())
        val rows = listOf(local, remote, dns, blocked, work)
        val stats = deviceTraffic("one", rows)
        val tailKey = devicePathKey("one", "personal", "100.64.3.17")
        assertEquals(1, stats.lookups.count)
        assertEquals(3, stats.connections.count)
        assertEquals(120L, stats.services.getValue("one/files").summary.down)
        assertEquals(60L, stats.paths.getValue(tailKey).summary.down)
        assertEquals(1, stats.paths.getValue("").summary.blocked)
        assertTrue(requireNotNull(dns.device).ip.isEmpty())
        val choices = HistoryField.DEVICE_PATH.recordedValues(rows, emptyMap(), null)
        assertTrue(choices.single { it.raw == tailKey }.title.contains("Tailscale"))
        val filter = groupSelector(HistoryField.DEVICE_PATH, tailKey)
        val view = SavedActivityView(newId(), "Remote access", HistorySource.EVENTS, filter)
        val restored = initial().withActivityView(view).activityViews().single()
        assertEquals(listOf(remote), requireNotNull(restored.query.run(rows, 900, ZoneOffset.UTC)).matching)
        val service = groupSelector(HistoryField.DEVICE_SERVICE, "one/files")
        val across = requireNotNull(service.reportRule(listOf(local, remote), emptyMap()))
        assertEquals(local.ip, across.text("ips"))
        assertEquals("443", across.text("ports"))
        assertTrue(across.text("route").isBlank())
        assertEquals(local.ip, requireNotNull(filter.reportRule(listOf(remote), emptyMap())).text("ips"))
        assertNull(filter.reportRule(listOf(local), emptyMap()))
    }

    @Test fun onlyAttemptedLocalAddressesAppearInDirectAuditAfterFailover() {
        val fallback = remote.copy(reason = "Saved device · Failover", details = remoteDetails.change(
            "deviceDirectIP" to sharedIp, "directAttemptMs" to 37, "directFailure" to "Connection refused",
            "devicePathReason" to "Local connection failed", "attempts" to 2, "backupUsed" to true).toString())
        val evidence = RouteEvidence()
        assertEquals("", evidence.value(remote, HistoryField.DIRECT_STATE))
        assertEquals(DirectState.ATTEMPT.name, evidence.value(fallback, HistoryField.DIRECT_STATE))
        assertEquals(DirectReason.LOCAL_DEVICE.name, evidence.value(fallback, HistoryField.DIRECT_REASON))
        assertEquals(sharedIp, evidence.value(fallback, HistoryField.DIRECT_IP))
        assertEquals("100.64.3.17", HistoryField.DEVICE_IP.value(fallback, ZoneOffset.UTC))
        assertTrue(HistoryFilter.BACKUP.matches(fallback))
        assertFalse(HistoryFilter.DIRECT.matches(fallback))
        assertFalse(HistoryFilter.LAN.matches(fallback))
        assertTrue(fallback.routeNote().contains(sharedIp))
        val paths = deviceTraffic("one", listOf(fallback)).paths
        assertEquals(requireNotNull(remote.device).pathKey, paths.keys.single())

        val denied = fallback.copy(status = "blocked", route = "block", details = Doc(fallback.diagnostics).change(
            "devicePathAttempted" to false, "attempts" to 1, "backupUsed" to null).toString())
        assertEquals(DirectState.ATTEMPT.name, evidence.value(denied, HistoryField.DIRECT_STATE))
        assertEquals(sharedIp, evidence.value(denied, HistoryField.DIRECT_IP))
        assertEquals("", HistoryField.DEVICE_PATH.value(denied, ZoneOffset.UTC))
        val cancelled = local.copy(status = "failed", details = lanDetails.change("devicePathAttempted" to false).toString())
        assertEquals("", evidence.value(cancelled, HistoryField.DIRECT_STATE))
    }

    @Test fun orderedPathsDistinguishSkippedAndAttemptedNetworksEvenWithTheSameAddress() {
        val endpoint = requireNotNull(remote.device).ip
        val paths = JSONArray(listOf(
            doc("route" to "lan", "ip" to sharedIp, "issue" to "Device Wi-Fi unavailable"),
            doc("route" to "personal", "ip" to endpoint, "name" to "Personal"),
            doc("route" to "work", "ip" to endpoint, "name" to "Work")))
        val info = remoteDetails.change("devicePaths" to paths, "devicePathCount" to 3)
        val row = remote.copy(network = "wifi", details = info.toString())
        val recorded = row.recordedDevicePaths(info)
        assertEquals(3, recorded.size)
        assertTrue(recorded.first().second.contains("Wi-Fi name unavailable"))
        assertEquals(joinFields("Personal", endpoint, "Used"), recorded[1].second)
        assertEquals(joinFields("Work", endpoint), recorded[2].second)
        assertTrue(row.copy(ip = endpoint).recordedDevicePaths(info).isEmpty())
    }

    @Test fun liveSpeedsAndRetainedTotalsReplaceSamplesWhenFlowsCloseOrPathsChange() {
        val rates = DeviceRates("one")
        val history = DeviceHistory("one")
        val archive = listOf(work, storage)
        val first = local.copy(status = "active", duration = 1000, down = 2000)
        val second = first.copy(id = "stream", down = 100000)
        val open = listOf(first, second)
        val warmup = rates.sample(open).values.single()
        assertFalse(warmup.sampled)
        assertEquals(2, warmup.count)
        val before = history.update(LiveHistoryRows(open, archive)) {}
        val next = first.copy(duration = 1500, down = 2500, up = 72)
        val away = remote.copy(status = "active")
        val samples = rates.sample(listOf(next, away, first.copy(diskId = 9),
            next.copy(dns = true), work.copy(status = "active"), second.copy(status = "closed")))
        assertEquals(2, samples.size)
        val lan = samples.getValue(requireNotNull(first.device).pathKey)
        assertEquals(1, lan.count)
        assertEquals(setOf("Files"), lan.services)
        assertEquals(1000L, lan.downSpeed)
        assertEquals(120L, lan.upSpeed)
        assertFalse(samples.getValue(requireNotNull(away.device).pathKey).sampled)
        val updated = history.update(LiveHistoryRows(listOf(next), archive)) {}
        assertEquals(2560L, updated.connections.down)
        assertEquals(102060L, before.connections.down)
        val afterClose = history.update(archive + next.copy(status = "closed")) {}
        assertEquals(updated.connections, afterClose.connections)
        assertEquals(0L, history.update(emptyList()) {}.connections.down)
        assertTrue(rates.sample(emptyList()).isEmpty())
    }
}
