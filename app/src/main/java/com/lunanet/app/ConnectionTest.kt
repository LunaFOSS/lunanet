package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

internal data class ConnectionTarget(
    val host: String = "", val port: Int = 443, val routeId: String = "", val deviceId: String = "",
)

private data class TcpPlan(
    val target: ConnectionTarget, val epoch: Long, val routeName: String, val server: String,
    val family: Int, val count: Int,
) {
    val direct get() = target.routeId == "direct" || target.routeId == "lan"

    fun request(token: String) = doc("service" to doc(
        "host" to target.host, "port" to target.port, "deviceID" to target.deviceId,
        "id" to target.routeId, "epoch" to epoch, "server" to server,
        "family" to family, "count" to count, "token" to token,
    ))
}

@Composable
internal fun ConnectionTest(
    app: NetApplication, cfg: Doc, profile: Doc, running: Boolean, initial: ConnectionTarget = ConnectionTarget(),
    close: () -> Unit,
) {
    val policy by app.appliedPolicy.collectAsStateWithLifecycle()
    val network by app.environment.collectAsStateWithLifecycle()
    Sheet(NetworkTool.SERVICE.title, close) {
        ConnectionTestForm(cfg, profile, running, initial, policy, network.text("handle")) { op, args ->
            Native.request(op, args)
        }
    }
}

private val versions = mapOf("0" to "Compare IPv4 and IPv6", "4" to "IPv4 only", "6" to "IPv6 only")
private val attempts = mapOf("1" to "Once", "5" to "5 times", "10" to "10 times", "20" to "20 times", "60" to "60 times")

@Composable
internal fun ConnectionTestForm(
    cfg: Doc, profile: Doc, running: Boolean, initial: ConnectionTarget, policy: AppliedPolicy?, network: String,
    request: (String, Doc) -> Doc,
) {
    var input by retain(initial) { mutableStateOf(initial.host) }
    var port by retain(initial) { mutableStateOf(initial.port.toString()) }
    var count by retain { mutableStateOf("1") }
    var version by retain { mutableStateOf("0") }
    if (initial.deviceId.isEmpty()) {
        Field("Host or IP address", input, placeholder = "e.g. example.org") { input = it }
    } else {
        DetailField("Saved device", cfg.rows("devices").find { it.id == initial.deviceId }?.name ?: "Unavailable")
        DetailField("Virtual IP", initial.host)
    }
    NumberField("TCP port", port) { port = it }
    if (!running) return Caption("Start Luna Net to check a connection.")
    val target = remember(input) { parseLookupTarget(input) }
    if (target == null) {
        if (input.isNotBlank()) RuleWarning("Enter one hostname or IP address. Put the port in its own field.")
        else Caption("Check whether a service accepts TCP connections. Use a hostname to compare IPv4 and IPv6, or a saved device to test an access path.")
        return
    }
    val number = port.toIntOrNull()?.takeIf { it in 1..65535 }
    if (number == null) RuleWarning("Enter a port from 1 to 65535.")
    var revision by remember { mutableIntStateOf(0) }
    key(target, initial, policy, network, revision) {
        val menu by produceState<Doc?>(null) {
            delay(200)
            val args = doc("service" to doc("host" to target.value, "deviceID" to initial.deviceId))
            value = try { withContext(Dispatchers.IO) { request("serviceOptions", args) } }
                catch (e: InvalidSettings) { doc("Issue" to e.message) }
        }
        val options = menu ?: return DelayedProgress()
        val routes = remember(options) { options.rows("Routes").associateBy { it.text("ID") } }
        val device = options.text("DeviceID")
        // A missing or changed VPN must never silently select regular internet or a LAN.
        var selected by remember {
            val preferred = when {
                initial.routeId.isNotBlank() -> initial.routeId
                device.isNotBlank() -> routes.keys.firstOrNull()
                initial.host.isNotBlank() -> null
                else -> profile.internet
            }
            mutableStateOf(preferred?.takeIf { it in routes && it != "direct" && it != "lan" }.orEmpty())
        }
        val route = routes[selected]
        val servers = route?.values("Servers").orEmpty()
        var server by remember(selected) { mutableStateOf(servers.firstOrNull().orEmpty()) }
        Panel {
            if (device.isNotEmpty() && initial.deviceId.isEmpty()) DetailField("Saved device", options.text("Device"))
            if (routes.isNotEmpty()) {
                val placeholder = if (route == null) "Choose a connection" else null
                if (device.isEmpty()) {
                    RoutePick(cfg, "Connection", selected, routes.mapValues { it.value.text("Name") },
                        placeholder = placeholder, profile = profile) { selected = it }
                } else {
                    val names = routes.mapValues { (_, r) -> joinFields(r.text("Name"), r.text("IP")) }
                    Pick("Access path", selected, names, placeholder = placeholder) { selected = it }
                }
            }
            val issue = route?.text("Issue").orEmpty().ifEmpty { options.text("Issue") }
            if (issue.isNotEmpty()) RuleWarning(issue)
            if (servers.isNotEmpty()) {
                if (servers.size == 1) DetailField("Resolve with", displayResolver(server))
                else Pick("DNS server", server, servers.associateWith(::displayResolver)) { server = it }
                Pick("IP version", version, versions) { version = it }
            }
            Pick("Attempts", count, attempts) { count = it }
        }
        val valid = route != null && route.text("Issue").isEmpty() && number != null
        if (valid) {
            val plan = TcpPlan(ConnectionTarget(target.value, number, selected, device), options.optLong("Epoch"),
                route.text("Name"), server, if (servers.isEmpty()) 0 else version.toInt(), count.toInt())
            if (plan.count > 1) Caption("Waits one second between rounds and reuses the first address for each IP version.")
            if (profile.onDemandMinutes(selected) > 0) Caption("This can start the selected VPN. Startup may add to the first timing.")
            Caption("Luna opens and closes a TCP connection without sending app data. This check skips app rules and uses only the path shown.")
            TcpTestAction(plan, request) { revision++ }
        }
        TextButton(onClick = { revision++ }) {
            Icon(Icons.Outlined.Refresh, null)
            Text(" Reload connections")
        }
    }
}

