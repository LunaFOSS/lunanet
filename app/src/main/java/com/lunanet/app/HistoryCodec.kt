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
    diskId: Long = 0, diskSize: Long = 0, captureSize: Long = 0,
): HistoryEntry? {
    val status = text("status")
    if (status !in entryStatuses) return null
    val capture = if (diskId == 0L && status != "total") CapturedBytes.read(this, MAX_INLINE_CAPTURE_KIB) else null
    return HistoryEntry(
        diskId = diskId, diskSize = diskSize, captureSize = captureSize,
        id = text("id"), time = optLong("time"), duration = optLong("duration"),
        app = text("app"), network = text("network"), ssid = text("ssid"),
        background = opt("background") as? Boolean, ip = text("ip"), domain = text("domain"),
        visibility = text("visibility").ifEmpty { "unknown" },
        sourcePort = optInt("sourcePort"), destPort = optInt("destPort"),
        protocol = text("protocol"), route = text("route"), tunnel = text("tunnel"),
        provider = text("provider"), rule = text("rule"), list = text("list"), reason = text("reason"),
        failure = text("failure"),
        details = text("details"),
        status = status, dns = optBoolean("dns"), up = optLong("up"), down = optLong("down"),
        count = optInt("count", 1), blocked = optInt("blocked", if (status == "blocked") 1 else 0),
        failed = optInt("failed", if (status == "failed") 1 else 0),
        dnsType = text("dnsType"), dnsCode = text("dnsCode"), dnsResult = text("dnsResult"),
        dnsAnswers = values("dnsAnswers").take(16),
        storedPayload = optBoolean("hasPayload"),
        payload = capture, applicationProtocol = text("applicationProtocol"),
        hasPackets = optBoolean("hasPackets") || capture?.pcap?.isNotEmpty() == true,
        captureRemoved = optBoolean("dataPurged"),
        appVersion = text("appVersion"), appBuild = (opt("appBuild") as? Number)?.toLong(),
        appUpdated = (opt("appUpdated") as? Number)?.toLong(), screenOn = opt("screenOn") as? Boolean,
        recordingSegment = text("recordingSegment"), recordingIndex = optLong("recordingIndex"),
    )
}

internal fun HistoryEntry.withoutCapture(): HistoryEntry {
    val cleaned = copy(payload = null, storedPayload = false, hasPackets = false, captureRemoved = true,
        diskSize = historySize, captureSize = 0)
    val text = diagnostics
    if ("Chunks" !in text) return cleaned
    val info = Doc(text)
    for (part in capturePartNames) info.remove(part + "Chunks")
    return cleaned.copy(details = if (info.length() == 0) "" else info.toString())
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
        val details = row.diagnostics
        if (details.isNotEmpty()) put("details", if (forStorage) details else Doc(details))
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
