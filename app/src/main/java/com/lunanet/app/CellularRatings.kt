package com.lunanet.app

internal enum class CellularRating(val label: String) {
    POOR("Poor"), FAIR("Fair"), GOOD("Good"), EXCELLENT("Excellent")
}

// Fixed comparison guides, independent of the carrier's bar thresholds. The guide
// documents the source and how Luna handles overlapping boundaries at whole dB.
internal enum class CellularScale(
    val title: String, val unit: String, val fair: Int, val good: Int, val excellent: Int,
) {
    POWER("LTE and 5G power", "dBm", -100, -90, -80),
    QUALITY("Quality", "dB", -19, -15, -10),
    RATIO("Signal to noise", "dB", 1, 13, 20),
    LEGACY("2G and 3G power", "dBm", -100, -85, -70);

    fun rating(value: Int): CellularRating = when {
        value >= excellent -> CellularRating.EXCELLENT
        value >= good -> CellularRating.GOOD
        value >= fair -> CellularRating.FAIR
        else -> CellularRating.POOR
    }
}

internal val RadioSignal.powerScale: CellularScale?
    get() = when (radio) {
        "LTE", "5G NR" -> CellularScale.POWER
        "GSM", "WCDMA", "TD-SCDMA", "CDMA" -> CellularScale.LEGACY
        else -> null
    }
