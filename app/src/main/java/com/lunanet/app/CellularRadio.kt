package com.lunanet.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.telephony.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class CellularAccess(val cells: Boolean = false, val sims: Boolean = false)

internal fun Context.cellularAccess(cfg: Doc?): CellularAccess {
    fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    return CellularAccess(
        cfg?.optBoolean("readCells") == true && allowed(Manifest.permission.ACCESS_FINE_LOCATION) &&
            radioValue { getSystemService(LocationManager::class.java)?.isLocationEnabled } == true,
        cfg?.optBoolean("readSims") == true && allowed(Manifest.permission.READ_PHONE_STATE),
    )
}

internal data class CellularSim(
    val id: Int,
    val dataSim: Boolean?,
    val slot: Int? = null,
    val embedded: Boolean? = null,
    val carrier: String = "",
    val operator: String = "",
    val roaming: Boolean? = null,
    val service: String? = null,
    val dataRadio: String? = null,
    val signals: List<RadioSignal> = emptyList(),
    val signalStamp: Long? = null,
)

internal data class CellularReport(
    val access: CellularAccess,
    val network: LinkType,
    val sims: List<CellularSim>,
    val supported: Boolean = true,
    val simListAvailable: Boolean = true,
)

private fun Int.serviceLabel() = when (this) {
    ServiceState.STATE_IN_SERVICE -> "In service"
    ServiceState.STATE_OUT_OF_SERVICE -> "Out of service"
    ServiceState.STATE_EMERGENCY_ONLY -> "Emergency calls only"
    ServiceState.STATE_POWER_OFF -> "Radio off"
    else -> null
}

@Suppress("DEPRECATION")
private fun Int.radioLabel() = when (this) {
    TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
    TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
    TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
    TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
    TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
    TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
    TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
    TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
    TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
    TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
    TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
    TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
    TelephonyManager.NETWORK_TYPE_CDMA -> "CDMA"
    TelephonyManager.NETWORK_TYPE_1xRTT -> "1xRTT"
    TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
    TelephonyManager.NETWORK_TYPE_EVDO_B -> "EV-DO"
    TelephonyManager.NETWORK_TYPE_EHRPD -> "eHRPD"
    else -> null
}

private fun Context.radioFor(id: Int) = radioValue {
    getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id)
}

@SuppressLint("MissingPermission") // Both the user's opt-in and Android grants are checked in cellularAccess.
internal fun NetApplication.cellularReport(): CellularReport? {
    val access = cellularAccess(settings.value)
    val net = radioValue { connectivity.activeNetwork }
    val caps = net?.let { radioValue { connectivity.getNetworkCapabilities(it) } }
    val type = caps?.linkType() ?: if (net == null) LinkType.OFFLINE else LinkType.UNAVAILABLE
    if (!supportsCellular()) return CellularReport(access, type, emptyList(), supported = false)
    fun dataSim() = radioValue { dataSubscription(caps?.takeIf { type == LinkType.MOBILE }) }
    val data = dataSim()
    val subscriptions = if (access.sims) radioValue {
        getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList
            ?.filter { SubscriptionManager.isUsableSubscriptionId(it.subscriptionId) }
            ?.sortedBy { it.simSlotIndex }?.associateBy { it.subscriptionId }
    } else null
    // Some carriers hide subscriptions. Keep a known data SIM available even if the list omits it.
    val ids = subscriptions.orEmpty().keys + listOfNotNull(data)
    val sims = ids.map { id ->
        val info = subscriptions?.get(id)
        val radio = radioFor(id)
        val strength = radioValue { radio?.signalStrength }
        val service = if (access.sims && access.cells) radioValue {
            if (Build.VERSION.SDK_INT >= 33) radio?.getServiceState(TelephonyManager.INCLUDE_LOCATION_DATA_NONE)
            else radio?.serviceState
        } else null
        CellularSim(
            id, data?.let { it == id }, info?.simSlotIndex?.takeIf { it >= 0 }, info?.isEmbedded,
            carrier = radioValue { radio?.networkOperatorName }.orEmpty().trim()
                .ifEmpty { info?.carrierName?.toString().orEmpty().trim() },
            operator = radioValue { radio?.networkOperator }.orEmpty().operatorLabel(),
            roaming = radioValue { radio?.isNetworkRoaming },
            service = service?.state?.serviceLabel(),
            dataRadio = if (access.sims) radioValue { radio?.dataNetworkType?.radioLabel() } else null,
            signals = radioValue { strength?.radioSignals() }.orEmpty(),
            signalStamp = if (Build.VERSION.SDK_INT >= 30) strength?.timestampMillis?.takeIf { it > 0 } else null,
        )
    }
    // A handoff during the modem calls can mix the previous link with the new data SIM.
    if (net != radioValue { connectivity.activeNetwork } || data != dataSim() ||
        access != cellularAccess(settings.value)) return null
    return CellularReport(access, type, sims, simListAvailable = !access.sims || !subscriptions.isNullOrEmpty())
}

// allCellInfo combines radios from every SIM. Ask each subscription independently.
@SuppressLint("MissingPermission")
internal suspend fun NetApplication.requestCells(id: Int, expected: CellularAccess): List<RadioCell>? {
    val radio = radioFor(id) ?: return null
    if (!expected.cells || cellularAccess(settings.value) != expected) return null
    val cells = withTimeoutOrNull(8_000) {
        suspendCancellableCoroutine<List<CellInfo>?> { result ->
            val callback = object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: List<CellInfo>) = result.resume(cellInfo)
                override fun onError(errorCode: Int, detail: Throwable?) = result.resume(null)
            }
            if (radioValue { radio.requestCellInfoUpdate(mainExecutor, callback) } == null) result.resume(null)
        }
    }
    if (cellularAccess(settings.value) != expected) return null
    return cells?.mapNotNull { radioValue { it.radioCell() } }
}
