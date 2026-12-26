package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive

@Composable
internal fun DecisionComparison(cfg: Doc, plan: RulePreviewPlan, event: HistoryEntry) {
    // Only the open record needs a full trace, which can include every rule in the profile.
    val detail by produceState<Doc?>(null, plan, event.id) {
        value = try {
            plan.previewRuleDetails(event)
        } catch (e: Exception) {
            ensureActive()
            doc("error" to e.previewMessage())
        }
    }
    Panel {
        Line(appDisplayName(event.app), event.dateText(), leading = { AppIcon(event.app) })
        val address = if (event.dns) event.domain else event.ip
        if (address.isNotEmpty()) SelectionContainer { Text(address, style = MaterialTheme.typography.titleMedium) }
        DetailField(if (event.dns) "DNS lookup" else "Protocol", joinFields(event.dnsType,
            event.protocol.uppercase(), if (event.destPort > 0) "Port ${event.destPort}" else ""))
        DetailField("Network", joinFields(activityNetworkLabel(event.network), event.ssid))
    }
    val result = detail
    when {
        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        result.has("error") -> RuleWarning(result.text("error"))
        result.text("unknown").isNotBlank() -> Panel { Line("Unknown", result.text("unknown")) }
        else -> {
            Section(previewOutcome(result.values("changes")))
            CompareFields(cfg, event.dns, result.getJSONObject("current"), result.getJSONObject("proposed"))
        }
    }
    Disclosure("Recorded event") {
        DetailField("Package", event.app)
        DetailField("App activity", when (event.background) {
            true -> "Background"
            false -> "Foreground"
            null -> "Unknown"
        })
        if (event.dns) DetailField("Destination IP", event.ip) else DetailField(event.nameSource, event.domain)
        DetailField("Status", activityStatus(event.status))
        DetailField("Route", joinFields(activityRouteLabel(event.connection), event.provider))
        DetailField("Rule", event.rule)
        DetailField("Filter list", event.list)
    }
}

private fun Doc.previewRoute(id: String) = when (id) {
    "block" -> "Blocked"
    "direct" -> "Direct (no VPN)"
    TAIL_BACKUP -> TAIL_BACKUP_LABEL
    else -> routeName(id)
}

private fun Doc.routingReason() = when (val cause = text("reason")) {
    "Default" -> "Profile default"
    "Rule" -> text("rule")
    "Filter" -> "Filter · " + text("list")
    "Tailnet" -> TAIL_RULE_TITLE
    "Restricted route" -> "Profile restriction"
    "Unknown app" -> "Unidentified apps blocked"
    else -> cause
}

internal fun Doc.previewDecisionFields(cfg: Doc, dns: Boolean) = buildMap {
    val route = text("route")
    val blocked = route == "block"
    put(if (dns) "DNS route" else "Route", cfg.previewRoute(route))
    if (dns && !blocked) put("DNS server", when {
        optBoolean("magicDNS") -> "MagicDNS"
        text("resolver").isNotEmpty() -> text("resolver")
        else -> "From connection"
    })
    if (!blocked) put("If unavailable", text("fallback").takeUnless { it.isBlank() || it == "block" }
        ?.let { cfg.previewRoute(it) } ?: "Block")
    val dnsRule = text("dnsRule")
    val routingRule = text("rule")
    val reason = when (text("dnsDecision")) {
        "block" -> dnsRule.ifBlank { "Profile blocks DNS" }
        "rule" -> dnsRule
        "private" -> TAIL_RULE_TITLE
        "profile" -> "Profile DNS settings"
        else -> routingReason()
    }
    put("Decision", if (text("interactive") == "block") routingReason() else reason)
    when (text("interactive")) {
        "ask" -> put("Firewall", "Ask before forwarding")
        "allow" -> put("Firewall", "Saved approval")
        "block" -> put("Firewall", if (text("reason") == "Outside allowlist") "No matching approval" else "Saved block")
    }
    if (routingRule.isNotBlank() && routingRule != reason) put("Routing rule", routingRule)
    if (dnsRule.isNotBlank() && dnsRule != reason && dnsRule != routingRule) put("Matched DNS rule", dnsRule)
    if (optBoolean("bypass")) put("Filter lists", "Skipped")
    ruleStopReason()?.let { put("Stopped checking rules", it) }
    if (!dns) {
        val name = text("domain")
        val source = when (text("websiteSource")) {
            "http" -> "HTTP Host"
            "tls" -> "TLS"
            "outer" -> "Outer TLS"
            "quic" -> "QUIC"
            else -> "DNS match"
        }
        put("Name at opening", if (name.isEmpty()) "None" else "$name · $source")
    }
    if (text("otherName").isNotEmpty()) put("Also checked via DNS", text("otherName"))
    if (text("country").isNotEmpty()) put("Destination country", countryLabel(text("country")))
}

@Composable
private fun CompareFields(cfg: Doc, dns: Boolean, current: Doc, proposed: Doc) {
    val left = remember(current) { current.previewDecisionFields(cfg, dns) }
    val right = remember(proposed) { proposed.previewDecisionFields(cfg, dns) }
    val before = remember(current) { current.values("matches") }
    val after = remember(proposed) { proposed.values("matches") }
    val stacked = with(LocalDensity.current) { 260.dp * fontScale }
    Panel {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < stacked
            Column {
                if (!narrow) PairOfValues("Current", "Proposed", narrow = false, heading = true)
                for (label in left.keys + right.keys) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    HistoryCaption(label)
                    PairOfValues(left[label] ?: "—", right[label] ?: "—", narrow)
                }
            }
        }
    }
    val length = maxOf(before.size, after.size)
    if (length > 0) Disclosure("Matching rules", "${before.size} current · ${after.size} proposed") {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < stacked
            Column {
                if (!narrow) PairOfValues("Current", "Proposed", narrow = false, heading = true)
                CaptureList {
                    items(length) { index ->
                        if (index > 0) HorizontalDivider()
                        PairOfValues(before.getOrNull(index) ?: "—", after.getOrNull(index) ?: "—", narrow)
                    }
                }
            }
        }
    }
}

@Composable
private fun PairOfValues(left: String, right: String, narrow: Boolean, heading: Boolean = false) {
    if (narrow) {
        DetailField("Current", left)
        DetailField("Proposed", right)
    } else Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val style = if (heading) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium
        Text(left, Modifier.weight(1f), style = style)
        Text(right, Modifier.weight(1f), style = style, color = if (heading || left != right)
            MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}
