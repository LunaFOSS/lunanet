package com.lunanet.app

import java.text.NumberFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class CellularFrequencyTest {
    private fun mhz(value: Double) = NumberFormat.getNumberInstance().format(value) + " MHz"

    @Test fun lteUsesDownlinkBlocksIncludingTddAndExtendedChannels() {
        assertEquals(mhz(2110.0), cellularFrequency("LTE", 0))
        assertEquals(mhz(1843.5), cellularFrequency("LTE", 1585))
        assertEquals("B3 (inferred)", cellularBandLabel("LTE", emptyList(), 1585))
        assertEquals(mhz(2526.0), cellularFrequency("LTE", 39950))
        assertEquals(mhz(2120.0), cellularFrequency("LTE", 66536))
        assertEquals(mhz(632.0), cellularFrequency("LTE", 68736))
        assertNull(cellularFrequency("LTE", 4950))
        assertNull(cellularFrequency("LTE", 18000))
        assertEquals("B2, B25", cellularBandLabel("LTE", listOf(2, 25), 800))
    }

    @Test fun nrPreservesKilohertzPrecisionAtEachRasterBoundaryAndUsesReportedBands() {
        assertEquals(mhz(2999.995), cellularFrequency("5G NR", 599999))
        assertEquals(mhz(3000.0), cellularFrequency("5G NR", 600000))
        assertEquals(mhz(24249.99), cellularFrequency("5G NR", 2016666))
        assertEquals(mhz(24250.08), cellularFrequency("5G NR", 2016667))
        assertEquals(mhz(99999.96), cellularFrequency("5G NR", 3279165))
        assertNull(cellularFrequency("5G NR", 3279166))
        assertNull(cellularFrequency("5G NR", Int.MAX_VALUE))
        assertNull(cellularBandLabel("5G NR", emptyList(), 633333))
        assertEquals("n77, n78", cellularBandLabel("5G NR", listOf(77, 78, 77, Int.MAX_VALUE), 633333))
    }

    @Test fun legacyChannelsHandleOffsetsAndSkipAmbiguousResults() {
        assertEquals(mhz(2112.4), cellularFrequency("WCDMA", 10562))
        assertEquals(mhz(1932.5), cellularFrequency("WCDMA", 412))
        assertNull(cellularFrequency("WCDMA", 413))
        assertEquals(mhz(743.5), cellularFrequency("WCDMA", 3992))
        assertEquals(mhz(880.0), cellularFrequency("WCDMA", 4400))
        assertNull(cellularBandLabel("WCDMA", emptyList(), 4400))
        assertEquals(mhz(2010.8), cellularFrequency("TD-SCDMA", 10054))
        assertEquals(mhz(925.2), cellularFrequency("GSM", 975))
        assertNull(cellularFrequency("GSM", 600))
        assertNull(cellularFrequency("CDMA", 128))
    }
}
