package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TraceTarget(val ip: String = "", val dnsName: String = "")

internal fun Doc.ruleMatchSummary(): String {
    val count = optJSONArray("matches")?.length() ?: 0
    return if (count > 1) "$count matching rules" else ""
}

internal fun Doc.ruleStopReason(): String? {
    val name = text("stoppedBy")
    return when (text("stop")) {
        "match" -> "“$name” matched"
        "miss" -> "Conditions for “$name” weren’t met"
        else -> null
    }
}

internal fun Doc.ruleTraceFields(): List<Pair<String, String>> = buildList {
    ruleOperatorLabel().takeIf(String::isNotBlank)?.let { add("Network operator" to it) }
    text("country").takeIf(String::isNotBlank)?.let { add("Destination country" to countryLabel(it)) }
    add("Matching rules" to values("matches").joinToString(" → ").ifEmpty { "None" })
    ruleStopReason()?.let { add("Stopped checking rules" to it) }
}

internal fun tailIssue(reason: String) = when (reason) {
    "overlap" -> "More than one Tailscale network matches this destination."
    "unknown" -> "No connected Tailscale network recognizes this destination."
    "unavailable" -> "This destination belongs to a Tailscale network where it’s currently unavailable."
    "pending" -> "Waiting for Tailscale device lists before choosing a network."
    "disconnected" -> "The selected Tailscale network isn’t connected."
    "noRoute" -> "The selected Tailscale network lists no device or subnet for this address."
    else -> ""
}

internal fun Doc.tailTraceDetail(response: Doc): String {
    val backup = response.text("tailBackup")
    val route = backup.ifBlank { response.text("tailRoute") }
    if (route == "block") {
        val reason = if (backup.isNotEmpty()) "tailBackupReason" else "tailBlock"
        return tailIssue(response.text(reason)).ifBlank { "No matching Tailscale network." }
    }
    val match = response.text(if (backup.isEmpty()) "tailMatch" else "backupMatch")
    return listOf(match, routeName(route)).filter(String::isNotBlank).joinToString(" → ")
}

@Composable
internal fun Trace(app: NetApplication, cfg: Doc, p: Doc, env: Doc, close: () -> Unit, target: TraceTarget = TraceTarget()) {
    var dnsTest by remember { mutableStateOf(target.dnsName.isNotEmpty()) }
    var packet by remember { mutableStateOf(env.change("protocol" to "tcp", "port" to "443",
        "ip" to target.ip, "domain" to target.dnsName)) }
    var scenario by remember(cfg, p) { mutableStateOf(FailureScenario.empty) }
    var history by remember(cfg, p, scenario) { mutableStateOf(false) }
    val network = scenario.network.ifEmpty { env.text("network") }
    val ssid = if (scenario.network.isEmpty()) env.text("ssid") else scenario.ssid
    val phase by app.phase.collectAsStateWithLifecycle()
    var choose by remember { mutableStateOf(false) }
    Sheet("Test a rule", close) {
        fun field(key: String, value: Any) { packet = packet.change(key to value) }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for ((i, name) in listOf("Connection", "DNS lookup").withIndex()) {
                SegmentedButton(dnsTest == (i == 1), { dnsTest = i == 1 },
                    shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(name) }
            }
        }
        val pkg = packet.text("app")
        Panel {
            if (pkg.isBlank()) Line("Choose an app", "Unidentified app", Icons.Outlined.Widgets, { choose = true })
            else Line("App", appDisplayName(pkg), onClick = { choose = true }, leading = { AppIcon(pkg) })
        }
        Field(if (dnsTest) "DNS name" else "Website name", packet.text("domain")) { field("domain", it.trim()) }
        if (!dnsTest) Field("IP address", packet.text("ip")) { field("ip", it.trim()) }
        Caption("Local simulation · No traffic sent")
        val proto = if (dnsTest) packet.text("dnsProtocol", "udp") else packet.text("protocol")
        val port = if (dnsTest) "53" else packet.text("port")
        Disclosure("Test conditions", "${ruleNetworks[network] ?: "Offline"} · ${proto.uppercase()} · Port $port") {
            Field("App package name", packet.text("app")) { field("app", it.trim()) }
            if (!dnsTest) Field("Port", packet.text("port")) { field("port", it) }
            Pick("Protocol", proto, ruleProtocols - "") { field(if (dnsTest) "dnsProtocol" else "protocol", it) }
            Toggle("App in background", "", packet.optBoolean("background")) { field("background", it) }
            StateTestFields(cfg, p, packet, scenario.down, network == "offline",
                network != env.text("network") || ssid != env.text("ssid"), ::field)
        }
        Panel {
            ScenarioChooser(cfg, p, scenario, env) { scenario = it }
            if (scenario.active) {
                HorizontalDivider()
                Line("Compare with History", "Test these conditions across ${p.name} traffic", onClick = { history = true })
            }
        }
        if (history) FailureHistory(app, cfg, p, scenario) { history = false }
        // Changing the sample or active network cancels this run and drops stale results and errors.
        key(packet, dnsTest, scenario, cfg, p, phase, env.optJSONArray("servers")?.toString(), env.text("handle"), env.text("network"), env.text("ssid"),
            env.opt("metered"), env.opt("roaming"), env.optJSONArray("lanRoutes")?.toString()) {
            val invalidBattery = packet.invalidTestBattery()
            if (invalidBattery) RuleWarning("Enter a battery level from 0 to 100%.")
            TraceRun(app, cfg, p, env, phase, dnsTest, scenario,
                enabled = !invalidBattery && (!dnsTest || packet.text("domain").isNotBlank())) {
                packet.change("port" to (port.toIntOrNull() ?: -1), "protocol" to proto, "query" to dnsTest,
                    "network" to network, "ssid" to ssid,
                    "ip" to if (dnsTest) null else packet.text("ip"), "background" to packet.optBoolean("background"))
            }
        }
    }
    if (choose) AppPicker(app, { choose = false }) {
        packet = packet.change("app" to it)
        choose = false
    }
}

