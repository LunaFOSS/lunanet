package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private fun Doc.speed(field: String) = optLong(field).takeIf { it > 0 }?.let { "${trafficBytes(it)}/s" }.orEmpty()

private fun Doc.performanceSummary(): String = buildList {
    optLong("LatencyMs").takeIf { it > 0 }?.let { add("$it ms") }
    val attempts = optInt("Attempts")
    if (attempts > 0) add("${optInt("Successes")}/$attempts TCP connections")
    speed("DownBps").takeIf { it.isNotEmpty() }?.let { add("↓ $it") }
    speed("UpBps").takeIf { it.isNotEmpty() }?.let { add("↑ $it") }
}.joinToString(" · ")

@Composable
private fun QualityFields(quality: Doc) {
    val attempts = quality.optInt("Attempts")
    val successes = quality.optInt("Successes")
    if (attempts > 0) DetailField("TCP successes", "$successes of $attempts")
    quality.optInt("Streak").takeIf { it > 0 }?.let { DetailField("Failed in a row", it.toString()) }
    quality.optLong("LatencyMs").takeIf { it > 0 }?.let { DetailField("Avg. connect time", "$it ms") }
    if (successes > 1) DetailField("Time variation", "${quality.optLong("JitterMs")} ms")
    DetailField("Download", quality.speed("DownBps"))
    DetailField("Upload", quality.speed("UpBps"))
    if (quality.optLong("UpdatedAt") > 0) DetailField("Last sample", timestamp(quality.optLong("UpdatedAt")))
}

@Composable
private fun PerformanceHeading(section: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (section) Section("VPN traffic and performance") else Caption("Last five minutes")
        }
        HelpButton("How Luna measures performance") {
            Line("Traffic share", "All traffic through each VPN counts, including fixed routes, DNS and tools. Filtering by provider or folder changes which servers are compared.")
            Line("Totals", "Data and opened TCP and UDP sockets accumulate until that VPN is turned off or rebuilt, including after a network change. Going idle keeps its totals.")
            Line("Live load", "Busy connections include pending requests. Current speed combines upload and download over five seconds, including idle time.")
            Line("Last five minutes", "Luna uses traffic already flowing through each VPN. No speed tests run.")
            Line("TCP connections", "Luna counts connections and timeouts, excluding cancellations and refusals by the destination.")
            Line("Repeated failures", "After two failures in a row, automatic selection favors other servers. Fixed routes stay fixed.")
            Line("Time variation", "Standard deviation of successful TCP connect times. Lower means more consistent.")
            Line("Transfer speeds", "The performance average includes seconds with at least 32 KiB transferred, with two or more such seconds per direction.")
        }
    }
}

private enum class VpnMetric(val label: String) {
    DATA("Data transferred"), OPENED("Connections opened"), BUSY("Open or pending"),
    SPEED("Current speed"), PERFORMANCE("Performance · Last 5 minutes");

    fun amount(load: Doc) = when (this) {
        DATA -> load.optLong("Up") + load.optLong("Down")
        OPENED -> load.optLong("Opened")
        BUSY -> load.optLong("Busy")
        SPEED -> load.optLong("Bps")
        PERFORMANCE -> 0L
    }

    fun format(n: Long) = when (this) {
        DATA -> trafficBytes(n)
        SPEED -> "${trafficBytes(n)}/s"
        OPENED -> "$n opened"
        BUSY -> "$n open or pending"
        PERFORMANCE -> ""
    }
}

private val comparisons = VpnMetric.entries.associate { it.name to it.label }

private fun share(value: Long, total: Long): String {
    if (total == 0L) return ""
    val percent = (100.0 * value / total).roundToInt()
    return when {
        percent == 0 && value > 0 -> "<1%"
        percent == 100 && value < total -> ">99%"
        else -> "$percent%"
    }
}

@Composable
private fun LoadFields(load: Doc) {
    DetailField("Open or pending", load.optInt("Busy").toString())
    DetailField("Current speed", VpnMetric.SPEED.format(load.optLong("Bps")))
    DetailField("Connections opened", load.optLong("Opened").toString())
    DetailField("Downloaded", trafficBytes(load.optLong("Down")))
    DetailField("Uploaded", trafficBytes(load.optLong("Up")))
    HorizontalDivider()
}

@Composable
internal fun VpnPerformance(status: Doc) {
    val quality = status.optJSONObject("Quality")
    Disclosure("Recent performance", quality?.performanceSummary() ?: "No recent samples") {
        status.optJSONObject("Load")?.let { LoadFields(it) }
        PerformanceHeading()
        if (quality == null) Caption("Measurements appear as apps use this VPN.") else QualityFields(quality)
    }
}

