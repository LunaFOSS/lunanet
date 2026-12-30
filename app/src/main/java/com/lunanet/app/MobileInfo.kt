package com.lunanet.app

import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.os.Build
import android.telephony.*
import java.util.concurrent.CancellationException

// Each modem read can fail independently during a handover or SIM change.
internal inline fun <T> radioValue(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: RuntimeException) {
    null
}

internal fun Context.supportsCellular(): Boolean {
    val feature = if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_RADIO_ACCESS
        else PackageManager.FEATURE_TELEPHONY
    return packageManager.hasSystemFeature(feature)
}

// The default voice SIM can differ from the one carrying data.
internal fun dataSubscription(caps: NetworkCapabilities?): Int? {
    val id = if (Build.VERSION.SDK_INT >= 30) {
        (caps?.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
            ?.takeIf(SubscriptionManager::isUsableSubscriptionId) ?: SubscriptionManager.getActiveDataSubscriptionId()
    } else SubscriptionManager.getDefaultDataSubscriptionId()
    return id.takeIf(SubscriptionManager::isUsableSubscriptionId)
}

internal fun String.operatorLabel(): String =
    if (length in 5..6 && all { it in '0'..'9' }) "${take(3)} / ${drop(3)}" else ""

internal fun Context.mobileDetails(caps: NetworkCapabilities): List<Pair<String, String>> = buildList {
    val radio = radioValue {
        if (supportsCellular()) dataSubscription(caps)?.let {
            getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(it)
        } else null
    }
    val carrier = radioValue { radio?.networkOperatorName }?.trim()
    if (!carrier.isNullOrBlank()) add("Carrier" to carrier)
    add("Roaming" to if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)) "No" else "Yes")
    if (radio == null) return@buildList
    val operator = radioValue { radio.networkOperator }.orEmpty().operatorLabel()
    if (operator.isNotEmpty()) add("MCC / MNC" to operator)
    // LTE and NR readings can coexist. Neither identifies which radio carries data.
    for (signal in radioValue { radio.signalStrength?.radioSignals() }.orEmpty()) {
        signal.dbm?.let { add("${signal.radio} signal" to "$it dBm") }
    }
}
