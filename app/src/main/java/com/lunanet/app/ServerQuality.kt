package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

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
            if (section) Section("Performance · Last 5 minutes") else Caption("Last five minutes")
        }
        HelpButton("How Luna measures performance") {
            Line("Last five minutes", "Luna uses traffic already flowing through each VPN. No speed tests run.")
            Line("TCP connections", "Luna counts connections and timeouts, excluding cancellations and refusals by the destination.")
            Line("Repeated failures", "After two failures in a row, automatic selection favors other servers. Fixed routes stay fixed.")
            Line("Time variation", "Standard deviation of successful TCP connect times. Lower means more consistent.")
            Line("Transfer speeds", "Speeds reflect app traffic. The average includes seconds with at least 32 KiB transferred, with two or more such seconds per direction.")
        }
    }
}

@Composable
internal fun VpnPerformance(status: Doc) {
    val quality = status.optJSONObject("Quality")
    Disclosure("Recent performance", quality?.performanceSummary() ?: "No recent samples") {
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
    val states = remember(links) { links.associateBy { it.text("ID") } }
    PerformanceHeading(section = true)
    if (servers.none { it.id in states }) {
        Caption("Connect a WireGuard VPN to see its performance here.")
        return
    }
    var query by retain(servers) { mutableStateOf("") }
    if (servers.size > 6) SearchField("Search selected VPNs", query) { query = it }
    val matches = remember(servers, query) {
        val terms = query.vpnSearchTerms()
        servers.filter { it.matchesVpnQuery(terms) }
    }
    if (matches.isEmpty()) Caption("No matching VPNs")
    DisclosureGroup {
        for (server in matches) key(server.id) {
            val state = states[server.id]
            val quality = state?.optJSONObject("Quality")
            val label = state?.linkState() ?: "Waiting for status"
            val summary = joinFields(if (state?.isReady() == true) "" else label, quality?.performanceSummary().orEmpty())
            Disclosure(server.displayServer(), summary.ifEmpty { label }) {
                DetailField("Status", label)
                DetailField("Folder", server.vpnGroup)
                if (quality == null) Caption("No recent samples") else QualityFields(quality)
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
internal fun ServerChoiceDetails(choice: Doc) = with(choice) {
    val reason = selectionReason()
    Disclosure("Server selection", reason) {
        DetailField("Reason", reason)
        val pool = text("pool")
        DetailField(if (pool.startsWith("provider:")) "Provider" else "VPN folder", activityRouteLabel(pool))
        DetailField("Preference", serverStrategies[text("strategy", "balanced")].orEmpty())
        val stick = text("stick")
        if (stick.isNotEmpty()) {
            val minutes = optInt("minutes")
            DetailField("Prefer same server", joinFields(serverScopes[stick].orEmpty(), if (minutes > 0) timeoutLabel(minutes * 60) else ""))
            if (optBoolean("unknownApp")) Caption("Luna couldn’t identify the app. Server reuse was skipped.")
        }
        optJSONObject("quality")?.let {
            HorizontalDivider()
            Caption("Five minutes before selection")
            QualityFields(it)
        }
    }
}
