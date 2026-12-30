package com.lunanet.app

import android.os.Build
import android.telephony.*
import kotlin.math.roundToInt

internal data class RadioSignal(
    val radio: String,
    val dbm: Int?,
    val rsrq: Int? = null,
    val snr: Int? = null,
    val rssi: Int? = null,
    val timingAdvance: Int? = null,
    val androidLevel: Int? = null,
)

internal data class RadioCell(
    val signal: RadioSignal,
    val registered: Boolean,
    val role: Int,
    val stampMs: Long?,
    val operator: String?,
    val cellId: String?,
    val area: Int?,
    val pci: Int?,
    val channel: Int?,
    val bands: List<Int>,
    val bandwidthKhz: Int? = null,
)

private fun Int.reading(range: IntRange) = takeIf { it in range }
private fun Int.identifier() = takeIf { it >= 0 && it != CellInfo.UNAVAILABLE }

private fun CellSignalStrength.radioSignal(): RadioSignal? {
    val bars = level.reading(0..4)
    return when (this) {
        is CellSignalStrengthLte -> RadioSignal(
            "LTE", rsrp.reading(-140..-43), rsrq.reading(-34..3),
            // Android 10 exposed tenths of a dB. Android 11 normalized this to dB.
            if (Build.VERSION.SDK_INT == 29) rssnr.reading(-200..300)?.let { (it / 10.0).roundToInt() }
            else rssnr.reading(-20..30),
            rssi.reading(-113..-51), timingAdvance.reading(0..1282), bars,
        )
        is CellSignalStrengthNr -> RadioSignal(
            "5G NR", ssRsrp.reading(-156..-31), ssRsrq.reading(-43..20), ssSinr.reading(-23..40),
            // Despite the API name this is a timing advance command index.
            timingAdvance = if (Build.VERSION.SDK_INT >= 34) timingAdvanceMicros.reading(0..3846) else null,
            androidLevel = bars,
        )
        is CellSignalStrengthGsm -> RadioSignal("GSM", dbm.reading(-113..-51),
            timingAdvance = timingAdvance.reading(0..219), androidLevel = bars)
        is CellSignalStrengthWcdma -> RadioSignal("WCDMA", dbm.reading(-120..-24), androidLevel = bars)
        is CellSignalStrengthTdscdma -> RadioSignal("TD-SCDMA", dbm.reading(-120..-24), androidLevel = bars)
        is CellSignalStrengthCdma -> RadioSignal("CDMA", dbm.reading(-160..-1), androidLevel = bars)
        else -> null
    }
}

internal fun SignalStrength.radioSignals(): List<RadioSignal> = cellSignalStrengths.mapNotNull { reading ->
    reading.radioSignal()?.takeIf { it.dbm != null || it.rsrq != null || it.snr != null || it.rssi != null }
}

private fun plmn(mcc: String?, mnc: String?): String? {
    if (mcc == null || mcc.length != 3 || mnc == null || mnc.length !in 2..3) return null
    return (mcc + mnc).takeIf { code -> code.all { it in '0'..'9' } }
}

@Suppress("DEPRECATION")
internal fun CellInfo.radioCell(): RadioCell? {
    // An unset modem timestamp is Long.MAX_VALUE nanoseconds. Android 11+
    // also divides this sentinel by a million when returning milliseconds.
    val elapsed = if (Build.VERSION.SDK_INT >= 30) timestampMillis else timeStamp / 1_000_000
    val stamp = elapsed.takeIf { it in 1 until Long.MAX_VALUE / 1_000_000 }
    fun read(
        strength: CellSignalStrength, operator: String?, id: String?, area: Int, pci: Int? = null,
        channel: Int? = null, bands: IntArray? = null, bandwidth: Int? = null,
    ): RadioCell? {
        val signal = strength.radioSignal() ?: return null
        return RadioCell(signal, isRegistered, cellConnectionStatus, stamp, operator, id,
            area.identifier(), pci?.identifier(), channel?.identifier(),
            bands?.filter { it > 0 && it != CellInfo.UNAVAILABLE }?.distinct().orEmpty(),
            bandwidth?.reading(1..20_000))
    }

    // On Android 10 the getters are available only on the concrete CellInfo types.
    return when (this) {
        is CellInfoLte -> with(cellIdentity) {
            read(cellSignalStrength, plmn(mccString, mncString), ci.identifier()?.toString(), tac, pci, earfcn,
                if (Build.VERSION.SDK_INT >= 30) bands else null, bandwidth)
        }
        is CellInfoNr -> {
            val nr = cellIdentity as? CellIdentityNr ?: return null
            val id = nr.nci.takeIf { it in 0 until (1L shl 36) }
            read(cellSignalStrength, plmn(nr.mccString, nr.mncString), id?.toString(), nr.tac, nr.pci, nr.nrarfcn,
                if (Build.VERSION.SDK_INT >= 30) nr.bands else null)
        }
        is CellInfoGsm -> with(cellIdentity) {
            read(cellSignalStrength, plmn(mccString, mncString), cid.identifier()?.toString(), lac, bsic, arfcn)
        }
        is CellInfoWcdma -> with(cellIdentity) {
            read(cellSignalStrength, plmn(mccString, mncString), cid.identifier()?.toString(), lac, psc, uarfcn)
        }
        is CellInfoTdscdma -> with(cellIdentity) {
            read(cellSignalStrength, plmn(mccString, mncString), cid.identifier()?.toString(), lac, cpid, uarfcn)
        }
        is CellInfoCdma -> with(cellIdentity) {
            read(cellSignalStrength, null, basestationId.identifier()?.toString(), networkId)
        }
        else -> null
    }
}
