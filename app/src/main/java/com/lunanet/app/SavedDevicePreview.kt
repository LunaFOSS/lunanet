package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

internal fun Doc.serviceTarget(service: Doc?) = TraceTarget(
    ip = text("virtual"), protocol = service?.text("protocol") ?: "tcp", port = service?.optInt("port") ?: 443,
    background = null,
)

// An app using the real IP bypasses the device's path list. Model only a
// virtual connection here, without carrying over its route or old Wi-Fi.
internal fun Doc.previewTarget(open: List<HistoryEntry>): TraceTarget {
    val virtual = text("virtual")
    val sample = open.asSequence().filter { row ->
        row.device?.id == id && !row.dns && row.status == "active" && !row.activeSnapshot &&
            row.destPort in 1..65535 && row.destPort != 53 &&
            (row.ip == virtual || ':' in virtual && virtualAddress(row.ip) == virtualAddress(virtual))
    }.maxByOrNull { it.bytes } ?: return serviceTarget(rows("services").firstOrNull())
    return TraceTarget(virtual, protocol = sample.protocol, port = sample.destPort, app = sample.app,
        background = sample.background)
}

internal fun Doc.devicePreviewTitle(cfg: Doc): String {
    val outcome = getJSONObject("outcome")
    val id = outcome.text("route")
    return when {
        outcome.text("issue").isNotEmpty() -> "Route unknown"
        id == "block" -> "Blocked"
        id.isEmpty() -> "No available route"
        else -> {
            val path = cfg.deviceRouteLabel(doc("route" to id))
            if (text("interactive") == "ask") "Ask before using $path" else path
        }
    }
}

private fun Doc.pathDecision(): String {
    val rule = text("rule")
    val label = when {
        optBoolean("selected") -> "Try first"
        optBoolean("backup") -> "Available backup"
        else -> when (val issue = text("issue")) {
            "Device route unavailable" -> if (text("route") == "lan") "No local route" else "VPN path unavailable"
            "Device route conflict" -> "Another path required"
            "Device Wi-Fi unavailable" -> "Wi-Fi requirement not met"
            "Trusted network unavailable" -> "Couldn’t verify the trusted network"
            "Outside trusted network" -> "Outside the trusted network"
            "Interactive firewall" -> "Blocked by a saved decision"
            "Outside allowlist" -> "No matching approval"
            "Restricted route" -> "Restricted by profile"
            "Rule" -> if (rule.isBlank()) "Blocked by rule" else return "Blocked by “$rule”"
            "Global protection" -> joinFields("Global protection", text("protection"))
            "Filter" -> joinFields("Blocked by filter", text("list"))
            "Default" -> "Blocked by default"
            "Unknown app" -> "Unidentified apps blocked"
            "" -> "Unavailable"
            else -> deviceDecisionLabel(issue) ?: issue.stateIssueDescription() ?: issue
        }
    }
    val ask = if (text("interactive") == "ask") "Ask before connecting" else ""
    return joinFields(label, ask, if (rule.isBlank()) "" else "Rule · $rule")
}

@Composable
internal fun DeviceTracePaths(cfg: Doc, profile: Doc, trace: Doc) {
    for (path in trace.rows("devicePaths")) {
        val startup = if (profile.onDemandMinutes(path.text("route")) > 0) "On demand" else ""
        Line(joinFields(cfg.deviceRouteLabel(path), path.text("ip")), joinFields(path.pathDecision(), startup))
    }
}

@Composable
internal fun SavedDevicePreview(
    app: NetApplication, cfg: Doc, profile: Doc, device: Doc, env: Doc, statuses: Map<String, DevicePathStatus>,
) {
    val history by app.history.state.collectAsStateWithLifecycle()
    val open = (history.events as? LiveHistoryRows)?.open.orEmpty()
    val sample = remember(device, open) { device.previewTarget(open) }
    val links by app.links.collectAsStateWithLifecycle()
    // Ignore byte counters and peer handshake timestamps. Refresh for path
    // and policy changes and on minute boundaries for scheduled rules.
    val availability = statuses.mapValues { it.value.issue }
    val states = links.map { it.text("ID") to it.text("State") }
    var refresh by remember { mutableIntStateOf(0) }
    var test by rememberMenuState<TraceTarget?>(null)
    val preview = remember(cfg, profile, sample, env, availability, states, refresh) {
        flow {
            if (availability.isEmpty()) return@flow
            val packet = env.change("ip" to sample.ip, "protocol" to sample.protocol, "port" to sample.port,
                "app" to sample.app, "background" to sample.background)
            while (currentCoroutineContext().isActive) {
                emit(try { app.traceDecision(cfg, profile, env, packet) } catch (_: InvalidSettings) { Doc() })
                delay(60_000 - System.currentTimeMillis() % 60_000)
            }
        }.flowOn(Dispatchers.IO)
    }
    val result by key(preview) { preview.collectAsStateWithLifecycle(null) }
    val trace = result?.takeIf { it.has("outcome") }
    val title = trace?.devicePreviewTitle(cfg) ?: if (result == null) "Checking paths…" else "Preview unavailable"
    val source = if (sample.app.isBlank()) "Unidentified app" else appDisplayName(sample.app)
    val detail = joinFields(source, "${sample.protocol.uppercase()} ${sample.port}")
    val phase = when (sample.background) {
        true -> "Background"
        false -> "Foreground"
        null -> ""
    }
    DisclosureGroup {
        Disclosure("New connection", "$title\n$detail") {
            Line(title, joinFields(detail, phase), leading = if (sample.app.isBlank()) null else ({ AppIcon(sample.app) })) {
                CompactAction("Refresh route preview", Icons.Outlined.Refresh) { refresh++ }
            }
            Caption(joinFields(profile.name, "Route preview · No traffic sent"))
            if (trace != null) {
                trace.getJSONObject("outcome").text("issue").takeIf { it.isNotEmpty() }?.let { Caption(it) }
                DeviceTracePaths(cfg, profile, trace)
                if (trace.optBoolean("websiteCheck")) Caption("A visible website name can change this decision.")
            }
            HorizontalDivider()
            Line("Test another connection", "App, service or network", Icons.Outlined.Science, { test = sample })
        }
    }
    test?.let { target -> Trace(app, cfg, profile, env, { test = null }, target) }
}
