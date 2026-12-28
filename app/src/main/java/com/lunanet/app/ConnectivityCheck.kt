package com.lunanet.app

import android.net.InetAddresses
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.InetAddress
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class CheckRoute(val epoch: Long, val servers: List<String>)
private data class CheckPlan(
    val id: String, val epoch: Long, val server: String, val url: String,
    val https: Boolean, val udp: Boolean, val dns: Boolean,
) {
    val valid get() = (https || udp || dns) && (url.isBlank() || url.startsWith("https://"))

    fun request(token: String) = doc("check" to doc(
        "id" to id, "epoch" to epoch, "token" to token, "server" to server, "url" to url,
        "https" to https, "udp" to udp, "dns" to dns,
    ))
}

private data class Observations(val plan: CheckPlan, val rows: List<Doc>) {
    val checked = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
    val publicIPs = rows.filter { it.text("Kind") != "dns" }.map { it.text("IP") }.filter(String::isNotEmpty).toSet()
    val resolver = rows.firstOrNull { it.text("Kind") == "dns" }?.text("IP").orEmpty()
}

@Composable
internal fun CheckConnectivity(
    cfg: Doc, profile: Doc, network: String, running: Boolean, close: () -> Unit, home: () -> Unit,
    request: (String, Doc) -> Doc = { op, args -> Native.request(op, args) },
) {
    val routes = remember(cfg, profile) { cfg.downloadRoutes(profile) }
    var id by retain(profile.id) { mutableStateOf(profile.internet.takeIf { it in routes }.orEmpty()) }
    var url by retain(profile.id) { mutableStateOf("") }
    val active = remember { mutableStateOf("") }
    var reports by retain(profile, network, running) { mutableStateOf(emptyMap<String, Observations>()) }
    Sheet("Check public IP", close) {
        RoutePick(cfg, "Connection", id, routes, profile = profile) { if (active.value.isEmpty()) id = it }
        Field("Custom IP website (optional)", url, placeholder = "https://…") {
            if (active.value.isEmpty()) url = it.trim()
        }
        if (!running) {
            Caption("Start Luna Net to check this connection.")
            MainButton("Go to Home") { close(); home() }
            return@Sheet
        }
        if (id.isBlank() || id !in routes) {
            Caption("Choose a VPN or regular internet.")
            return@Sheet
        }
        val current = key(profile, network, id) {
            produceState<CheckRoute?>(null) {
                // This reads local state only. An epoch change invalidates earlier comparisons.
                while (true) {
                    value = withContext(Dispatchers.IO) {
                        try {
                            val menu = request("connectivityOptions", doc("id" to id))
                            CheckRoute(menu.getLong("epoch"), menu.values("servers").distinct())
                        } catch (_: InvalidSettings) { CheckRoute(0, emptyList()) }
                    }
                    delay(5_000)
                }
            }.value
        }
        when {
            current == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            current.epoch == 0L -> RuleWarning(if (cfg.connection(id)?.isTail == true)
                "Connect to a Tailscale exit node to check this route." else "This connection is unavailable.")
            else -> key(id, current) {
                if (profile.onDemandMinutes(id) > 0) Caption("Running checks starts this VPN if needed.")
                CheckForm(id, url, current, routes, reports, request, active) { result ->
                    reports = reports.filterValues { it.plan.epoch == current.epoch } + (id to result)
                }
            }
        }
    }
}