@Composable
private fun TraceRun(
    app: NetApplication, cfg: Doc, profile: Doc, env: Doc, phase: Phase, dnsTest: Boolean, scenario: FailureScenario,
    enabled: Boolean, sample: () -> Doc,
) {
    var result by remember { mutableStateOf<Doc?>(null) }
    var error by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    MainButton(if (pending) "Testing…" else "Run test", enabled = !pending && enabled) {
        error = ""
        result = null
        val packet = sample()
        pending = true
        scope.launch {
            try {
                require(packet.getInt("port") in 1..65535)
                result = withContext(Dispatchers.IO) {
                    val links = cfg.simulationLinks()
                    val settings = doc("profile" to profile.withProtections(cfg), "env" to env,
                        "dir" to app.noBackupFilesDir.absolutePath, "connections" to links)
                    val conditions = packet.withTestState(app.deviceReadings.sample(), env)
                    Native.request("trace", doc("settings" to settings, "packet" to conditions,
                        "simulation" to scenario.payload(), "links" to links))
                }
            } catch (e: InvalidSettings) {
                error = e.message?.takeIf { it.startsWith("Couldn’t load protected") }
                    ?: "Check the address. Try a numeric IP such as 192.0.2.1."
            } catch (_: IllegalArgumentException) {
                error = "Enter a port between 1 and 65535."
            } finally {
                pending = false
            }
        }
    }
    if (error.isNotEmpty()) RuleWarning(error)
    result?.let { TraceResult(cfg, profile, it, phase, dnsTest, scenario) }
}

