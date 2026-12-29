package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

class WifiHistoryTest {
    private val history = WifiHistory()
    private val link = WifiLink("Lab", "02:11:22:33:44:51", 2412, -55)
    private val wifi = CurrentNetwork(LinkType.WIFI, "Internet verified", wifi = link)
    private val neighbor = WifiAccessPoint("02:11:22:33:44:52", "Lab", 5180, -68, 20, 0, 0, 8_000, null, "WPA2")

    @Test fun scansUseMeasurementTimeWithoutRepeatingCachedResults() {
        history.record(10_000, wifi, listOf(neighbor))
        history.record(12_000, wifi, listOf(neighbor, neighbor.copy(seenMs = 7_000)))
        history.record(14_000, wifi, listOf(neighbor.copy(seenMs = 16_000)))
        history.record(16_000, wifi, listOf(neighbor.copy(seenMs = 15_000, level = -71)))

        assertEquals(listOf(SignalReading(8_000, -68), SignalReading(15_000, -71)), history.readings(0, neighbor.bssid))
        assertEquals(listOf(15_000L), history.readings(10_000, neighbor.bssid).map { it.at })
        assertEquals(4, history.readings(0).size)
        assertTrue(history.changes(0).isEmpty())
    }

    @Test fun roamingReportsBothRadiosAndTheirChannelsAndBreaksTheSignalLine() {
        history.record(10_000, wifi, emptyList())
        history.record(12_000, wifi.copy(wifi = link.copy(level = -79)), emptyList())
        history.record(14_000, wifi.copy(wifi = link.copy(bssid = neighbor.bssid, frequency = neighbor.frequency)), emptyList())

        val change = history.changes(0).single()
        assertEquals(14_000L, change.at)
        assertTrue(change.title.contains("Roamed"))
        val fields = change.fields.toMap()
        assertEquals("${link.bssid} → ${neighbor.bssid}", fields["Access point"])
        assertTrue(fields.getValue("Channel").let { "Ch 1" in it && "Ch 36" in it })
        assertEquals("-79 dBm → -55 dBm", fields["Signal"])
        assertEquals(listOf(false, true, false), history.readings(0).map { it.continuous })
    }

    @Test fun redactedIdentityDoesNotImplyRoamingAndMissingReadingsLeaveGaps() {
        val redacted = link.copy(ssid = "", bssid = null)
        history.record(10_000, wifi, emptyList())
        history.record(12_000, wifi.copy(wifi = redacted.copy(level = null)), emptyList())
        history.record(14_000, wifi.copy(wifi = redacted), emptyList())
        assertTrue(history.changes(0).isEmpty())
        assertEquals(listOf(SignalReading(10_000, -55), SignalReading(14_000, -55)), history.readings(0))

        history.record(16_000, wifi.copy(wifi = redacted.copy(frequency = 5180)), emptyList())
        assertEquals("Band changed", history.changes(0).single().title)
        history.record(18_000, CurrentNetwork(LinkType.MOBILE), emptyList())
        assertTrue(history.changes(18_000).single().fields.toMap().containsKey("Network"))
    }

    @Test fun addressOrderIsIncidentalButDnsOrderGatewayAndStatusMatter() {
        val network = wifi.copy(addresses = listOf("IPv4" to "192.0.2.2/24\n192.0.2.3/24", "Gateway" to "192.0.2.1"),
            dns = listOf("Servers" to "192.0.2.4\n192.0.2.5"))
        history.record(10_000, network, emptyList())
        val reordered = network.copy(addresses = listOf("IPv4" to "192.0.2.3/24\n192.0.2.2/24", "Gateway" to "192.0.2.1"))
        history.record(12_000, reordered, emptyList())
        history.record(14_000, reordered.copy(status = "Sign-in required", addresses = reordered.addresses.take(1),
            dns = listOf("Servers" to "192.0.2.5\n192.0.2.4")), emptyList())
        val fields = history.changes(0).single().fields.toMap()
        assertEquals(setOf("Connection", "Gateway", "DNS servers"), fields.keys)
    }

    @Test fun resumeDoesNotInferRoamingOrCollectBackgroundReadingsAndClearDiscardsCachedData() {
        history.record(10_000, wifi, listOf(neighbor))
        history.pause(11_000)
        val newWifi = wifi.copy(wifi = link.copy(bssid = neighbor.bssid))
        val cached = neighbor.copy(seenMs = 12_000)
        history.record(14_000, newWifi, listOf(cached))
        assertEquals(listOf("Monitoring paused", "Monitoring resumed"), history.changes(0).map { it.title })
        assertFalse(history.readings(0).last().continuous)
        assertEquals(listOf(neighbor.seenMs), history.readings(0, neighbor.bssid).map { it.at })

        history.clear(15_000)
        history.record(16_000, wifi, listOf(cached.copy(seenMs = 14_500)))
        assertTrue(history.changes(0).isEmpty())
        assertTrue(history.readings(0, neighbor.bssid).isEmpty())
        assertEquals(listOf(SignalReading(16_000, -55)), history.readings(0))
    }

    @Test fun oldReadingsAndNetworkChangesExpireEvenAcrossLongInterruptions() {
        history.record(10_000, wifi, listOf(neighbor))
        history.record(12_000, CurrentNetwork(LinkType.OFFLINE), emptyList())
        val later = 12_001L + 15 * 60_000
        history.record(later, wifi, listOf(neighbor))
        assertTrue(history.readings(0, neighbor.bssid).isEmpty())
        assertEquals(listOf(SignalReading(later, -55)), history.readings(0))
        assertTrue(history.changes(0).none { it.at < later })
    }
}
