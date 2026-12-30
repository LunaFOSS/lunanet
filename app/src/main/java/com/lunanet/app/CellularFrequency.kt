package com.lunanet.app

import java.text.NumberFormat

// Android supplies downlink channel numbers. Keep the calculations in kHz
// so the 5G raster and fractional MHz offsets remain exact.
private class Downlink(
    val band: String, val channels: IntProgression, val firstKhz: Int, val spacingKhz: Int,
) {
    fun matches(channel: Int) = channel in channels.first..channels.last &&
        (channel - channels.first) % channels.step == 0

    fun frequency(channel: Int) = firstKhz + (channel - channels.first) * spacingKhz
}

// 3GPP TS 36.101 §5.7.3. Each block starts a new 100 kHz raster.
private fun lte(band: Int, channels: IntRange, firstKhz: Int) = Downlink("B$band", channels, firstKhz, 100)

private val lteDownlinks = listOf(
    lte(1, 0..599, 2_110_000),
    lte(2, 600..1199, 1_930_000),
    lte(3, 1200..1949, 1_805_000),
    lte(4, 1950..2399, 2_110_000),
    lte(5, 2400..2649, 869_000),
    lte(6, 2650..2749, 875_000),
    lte(7, 2750..3449, 2_620_000),
    lte(8, 3450..3799, 925_000),
    lte(9, 3800..4149, 1_844_900),
    lte(10, 4150..4749, 2_110_000),
    lte(11, 4750..4949, 1_475_900),
    lte(12, 5010..5179, 729_000),
    lte(13, 5180..5279, 746_000),
    lte(14, 5280..5379, 758_000),
    lte(17, 5730..5849, 734_000),
    lte(18, 5850..5999, 860_000),
    lte(19, 6000..6149, 875_000),
    lte(20, 6150..6449, 791_000),
    lte(21, 6450..6599, 1_495_900),
    lte(22, 6600..7399, 3_510_000),
    lte(23, 7500..7699, 2_180_000),
    lte(24, 7700..8039, 1_525_000),
    lte(25, 8040..8689, 1_930_000),
    lte(26, 8690..9039, 859_000),
    lte(27, 9040..9209, 852_000),
    lte(28, 9210..9659, 758_000),
    lte(29, 9660..9769, 717_000),
    lte(30, 9770..9869, 2_350_000),
    lte(31, 9870..9919, 462_500),
    lte(32, 9920..10359, 1_452_000),
    lte(33, 36000..36199, 1_900_000),
    lte(34, 36200..36349, 2_010_000),
    lte(35, 36350..36949, 1_850_000),
    lte(36, 36950..37549, 1_930_000),
    lte(37, 37550..37749, 1_910_000),
    lte(38, 37750..38249, 2_570_000),
    lte(39, 38250..38649, 1_880_000),
    lte(40, 38650..39649, 2_300_000),
    lte(41, 39650..41589, 2_496_000),
    lte(42, 41590..43589, 3_400_000),
    lte(43, 43590..45589, 3_600_000),
    lte(44, 45590..46589, 703_000),
    lte(45, 46590..46789, 1_447_000),
    lte(46, 46790..54539, 5_150_000),
    lte(47, 54540..55239, 5_855_000),
    lte(48, 55240..56739, 3_550_000),
    lte(49, 56740..58239, 3_550_000),
    lte(50, 58240..59089, 1_432_000),
    lte(51, 59090..59139, 1_427_000),
    lte(52, 59140..60139, 3_300_000),
    lte(53, 60140..60254, 2_483_500),
    lte(54, 60255..60304, 1_670_000),
    lte(65, 65536..66435, 2_110_000),
    lte(66, 66436..67335, 2_110_000),
    lte(67, 67336..67535, 738_000),
    lte(68, 67536..67835, 753_000),
    lte(69, 67836..68335, 2_570_000),
    lte(70, 68336..68585, 1_995_000),
    lte(71, 68586..68935, 617_000),
    lte(72, 68936..68985, 461_000),
    lte(73, 68986..69035, 460_000),
    lte(74, 69036..69465, 1_475_000),
    lte(75, 69466..70315, 1_432_000),
    lte(76, 70316..70365, 1_427_000),
    lte(85, 70366..70545, 728_000),
    lte(87, 70546..70595, 420_000),
    lte(88, 70596..70645, 422_000),
    lte(103, 70646..70655, 757_000),
    lte(106, 70656..70705, 935_000),
)

// 3GPP TS 25.101 §5.4. Additional UARFCNs fall between the main raster points.
private fun utra(band: String, channels: IntProgression, offsetKhz: Int = 0) =
    Downlink(band, channels, offsetKhz + channels.first * 200, 200)