@Composable
internal fun ServerQualityList(cfg: Doc, profile: Doc, links: List<Doc>) {
    val servers = remember(cfg, profile) {
        val active = profile.activeIds.toSet()
        cfg.connections.filter { it.isVpn && it.id in active }
    }
    val states = remember(links, cfg) { cfg.currentLinks(links).associateBy { it.text("ID") } }
    PerformanceHeading(section = true)
    if (servers.none { it.id in states }) {
        Caption("Connect a WireGuard VPN to see its performance here.")
        return
    }
    val options = remember(cfg, profile) { mapOf("" to "All selected VPNs") + cfg.selectedServerGroups(profile) }
    var pool by retain(options) { mutableStateOf("") }
    var metric by retain { mutableStateOf(VpnMetric.DATA) }
    val scoped = remember(servers, pool) { servers.filter { pool.isEmpty() || it.matchesConnection(pool) } }
    val compare = servers.size > 1
    if (compare) Panel {
        if (options.size > 1) {
            Pick("Show traffic for", pool, options) { pool = it }
            HorizontalDivider()
        }
        Pick("Compare", metric.name, comparisons) { metric = VpnMetric.valueOf(it) }
    }
    val total = if (compare) scoped.sumOf { states[it.id]?.optJSONObject("Load")?.let(metric::amount) ?: 0L } else 0L
    var query by retain(scoped) { mutableStateOf("") }
    if (scoped.size > 6) SearchField("Search selected VPNs", query) { query = it }
    val matches = remember(scoped, query) {
        val terms = query.vpnSearchTerms()
        scoped.filter { it.matchesVpnQuery(terms) }
    }
    if (matches.isEmpty()) Caption("No matching VPNs")
    DisclosureGroup {
        for (server in matches) key(server.id) {
            val state = states[server.id]
            val quality = state?.optJSONObject("Quality")
            val label = state?.linkState() ?: "Waiting for status"
            val load = state?.optJSONObject("Load")
            val value = load?.let(metric::amount) ?: 0L
            val measurement = if (compare && load != null && metric != VpnMetric.PERFORMANCE)
                joinFields(share(value, total), metric.format(value))
            else quality?.performanceSummary().orEmpty()
            val summary = joinFields(if (state?.isReady() == true) "" else label, measurement)
            Box {
                Disclosure(cfg.wireServerLabel(server), summary.ifEmpty { label }) {
                    DetailField("Status", label)
                    DetailField("Folder", server.vpnGroup)
                    if (load != null) {
                        if (total > 0) DetailField("Share", share(value, total))
                        LoadFields(load)
                        Caption("Last five minutes")
                    }
                    if (quality == null) Caption("No recent samples") else QualityFields(quality)
                }
                if (total > 0 && value > 0) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(value.toFloat() / total)
                    .height(3.dp).background(MaterialTheme.colorScheme.primary))
            }
        }
    }
}

private fun Doc.selectionReason() = when (text("reason")) {
    "stable" -> when (text("stick")) {
        "app" -> "Same server as before for this app"
        "destination" -> "Same server as before for this destination"
        else -> "Same server as before for this app and destination"
    }
    "pending" -> "Another request is already connecting through this server"
    "interval" -> "Rotation interval reached"
    "session" -> "New app session after a break"
    "noAlternative" -> "No other suitable server for rotation"
    "roundRobin" -> "Next server in turn"
    "weighted" -> "Next weighted turn"
    "random" -> "Selected at random"
    "leastBusy" -> "Fewest open or pending connections"
    "lowestTraffic" -> "Lowest recent traffic"
    "performance" -> "Based on recent performance"
    "only" -> "Only eligible server"
    "retry" -> "Another server was tried first"
    "unavailable" -> "Previous server unavailable or unreliable"
    "handshake" -> "Recent WireGuard handshake"
    "running" -> "Preferred an already running VPN"
    "unmeasured" -> "No recent measurements"
    else -> ""
}

@Composable
internal fun ServerChoiceDetails(choice: Doc, preview: Boolean = false) = with(choice) {
    val reason = selectionReason()
    Disclosure("Server selection", reason) {
        DetailField("Reason", reason)
        val pool = text("pool")
        DetailField(if (pool.startsWith("provider:")) "Provider" else "VPN folder", activityRouteLabel(pool))
        val strategy = text("strategy", "balanced")
        DetailField("Preference", serverStrategies[strategy].orEmpty())
        if (optBoolean("ruleOverride")) DetailField("Settings", "Rule override")
        else if (optBoolean("override")) DetailField("Settings", if (pool.startsWith("provider:")) "Provider override" else "Folder override")
        if (optBoolean("includeWaiting")) DetailField("Waiting VPNs", "Included")
        optInt("candidates").takeIf { it > 1 }?.let { DetailField("Servers considered", it.toString()) }
        when (strategy) {
            "leastBusy" -> DetailField("Open or pending", optLong("load").toString())
            "lowestTraffic" -> DetailField("Last 5 seconds", "${trafficBytes(optLong("load"))}/s")
            "weighted" -> {
                val weight = optInt("weight")
                val total = optInt("totalWeight")
                DetailField("Server weight", if (total > 0) "$weight of $total" else weight.toString())
            }
            "random" -> if (preview && text("reason") == "random")
                Caption("One possible choice. A real connection can use a different server.")
        }
        val stick = text("stick")
        if (stick.isNotEmpty()) {
            val duration = timeoutLabel(optInt("minutes") * 60)
            val rotation = text("rotation")
            when (rotation) {
                "interval" -> DetailField("Rotate per app", "Every $duration")
                "session" -> DetailField("Rotate per app", "After $duration idle")
                else -> DetailField("Prefer same server", joinFields(serverScopes[stick].orEmpty(), duration))
            }
            if (optBoolean("unknownApp")) Caption(if (rotation.isEmpty())
                "Luna couldn’t identify the app. Server reuse was skipped."
            else "Luna couldn’t identify the app. Rotation was skipped.")
        }
        optJSONObject("quality")?.let {
            HorizontalDivider()
            Caption("Five minutes before selection")
            QualityFields(it)
        }
    }
}
