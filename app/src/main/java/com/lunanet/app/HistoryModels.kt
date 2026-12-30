package com.lunanet.app

internal data class TrafficTotals(
    val up: Long = 0,
    val down: Long = 0,
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val blocked: Int = 0,
    val active: Int = 0,
    val failed: Int = 0,
)

internal data class HistoryOptions(
    val persistent: Boolean = false,
    val captureKiB: Int = DEFAULT_CAPTURE_KIB,
    val days: Int = 7,
    val maxMiB: Int = 128,
    val maxEvents: Int = 0,
    val captureDays: Int = 0,
    val maxCaptureMiB: Int = 128,
) {
    init {
        require(captureKiB == UNLIMITED_CAPTURE || captureKiB > 0)
        require(days >= 0 && maxMiB >= 0 && maxEvents >= 0)
        require(captureDays >= 0 && (days == 0 || captureDays <= days) && maxCaptureMiB >= 0)
    }
}

internal data class HistoryEntry(
    val id: String,
    val time: Long,
    val duration: Long = 0,
    val app: String = "",
    val network: String = "",
    val ssid: String = "",
    val background: Boolean? = null,
    val ip: String = "",
    val domain: String = "",
    val visibility: String = "unknown",
    val sourcePort: Int = 0,
    val destPort: Int = 0,
    val protocol: String = "",
    val route: String = "",
    val tunnel: String = "",
    val provider: String = "",
    val rule: String = "",
    val list: String = "",
    val reason: String = "",
    val failure: String = "",
    private val details: CharSequence = "",
    val status: String = "active",
    val dns: Boolean = false,
    val up: Long = 0,
    val down: Long = 0,
    val count: Int = 1,
    val blocked: Int = if (status == "blocked") 1 else 0,
    val failed: Int = if (status == "failed") 1 else 0,
    val dnsType: String = "",
    val dnsCode: String = "",
    val dnsResult: String = "",
    val dnsAnswers: List<String> = emptyList(),
    val payload: CapturedBytes? = null,
    val storedPayload: Boolean = false,
    val diskId: Long = 0,
    val diskSize: Long = 0,
    val applicationProtocol: String = "",
    val hasPackets: Boolean = payload?.pcap?.isNotEmpty() == true,
    val captureRemoved: Boolean = false,
    val captureSize: Long = 0L,
    val appVersion: String = "",
    val appBuild: Long? = null,
    val appUpdated: Long? = null,
    val screenOn: Boolean? = null,
    val recordingSegment: String = "",
    val recordingIndex: Long = 0,
) {
    val diagnostics get() = details.toString()
    val diagnosticsLength get() = details.length
    val plainDiagnostics get() = details as? String

    // A budget can stop an open connection after the route has carried data.
    val stoppedByBudget get() = status == "blocked" && !dns && reason == "Data budget" &&
        (bytes > 0 || "\"openMs\"" in diagnostics)
    val device = detailFields("\"deviceId\"")?.recordedDevice(this)
    val historySize get() = diskSize - captureSize
    val sessionOnly get() = diskId < 0
    // Open flows stay in memory. Only a frozen bookmark has a stored row while still active.
    val activeSnapshot get() = status == "active" && diskId != 0L
    val hasPayload get() = storedPayload || payload?.hasStream == true

    // A report or linked event can outlive the original record. Retain the capture
    // flags for filtering, but leave the bytes with the owning ActivityRecords.
    fun metadataOnly() = if (payload == null) this else copy(payload = null, storedPayload = hasPayload)

    val bytes get() = up + down
    val destination get() = if (dns) domain else domain.ifEmpty { ip }
    private val observedSource get() = if (dns || domain.isBlank()) null else when (visibility) {
        "http" -> "HTTP Host"
        "tls" -> "TLS server name"
        "outer" -> "Outer TLS name"
        "quic" -> "QUIC server name"
        else -> null
    }
    val observed get() = observedSource != null
    val inferred get() = !dns && domain.isNotBlank() && !observed && visibility != "query"
    val nameSource get() = observedSource ?: if (dns) "DNS question" else if (inferred) "DNS match" else "IP only"
    val connection get() = tunnel.ifEmpty { route }
}

internal data class RestoreProgress(val read: Long = 0, val total: Long? = null, val finishing: Boolean = false)

internal data class HistoryState(
    val options: HistoryOptions = HistoryOptions(),
    val events: List<HistoryEntry> = emptyList(),
    val daily: List<HistoryEntry> = emptyList(),
    val sessionStart: Long = 0,
    val storageBytes: Long = 0,
    val ready: Boolean = false,
    val error: String? = null,
    val unsupportedVersion: Boolean = false,
    val completedCount: Int = events.count { it.status != "active" },
    val completedBytes: Long = storageBytes,
    val completedCaptureBytes: Long = 0L,
    val captureBytes: Long = completedCaptureBytes,
    // In-memory report snapshots can be kept while new events arrive, but
    // must drop references to events that have since left Activity.
    val removalRevision: Long = 0,
    val restoring: Boolean = false,
    val progress: RestoreProgress = RestoreProgress(),
) {
    val recordingReady get() = ready || restoring
    val historyBytes get() = completedBytes - completedCaptureBytes
}