@Composable
private fun TraceResult(cfg: Doc, profile: Doc, res: Doc, phase: Phase, dnsTest: Boolean, scenario: FailureScenario) {
    val d = res.getJSONObject("decision")
    val route = d.text("Route")
    val tail = res.text("tailRoute")
    val backup = res.text("tailBackup")
    val skipped = res.optBoolean("directSkipped")
    val dnsRoute = res.text("dnsRoute")
    val attempts = res.values("available")
    val effective = if (dnsTest) dnsRoute else route
    val requested = res.text("deniedRoute").ifEmpty { effective }
    val outcome = res.getJSONObject("outcome")
    val selected = outcome.text("route")
    val simulated = scenario.active
    val issue = outcome.text("issue")
    val summary = when {
        issue.isNotEmpty() -> "Unknown"
        route == "block" || dnsRoute == "block" -> "Blocked"
        !simulated && phase != Phase.ON -> "Configured for ${cfg.routeName(effective)}"
        selected.isEmpty() -> if (dnsTest) "DNS lookup fails" else "No available connection"
        res.optBoolean("magicDNS") -> "MagicDNS · ${cfg.routeName(selected)}"
        outcome.optBoolean("backup") -> "Backup · ${cfg.routeName(selected)}"
        dnsTest -> "DNS route · ${cfg.routeName(selected)}"
        else -> "Try ${cfg.routeName(selected)}"
    }
    val reason = when {
        issue.isNotEmpty() -> issue
        d.text("Protection").isNotEmpty() -> "Global protection · ${d.text("Protection")}"
        res.text("interactive") == "block" -> if (d.text("Reason") == "Outside allowlist")
            "No approval matches this request" else "Blocked by a saved decision"
        dnsTest && route != "block" && d.text("DNSRule").isNotBlank() &&
            (!res.optBoolean("magicDNS") || dnsRoute == d.text("DNS")) -> "DNS rule · ${d.text("DNSRule")}"
        dnsTest && route != "block" && d.text("DNS") == "block" -> "DNS lookups blocked by this profile"
        else -> when (d.text("Reason")) {
            "Rule" -> "Your rule · ${d.text("Rule")}"
            "Tailnet" -> "System rule · $TAIL_RULE_TITLE"
            "Filter" -> "Blocked by ${d.text("List")}"
            "Restricted route" -> "Restricted by your profile"
            "Unknown app" -> "Your profile blocks unidentified apps"
            "Network operator data unavailable", "Country data unavailable" -> d.text("Reason")
            else -> d.text("Reason").stateIssueDescription() ?: "Default for ${profile.name}"
        }
    }
    Panel {
        Line(summary, reason)
        if (scenario.checksOutcome) {
            val status = outcome.text("expectation")
            if (status == "miss") RuleWarning(status.expectationLabel()) else Caption(status.expectationLabel())
            if (scenario.expected == "protected" && outcome.optBoolean("directEligible") && !selected.directRoute)
                Caption("A route outside the VPN is also eligible.")
        }
        if (d.text("Protection").isNotEmpty()) Caption(cfg.protectionLabel(d.text("Restriction")))
        if (d.text("ProtectedBackup").isNotEmpty()) Line("Backup restricted by", d.text("ProtectedBackup"))
        if (issue.isEmpty() && outcome.values("skipped").isNotEmpty()) Line("DNS timeouts", outcome.values("skipped").joinToString(" → "))
        if (issue.isEmpty() && dnsTest && outcome.text("server").isNotBlank() && !res.optBoolean("magicDNS"))
            Line("DNS server", outcome.text("server"))
        if (res.optBoolean("modeled")) Caption("Assumes enabled WireGuard servers are available except those you turned off in this test.")
        if (res.text("interactive") == "ask") Line("Firewall", "Ask before forwarding")
        if (res.text("interactive") == "allow") Line("Firewall", "Saved approval")
        if (backup.isNotBlank()) {
            if (res.has("lanMatch")) Line("Local route", res.text("lanMatch"))
            if (res.optBoolean("lanUnknown")) Caption("Local routes unavailable for this network. Luna tries direct first.")
            val label = when {
                skipped -> "Direct skipped · No local route"
                backup == "block" -> "No Tailscale backup"
                else -> "If the route outside the VPN fails"
            }
            Line(label, cfg.tailTraceDetail(res))
        } else if (tail.isNotBlank()) {
            val label = when {
                d.text("Reason") == "Tailnet" && effective == tail -> if (tail == "block") "Why it was blocked" else "Matched destination"
                effective != tail -> "Overridden system rule · $TAIL_RULE_TITLE"
                else -> "Matching system rule · $TAIL_RULE_TITLE"
            }
            Line(label, cfg.tailTraceDetail(res))
        }
        if (!dnsTest && route != "block") Caption("Choose DNS lookup to test the resolver separately.")
        if (effective != "block" && !simulated && phase != Phase.ON)
            Caption("Start Luna Net to check available connections and backups.")
        else if (issue.isEmpty() && effective != "block" && selected.isEmpty()) {
            Caption(if (scenario.network == "offline") "No network available."
                else if (dnsTest) "No eligible DNS server would reply." else "No eligible path remains.")
        }
        Disclosure("Decision details", res.ruleMatchSummary()) {
            Line(if (dnsTest) "Requested DNS route" else "Requested connection", cfg.routeName(requested))
            res.stateDetails(cfg).forEach { (label, value) -> Line(label, value) }
            res.ruleTraceFields().forEach { (label, value) -> Line(label, value) }
            if (res.has("websiteCheck")) Line("Website check", when {
                !res.optBoolean("websiteCheck") -> "No wait needed"
                res.has("websiteRule") -> joinFields("Wait for app data", res.text("websiteRule"))
                res.text("interactive") in setOf("ask", "allow", "block") -> "Wait for app data · Firewall"
                else -> "Wait for app data · Protection or filter list"
            })
            if (d.optBoolean("Bypass")) Line("Filter lists", "Skipped by rule")
            if (d.text("List").isNotBlank()) Line("Filter list", d.text("List"))
            if (d.text("DNSRule").isNotBlank()) Line("DNS rule", d.text("DNSRule"))
            if (!dnsTest) Line("Connections to try", attempts.joinToString(" → ") { cfg.routeName(it) }.ifEmpty { "None" })
        }
    }
}
