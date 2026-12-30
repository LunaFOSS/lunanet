package com.lunanet.app

internal const val MAX_BANDWIDTH_RATE = 1_000_000_000_000L
private val rateFields = listOf("uploadRate", "downloadRate")
internal val bandwidthFields = rateFields + listOf("trafficPriority", "bandwidthRoute")
internal val bandwidthPriorities = mapOf("" to "Inherit", "low" to "Low", "normal" to "Normal", "high" to "High")
internal val bandwidthUnits = mapOf("Mbps" to 125_000L, "kbps" to 125L, "MB/s" to 1_000_000L, "kB/s" to 1_000L, "B/s" to 1L)

// Reopen in a unit that can express the entire rate with an integer.
internal fun bandwidthUnit(bytesPerSecond: Long): String =
    bandwidthUnits.entries.first { bytesPerSecond % it.value == 0L }.key

internal fun bandwidthRateLabel(bytesPerSecond: Long): String {
    val unit = bandwidthUnit(bytesPerSecond)
    return "${bytesPerSecond / bandwidthUnits.getValue(unit)} $unit"
}

internal fun Doc.hasBandwidth() =
    has("uploadRate") || has("downloadRate") || text("trafficPriority").isNotEmpty()

internal const val PRIORITY_NEEDS_LIMIT =
    "Traffic priority has no effect yet. Add or enable a shared upload or download limit in this profile."

internal fun Doc.hasSpeedLimit() = optLong("uploadRate") > 0 || optLong("downloadRate") > 0

// An edit replaces the saved rule, so its previous rate cannot support the new priority.
internal fun List<Doc>.speedLimitUntil(exceptId: String? = null) = asSequence()
    .filter { it.optBoolean("enabled") && it.hasSpeedLimit() && it.id != exceptId }
    .maxOfOrNull { it.ruleExpiry() } ?: 0L

internal fun Doc.bandwidthProblem(): String? {
    for (key in keys()) {
        if (key !in bandwidthFields && bandwidthFields.any { it.equals(key, true) })
            return "Invalid bandwidth setting."
    }
    for (field in rateFields) {
        if (!has(field)) continue
        val value = opt(field)
        if ((value !is Int && value !is Long) || optLong(field) !in 1L..MAX_BANDWIDTH_RATE)
            return "Enter a speed from 1 B/s to ${bandwidthRateLabel(MAX_BANDWIDTH_RATE)}."
    }
    val route = text("bandwidthRoute")
    return when {
        has("trafficPriority") && (opt("trafficPriority") !is String || text("trafficPriority") !in bandwidthPriorities) ->
            "Choose a traffic priority."
        has("bandwidthRoute") && opt("bandwidthRoute") !is String -> "Choose a route for bandwidth controls."
        !hasBandwidth() && (route.isNotEmpty() || text("task") == "bandwidth") ->
            "Set an upload or download limit, or choose a traffic priority."
        hasBandwidth() && text("route") == "block" ->
            "Blocked connections can’t use bandwidth controls. Clear the controls or choose another action."
        else -> route.trafficRouteProblem()
    }
}

internal fun Doc.bandwidthRouteProblem(cfg: Doc): String? {
    val route = text("bandwidthRoute")
    return if (route.isEmpty() || route in cfg.trafficRoutes()) null
        else "Choose an available route for bandwidth controls or select All routes."
}

internal fun Doc.bandwidthSummary(cfg: Doc): String = buildList {
    if (!hasBandwidth()) return@buildList
    if (optLong("downloadRate") > 0) add("Download ≤ ${bandwidthRateLabel(optLong("downloadRate"))}")
    if (optLong("uploadRate") > 0) add("Upload ≤ ${bandwidthRateLabel(optLong("uploadRate"))}")
    val priority = text("trafficPriority")
    if (priority.isNotEmpty()) bandwidthPriorities[priority]?.let { add("$it priority") }
    val route = text("bandwidthRoute")
    if (route.isNotEmpty()) add("Bandwidth route · ${cfg.trafficRoutes()[route] ?: "Unavailable"}")
}.joinToString(" · ")

// Waits cover the entire transfer. After a live rule change they can remain
// visible alongside a different limit or after all limits have been removed.
internal fun Doc.bandwidthDetails(): List<Pair<String, String>> = buildList {
    val rates = optJSONObject("bandwidth") ?: return@buildList
    if (rates.optBoolean("dependsOnServer")) {
        add("Bandwidth" to "Depends on which VPN server is used")
        return@buildList
    }
    with(rates) {
        fun limit(direction: String, key: String) {
            val rate = optLong(key + "Rate")
            if (rate > 0) add("$direction limit" to joinFields(bandwidthRateLabel(rate), text(key + "Rule")))
        }
        limit("Download", "download")
        limit("Upload", "upload")
        val priority = text("trafficPriority")
        if (priority.isNotEmpty()) bandwidthPriorities[priority]?.let {
            val scope = if (!has("downloadRate") && !has("uploadRate")) "No shared limit" else ""
            add("Traffic priority" to joinFields(it, text("priorityRule"), scope))
        }
        val wait = buildList {
            if (optBoolean("waitingForBandwidth")) add("Waiting now")
            if (optLong("downloadWaitMs") > 0) add("Download " + historyDuration(optLong("downloadWaitMs")))
            if (optLong("uploadWaitMs") > 0) add("Upload " + historyDuration(optLong("uploadWaitMs")))
        }
        if (wait.isNotEmpty()) add("Bandwidth wait" to wait.joinToString("  ·  "))
    }
}

internal fun HistoryEntry.bandwidthNote(): String {
    val details = diagnostics
    return when {
        "\"bandwidth\"" !in details -> ""
        "\"waitingForBandwidth\"" in details -> "Waiting for bandwidth"
        "\"downloadWaitMs\"" in details || "\"uploadWaitMs\"" in details -> "Speed limited"
        else -> ""
    }
}
