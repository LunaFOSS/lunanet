package com.lunanet.app

import android.content.Context
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi

@RequiresApi(30)
internal fun wifiStandardName(standard: Int): String? = when (standard) {
    ScanResult.WIFI_STANDARD_LEGACY -> "802.11a/b/g"
    ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4 (802.11n)"
    ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5 (802.11ac)"
    ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6 (802.11ax)"
    ScanResult.WIFI_STANDARD_11AD -> "802.11ad"
    ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7 (802.11be)"
    else -> null
}

@RequiresApi(31)
internal fun wifiSecurityName(type: Int): String? = when (type) {
    WifiInfo.SECURITY_TYPE_OPEN -> "Open"
    WifiInfo.SECURITY_TYPE_WEP -> "WEP"
    WifiInfo.SECURITY_TYPE_PSK -> "WPA/WPA2 Personal"
    WifiInfo.SECURITY_TYPE_SAE -> "WPA3 Personal"
    WifiInfo.SECURITY_TYPE_OWE -> "Enhanced Open (OWE)"
    WifiInfo.SECURITY_TYPE_EAP -> "WPA/WPA2 Enterprise"
    WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> "WPA3 Enterprise"
    WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> "WPA3 Enterprise 192-bit"
    WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2 -> "Passpoint R1/R2"
    WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> "Passpoint R3"
    WifiInfo.SECURITY_TYPE_WAPI_CERT -> "WAPI Certificate"
    WifiInfo.SECURITY_TYPE_WAPI_PSK -> "WAPI PSK"
    WifiInfo.SECURITY_TYPE_DPP -> "DPP"
    else -> null
}

internal data class WifiLink(val ssid: String, val bssid: String?, val frequency: Int, val level: Int?)
internal data class WifiRadio(val link: WifiLink, val fields: NetworkFields)

@Suppress("DEPRECATION")
internal fun Context.wifiDetails(caps: NetworkCapabilities, namesAllowed: Boolean, identified: WifiInfo?): WifiRadio {
    // Before Android 12 the default link may lack transport info. Newer
    // Android versions supply identifiers via the location-aware callback.
    val legacy = if (Build.VERSION.SDK_INT < 31) try {
        getSystemService(WifiManager::class.java)?.connectionInfo
    } catch (_: SecurityException) { null } else null
    val radio = (caps.transportInfo as? WifiInfo) ?: legacy ?: identified
    val identity = if (namesAllowed) identified ?: legacy ?: radio else null
    val name = identity?.ssid?.removeSurrounding("\"")?.takeUnless { it == UNKNOWN_WIFI_NAME }.orEmpty()
    val level = radio?.rssi?.takeIf { it in -126..-1 } ?: caps.signalStrength.takeIf { it in -126..-1 }
    val link = WifiLink(name, usableBssid(identity?.bssid), radio?.frequency ?: 0, level)
    val fields = buildList {
        if (name.isNotBlank()) add("Network name" to name)
        link.bssid?.let { add("BSSID" to it) }
        level?.let { add("Signal" to "$it dBm") }
        if (radio == null) return@buildList
        if (radio.frequency > 0) {
            val mhz = radio.frequency
            add("Frequency" to joinFields(wifiBand(mhz).title, "$mhz MHz"))
            wifiChannel(mhz)?.let { add("Channel" to it.toString()) }
        }
        if (Build.VERSION.SDK_INT >= 30) wifiStandardName(radio.wifiStandard)?.let { add("Standard" to it) }
        if (Build.VERSION.SDK_INT >= 31) wifiSecurityName(radio.currentSecurityType)?.let { add("Security" to it) }
        if (radio.rxLinkSpeedMbps > 0) add("Receive link" to "${radio.rxLinkSpeedMbps} Mbps")
        if (radio.txLinkSpeedMbps > 0) add("Transmit link" to "${radio.txLinkSpeedMbps} Mbps")
        if (radio.rxLinkSpeedMbps <= 0 && radio.txLinkSpeedMbps <= 0 && radio.linkSpeed > 0)
            add("Link speed" to "${radio.linkSpeed} Mbps")
    }
    return WifiRadio(link, fields)
}