private val wcdmaDownlinks = listOf(
    utra("I", 10562..10838),
    utra("II", 9662..9938), utra("II", 412..687 step 25, 1_850_100),
    utra("III", 1162..1513, 1_575_000),
    utra("IV", 1537..1738, 1_805_000), utra("IV", 1887..2087 step 25, 1_735_100),
    utra("V", 4357..4458),
    utra("V", 1007..1032 step 25, 670_100), utra("V", 1012..1087 step 25, 670_100),
    utra("VI", 4387..4413), utra("VI", 1037..1062 step 25, 670_100),
    utra("VII", 2237..2563, 2_175_000), utra("VII", 2587..2912 step 25, 2_105_100),
    utra("VIII", 2937..3088, 340_000),
    utra("IX", 9237..9387),
    utra("X", 3112..3388, 1_490_000), utra("X", 3412..3687 step 25, 1_430_100),
    utra("XI", 3712..3787, 736_000),
    utra("XII", 3842..3903, -37_000), utra("XII", 3932..3957 step 25, -54_900),
    utra("XII", 3962..3987 step 25, -54_900), utra("XII", 3992..3992, -54_900),
    utra("XIII", 4017..4043, -55_000), utra("XIII", 4067..4092 step 25, -64_900),
    utra("XIV", 4117..4143, -63_000), utra("XIV", 4167..4192 step 25, -72_900),
    utra("XIX", 712..763, 735_000), utra("XIX", 787..837 step 25, 720_100),
    utra("XX", 4512..4638, -109_000),
    utra("XXI", 862..912, 1_326_000),
    utra("XXII", 4662..5038, 2_580_000),
    utra("XXV", 5112..5413, 910_000), utra("XXV", 6292..6592 step 25, 674_100),
    utra("XXVI", 5762..5913, -291_000),
    utra("XXVI", 5937..6087 step 25, -325_900), utra("XXVI", 5992..6067 step 25, -325_900),
    utra("XXXII", 6617..6813, 131_000), utra("XXXII", 6837..7012 step 25, 87_100),
)

// 3GPP TS 25.102 §5.4.4.2. Several bands share the same frequencies.
private val tdDownlinks = listOf(
    utra("A", 9504..9596), utra("A", 10054..10121),
    utra("B", 9254..9546), utra("B", 9654..9946),
    utra("C", 9554..9646), utra("D", 12854..13096), utra("E", 11504..11996), utra("F", 9404..9596),
)

// 3GPP TS 45.005 §2. Omit 512–810 because DCS and PCS use different frequencies.
private val gsmDownlinks = listOf(
    Downlink("GSM 900", 0..124, 935_000, 200),
    Downlink("GSM 900", 940..1023, 918_200, 200),
    Downlink("GSM 850", 128..251, 869_200, 200),
    Downlink("GSM 450", 259..293, 460_600, 200),
    Downlink("GSM 480", 306..340, 489_000, 200),
    Downlink("DCS 1800", 811..885, 1_865_000, 200),
)

private fun downlinks(radio: String) = when (radio) {
    "LTE" -> lteDownlinks
    "WCDMA" -> wcdmaDownlinks
    "TD-SCDMA" -> tdDownlinks
    "GSM" -> gsmDownlinks
    else -> emptyList()
}

// The NR global raster (3GPP TS 38.104 §5.4.2.1) gives a reference
// frequency even when multiple operating bands could use the same channel.
private fun nrReferenceKhz(channel: Int): Int? = when (channel) {
    in 1..599999 -> channel * 5
    in 600000..2016666 -> 3_000_000 + (channel - 600000) * 15
    in 2016667..3279165 -> 24_250_080 + (channel - 2016667) * 60
    else -> null
}

internal fun cellularFrequency(radio: String, channel: Int): String? {
    val khz = if (radio == "5G NR") nrReferenceKhz(channel)
        else downlinks(radio).firstOrNull { it.matches(channel) }?.frequency(channel)
    return khz?.let { NumberFormat.getNumberInstance().format(it / 1000.0) + " MHz" }
}

internal fun cellularBandLabel(radio: String, bands: List<Int>, channel: Int?): String? {
    val reported = bands.filter { it in 1 until Int.MAX_VALUE }.distinct()
    if (reported.isNotEmpty() && (radio == "LTE" || radio == "5G NR")) {
        val prefix = if (radio == "LTE") "B" else "n"
        return reported.joinToString { "$prefix$it" }
    }
    if (channel == null) return null
    return downlinks(radio).singleOrNull { it.matches(channel) }?.let { "${it.band} (inferred)" }
}
