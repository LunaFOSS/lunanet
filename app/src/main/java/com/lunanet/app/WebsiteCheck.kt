package com.lunanet.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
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

internal data class WebsiteTarget(val url: String, val server: String, val deviceId: String) {
    val authority get() = url.substringAfter("://").substringBefore('/').substringBefore('?')
}

internal data class WebsiteResponse(val target: WebsiteTarget, val result: Doc)

private data class WebsitePlan(
    val target: WebsiteTarget, val connection: String, val name: String, val epoch: Long, val certificateOnly: Boolean,
) {
    val direct get() = connection == "direct" || connection == "lan"
}

@Composable
internal fun WebsiteCheck(
    app: NetApplication, cfg: Doc, profile: Doc, running: Boolean, initial: String,
    initialRoute: String = "", close: () -> Unit,
) {
    val policy by app.appliedPolicy.collectAsStateWithLifecycle()
    val network by app.environment.collectAsStateWithLifecycle()
    Sheet("Website check", close) {
        WebsiteCheckForm(cfg, profile, running, initial, initialRoute, policy, network.text("handle")) { op, args ->
            Native.request(op, args)
        }
    }
}

// Both typed addresses and redirect targets use the engine's local URL parser.
// Only a button press starts the resolver or sends a request.
@Composable
private fun websiteOptions(url: String, request: (String, Doc) -> Doc): Doc? =
    produceState<Doc?>(null, url) {
        delay(200)
        value = try {
            withContext(Dispatchers.IO) { request("websiteOptions", doc("website" to doc("url" to url))) }
        } catch (_: InvalidSettings) {
            doc("Issue" to "Couldn’t load available connections.")
        }
    }.value

@Composable
internal fun WebsiteCheckForm(
    cfg: Doc, profile: Doc, running: Boolean, initial: String, initialRoute: String,
    policy: AppliedPolicy?, network: String, request: (String, Doc) -> Doc,
) {
    var input by retain(initial) { mutableStateOf(initial) }
    var certificateOnly by retain(initial) { mutableStateOf(false) }
    Field("Website address", input, lines = 3, placeholder = "e.g. https://example.org/") { input = it }
    if (!running) return Caption("Start Luna Net to check a website.")
    if (input.isBlank()) return Caption("Enter a website, device name or URL. Luna uses HTTPS by default. You can also check just the certificate.")
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember(initialRoute, profile.id, policy, network) {
        val preferred = initialRoute.ifEmpty { profile.internet }
        mutableStateOf(preferred.takeUnless { it == "direct" || it == "lan" }.orEmpty())
    }
    var preferredServer by remember(selected, policy, network) { mutableStateOf("") }
    key(input, revision, policy, network) {
        val options = websiteOptions(input.trim(), request) ?: return DelayedProgress()
        val url = options.text("URL")
        val routes = options.rows("Routes").associateBy { it.text("ID") }
        val route = routes[selected]
        val deviceId = options.text("DeviceID")
        val issue = options.text("Issue")
        val https = url.startsWith("https://")
        val servers = route?.values("Servers").orEmpty()
        val server = websiteServer(servers, preferredServer)
        if (issue.isNotEmpty()) RuleWarning(issue)
        else if (routes.isEmpty()) Caption("No available connection for this website.")
        else {
            Panel {
                val placeholder = if (route == null) "Choose a connection" else null
                if (deviceId.isEmpty()) {
                    RoutePick(cfg, "Connection", selected, routes.mapValues { it.value.text("Name") },
                        placeholder = placeholder, profile = profile) { selected = it }
                } else {
                    DetailField("Saved device", options.text("Device"))
                    val names = routes.mapValues { (_, path) -> joinFields(path.text("Name"), path.text("IP")) }
                    Pick("Access path", selected, names, placeholder = placeholder) { selected = it }
                }
                WebsiteResolver(servers, server) { preferredServer = it }
                if (https || certificateOnly) Toggle("Certificate only", "Stop after the TLS handshake", certificateOnly) { certificateOnly = it }
            }
            if (certificateOnly && !https) RuleWarning("Use HTTPS or turn off Certificate only to send an HTTP request.")
            else if (route != null && route.text("Issue").isNotEmpty()) RuleWarning(route.text("Issue"))
            else if (servers.isNotEmpty() && server.isEmpty()) RuleWarning("Choose an available DNS server.")
            else if (route != null && url.isNotEmpty()) {
                val plan = WebsitePlan(WebsiteTarget(url, server, deviceId), selected, route.text("Name"), options.optLong("Epoch"),
                    certificateOnly)
                WebsiteAddress(if (plan.certificateOnly) "TLS host" else "Request URL",
                    if (plan.certificateOnly) plan.target.authority else url)
                if (!https) RuleWarning("This HTTP request is unencrypted.")
                if (profile.onDemandMinutes(selected) > 0) Caption("This check can start the selected VPN.")
                Caption(if (plan.certificateOnly) "Checks the certificate on this connection without sending an HTTP request."
                    else "Sends the URL including any query, without browser cookies. Luna reads up to 1 MiB and asks before following redirects.")
                Caption("Checks skip app rules and use only the selected connection.")
                WebsiteAction(plan, request) { revision++ }
            }
        }
        TextButton(onClick = { revision++ }) {
            Icon(Icons.Outlined.Refresh, null)
            Text(" Reload connections")
        }
    }
}

