package com.lunanet.app

import org.json.JSONArray

private val entryStatuses = setOf("active", "closed", "blocked", "failed", "total")

internal fun JSONArray.entries(start: Int = 0, end: Int = length()) = sequence {
    for (i in start until end) {
        val entry = optJSONObject(i)?.historyEntry() ?: continue
        yield(entry)
    }
}

internal fun Doc.historyEntry(
    diskId: Long = 0, diskSize: Long = 0, captureSize: Long = 0, labels: MutableMap<String, String>? = null,
): HistoryEntry? {
    // Share repeated labels within a batch without keeping a process-wide
    // dictionary of apps, domains or private addresses.
    fun label(key: String): String {
        val value = text(key)
        return if (labels == null || value.isEmpty()) value else labels.getOrPut(value) { value }
    }
    val status = label("status")
    if (status !in entryStatuses) return null
    val capture = if (diskId == 0L && status != "total") CapturedBytes.read(this, MAX_INLINE_CAPTURE_KIB) else null
    return HistoryEntry(
        diskId = diskId, diskSize = diskSize, captureSize = captureSize,
        id = text("id"), time = optLong("time"), duration = optLong("duration"),
        app = label("app"), network = label("network"), ssid = label("ssid"),
        background = opt("background") as? Boolean, ip = label("ip"), domain = label("domain"),
        visibility = label("visibility").ifEmpty { "unknown" },
        sourcePort = optInt("sourcePort"), destPort = optInt("destPort"),
        protocol = label("protocol"), route = label("route"), tunnel = label("tunnel"),
        provider = label("provider"), rule = label("rule"), list = label("list"), reason = label("reason"),
        failure = text("failure"),
        details = text("details"),
        status = status, dns = optBoolean("dns"), up = optLong("up"), down = optLong("down"),
        count = optInt("count", 1), blocked = optInt("blocked", if (status == "blocked") 1 else 0),
        failed = optInt("failed", if (status == "failed") 1 else 0),
        dnsType = label("dnsType"), dnsCode = label("dnsCode"), dnsResult = label("dnsResult"),
        dnsAnswers = values("dnsAnswers").take(16),
        storedPayload = optBoolean("hasPayload"),
        payload = capture, applicationProtocol = label("applicationProtocol"),
        hasPackets = optBoolean("hasPackets") || capture?.pcap?.isNotEmpty() == true,
        captureRemoved = optBoolean("dataPurged"),
        appVersion = label("appVersion"), appBuild = (opt("appBuild") as? Number)?.toLong(),
        appUpdated = (opt("appUpdated") as? Number)?.toLong(), screenOn = opt("screenOn") as? Boolean,
        recordingSegment = label("recordingSegment"), recordingIndex = optLong("recordingIndex"),
    )
}

internal fun HistoryEntry.withoutCapture(): HistoryEntry {
    val diagnostics = if ("Chunks" in details) {
        val info = Doc(details)
        for (part in capturePartNames) info.remove(part + "Chunks")
        if (info.length() == 0) "" else info.toString()
    } else details
    return copy(payload = null, storedPayload = false, hasPackets = false, captureRemoved = true,
        details = diagnostics, diskSize = historySize, captureSize = 0)
}

internal fun HistoryEntry.metadata(forStorage: Boolean = false): Doc = Doc().apply {
    val row = this@metadata
    fun field(key: String, text: String) { if (text.isNotEmpty()) put(key, text) }
    put("id", row.id)
    put("time", row.time)
    field("app", row.app)
    field("network", row.network)
    if (row.background != null) put("background", row.background)
    field("route", row.route)
    field("tunnel", row.tunnel)
    field("provider", row.provider)
    put("status", row.status)
    put("up", row.up)
    put("down", row.down)
    if (row.status == "total") {
        put("count", row.count)
        put("blocked", row.blocked)
        put("failed", row.failed)
    } else {
        put("duration", row.duration)
        field("appVersion", row.appVersion)
        if (row.appBuild != null) put("appBuild", row.appBuild)
        if (row.appUpdated != null) put("appUpdated", row.appUpdated)
        if (row.screenOn != null) put("screenOn", row.screenOn)
        field("recordingSegment", row.recordingSegment)
        if (row.recordingIndex > 0) put("recordingIndex", row.recordingIndex)
        field("ssid", row.ssid)
        field("ip", row.ip)
        field("domain", row.domain)
        field("visibility", row.visibility)
        if (row.sourcePort != 0) put("sourcePort", row.sourcePort)
        if (row.destPort != 0) put("destPort", row.destPort)
        field("protocol", row.protocol)
        field("applicationProtocol", row.applicationProtocol)
        if (row.hasPackets) put("hasPackets", true)
        // Replacing either presence flag must not increase history storage.
        if (row.captureRemoved) put("dataPurged", true)
        field("rule", row.rule)
        field("list", row.list)
        field("reason", row.reason)
        field("failure", row.failure)
        // Keep diagnostics opaque on disk so loading the timeline doesn't
        // parse and re-encode every nested object. Exports expose structured JSON.
        if (row.details.isNotEmpty()) put("details", if (forStorage) row.details else Doc(row.details))
        if (row.dns) {
            put("dns", true)
            field("dnsType", row.dnsType)
            field("dnsCode", row.dnsCode)
            field("dnsResult", row.dnsResult)
            if (row.dnsAnswers.isNotEmpty()) put("dnsAnswers", JSONArray(row.dnsAnswers))
        }

        if (row.hasPayload) put("hasPayload", true)
    }
}
