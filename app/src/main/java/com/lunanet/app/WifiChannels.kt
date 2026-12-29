package com.lunanet.app

import kotlin.math.abs
import kotlin.math.pow

internal enum class WifiBand(val title: String) {
    BAND_24("2.4 GHz"), BAND_5("5 GHz"), BAND_6("6 GHz"), BAND_60("60 GHz"), OTHER("Other");

    val widths: List<Int> get() = when (this) {
        BAND_24 -> listOf(20)
        BAND_5 -> listOf(20, 40, 80, 160)
        BAND_6 -> listOf(20, 40, 80, 160, 320)
        BAND_60, OTHER -> emptyList()
    }
}

internal fun wifiBand(mhz: Int): WifiBand = when (mhz) {
    in 2400..2500 -> WifiBand.BAND_24
    in 4900..5924 -> WifiBand.BAND_5
    in 5925..7125 -> WifiBand.BAND_6
    in 58320..70200 -> WifiBand.BAND_60
    else -> WifiBand.OTHER
}

// Channel 14 and 6 GHz operating class 136 fall outside the usual 5 MHz spacing.
internal fun wifiChannel(mhz: Int): Int? = when {
    mhz == 2484 -> 14
    mhz == 5935 -> 2
    mhz in 2412..2472 && (mhz - 2407) % 5 == 0 -> (mhz - 2407) / 5
    mhz in 5160..5885 && mhz % 5 == 0 -> (mhz - 5000) / 5
    mhz in 5955..7115 && mhz % 5 == 0 && mhz != 5960 -> (mhz - 5950) / 5
    mhz in 58320..69120 && (mhz - 58320) % 2160 == 0 -> (mhz - 58320) / 2160 + 1
    else -> null
}

internal data class WifiChannelBlock(val center: Int, val width: Int) {
    val low = center - width / 2
    val high = center + width / 2

    fun overlap(other: WifiChannelBlock) = (minOf(high, other.high) - maxOf(low, other.low)).coerceAtLeast(0)

    // Name bonded blocks by their first and last primary channels, as shown on routers.
    val channels: String get() = if (width == 20) wifiChannel(center).toString()
        else "${wifiChannel(low + 10)}–${wifiChannel(high - 10)}"
}

// Android reports the primary frequency even when the access point uses several
// channels. A missing center leaves the primary as our only reliable segment.
internal fun WifiAccessPoint.channelBlocks(): List<WifiChannelBlock> {
    val primary = listOf(WifiChannelBlock(frequency, 20))
    val span = if (split) 80 else width ?: return primary
    if (span !in listOf(40, 80, 160, 320) || wifiBand(center0) != band) return primary
    val offset = abs(frequency - center0)
    if (offset >= span / 2 || offset % 20 != 10) return primary
    val first = WifiChannelBlock(center0, span)
    if (split && wifiBand(center1) == band && abs(center1 - center0) >= 80)
        return listOf(first, WifiChannelBlock(center1, 80))
    return listOf(first)
}

internal data class WifiSignal(val point: WifiAccessPoint) {
    val blocks = point.channelBlocks()
    val incomplete = blocks.sumOf { it.width } != point.width
}

private fun WifiBand.candidates(width: Int): List<WifiChannelBlock> {
    if (width !in widths) return emptyList()
    if (this == WifiBand.BAND_24) return listOf(2412, 2437, 2462).map { WifiChannelBlock(it, 20) }
    // Each range starts a new alignment for bonded channels. Wi-Fi 7 has
    // two interleaved sets of 320 MHz blocks, offset by 160 MHz.
    val ranges = if (this == WifiBand.BAND_5) listOf(5170..5330, 5490..5730, 5735..5835)
        else listOf(5945..7125)
    return ranges.flatMap { range ->
        (range.first..range.last - width step minOf(width, 160)).map { WifiChannelBlock(it + width / 2, width) }
    }
}

internal data class WifiChannelEstimate(
    val block: WifiChannelBlock, val count: Int, val strongest: Int?, val score: Double, val current: Boolean,
)

internal fun channelEstimates(
    band: WifiBand, width: Int, signals: List<WifiSignal>, connected: String?,
): List<WifiChannelEstimate> {
    val current = signals.firstOrNull { it.point.bssid == connected }
    val neighbors = signals.filter { it.point.band == band && it.point.bssid != connected }
    if (neighbors.isEmpty()) return emptyList()
    return band.candidates(width).map { candidate ->
        var count = 0
        var strongest: Int? = null
        var score = 0.0
        for (signal in neighbors) {
            val overlap = signal.blocks.sumOf { candidate.overlap(it) }
            if (overlap == 0) continue
            count++
            val level = signal.point.level
            strongest = maxOf(strongest ?: level, level)
            // Relative ranking only. A 10 dB increase doubles the weight so
            // several weaker neighbors still count beside a strong signal.
            score += 2.0.pow(level / 10.0) * overlap / width
        }
        val connectedHere = current != null && !current.incomplete && candidate in current.blocks
        WifiChannelEstimate(candidate, count, strongest, score, connectedHere)
    }.sortedWith(compareBy<WifiChannelEstimate> { it.score }.thenByDescending { it.current })
}
