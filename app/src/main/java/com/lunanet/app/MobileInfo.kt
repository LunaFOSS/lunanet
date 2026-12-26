package com.lunanet.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.*
import java.util.concurrent.CancellationException

// Each modem read can fail independently during a handover or SIM change.
private inline fun <T> radioValue(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: RuntimeException) {
    null
}

private fun Context.dataRadio(caps: NetworkCapabilities): TelephonyManager? {
    val feature = if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS
        else PackageManager.FEATURE_TELEPHONY
    if (!packageManager.hasSystemFeature(feature)) return null
    // The default voice SIM can differ from the one carrying data.
    val id = if (Build.VERSION.SDK_INT >= 30) {
        (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
            ?.takeIf(SubscriptionManager::isUsableSubscriptionId) ?: SubscriptionManager.getActiveDataSubscriptionId()
    } else SubscriptionManager.getDefaultDataSubscriptionId()
    if (!SubscriptionManager.isUsableSubscriptionId(id)) return null
    return getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id)
}

internal fun Context.mobileDetails(caps: NetworkCapabilities): List<Pair<String, String>> = buildList {
    val radio = radioValue { dataRadio(caps) }
    val carrier = radioValue { radio?.networkOperatorName }?.trim()
    if (!carrier.isNullOrBlank()) add("Carrier" to carrier)
    add("Roaming" to if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)) "No" else "Yes")
    if (radio == null) return@buildList
    val operator = radioValue { radio.networkOperator }.orEmpty()
    if (operator.length in 5..6 && operator.all { it in '0'..'9' }) {
        add("MCC / MNC" to "${operator.take(3)} / ${operator.drop(3)}")
    }
    // LTE and NR readings can coexist. Neither identifies which radio carries data.
    for (cell in radioValue { radio.signalStrength?.cellSignalStrengths }.orEmpty()) {
        val dbm = cell.dbm
        if (dbm !in -160..-1) continue
        val label = when (cell) {
            is CellSignalStrengthNr -> "5G NR"
            is CellSignalStrengthLte -> "LTE"
            is CellSignalStrengthWcdma -> "WCDMA"
            is CellSignalStrengthGsm -> "GSM"
            is CellSignalStrengthTdscdma -> "TD-SCDMA"
            is CellSignalStrengthCdma -> "CDMA"
            else -> continue
        }
        add("$label signal" to "$dbm dBm")
    }
}
