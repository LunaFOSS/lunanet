package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ConnectionTimelineTest {
    private fun event(index: Long, time: Long, app: String = "example.reader", status: String = "closed") =
        HistoryEntry(index.toString(), time, app = app, ip = "192.0.2.8", destPort = 443, protocol = "tcp",
            network = "wifi", status = status, recordingSegment = "a", recordingIndex = index)

    @Test fun repliesAndFailuresUseTheOutcomeTimeAndRepeatsRequireAnEarlierFailure() = runBlocking {
        val dns = event(1, 10).copy(dns = true, domain = "sample.example", dnsResult = "NOERROR", duration = 40)
        val failed = event(2, 20, status = "failed").copy(duration = 20)
        val parallel = event(3, 30)
        val other = event(4, 45, app = "example.other", status = "failed")
        val retry = event(5, 60)
        val fallback = event(6, 70).copy(details = doc("attempts" to 2, "backupUsed" to true).toString())
        val unrelated = event(7, 80)
        val rows = listOf(retry, failed, other, dns, fallback, parallel, unrelated)
        val all = connectionTimeline(rows, TimelineView.ALL, failed.id)
        assertEquals(listOf(parallel, failed, other, dns, retry, fallback, unrelated), all.items.map { it.row })
        assertEquals(failed, all.items[all.selectedIndex].row)
        assertEquals(setOf(failed.app, other.app), all.affectedApps)
        val repeats = connectionTimeline(rows, TimelineView.REPEATS, failed.id)
        assertEquals(listOf(retry, fallback), repeats.items.map { it.row })
        val failures = connectionTimeline(rows, TimelineView.ISSUES, failed.id, app = failed.app)
        assertEquals(failed, failures.items.single().row)
    }

    @Test fun sharedAddressesAndResolverRetriesAreNotEvidenceOfVpnFailure() = runBlocking {
        val failed = event(1, 10, status = "failed").copy(domain = "a.example", visibility = "tls")
        val unrelated = event(2, 20).copy(domain = "b.example", visibility = "tls")
        val dns = event(3, 30).copy(dns = true, dnsResult = "NOERROR", details = doc(
            "attempts" to 2, "dnsResolver" to "192.0.2.1", "dnsBackupRoute" to false, "backupUsed" to true).toString())
        val rows = listOf(failed, unrelated, dns)
        assertEquals(listOf(dns), connectionTimeline(rows, TimelineView.REPEATS).items.map { it.row })
        val span = connectionTimeline(rows, TimelineView.PROTECTION).items.single() as ProtectionSpan
        assertEquals(ProtectionSample.ACTIVE, span.sample)
    }

    @Test fun doNotCompareAcrossMissingHistoryOrNewRecordings() = runBlocking {
        fun details(revision: Long) = doc("ruleRevision" to revision, "profile" to "Work").toString()
        val a = event(1, 10, status = "failed").copy(details = details(1))
        val b = event(3, 20).copy(network = "mobile", details = details(2))
        val c = event(4, 30).copy(recordingSegment = "b", details = details(3))
        val timeline = connectionTimeline(listOf(a, b, c), TimelineView.ALL, a.id)
        assertEquals(listOf("Missing history", "Recording boundary"), timeline.items.filterIsInstance<TimelineChange>().map { it.text })
        assertFalse(timeline.items.filterIsInstance<TimelineEvent>().any { it.repeat })
    }

    @Test fun observeRuleAndNetworkChangesEvenWhenArrivalOrderDiffers() = runBlocking {
        fun details(profile: String, revision: Long, up: Boolean) = doc("ruleRevision" to revision, "profile" to profile,
            "tunnelStates" to doc("t" to up), "tunnelNames" to doc("t" to "Server")).toString()
        val a = event(1, 10).copy(ssid = "One", details = details("Work", 1, true))
        val b = event(3, 20).copy(ssid = "Two", details = details("Work", 2, false))
        val c = event(2, 30).copy(network = "mobile", details = details("Travel", 1, false))
        val changes = connectionTimeline(listOf(c, a, b), TimelineView.CHANGES, a.id).items.filterIsInstance<TimelineChange>()
        assertEquals(listOf(b, c), changes.map { it.row })
        assertTrue(changes.first().text.contains("One → Two"))
        assertTrue(changes.first().text.contains("Server no longer connected"))
        assertTrue(changes.first().text.contains("Rules changed"))
        assertTrue(changes.last().text.contains("Wi-Fi → Mobile data"))
        assertTrue(changes.last().text.contains("Work → Travel"))
        assertFalse(changes.last().text.contains("Rules changed"))
    }

    @Test fun protectionEvidenceDistinguishesServiceBlocksFromPolicyAndLeavesSilentGaps() = runBlocking {
        val startup = event(1, 50, status = "blocked").copy(reason = ServiceProtection.STARTUP.reason)
        val second = event(2, 100, "example.other", "blocked").copy(reason = ServiceProtection.STARTUP.reason)
        val firewall = event(3, 110, status = "blocked").copy(reason = "Rule")
        val failed = event(4, 200, status = "failed")
        val local = event(5, 300).copy(dns = true, down = 100, details = doc("dnsLocalReply" to true).toString())
        val open = event(6, 500).copy(details = doc("openMs" to 23).toString())
        val backup = event(7, 550).copy(details = doc("backupUsed" to true).toString())
        val recovery = event(8, 600, status = "blocked").copy(reason = ServiceProtection.RECOVERY.reason)
        val late = event(9, 50_000).copy(down = 42)
        val offline = event(10, 51_000, status = "failed").copy(network = "offline")
        val rows = listOf(startup, second, firewall, failed, local, open, backup, recovery, late, offline)
        val spans = connectionTimeline(rows, TimelineView.PROTECTION, startup.id).items.filterIsInstance<ProtectionSpan>()
        assertEquals(listOf(ProtectionSample.BLOCKED, ProtectionSample.ACTIVE, ProtectionSample.DEGRADED,
            ProtectionSample.BLOCKED, ProtectionSample.ACTIVE, ProtectionSample.UNAVAILABLE), spans.map { it.sample })
        assertEquals(setOf(startup.app, second.app), spans.first().apps)
        assertEquals(50, spans.first().last - spans.first().at)
        assertEquals(open, spans.first().nextTraffic?.row)
        assertNull(spans[3].nextTraffic)
        assertTrue(spans[4].gap.isNotBlank())
    }

    @Test fun revisionIgnoresDeviceFieldOrderButTracksChangesToPathPriority() {
        val settings = initial()
        val revisions = RuleRevisions()
        val tail = newId()
        val device = doc("id" to newId(), "route" to "lan", "ip" to "192.168.1.42")
        val remote = doc("route" to tail, "ip" to "100.64.0.2")
        val local = doc("route" to "lan", "ip" to "192.168.1.43")
        fun profile(vararg paths: Doc) = settings.profiles.single()
            .replace("devices", device.change("paths" to JSONArray(paths.toList())))
        revisions.applied(settings, profile(remote, local), 1)
        assertEquals(1L, revisions.next(profile(doc("ip" to remote.text("ip"), "route" to tail), local)))
        assertEquals(2L, revisions.next(profile(local, remote)))
    }

    @Test fun revisionTracksInstalledPriorityCriteriaAndFiltersWithoutLoggingCosmeticEdits() {
        val revisions = RuleRevisions()
        val settings = initial()
        val first = newRule().change("appGroup" to "readers")
        val other = newRule().change("route" to "direct")
        val group = doc("id" to "readers", "apps" to "example.reader")
        val filter = doc("id" to "filter", "enabled" to true, "text" to "sample.example")
        val profile = settings.profiles.single().replace("rules", first).replace("rules", other)
            .replace("appGroups", group).replace("lists", filter)
        revisions.applied(settings, profile, revisions.next(profile))
        val labels = profile.replace("rules", first.change("name" to "Label", "icon" to "star", "ruleGroup" to "Folder"))
            .replace("lists", filter.change("updated" to 30_000L))
        assertEquals(1L, revisions.next(labels))
        assertEquals(2L, revisions.next(profile.change("rules" to JSONArray(listOf(other, first)))))
        assertEquals(2L, revisions.next(profile.replace("appGroups", group.change("apps" to "example.other"))))
        assertEquals(2L, revisions.next(profile.replace("lists", filter.change("enabled" to false))))
        // A failed configuration never becomes the comparison baseline.
        assertEquals(1L, revisions.next(profile))
    }
}
