package com.lunanet.app

import android.telephony.CellInfo
import org.junit.Assert.*
import org.junit.Test

class CellularHistoryTest {
    private val history = CellularHistory()
    private val lte = RadioSignal("LTE", -96)
    private val nr = RadioSignal("5G NR", -102)
    private val primary = RadioCell(lte, true, CellInfo.CONNECTION_PRIMARY_SERVING,
        30_000, "00101", "110", 12, 3, 650, listOf(2))
    private val secondary = primary.copy(signal = nr, role = CellInfo.CONNECTION_SECONDARY_SERVING,
        channel = 630000, cellId = "990", bands = listOf(78))
    private val neighbor = primary.copy(role = CellInfo.CONNECTION_NONE, registered = false, cellId = "300")

    private fun frame(second: Int, vararg cells: RadioCell): CellularFrame {
        val now = second * 1000L
        return CellularFrame(now, now, listOf(lte, nr), cells.toList(), "Wi-Fi", true, now, "In service")
    }

    @Test fun measurementsUseModemTimeAndDoNotJoinOverMissingRadios() {
        history.add(frame(30))
        history.add(frame(33).copy(signalStamp = 30_000))
        history.add(frame(36).copy(signalStamp = 29_000))
        history.add(frame(39).copy(signals = listOf(lte)))
        history.add(frame(42).copy(signalStamp = 41_000))
        history.add(frame(45).copy(signalStamp = 46_000))

        val series = history.readings(0)
        assertEquals(listOf(SignalReading(30_000, -96), SignalReading(39_000, -96, true),
            SignalReading(41_000, -96, true)), series["LTE"])
        assertEquals(listOf(SignalReading(30_000, -102), SignalReading(41_000, -102)), series["5G NR"])
        assertTrue(history.changes(0).isEmpty())
    }

    @Test fun withoutTimestampsOnlyObservedChangesCount() {
        history.add(frame(30).copy(signalStamp = null))
        history.add(frame(33).copy(signalStamp = null))
        history.add(frame(36).copy(signalStamp = null, signals = listOf(lte.copy(dbm = -106), nr)))

        assertEquals(listOf(SignalReading(30_000, -96), SignalReading(36_000, -106, true)),
            history.readings(0)["LTE"])
        assertEquals(setOf("LTE"), history.readings(31_000).keys)
    }

    @Test fun comparesOnlyTheServingRadioDespiteNeighborsAndDualConnectivity() {
        history.add(frame(30, secondary, primary, neighbor))
        history.add(frame(33, neighbor.copy(cellId = "500"), primary))
        history.add(frame(36, primary.copy(stampMs = 36_000), secondary))
        assertTrue(history.changes(0).isEmpty())

        val next = primary.copy(stampMs = 39_000, cellId = "240", bands = listOf(12), channel = 5100)
        history.add(frame(39, secondary, next))
        val change = history.changes(0).single()
        assertEquals(mapOf("Serving cell" to "110 → 240", "Band" to "B2 → B12", "Channel" to "650 → 5100"),
            change.fields.toMap())
        assertFalse(history.readings(0).getValue("LTE").last().continuous)

        history.add(frame(42, secondary.copy(role = CellInfo.CONNECTION_PRIMARY_SERVING, stampMs = 42_000)))
        assertEquals(listOf("Serving radio" to "LTE → 5G NR"), history.changes(41_000).single().fields)
    }

    @Test fun missingAmbiguousAndStaleCellRecordsCannotEstablishHandover() {
        val other = primary.copy(cellId = "200")
        history.add(frame(30, primary))
        history.add(frame(33, other.copy(stampMs = 29_000)))
        history.add(frame(36, primary.copy(stampMs = 36_000)))
        history.add(frame(39, primary.copy(stampMs = 39_000, cellId = null, pci = 44)))
        history.add(frame(42, other.copy(stampMs = 42_000)))
        history.add(frame(45, other, primary))
        history.add(frame(48, primary.copy(stampMs = 48_000)))
        history.add(frame(51))
        history.add(frame(54, other.copy(stampMs = 54_000)))
        history.add(frame(57, primary.copy(stampMs = null)))
        assertTrue(history.changes(0).isEmpty())
    }

    @Test fun dataTechnologyWorksWithoutCellAccessAndDoesNotDuplicateAServingTransition() {
        history.add(frame(30).copy(dataRadio = "LTE"))
        history.add(frame(33).copy(dataRadio = "5G NR"))
        val nrPrimary = secondary.copy(role = CellInfo.CONNECTION_PRIMARY_SERVING, stampMs = 36_000)
        history.add(frame(36, nrPrimary).copy(dataRadio = "5G NR"))
        history.add(frame(39, primary.copy(stampMs = 39_000)).copy(dataRadio = "LTE"))
        assertEquals(listOf(listOf("Data radio" to "LTE → 5G NR"), listOf("Data radio" to "5G NR → LTE")),
            history.changes(0).map { it.fields })
    }

    @Test fun missingBandReportsUseUnambiguousChannelChanges() {
        history.add(frame(30, primary))
        val noBands = primary.copy(bands = emptyList())
        history.add(frame(33, noBands.copy(stampMs = 33_000)))
        history.add(frame(36, noBands.copy(stampMs = 36_000, channel = 5100)))
        val fields = history.changes(0).single().fields.toMap()
        assertEquals("B2 (inferred) → B12 (inferred)", fields["Band"])
    }

    @Test fun onlyConfirmedConnectionAndSubscriptionChangesAppear() {
        history.add(frame(30).copy(dataSim = null, service = null))
        history.add(frame(33))
        history.add(frame(36).copy(network = "Mobile", service = "Out of service", dataSim = false))
        assertEquals(mapOf("Connection" to "Wi-Fi → Mobile", "Voice service" to "In service → Out of service",
            "Data SIM role" to "Data SIM → Other SIM"), history.changes(0).single().fields.toMap())
    }

    @Test fun pauseAndClearRejectResultsFromBeforeTheNewSessionAndOldReadingsExpire() {
        history.add(frame(30, primary))
        history.gap()
        history.add(frame(33, primary.copy(cellId = "220", stampMs = 32_000)).copy(signalStamp = 32_000))
        history.add(frame(36, primary.copy(stampMs = 36_000)))
        assertEquals(listOf("Observation resumed"), history.changes(0).map { it.title })
        assertEquals(listOf(SignalReading(30_000, -96), SignalReading(36_000, -96)), history.readings(0)["LTE"])

        history.clear(37_000)
        history.add(frame(39, primary).copy(signalStamp = 36_000))
        assertTrue(history.readings(0).isEmpty())
        assertTrue(history.changes(0).isEmpty())

        history.add(frame(42))
        history.add(frame(46).copy(network = "Mobile"))
        history.add(frame(950))
        assertEquals(listOf(SignalReading(950_000, -96)), history.readings(0)["LTE"])
        assertTrue(history.changes(0).all { it.at >= 950_000 })
    }
}