// Only a button press can create a run. Resuming the app must not restart a test.
private class TcpRun(private val plan: TcpPlan, private val request: (String, Doc) -> Doc) {
    private val token = newId()
    private val id = doc("id" to token)
    private lateinit var job: Job
    var running by mutableStateOf(true)
        private set
    var issue by mutableStateOf("")
        private set
    var rounds by mutableStateOf(emptyList<List<Doc>>())
        private set

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { request("startServiceTest", plan.request(token)) }
                for (i in 1..plan.count) {
                    val round = withContext(Dispatchers.IO) { request("serviceRound", id) }
                    rounds = rounds + listOf(round.rows("results"))
                    if (round.optBoolean("done") || i == plan.count) break
                    delay(1_000)
                }
            } catch (error: InvalidSettings) {
                ensureActive()
                issue = error.message ?: "Connection changed."
            } finally {
                running = false
                // Repeat the local cancellation in case Stop raced the registration.
                cancelNative()
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        issue = "Stopped"
        job.cancel()
        cancelNative()
    }

    private fun cancelNative() {
        try { request("stopServiceTest", id) } catch (_: InvalidSettings) { /* Session already closed. */ }
    }
}

@Composable
private fun TcpTestAction(plan: TcpPlan, request: (String, Doc) -> Doc, reload: () -> Unit) {
    val scope = rememberCoroutineScope()
    var current by remember(plan) { mutableStateOf<TcpRun?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Watch before the first tap, including a pause before results are composed.
    LifecycleResumeEffect(plan) {
        onPauseOrDispose { current?.stop() }
    }
    fun start() {
        if (lifecycle.currentState != Lifecycle.State.RESUMED || current?.running == true) return
        current = TcpRun(plan, request).also { it.start(scope) }
    }
    val label = if (plan.direct) "Test without VPN" else "Start test"
    MainButton(label, enabled = current == null, onClick = ::start)
    val run = current ?: return
    Sheet("TCP results", { run.stop(); current = null }) {
        val rows = run.rounds.flatten().groupBy { it.optInt("Family") }.values.toList()
        Panel {
            Line(plan.target.host, joinFields("TCP ${plan.target.port}", plan.routeName))
            if (plan.server.isNotEmpty()) DetailField("Resolve with", displayResolver(plan.server))
            if (rows.size == 2 && plan.count > 1) {
                HorizontalDivider()
                rows.forEach { family ->
                    val stats = tcpTimingStats(family.timings())
                    val summary = if (stats == null) "No connections" else
                        joinFields("${stats.successes} connected", "Median ${tcpDuration(stats.medianUs)}")
                    DetailField("IPv${family.first().optInt("Family")}", summary)
                }
            }
        }
        if (run.running) {
            val round = run.rounds.size + 1
            Caption(if (plan.count == 1) "Checking connection…" else "Checking round $round of ${plan.count}…")
            LinearProgressIndicator(Modifier.fillMaxWidth())
            MainButton("Stop", onClick = run::stop)
        } else {
            if (run.issue.isNotEmpty()) Caption(run.issue)
            if (run.issue.isEmpty() || run.issue == "Stopped") {
                MainButton(if (plan.direct) "Test again without VPN" else "Test again", onClick = ::start)
            } else {
                MainButton("Reload connections", onClick = reload)
            }
        }
        when (rows.size) {
            1 -> FamilyResults(rows.first(), plan.server)
            2 -> PageColumns(first = { FamilyResults(rows[0], plan.server) },
                second = { FamilyResults(rows[1], plan.server) })
        }
        if (rows.isNotEmpty()) Caption("A successful connection means the port accepted TCP. It doesn’t verify TLS, sign-in or the service itself.")
    }
}

@Composable
private fun FamilyResults(rows: List<Doc>, server: String) {
    val latest = rows.last()
    Section("IPv${latest.optInt("Family")}")
    Panel {
        latest.text("IP").takeIf { it.isNotBlank() }?.let { CopyAddress("Address", it) }
        val time = latest.optLong("DNSUs")
        if (time > 0) DetailField(if (server == MAGIC_DNS_SERVER) "Device lookup" else "DNS lookup", tcpDuration(time))
        latest.text("Issue").takeIf { it.isNotEmpty() }?.let { Caption(it) }
    }
    TcpTimingResults(rows.timings())
}

private fun List<Doc>.timings() = mapIndexedNotNull { index, row ->
    val us = row.optLong("ElapsedUs")
    if (us > 0) TcpTiming(index + 1, us, row.text("Failure")) else null
}
