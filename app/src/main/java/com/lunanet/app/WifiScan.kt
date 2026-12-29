package com.lunanet.app

import android.annotation.SuppressLint
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class WifiAccessPoint(
    val bssid: String,
    val ssid: String,
    val frequency: Int,
    val level: Int,
    val width: Int?,
    val center0: Int,
    val center1: Int,
    val seenMs: Long,
    val standard: String?,
    val security: String,
    val split: Boolean = false,
) {
    val name get() = ssid.ifBlank { "Hidden network" }
    val band get() = wifiBand(frequency)
    val channel get() = wifiChannel(frequency)
    val widthLabel get() = when {
        width == null -> "Unknown width"
        split -> "80 + 80 MHz"
        else -> "$width MHz"
    }
}

private fun ScanResult.securityLabel(): String {
    if (Build.VERSION.SDK_INT >= 33) {
        val names = securityTypes.map { wifiSecurityName(it) }.filterNotNull().distinct()
        if (names.isNotEmpty()) return names.joinToString(" / ")
    }
    // Earlier Android versions only expose the advertised capability strings.
    val flags = capabilities.orEmpty().uppercase()
    return when {
        "WEP" in flags -> "WEP"
        "WAPI" in flags -> "WAPI"
        "OWE_TRANSITION" in flags -> "Open / Enhanced Open (OWE)"
        "OWE" in flags -> "Enhanced Open (OWE)"
        "SAE" in flags && "PSK" in flags -> "WPA2 / WPA3 Personal"
        "SAE" in flags -> "WPA3 Personal"
        "EAP" in flags -> "Enterprise"
        "PSK" in flags -> "WPA/WPA2 Personal"
        flags == "[ESS]" -> "Open"
        else -> "Unknown"
    }
}

@Suppress("DEPRECATION")
private fun ScanResult.point(nowMs: Long): WifiAccessPoint? {
    val address = usableBssid(BSSID) ?: return null
    // ScanResult.timestamp is microseconds since boot. Reading the cache again
    // must never make an old observation look like a new measurement.
    val seen = timestamp / 1_000
    if (seen !in 1..nowMs || frequency <= 0 || level !in -126..-1) return null
    val width = when (channelWidth) {
        ScanResult.CHANNEL_WIDTH_20MHZ -> 20
        ScanResult.CHANNEL_WIDTH_40MHZ -> 40
        ScanResult.CHANNEL_WIDTH_80MHZ -> 80
        ScanResult.CHANNEL_WIDTH_160MHZ, ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160
        ScanResult.CHANNEL_WIDTH_320MHZ -> 320
        else -> null
    }
    val split = channelWidth == ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ
    val ssid = SSID.orEmpty().filterNot(Char::isISOControl).takeUnless { it == UNKNOWN_WIFI_NAME }.orEmpty()
    val standard = if (Build.VERSION.SDK_INT >= 30) wifiStandardName(wifiStandard) else null
    return WifiAccessPoint(address, ssid, frequency, level, width, centerFreq0, if (split) centerFreq1 else 0,
        seen, standard, securityLabel(), split)
}

internal fun wifiAccessPoints(results: List<ScanResult>, nowMs: Long) =
    results.mapNotNull { it.point(nowMs) }.sortedByDescending { it.seenMs }.distinctBy { it.bssid }

internal enum class ScanAvailability(val hint: String) {
    READY(""), DISABLED("Turn on Wi-Fi to see nearby networks."),
    UNAVAILABLE("Android couldn’t provide Wi-Fi readings."), DENIED("Android denied access to Wi-Fi scans.")
}

internal data class WifiScan(
    val access: WifiAccess?,
    val availability: ScanAvailability = ScanAvailability.READY,
    val points: List<WifiAccessPoint>? = null,
    val requested: Boolean? = null,
) {
    val restricted get() = access != null || availability == ScanAvailability.DENIED
    val available get() = access == null && availability == ScanAvailability.READY
}

// Only the analyzer's foreground session may ask Android for a new scan.
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
internal suspend fun NetApplication.wifiScan(enabled: Boolean, readCache: Boolean, request: Boolean): WifiScan {
    fun missingAccess() = wifiNameAccess(enabled && settings.value?.optBoolean("readWifi") == true)
    return try {
        missingAccess()?.let { return WifiScan(it) }
        val manager = getSystemService(WifiManager::class.java) ?: return WifiScan(null, ScanAvailability.UNAVAILABLE)
        if (!manager.isWifiEnabled) return WifiScan(null, ScanAvailability.DISABLED)
        val points = if (readCache) wifiAccessPoints(manager.scanResults, SystemClock.elapsedRealtime()) else null
        if (readCache) missingAccess()?.let { return WifiScan(it) }
        if (!request) return WifiScan(null, points = points)
        // A cache read may outlive this visit. Keep readable results even
        // when Android refuses the separate request for an active scan.
        currentCoroutineContext().ensureActive()
        val started = try { manager.startScan() } catch (_: RuntimeException) { false }
        WifiScan(null, points = points, requested = started)
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        WifiScan(null, ScanAvailability.DENIED)
    } catch (_: RuntimeException) {
        WifiScan(null, ScanAvailability.UNAVAILABLE)
    }
}
