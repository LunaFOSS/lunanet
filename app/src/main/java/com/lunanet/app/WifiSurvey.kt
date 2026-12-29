package com.lunanet.app

import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext

private const val SCAN_INTERVAL = 35_000L
private const val SCAN_TIMEOUT = 15_000L
internal const val CHANNEL_WINDOW = 120_000L

// Nearby scans have their own timestamps. A new reading of the connected
// radio can arrive while Android is still serving the previous scan.
internal class WifiSurvey {
    val history = WifiHistory()
    var network by mutableStateOf<CurrentNetwork?>(null)
        private set
    var nowMs by mutableLongStateOf(0)
        private set
    var scan by mutableStateOf<WifiScan?>(null)
        private set
    var points by mutableStateOf<List<WifiAccessPoint>>(emptyList())
        private set
    var selected by mutableStateOf<List<WifiAccessPoint>>(emptyList())
        private set
    var automatic by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    private var waitingSince by mutableStateOf<Long?>(null)
    private var nextRequest = 0L
    private val requests = MutableSharedFlow<CurrentNetwork?>(extraBufferCapacity = 1)
    val waiting get() = waitingSince != null

    fun toggle(point: WifiAccessPoint) {
        selected = when {
            selected.any { it.bssid == point.bssid } -> selected.filterNot { it.bssid == point.bssid }
            selected.size < 3 -> selected + point
            else -> return
        }
    }

    fun request() {
        if (!waiting && scan?.available == true) requests.tryEmit(null)
    }

    fun autoScan(on: Boolean) {
        automatic = on
        if (on && nowMs >= nextRequest) request()
    }

    suspend fun observe(app: NetApplication, enabled: Boolean) {
        var readAt = 0L
        try {
            // Collect serially so an earlier cache read cannot overwrite a newer result.
            merge(app.networkDetails(enabled, pollMillis = 2_000), requests).collect { current ->
                val now = SystemClock.elapsedRealtime()
                val request = !waiting && (current == null || automatic && now >= nextRequest)
                // Poll the cache independently of requests. Android also updates it
                // for system scans and may decline or throttle a manual refresh.
                val read = request || now >= readAt
                val result = withContext(Dispatchers.IO) { app.wifiScan(enabled, read, request) }
                accept(SystemClock.elapsedRealtime(), current, result)
                readAt = when {
                    !result.available -> 0L
                    !read -> readAt
                    waiting -> now + 2_000
                    else -> now + 10_000
                }
            }
        } finally {
            history.pause(SystemClock.elapsedRealtime())
            automatic = false
            waitingSince = null
            message = ""
            network = null
        }
    }

    internal fun accept(now: Long, current: CurrentNetwork?, result: WifiScan) {
        nowMs = now
        if (result.restricted && scan?.restricted == false) {
            selected = emptyList()
            history.clear()
        }
        // Access can change between reading the link and reading scan results.
        val link = current ?: network
        network = if (result.restricted && link?.wifi != null)
            link.copy(wifi = link.wifi.copy(ssid = "", bssid = null), radio = emptyList()) else link
        scan = result.copy(points = null)
        if (!result.available) {
            automatic = false
            points = emptyList()
            waitingSince = null
            message = ""
        } else {
            if (result.points != null) {
                points = result.points
                selected = selected.map { p -> points.firstOrNull { it.bssid == p.bssid } ?: p }
            }
            val pending = waitingSince
            when {
                result.requested != null -> {
                    nextRequest = now + SCAN_INTERVAL
                    waitingSince = if (result.requested) now else null
                    message = if (result.requested) "" else "Android declined the scan. It may be limiting requests."
                }
                pending != null && points.any { it.seenMs >= pending } -> waitingSince = null
                pending != null && now - pending >= SCAN_TIMEOUT -> {
                    waitingSince = null
                    message = "No fresh results yet. Android may be limiting scans."
                }
                points.any { it.seenMs >= nextRequest - SCAN_INTERVAL } -> message = ""
            }
        }
        if (current != null) network?.let { history.record(now, it, points) }
    }
}
