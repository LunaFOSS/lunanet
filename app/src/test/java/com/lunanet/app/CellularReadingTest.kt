package com.lunanet.app

import android.app.Application
import android.telephony.CellInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class CellularReadingTest {
    @Test fun preservesSeparateMeasurementsAndFullWidthSecondaryCellIdentity() {
        val lte = CellSignalStrengthLteBuilder.newBuilder().setRsrp(-97).setRssi(-71).setRssnr(10).build()
        val nr = CellSignalStrengthNrBuilder.newBuilder().setSsRsrp(-103).setSsRsrq(-11).setSsSinr(0)
            .setCsiRsrp(-114).setTimingAdvance(23).build()
        val signals = SignalStrengthBuilder.newBuilder().setCellSignalStrengths(listOf(lte, nr)).build()
            .radioSignals().associateBy { it.radio }
        assertEquals(-97, signals.getValue("LTE").dbm)
        assertEquals(-71, signals.getValue("LTE").rssi)
        assertEquals(10, signals.getValue("LTE").snr)
        val cell = CellInfoNrBuilder.newBuilder().setCellSignalStrength(nr)
            .setCellIdentity(CellIdentityNrBuilder.newBuilder().setMcc("001").setMnc("02")
                .setNci(64_000_000_005L).setNrarfcn(640000).setPci(0).setBands(intArrayOf(77, 78)).build())
            .setCellConnectionStatus(CellInfo.CONNECTION_SECONDARY_SERVING).setTimeStampNanos(9_876_543_210)
            .build().radioCell()!!
        assertEquals(CellInfo.CONNECTION_SECONDARY_SERVING, cell.role)
        assertEquals("64000000005", cell.cellId)
        assertEquals("00102", cell.operator)
        assertEquals(0, cell.pci)
        assertEquals(listOf(77, 78), cell.bands)
        assertEquals(9876L, cell.stampMs)
        assertEquals(signals.getValue("5G NR"), cell.signal)
        assertEquals(-103, cell.signal.dbm)
        assertEquals(0, cell.signal.snr)
        assertEquals(23, cell.signal.timingAdvance)
    }

    @Test fun unreportedIdentityAndQualityDoNotHideANeighborsSignal() {
        val cell = CellInfoLteBuilder.newBuilder().setTimeStampNanos(Long.MAX_VALUE)
            .setCellIdentity(CellIdentityLteBuilder.newBuilder().setEarfcn(0).setPci(24).build())
            .setCellSignalStrength(CellSignalStrengthLteBuilder.newBuilder().setRsrp(-110).build())
            .build().radioCell()!!
        assertFalse(cell.registered)
        assertNull(cell.cellId)
        assertNull(cell.operator)
        assertNull(cell.stampMs)
        assertNull(cell.signal.timingAdvance)
        assertNull(cell.signal.snr)
        assertNull(cell.signal.rsrq)
        assertEquals(0, cell.channel)
        assertEquals(-110, cell.signal.dbm)
    }

    @Test @Config(sdk = [29])
    fun androidTenLteUsesNanosecondTimestampsAndTenthsOfADecibel() {
        val cell = CellInfoLteBuilder.newBuilder().setRegistered(true).setTimeStampNanos(8_541_000_000)
            .setCellIdentity(CellIdentityLteBuilder.newBuilder().setCi(43).setBandwidth(15_000).build())
            .setCellSignalStrength(CellSignalStrengthLteBuilder.newBuilder().setRsrp(-92).setRssnr(130).build())
            .build().radioCell()!!
        assertTrue(cell.registered)
        assertEquals(8541L, cell.stampMs)
        assertEquals(15_000, cell.bandwidthKhz)
        assertEquals(13, cell.signal.snr)
        assertTrue(cell.bands.isEmpty())
    }
}
