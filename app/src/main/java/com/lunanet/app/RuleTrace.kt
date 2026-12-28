package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TraceTarget(
    val ip: String = "", val dnsName: String = "", val protocol: String = "tcp", val port: Int = 443,
    val app: String = "", val background: Boolean? = false,
)

internal fun NetApplication.traceDecision(
    cfg: Doc, profile: Doc, env: Doc, packet: Doc, scenario: FailureScenario = FailureScenario.empty,
): Doc {
    val links = cfg.simulationLinks()
    // Explicit test values can still resolve a condition without local counters.
    val usage = try { traffic.seed(profile) } catch (_: InvalidSettings) { null }
    val settings = doc("profile" to profile.withProtections(cfg), "env" to env,
        "dir" to noBackupFilesDir.absolutePath, "connections" to links, "usage" to usage)
    val conditions = packet.withTestState(deviceReadings.sample(profile.observedApps()), env, scenario.network.isNotEmpty())
    return Native.request("trace", doc("settings" to settings, "packet" to conditions,
        "simulation" to scenario.payload(), "links" to links))
}

private fun Doc.ruleMatchSummary(): String {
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
    addAll(usageDetails())
    addAll(bandwidthDetails())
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
internal fun Trace(app: NetApplication, cfg: Doc, configured: Doc, env: Doc, close: () -> Unit, target: TraceTarget = TraceTarget()) {
    val p = app.liveProfile(cfg, configured)
    var dnsTest by retain { mutableStateOf(target.dnsName.isNotEmpty()) }
    var packet by retain { mutableStateOf(doc("protocol" to target.protocol, "port" to target.port.toString(),
        "app" to target.app, "background" to target.background,
        "followProtocol" to "tcp", "followPort" to "443",
        "ip" to target.ip, "domain" to target.dnsName)) }
    var scenario by retain(cfg, p) { mutableStateOf(FailureScenario.empty) }
    val testAmount = retain { TrafficAmount() }
    var history by retain(cfg, p, scenario) { mutableStateOf(false) }
    val network = scenario.network.ifEmpty { env.text("network") }
    val ssid = if (scenario.network.isEmpty()) env.text("ssid") else scenario.ssid
    val phase by app.phase.collectAsStateWithLifecycle()
    var choose by rememberMenuState(false)
    Sheet("Test a rule", close) {
        fun field(key: String, value: Any) { packet = packet.change(key to value) }
        val proto = if (dnsTest) packet.text("dnsProtocol", "udp") else packet.text("protocol")
        val port = if (dnsTest) "53" else packet.text("port")
        val followPort = packet.text("followPort").toIntOrNull() ?: -1
        PageColumns(first = {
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
            DevicePicker(cfg, "Test a saved device", services = true, namedOnly = dnsTest) { device, service ->
                field("domain", if (dnsTest) device.text("hostname") else "")
                if (!dnsTest) field("ip", device.text("virtual"))
                if (service != null) {
                    field(if (dnsTest) "followProtocol" else "protocol", service.text("protocol"))
                    field(if (dnsTest) "followPort" else "port", service.getInt("port").toString())
                }
            }
            Caption("Local simulation · No traffic sent")
        }, second = {
            Disclosure("Test conditions", "${ruleNetworks[network] ?: "Offline"} · ${proto.uppercase()} · Port $port") {
                Field("App package name", packet.text("app")) { field("app", it.trim()) }
                if (!dnsTest) Field("Port", packet.text("port")) { field("port", it) }
                Pick("Protocol", proto, ruleProtocols - "") { field(if (dnsTest) "dnsProtocol" else "protocol", it) }
                Pick("App state", packet.text("background"),
                    mapOf("" to "Unknown", "false" to "Foreground", "true" to "Background")) {
                    packet = packet.change("background" to it.toBooleanStrictOrNull())
                }
                TrafficTestFields(p, packet, testAmount) { packet = it }
                StateTestFields(cfg, p, packet, scenario.down, network == "offline", scenario.network.isNotEmpty(), ::field)
            }
            if (dnsTest) {
                val aliases = packet.text("testAliases")
                val addresses = packet.text("testAddresses")
                val supplied = aliases.isNotBlank() || addresses.isNotBlank()
                Disclosure("Simulate a DNS answer", if (supplied) "Using your test answer" else "Optional · CNAME targets and IPs") {
                    Caption("Test how Luna checks a reply from a DNS server. Separate names or addresses with commas or spaces.")
                    Field("CNAME targets", aliases, lines = 3) { field("testAliases", it) }
                    Field("Answer IPs", addresses, lines = 3) { field("testAddresses", it) }
                }
                val followProtocol = packet.text("followProtocol")
                Disclosure("Connection after DNS", "${followProtocol.uppercase()} · Port ${packet.text("followPort")}") {
                    Caption("Test a connection to each IP returned by a sample answer, local rule or MagicDNS.")
                    Field("Destination port", packet.text("followPort")) { field("followPort", it.trim()) }
                    Pick("Connection protocol", followProtocol, ruleProtocols - "") { field("followProtocol", it) }
                }
            }
            Panel {
                ScenarioChooser(cfg, p, scenario, env) { scenario = it }
                if (scenario.active) {
                    HorizontalDivider()
                    Line("Compare with History", "Test these conditions across ${p.name} traffic", onClick = { history = true })
                }
            }
        })
        if (history) FailureHistory(app, cfg, p, scenario) { history = false }
        // Changing the sample or active network cancels this run and drops stale results and errors.
        key(packet, dnsTest, scenario, cfg, p, phase, env.optJSONArray("servers")?.toString(), env.text("handle"), env.text("network"), env.text("ssid"),
            env.opt("metered"), env.opt("roaming"), env.optJSONObject("trusted")?.toString(),
            env.opt("offset"), env.optJSONArray("lanRoutes")?.toString()) {
            val invalidBattery = packet.invalidTestBattery()
            val invalidTraffic = testAmount.invalid ||
                packet.has("trafficConnections") && packet.text("trafficConnections").toLongOrNull() == null
            val invalidPort = dnsTest && (followPort !in 1..65535 || followPort == 53)
            if (invalidBattery) RuleWarning("Enter a battery level from 0 to 100%.")
            if (invalidTraffic) RuleWarning("Enter a smaller amount for app traffic.")
            if (invalidPort) RuleWarning("For the connection after DNS, choose a port from 1 to 65535 other than DNS port 53.")
            val sample = packet.change("port" to (port.toIntOrNull() ?: -1), "protocol" to proto, "query" to dnsTest,
                "network" to network, "ssid" to ssid, "offset" to env.opt("offset"), "followPort" to followPort.takeIf { dnsTest },
                "followProtocol" to packet.text("followProtocol").takeIf { dnsTest },
                "testAliases" to packet.text("testAliases").takeIf { dnsTest && it.isNotBlank() },
                "testAddresses" to packet.text("testAddresses").takeIf { dnsTest && it.isNotBlank() },
                "ip" to if (dnsTest) null else packet.text("ip"))
            TraceRun(app, cfg, p, env, phase, sample, scenario,
                enabled = !invalidBattery && !invalidTraffic && !invalidPort && (!dnsTest || packet.text("domain").isNotBlank()))
        }
    }
    if (choose) AppPicker(app, { choose = false }) {
        packet = packet.change("app" to it)
        choose = false
    }
}

@Composable
private fun TraceRun(
    app: NetApplication, cfg: Doc, profile: Doc, env: Doc, phase: Phase, packet: Doc, scenario: FailureScenario,
    enabled: Boolean,
) {
    var result by remember { mutableStateOf<Doc?>(null) }
    var error by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    MainButton(if (pending) "Testing…" else "Run test", enabled = !pending && enabled) {
        error = ""
        result = null
        pending = true
        scope.launch {
            try {
                require(packet.getInt("port") in 1..65535)
                result = withContext(Dispatchers.IO) { app.traceDecision(cfg, profile, env, packet, scenario) }
            } catch (e: InvalidSettings) {
                error = when (val message = e.message.orEmpty()) {
                    "Invalid saved budget counter", "Invalid saved traffic counters",
                    "Invalid saved traffic window" -> "Luna couldn’t read saved usage for this profile."
                    "Enter up to 64 IPv4 or IPv6 answer addresses",
                    "Enter up to 64 different CNAME targets without loops" -> "$message."
                    else -> message.takeIf { it.startsWith("Couldn’t load protected") }
                        ?: "Check the address. Try a numeric IP such as 192.0.2.1."
                }
            } catch (_: IllegalArgumentException) {
                error = "Enter a port between 1 and 65535."
            } finally {
                pending = false
            }
        }
    }
    if (error.isNotEmpty()) RuleWarning(error)
    result?.let { trace ->
        TraceResult(cfg, profile, trace, phase, packet.optBoolean("query"), scenario)
        val connections = trace.rows("connections")
        if (connections.isNotEmpty()) {
            Section("After DNS · ${packet.text("followProtocol").uppercase()} ${packet.getInt("followPort")}")
            Caption("Assumes Luna can see the name when the app connects.")
            DisclosureGroup {
                for (connection in connections) {
                    TraceResult(cfg, profile, connection.getJSONObject("result"), phase, false, scenario, connection.text("ip"))
                }
            }
        }
    }
}

@Composable
private fun TraceResult(
    cfg: Doc, profile: Doc, res: Doc, phase: Phase, dnsTest: Boolean, scenario: FailureScenario, address: String = "",
) {
    val d = res.getJSONObject("decision")
    val route = d.text("Route")
    val tail = res.text("tailRoute")
    val backup = res.text("tailBackup")
    val defaultBackup = res.optBoolean("defaultBackup")
    val fallback = d.text("Fallback")
    val skipped = res.optBoolean("directSkipped")
    val dnsRoute = res.text("dnsRoute")
    val local = dnsRoute == LOCAL_ANSWER
    val attempts = res.values("available")
    val effective = if (dnsTest) dnsRoute else route
    val requested = res.text("deniedRoute").ifEmpty { effective }
    val outcome = res.getJSONObject("outcome")
    val checks = res.rows("dnsChecks")
    val refused = checks.refusedAnswer()
    val selected = if (refused) outcome.text("dnsRoute").ifBlank { dnsRoute } else outcome.text("route")
    val simulated = scenario.active
    val issue = outcome.text("issue")
    val summary = when {
        issue.isNotEmpty() -> "Unknown"
        refused -> "DNS answer refused"
        route == "block" || dnsRoute == "block" -> "Blocked"
        local -> LOCAL_ANSWER_LABEL
        !simulated && phase != Phase.ON -> "Configured for ${cfg.routeName(effective)}"
        selected.isEmpty() -> if (dnsTest) "DNS lookup fails" else "No available connection"
        res.optBoolean("magicDNS") -> "MagicDNS · ${cfg.routeName(selected)}"
        outcome.optBoolean("backup") -> "Backup · ${cfg.routeName(selected)}"
        dnsTest -> "DNS route · ${cfg.routeName(selected)}"
        else -> "Try ${cfg.routeName(selected)}"
    }
    val reason = when {
        issue.isNotEmpty() -> issue
        res.optBoolean("budgetBlocked") || d.text("Reason") == "Data budget" -> res.budgetBlockExplanation()
        d.text("Protection").isNotEmpty() -> "Global protection · ${d.text("Protection")}"
        res.text("interactive") == "block" -> if (d.text("Reason") == "Outside allowlist")
            "No approval matches this request" else "Blocked by a saved decision"
        d.text("Reason") == "Local DNS name" -> LOCAL_NAME_BLOCKED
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
            else -> deviceDecisionLabel(d.text("Reason")) ?: d.text("Reason").stateIssueDescription() ?: "Default for ${profile.name}"
        }
    }
    val expectation = if (scenario.checksOutcome) outcome.text("expectation").expectationLabel() else ""
    @Composable fun Details() {
        if (refused) Line(if (outcome.optBoolean("backup")) "Backup DNS route" else "DNS route", cfg.routeName(selected))
        val path = cfg.wirePathLabel(selected.ifBlank { effective })
        if (path.isNotEmpty()) Line(if (selected.isEmpty()) "Configured chain" else "WireGuard chain", path)
        checks.dnsCheckSummaries().forEach { (label, detail) -> Line(label, detail) }
        if (res.text("dnsNote").isNotBlank()) Caption(res.text("dnsNote"))
        val idleMinutes = profile.onDemandMinutes(selected)
        if (issue.isEmpty() && idleMinutes > 0) {
            Line("VPN startup", "On demand · Disconnect after ${timeoutLabel(idleMinutes * 60)} idle")
        }
        res.recordedDevice()?.let { device ->
            Line("Saved device", joinFields(device.name, device.service))
            if (dnsTest || route == "block") Line("Virtual IP", device.virtual)
            else {
                Line("Virtual IP → Device IP", "${device.virtual} → ${device.ip}")
                Line("Device path", cfg.routeName(res.text("deviceRoute")))
                if (res.text("devicePathReason").isNotEmpty()) Line("Path selection", res.text("devicePathReason"))
                if (attempts.size > 1) Line("If unavailable", attempts.drop(1).joinToString("\n") { cfg.routeWithStartup(profile, it) })
            }
            if (!dnsTest && res.rows("devicePaths").isNotEmpty()) Disclosure("Access paths") {
                DeviceTracePaths(cfg, profile, res)
            }
        }
        if (scenario.checksOutcome) {
            if (outcome.text("expectation") == "miss") RuleWarning(expectation) else Caption(expectation)
            if (scenario.expected == "protected" && outcome.optBoolean("directEligible") && !selected.directRoute)
                Caption("A route outside the VPN is also eligible.")
        }
        if (d.text("Protection").isNotEmpty()) Caption(cfg.protectionLabel(d.text("Restriction")))
        if (d.text("ProtectedBackup").isNotEmpty()) Line("Backup restricted by", d.text("ProtectedBackup"))
        if (issue.isEmpty() && outcome.values("skipped").isNotEmpty())
            Line("DNS timeouts", outcome.values("skipped").joinToString(" → ", transform = ::displayResolver))
        if (issue.isEmpty() && dnsTest && !local && outcome.text("server").isNotBlank() && !res.optBoolean("magicDNS"))
            Line("DNS server", displayResolver(outcome.text("server")))
        if (dnsTest && !local && effective != "block" && !res.optBoolean("magicDNS")) {
            val dnsBackup = profile.text("dnsFallback")
            if (res.optBoolean("dnsNoFallback")) Line("DNS backup", "Disabled by rule")
            else if (dnsBackup.isNotBlank() && dnsBackup != "block") {
                Line("DNS backup", joinFields(cfg.routeName(dnsBackup), profile.text("backupResolver").resolverLabel()))
                profile.plainBackupWarning(d.text("Resolver"))?.let { RuleWarning(it) }
            }
        }
        if (res.optBoolean("modeled") && !local) Caption("Assumes enabled WireGuard servers are available except those you turned off in this test.")
        if (res.text("interactive") == "ask") Line("Firewall", "Ask before forwarding")
        if (res.text("interactive") == "allow") Line("Firewall", "Saved approval")
        if (!dnsTest && backup.isBlank() && route != "block" && fallback.isNotBlank() && fallback != "block") {
            Line("Configured backup", res.backupPathLabel(cfg.routeWithStartup(profile, fallback)))
        } else if (defaultBackup && fallback.isEmpty() && d.text("ProtectedBackup").isEmpty() && tail != "block") {
            Line("Default connection as backup", if (profile.internet == route) "Already the first choice" else "No eligible backup")
        }
        if (backup.isNotBlank()) {
            if (res.has("lanMatch")) Line("Local route", res.text("lanMatch"))
            if (res.optBoolean("lanUnknown")) Caption("Local routes unavailable for this network. Luna tries direct first.")
            val label = when {
                skipped -> "Direct skipped · No local route"
                backup == "block" -> "No Tailscale backup"
                else -> "If the route outside the VPN fails"
            }
            Line(label, res.backupPathLabel(cfg.tailTraceDetail(res)))
        } else if (tail.isNotBlank()) {
            val label = when {
                d.text("Reason") == "Tailnet" && effective == tail -> if (tail == "block") "Why it was blocked" else "Matched destination"
                defaultBackup && tail == "block" -> "Tailscale backup unavailable"
                defaultBackup && fallback == tail -> "Matched destination"
                effective != tail -> "Overridden system rule · $TAIL_RULE_TITLE"
                else -> "Matching system rule · $TAIL_RULE_TITLE"
            }
            Line(label, cfg.tailTraceDetail(res))
        }
        if (!dnsTest && address.isEmpty() && route != "block") Caption("Choose DNS lookup to test the resolver separately.")
        if (effective != "block" && !local && !simulated && phase != Phase.ON)
            Caption("Start Luna Net to check available connections and backups.")
        else if (issue.isEmpty() && effective != "block" && selected.isEmpty()) {
            Caption(if (scenario.network == "offline") "No network available."
                else if (dnsTest) "No eligible DNS server would reply." else "No eligible path remains.")
        }
        res.optJSONObject("serverChoice")?.let { ServerChoiceDetails(it, preview = true) }
        Disclosure("Decision details", res.ruleMatchSummary()) {
            if (!local) Line(if (dnsTest) "Requested DNS route" else "Requested connection", cfg.routeName(requested))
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
            if (!dnsTest) Line("Connections to try", attempts.joinToString("\n") { cfg.routeWithStartup(profile, it) }.ifEmpty { "None" })
        }
    }
    if (address.isEmpty()) Panel {
        Line(summary, reason)
        if (dnsTest && res.rows("connections").isEmpty() && res.values("answers").isNotEmpty())
            DetailField("Addresses", res.values("answers").joinToString("\n"))
        Details()
    } else Disclosure(joinFields(address, summary), joinFields(reason, expectation)) {
        Caption(reason)
        Details()
    }
}