private fun websiteServer(servers: List<String>, preferred: String) =
    if (preferred.isEmpty()) servers.firstOrNull().orEmpty() else preferred.takeIf { it in servers }.orEmpty()

@Composable
private fun WebsiteResolver(servers: List<String>, selected: String, choose: (String) -> Unit) {
    if (servers.isEmpty()) return
    if (servers.size == 1 && selected in servers) DetailField("DNS server", displayResolver(selected))
    else Pick("DNS server", selected, servers.associateWith(::displayResolver),
        placeholder = if (selected in servers) null else "Choose a DNS server", choose = choose)
}

@Composable
internal fun WebsiteAddress(label: String, value: String) {
    Caption(label)
    SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium) }
}

private class WebsiteVisit(
    val plan: WebsitePlan, val request: (String, Doc) -> Doc, private val scope: CoroutineScope, private val lifecycle: Lifecycle,
) {
    var responses by mutableStateOf(emptyList<WebsiteResponse>())
        private set
    var message by mutableStateOf("")
        private set
    private var token by mutableStateOf("")
    private var job: Job? = null
    val busy get() = token.isNotEmpty()

    fun check(target: WebsiteTarget) {
        if (busy || lifecycle.currentState != Lifecycle.State.RESUMED) return
        val id = newId()
        token = id
        message = ""
        val args = doc("website" to doc("url" to target.url, "id" to plan.connection, "server" to target.server,
            "epoch" to plan.epoch, "deviceID" to target.deviceId, "certificateOnly" to plan.certificateOnly, "token" to id))
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { request("checkWebsite", args) }
                if (token == id) responses = responses + WebsiteResponse(target, result)
            } catch (_: InvalidSettings) {
                if (token == id) message = "This check is unavailable. Reload connections and try again."
            } finally {
                if (token == id) token = ""
            }
        }
    }

    fun stop() {
        if (!busy) return
        val id = token
        token = ""
        job?.cancel()
        message = "Check stopped."
        try { request("cancelWebsite", doc("id" to id)) } catch (_: InvalidSettings) { /* Session already closed. */ }
    }
}

