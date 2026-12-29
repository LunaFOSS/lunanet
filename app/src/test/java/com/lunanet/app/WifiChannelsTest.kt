package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

internal class WifiChannelsTest {
    private fun signal(frequency: Int, level: Int, width: Int = 20, center0: Int = 0, center1: Int = 0, id: String = "neighbor") =
        WifiSignal(WifiAccessPoint(id, "Guest", frequency, level, width, center0, center1, 1L, null, "Open", split = center1 > 0))

    @Test fun exceptionalChannelNumbersAndBandBoundariesAreNotRoundedToAdjacentChannels() {
        assertEquals(14, wifiChannel(2484))
        assertEquals(2, wifiChannel(5935))
        assertEquals(WifiBand.BAND_6, wifiBand(5935))
        assertEquals(1, wifiChannel(5955))
        assertEquals(233, wifiChannel(7115))
        assertEquals(6, wifiChannel(69120))
        assertNull(wifiChannel(2413))
        assertNull(wifiChannel(5925))
    }

    @Test fun excludesOnlyConnectedRadioAndWeightsPartialOverlapBySignalStrength() {
        val current = signal(2462, -27, id = "connected")
        val sameName = signal(2462, -70, id = "mesh")
        val strong = signal(2417, -40)
        val ranking = channelEstimates(WifiBand.BAND_24, 20, listOf(current, sameName, strong), "connected")
        // The strong signal covers 15 MHz of channel 1. It stops at the edge of channel 6.
        assertEquals(listOf("6", "11", "1"), ranking.map { it.block.channels })
        assertEquals(0, ranking.first().count)
        assertTrue(ranking[1].current)
        assertEquals(-70, ranking[1].strongest)
        assertEquals(1, ranking[1].count)
        assertEquals(6.0, ranking[2].score / ranking[1].score, 1e-6)
        assertTrue(channelEstimates(WifiBand.BAND_24, 20, listOf(current), "connected").isEmpty())
    }

    @Test fun missingCenterDoesNotInventWhichSideOfThePrimaryIsOccupied() {
        val uncertain = signal(5180, -48, width = 80)
        val misaligned = signal(5180, -48, width = 80, center0 = 5180)
        for (sample in listOf(uncertain, misaligned)) {
            assertTrue(sample.incomplete)
            val ranking = channelEstimates(WifiBand.BAND_5, 20, listOf(sample), null)
            assertEquals("36", ranking.single { it.count > 0 }.block.channels)
        }
    }

    @Test fun splitChannelsLeaveTheGapClearAndDoNotDoubleCountTheAccessPoint() {
        val split = signal(5180, -50, 160, 5210, 5530)
        assertFalse(split.incomplete)
        val ranking = channelEstimates(WifiBand.BAND_5, 80, listOf(split), null)
        assertEquals(setOf("36–48", "100–112"), ranking.filter { it.count > 0 }.map { it.block.channels }.toSet())
        assertEquals(0, ranking.single { it.block.channels == "52–64" }.count)
        val adjacent = signal(5180, -50, 160, 5210, 5290)
        val wide = channelEstimates(WifiBand.BAND_5, 160, listOf(adjacent), null)
        assertEquals(1, wide.single { it.block.channels == "36–64" }.count)
    }

    @Test fun wifiSevenIncludesBothAlignmentsAndPrefersCurrentBlockWhenTied() {
        val current = signal(6275, -48, 320, center0 = 6425, id = "here")
        val neighbor = signal(5955, -51, 320, center0 = 6105)
        val ranking = channelEstimates(WifiBand.BAND_6, 320, listOf(current, neighbor), "here")
        assertTrue(ranking.first().current)
        assertEquals("65–125", ranking.first().block.channels)
        assertEquals("33–93", ranking[ranking.lastIndex - 1].block.channels)
        assertEquals("1–61", ranking.last().block.channels)
        assertEquals(2, ranking.count { it.count > 0 })
    }
}