@Composable
private fun CheckForm(
    id: String, url: String, route: CheckRoute, routes: Map<String, String>, reports: Map<String, Observations>,
    request: (String, Doc) -> Doc, active: MutableState<String>, complete: (Observations) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var token by active
    val busy = token.isNotEmpty()
    fun cancel() {
        val run = token
        if (run.isNotEmpty()) {
            token = ""
            request("cancelConnectivity", doc("id" to run))
        }
    }
    DisposableEffect(Unit) { onDispose { cancel() } }
    val custom = url.isNotEmpty()
    var server by retain(route, id) { mutableStateOf(route.servers.firstOrNull().orEmpty()) }
    var https by retain { mutableStateOf(true) }
    var udp by retain { mutableStateOf(true) }
    var dns by retain { mutableStateOf(true) }
    val useServer = server.isNotEmpty()
    val plan = CheckPlan(id, route.epoch, server, url, custom || https,
        !custom && udp && useServer, !custom && dns && useServer)
    var error by remember(plan) { mutableStateOf(false) }
    var expected by retain(id) { mutableStateOf("") }
    var expectedDNS by retain(id) { mutableStateOf("") }
    val publicCheck = plan.https || plan.udp
    val exits = remember(expected, publicCheck) { expectedIPs(if (publicCheck) expected else "") }
    val resolvers = remember(expectedDNS, plan.dns) { expectedIPs(if (plan.dns) expectedDNS else "") }

    if (!custom) Panel {
        Toggle("HTTPS · TCP", "Cloudflare · IPv4 and IPv6", https) { if (!busy) https = it }
        if (useServer) {
            Toggle("UDP", "Cloudflare STUN · uses DNS", udp) { if (!busy) udp = it }
            Toggle("Identify DNS resolver", "Akamai · resolver IP and client subnet", dns) { if (!busy) dns = it }
        } else Caption("UDP and resolver checks need DNS on this connection.")
    }
    if (useServer && (plan.udp || plan.dns || custom)) {
        if (route.servers.size > 1) Pick("DNS server", server, route.servers.associateWith(::displayResolver)) {
            if (!busy) server = it
        } else DetailField("DNS server", displayResolver(server))
    }
    val comparing = publicCheck && expected.isNotBlank() || plan.dns && expectedDNS.isNotBlank()
    Disclosure("Expected addresses", if (comparing) "Compare locally" else "Optional") {
        Caption("Separate IPs with commas. To compare a VPN with regular internet, check both separately.")
        if (publicCheck) Field("Expected public IPs", expected, lines = 3) { expected = it }
        if (plan.dns) Field("Expected resolver IPs", expectedDNS, lines = 3) { expectedDNS = it }
    }
    when {
        custom -> Caption("Only this site will be checked. It sees your public IP and must return it as plain text.")
        plan.dns && (plan.https || plan.udp) -> Caption("Cloudflare sees your public IP. Akamai sees the resolver and may see a client subnet.")
        plan.dns -> Caption("Akamai sees the resolver and may see a client subnet.")
        plan.valid -> Caption("Cloudflare sees your public IP.")
    }
    if (id == "direct") RuleWarning("Uses regular internet without a VPN.")
    if (custom && !plan.valid) RuleWarning("Use an address starting with https://.")
    if (exits == null || resolvers == null) RuleWarning("Enter only IP addresses, separated by commas.")
    if (busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        MainButton("Cancel check") { cancel() }
        return
    }
    MainButton(if (id == "direct") "Check without VPN" else "Run checks",
        enabled = plan.valid && exits != null && resolvers != null) {
        val run = newId()
        token = run
        error = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { request("checkConnectivity", plan.request(run)) }
                if (token == run) complete(Observations(plan, result.rows("results")))
            } catch (_: InvalidSettings) {
                if (token == run) error = true
            } finally {
                if (token == run) token = ""
            }
        }
    }
    if (error) {
        RuleWarning("Connection changed or unavailable. Check the selected route and try again.")
        return
    }
    val result = reports[id]?.takeIf { it.plan == plan } ?: return
    val comparisons = reports.values.filter {
        it.plan.epoch == plan.epoch && it.plan.url == plan.url && it.plan.id in routes &&
            (it.plan.id == "direct") != (plan.id == "direct")
    }
    CheckResults(result, comparisons, routes, exits.orEmpty(), resolvers.orEmpty())
}

private fun expectedIPs(text: String): Set<InetAddress>? {
    if (text.isBlank()) return emptySet()
    return text.split(',').map {
        val value = it.trim()
        if ('%' in value || !InetAddresses.isNumericAddress(value)) return null
        InetAddresses.parseNumericAddress(value)
    }.toSet()
}

private val observationNames = mapOf(
    "https4" to "HTTPS · IPv4", "https6" to "HTTPS · IPv6",
    "udp4" to "UDP · IPv4", "udp6" to "UDP · IPv6",
    "dns" to "Resolver seen by Akamai", "website" to "Public IP seen by the site",
)

private fun issueDescription(issue: String) = when (issue) {
    "timeout" -> "Timed out"
    "endpoint" -> "Use a public HTTPS address"
    "website" -> "Check that the site is reachable and returns one public IP"
    "lookup" -> "Couldn’t resolve the STUN server"
    "missing" -> "No STUN server address for this IP version"
    "blocked" -> "Blocked by global protection"
    else -> "No valid reply"
}

@Composable
private fun CheckResults(
    result: Observations, comparisons: List<Observations>, routes: Map<String, String>,
    exits: Set<InetAddress>, resolvers: Set<InetAddress>,
) {
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(result) { reveal.bringIntoView() }
    Column(Modifier.bringIntoViewRequester(reveal), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Section("Results")
        Caption("Checked at ${result.checked}. Other apps can follow different routing rules.")
        for (previous in comparisons) {
            val label = if (previous.plan.id == "direct") "regular internet" else routes.getValue(previous.plan.id)
            val common = result.publicIPs.intersect(previous.publicIPs)
            if (common.isNotEmpty()) RuleWarning("Possible exposure · Same public IP as $label (${common.joinToString()}).")
            else if (result.publicIPs.any { ip -> previous.publicIPs.any { (':' in ip) == (':' in it) } })
                Caption("Public IPs differ from $label.")
            if (previous.resolver.isNotBlank() && previous.resolver == result.resolver)
                Caption("Same resolver as $label. DNS services can be shared.")
        }
    }
    for (row in result.rows) {
        val kind = row.text("Kind")
        val dns = kind == "dns"
        val label = observationNames[kind] ?: continue
        val ip = row.text("IP")
        if (ip.isBlank()) {
            Panel { Line(label, "Inconclusive · ${issueDescription(row.text("Issue"))}") }
            continue
        }
        Panel {
            val observed = InetAddresses.parseNumericAddress(ip)
            val expected = if (dns) resolvers else exits.filter { it.address.size == observed.address.size }
            Line(label, ip)
            when {
                observed in expected -> Caption("Matches expected IP")
                expected.isNotEmpty() -> RuleWarning("Unexpected IP. Check your provider’s current addresses.")
            }
            DetailField("Time", "${row.optLong("Duration")} ms")
            if (dns) {
                DetailField("Transport", row.text("Transport"))
                DetailField("Client subnet", row.text("Subnet"))
            }
            Disclosure("Location and operator") { NetworkOwner(ip, showUnknown = true) }
        }
    }
}