@Composable
private fun WebsiteAction(plan: WebsitePlan, request: (String, Doc) -> Doc, reload: () -> Unit) {
    var current by remember(plan) { mutableStateOf<WebsiteVisit?>(null) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LifecycleResumeEffect(plan) {
        onPauseOrDispose { current?.stop() }
    }
    val label = when {
        plan.direct -> "Check without VPN"
        plan.certificateOnly -> "Check certificate"
        else -> "Check website"
    }
    MainButton(label, enabled = current == null) {
        if (current == null && lifecycle.currentState == Lifecycle.State.RESUMED)
            current = WebsiteVisit(plan, request, scope, lifecycle).also { it.check(plan.target) }
    }
    val visit = current ?: return
    SheetFrame("Website results", { visit.stop(); current = null }) {
        key(visit.responses.size) {
            Page {
                val latest = visit.responses.lastOrNull()
                PageColumns(first = {
                    if (latest == null) Panel { Line(if (plan.certificateOnly) plan.target.authority else plan.target.url, plan.name) }
                    else WebsiteSummary(latest, plan.name, plan.certificateOnly)
                    when {
                        visit.busy -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            MainButton("Stop check", onClick = visit::stop)
                        }
                        visit.message.isNotEmpty() -> {
                            Caption(visit.message)
                            MainButton("Reload connections", onClick = reload)
                        }
                        latest != null -> WebsiteRedirect(visit, latest)
                    }
                    if (visit.responses.size > 1) PreviousRequests(visit.responses.dropLast(1), plan.name)
                }, second = {
                    if (latest != null) WebsiteDetails(latest, plan.certificateOnly)
                })
            }
        }
    }
}

@Composable
private fun WebsiteRedirect(visit: WebsiteVisit, latest: WebsiteResponse) {
    val result = latest.result
    val raw = result.text("NextURL")
    if (result.text("RedirectIssue").isNotEmpty()) return RuleWarning(result.text("RedirectIssue"))
    if (raw.isEmpty() || visit.plan.certificateOnly) return
    Section("Redirect")
    val menu = websiteOptions(raw, visit.request) ?: return DelayedProgress()
    val next = menu.text("URL").ifEmpty { raw }
    val route = menu.rows("Routes").find { it.text("ID") == visit.plan.connection }
    val servers = route?.values("Servers").orEmpty()
    val oldHost = result.text("Host")
    val newHost = menu.text("Host")
    val deviceId = menu.text("DeviceID")
    val issue = when {
        menu.text("Issue").isNotEmpty() -> menu.text("Issue")
        newHost != oldHost && (deviceId.isNotEmpty() || MAGIC_DNS_SERVER in servers) ->
            "Open a saved device or private network name separately."
        next in visit.responses.map { it.target.url } -> "Redirect loop. This URL was already checked."
        visit.responses.size > 10 -> "Reached the limit of 10 redirects."
        route == null || menu.optLong("Epoch") != visit.plan.epoch -> "The original connection is unavailable for this URL."
        else -> route.text("Issue")
    }
    val previous = visit.responses.lastOrNull { it.target.server.isNotEmpty() }?.target?.server.orEmpty()
    var server by remember(menu) { mutableStateOf(websiteServer(servers, previous)) }
    Panel {
        WebsiteAddress("Next URL", next)
        if (newHost.isNotEmpty() && newHost != oldHost) DetailField("New host", newHost)
        if (deviceId.isNotEmpty() && route != null) DetailField("Device IP", route.text("IP"))
        if (next.startsWith("http://")) RuleWarning(if (latest.target.url.startsWith("https://"))
            "Switches from HTTPS to unencrypted HTTP." else "This HTTP request is unencrypted.")
        else if (latest.target.url.startsWith("http://")) Caption("Switches to HTTPS.")
        if (issue.isNotEmpty()) RuleWarning(issue)
        else WebsiteResolver(servers, server) { server = it }
    }
    if (issue.isNotEmpty()) return
    val label = if (visit.plan.direct) "Follow without VPN" else "Follow redirect"
    MainButton(label, enabled = servers.isEmpty() || server in servers) {
        visit.check(WebsiteTarget(next, server, deviceId))
    }
}
