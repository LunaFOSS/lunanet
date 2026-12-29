package com.lunanet.app

import android.net.InetAddresses
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.net.IDN
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal const val MAGIC_DNS_SERVER = "MagicDNS"
private val addressTypes = linkedMapOf(
    "addresses" to "IP addresses (A + AAAA)", "A" to "IPv4 addresses (A)", "AAAA" to "IPv6 addresses (AAAA)",
)
internal val dnsLookupTypes = addressTypes + linkedMapOf(
    "CNAME" to "Aliases (CNAME)", "NS" to "Name servers (NS)", "MX" to "Mail servers (MX)",
    "TXT" to "Text records (TXT)", "SOA" to "Zone information (SOA)", "SRV" to "Services (SRV)",
)

internal fun HistoryEntry.lookupTargets(): Map<String, String> = buildMap {
    // The destination of a DNS packet can be Luna Net’s synthetic resolver.
    // Offer the returned addresses, never present the resolver as the site.
    if (!dns && ip.isNotBlank()) put(ip, ip)
    if (domain.isNotBlank()) put(domain, if (inferred) "$domain · Inferred name" else domain)
    if (dns) for (answer in dnsAnswers) put(answer, answer)
}

internal fun HistoryEntry.preferredLookupRoute(menu: Doc, available: Set<String>): String {
    val recorded = if (route == "lan") "direct" else route
    if (recorded in available) return recorded
    val default = menu.text("Default")
    // Never quietly change a missing tunnel to a direct request.
    return if (default in available && default != "direct") default else ""
}

internal fun displayResolver(server: String) =
    if (server == MAGIC_DNS_SERVER) "Tailscale device list" else server.resolverLabel()

internal data class LookupTarget(val value: String, val reverse: Boolean)

// Parsing input must never resolve it through Android's system resolver.
internal fun parseLookupTarget(input: String): LookupTarget? {
    val raw = input.trim()
    if (raw.isEmpty() || raw.length > 1024 || '%' in raw) return null
    val address = if (':' in raw) raw.removeSurrounding("[", "]") else raw
    if (InetAddresses.isNumericAddress(address)) {
        val ip = InetAddresses.parseNumericAddress(address)
        if (ip.isAnyLocalAddress || ip.isMulticastAddress) return null
        if (ip.address.size == 4 && address != ip.hostAddress) return null
        return LookupTarget(address, reverse = true)
    }
    val name = try { IDN.toASCII(raw).removeSuffix(".").lowercase() } catch (_: IllegalArgumentException) { return null }
    if (name.length > 253 || name.all { it.isDigit() || it == '.' }) return null
    if (name.split('.').any { label ->
        label.length !in 1..63 || label.startsWith('-') || label.endsWith('-') ||
            label.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_' }
    }) return null
    return LookupTarget(name, reverse = false)
}

private enum class LookupTab(val label: String) {
    ABOUT("Overview"), DNS("DNS"), WHOIS("WHOIS")
}

@Composable
internal fun StandaloneLookup(
    running: Boolean,
    home: () -> Unit,
    request: (String, Doc) -> Doc = { op, args -> Native.request(op, args) },
    profile: Doc? = null, history: History? = null,
) {
    var input by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf(if (running) LookupTab.DNS else LookupTab.ABOUT) }
    val chosenRoute = rememberSaveable { mutableStateOf<String?>(null) }
    LookupTabs(tab, busy, standalone = true) { tab = it }
    if (!running && tab != LookupTab.ABOUT) {
        Caption("Start Luna Net to use your configured routes and DNS servers.")
        MainButton("Go to Home", onClick = home)
        return
    }
    val about = tab == LookupTab.ABOUT
    Field("Domain or IP address", input,
        placeholder = "e.g. example.org or 192.0.2.1") { if (!busy) input = it }
    val target = remember(input) { parseLookupTarget(input) }
    if (target == null && input.contains('/')) {
        Caption("Use Website check for a full URL.")
        LookupShortcuts(input.trim(), "", chosenRoute.value.orEmpty(), busy)
        return
    }
    if (about) {
        val catalog = rememberDomainCatalog()
        if (target != null) LookupShortcuts(target.value, target.value.takeIf { target.reverse }.orEmpty(), chosenRoute.value.orEmpty(), busy)
        when {
            input.isBlank() -> Caption("Check locations, network operators and services offline.")
            target == null -> RuleWarning("Enter an address without a path or port.")
            target.reverse -> if (InetAddresses.parseNumericAddress(target.value).address.publicIP()) {
                Panel { NetworkOwner(target.value, showUnknown = true) }
            } else Caption("Private and reserved IP addresses have no public location.")
            catalog == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> DomainInfo(target.value, remember(catalog, target) { catalog.lookup(target.value) }, profile, history, manual = true)
        }
        return
    }
    if (target == null) {
        if (input.isNotBlank()) RuleWarning("Enter a domain or a single IPv4 or IPv6 address.")
        return
    }
    LookupOptions(null, target.value, target.reverse, tab == LookupTab.WHOIS, busy, { busy = it }, request, chosenRoute)
    LookupShortcuts(target.value, target.value.takeIf { target.reverse }.orEmpty(), chosenRoute.value.orEmpty(), busy)
}

@Composable
private fun LookupTabs(selected: LookupTab, busy: Boolean, standalone: Boolean = false, choose: (LookupTab) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (tab in LookupTab.entries) {
            if (!standalone && tab == LookupTab.ABOUT) continue
            FilterChip(selected = selected == tab, enabled = !busy, onClick = { choose(tab) },
                label = { Text(tab.label) })
        }
    }
}

@Composable
internal fun HistoryLookup(
    entry: HistoryEntry,
    request: (String, Doc) -> Doc = { op, args -> Native.request(op, args) },
) {
    val targets = remember(entry.ip, entry.domain, entry.inferred, entry.dns, entry.dnsAnswers) { entry.lookupTargets() }
    if (targets.isEmpty()) return
    var selected by rememberSaveable(entry.id) { mutableStateOf(targets.keys.first()) }
    // Live entries can gain a host name during the handshake. Keep the selected
    // address and never carry results over to a replacement name.
    val target = selected.takeIf { it in targets } ?: targets.keys.first()
    var busy by remember(entry.id, target) { mutableStateOf(false) }
    var whois by rememberSaveable(entry.id) { mutableStateOf(false) }
    val chosenRoute = rememberSaveable(entry.id, target) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LookupTabs(if (whois) LookupTab.WHOIS else LookupTab.DNS, busy) { whois = it == LookupTab.WHOIS }
        if (targets.size > 1) Pick("Name or IP", target, targets) { if (!busy) selected = it }
        else DetailField("Name or IP", target)
        LookupOptions(entry, target, target != entry.domain, whois, busy, { busy = it }, request, chosenRoute)
        val ip = if (target != entry.domain) target else if (!entry.dns) entry.ip else ""
        val web = when {
            entry.dns || entry.destPort !in 1..65535 -> target
            entry.applicationProtocol == "HTTP" -> "http://" + webHost(target, entry.destPort, 80)
            entry.applicationProtocol == "TLS" -> webHost(target, entry.destPort, 443)
            else -> target
        }
        LookupShortcuts(web, ip, chosenRoute.value ?: entry.route, busy)
    }
}

private fun webHost(host: String, port: Int, standard: Int) =
    (if (':' in host) "[$host]" else host) + (if (port == standard) "" else ":$port")

@Composable
private fun LookupShortcuts(web: String, ip: String, route: String, busy: Boolean) {
    val app = LocalContext.current.applicationContext as? NetApplication ?: return
    var website by rememberMenuState(false, web)
    var explorer by rememberMenuState(false, ip)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(enabled = !busy, onClick = { website = true }) { Text(NetworkTool.WEBSITE.title) }
        if (ip.isNotBlank()) {
            TextButton(enabled = !busy, onClick = { explorer = true }) { Text(NetworkTool.EXPLORER.title) }
        }
    }
    if (explorer) IpExplorer(ip) { explorer = false }
    if (website) {
        val cfg = app.settings.collectAsStateWithLifecycle().value ?: return
        val env by app.environment.collectAsStateWithLifecycle()
        val phase by app.phase.collectAsStateWithLifecycle()
        val profile = app.currentProfile(cfg, env)
        WebsiteCheck(app, cfg, app.liveProfile(cfg, profile), phase == Phase.ON, web, route) { website = false }
    }
}

@Composable
private fun LookupOptions(
    entry: HistoryEntry?, target: String, reverse: Boolean, whois: Boolean,
    busy: Boolean, setBusy: (Boolean) -> Unit, request: (String, Doc) -> Doc,
    chosenRoute: MutableState<String?>? = null,
) {
    var optionsRevision by rememberSaveable(entry?.id) { mutableIntStateOf(0) }
    key(entry?.id, target, optionsRevision) {
        val menu by produceState<Doc?>(null) {
            // Option discovery reads local state only. Wait for a pause while typing.
            if (entry == null) delay(200)
            this.value = withContext(Dispatchers.IO) {
                try { request("lookupOptions", doc("text" to target)) }
                catch (_: InvalidSettings) { doc("unavailable" to true) }
            }
        }
        val choices = menu
        if (choices == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        // A visit restores the previous selection and reply only if the
        // target, route list, resolvers and network epoch still match.
        else key(whois, remember(choices) { choices.toString() }) {
            LookupForm(entry, target, reverse, whois, choices, busy, setBusy, request, chosenRoute,
                reloadOptions = { optionsRevision++ })
        }
    }
}

@Composable
private fun LookupForm(
    entry: HistoryEntry?, target: String, reverse: Boolean, registration: Boolean, menu: Doc,
    busy: Boolean, setBusy: (Boolean) -> Unit, request: (String, Doc) -> Doc,
    chosenRoute: MutableState<String?>?,
    reloadOptions: () -> Unit,
) {
    val app = LocalContext.current.applicationContext as? NetApplication
    val cfg = app?.settings?.collectAsStateWithLifecycle()?.value
    val profile = app?.automation?.result?.collectAsStateWithLifecycle()?.value?.effective
    val registered = menu.text("Registration")
    val routes = menu.rows("Routes").filter {
        if (registration) it.optBoolean("Registration") else it.values("Servers").isNotEmpty()
    }.associateBy { it.text("ID") }
    val names = routes.entries.sortedBy { it.key != "direct" && it.key != "lan" }.associate { it.key to it.value.text("Name") }
    if (registration && registered.isEmpty() && !menu.optBoolean("unavailable")) {
        Caption("No public registry for this address or name.")
        return
    }
    var id by rememberSaveable {
        // Keep an explicit route across manual checks. If it goes away,
        // ask the user instead of switching silently to the default.
        val preferred = chosenRoute?.value ?: entry?.preferredLookupRoute(menu, routes.keys) ?: menu.text("Default")
        mutableStateOf(preferred.takeIf { it in routes }.orEmpty())
    }
    val route = routes[id]
    val servers = route?.values(if (registration) "RegistryServers" else "Servers").orEmpty()
    var server by rememberSaveable(id) { mutableStateOf(servers.firstOrNull().orEmpty()) }
    val local = !registration && server == MAGIC_DNS_SERVER
    if (registration && registered != target) DetailField("Registry target", registered)
    Panel {
        when {
            menu.optBoolean("unavailable") -> RuleWarning("Couldn’t read the active routes.")
            routes.isEmpty() -> Caption("No available route with DNS.")
            else -> RoutePick(cfg, "Route", id, mapOf("" to "Choose a route") + names, profile = profile) {
                if (!busy) {
                    id = it
                    chosenRoute?.value = it
                }
            }
        }
        if (route != null) {
            if (profile != null && profile.onDemandMinutes(id) > 0) Caption("Running a lookup starts this VPN if needed.")
            val resolver = route.resolverRoute()
            fun label(server: String) = joinFields(resolver.role(server), displayResolver(server))
            when {
                registration -> DetailField("Registry DNS", servers.joinToString("\n", transform = ::displayResolver))
                servers.size > 1 -> Pick("DNS server", server, servers.associateWith(::label)) {
                    if (!busy) server = it
                }
                else -> DetailField(if (local) "Source" else "DNS server", label(server))
            }
            AddressLocations("DNS server locations", if (registration) servers else listOf(server))
        }
        TextButton(onClick = reloadOptions, enabled = !busy, contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp)) {
            Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Reload routes and DNS servers")
        }
    }
    var record by rememberSaveable(id, server) { mutableStateOf(if (reverse) "PTR" else "addresses") }
    @Composable fun CompareLink() {
        if (app == null || registration) return
        var comparing by rememberMenuState(false, target)
        TextButton({ comparing = true }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Compare DNS servers") }
        if (comparing) ResolverComparison(app, { comparing = false }, target, record)
    }
    if (route == null) return CompareLink()
    if (!registration) {
        if (reverse) DetailField("Find", if (local) "Device name" else "Host name (PTR)")
        else Pick("Records", record, if (local) addressTypes else dnsLookupTypes) { if (!busy) record = it }
    }
    val scope = rememberCoroutineScope()
    // The connection sheet uses its own in-memory registry. Returning to a
    // completed lookup can display the response without repeating the request.
    var result by rememberSaveable(id, server, record) { mutableStateOf<Doc?>(null) }
    var checked by rememberSaveable(id, server, record) { mutableStateOf("") }
    var error by remember(id, server, record) { mutableStateOf("") }
    if (!local) {
        HistoryCaption(joinFields(if (registration) "IANA and RDAP over HTTPS" else "", "Bypasses app rules and filters"))
    }
    val label = when {
        busy -> "Checking…"
        local -> if (result == null) "Check device list" else "Check device list again"
        registration -> if (result == null) "Run WHOIS lookup" else "Repeat WHOIS lookup"
        else -> if (result == null) "Run DNS lookup" else "Repeat DNS lookup"
    }
    MainButton(label, !busy, Icons.Outlined.Search) {
        setBusy(true)
        error = ""
        result = null
        val args = doc("id" to id, "text" to target, "record" to record, "server" to server, "epoch" to menu.getLong("Epoch"))
        scope.launch {
            try {
                result = withContext(Dispatchers.IO) { request(if (registration) "registration" else "lookupDNS", args) }
                checked = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("MMM d, HH:mm:ss z"))
            } catch (e: InvalidSettings) {
                error = e.message?.takeUnless { it == "unavailable" }.orEmpty().ifEmpty {
                    "Route unavailable. Reload routes and DNS servers."
                }
            } finally {
                setBusy(false)
            }
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    CompareLink()
    if (error.isNotBlank()) RuleWarning(error)
    result?.let { response ->
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        HistoryCaption("Checked $checked")
        if (registration || local) {
            if (registration) {
                if (response.text("target") != registered) DetailField("Registration", response.text("target"))
                DetailField("Registry", response.text("server"))
            }
            val fields = response.rows("fields")
            if (fields.isEmpty()) Caption(if (local) "No matching device in this tailnet." else "No registration details were published.")
            else Panel { fields.forEach { DetailField(it.text("label"), it.text("value")) } }
            val raw = response.text("raw")
            if (raw.isNotBlank()) Disclosure("Full registry reply", "RDAP · JSON") {
                SelectionContainer {
                    Column { raw.chunked(4000).forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) } }
                }
            }
        } else DnsResult(response, entry)
    }
}

@Composable
internal fun DnsResult(response: Doc, entry: HistoryEntry? = null) {
    val answers = response.rows("answers")
    val records = answers.flatMap { it.rows("Records") }
    AddressLocations("Server locations", records.filter { it.text("Type") in listOf("A", "AAAA") }.map { it.text("Value") })
    if (entry != null && !entry.dns && entry.inferred) {
        val addressMatch = records.any { it.text("Type") in listOf("A", "AAAA") && it.text("Value") == entry.ip }
        val nameMatch = records.any { it.text("Type") == "PTR" && it.text("Value").trimEnd('.').equals(entry.domain, true) }
        when {
            addressMatch -> Caption("Matches the recorded IP")
            nameMatch -> Caption("Matches the inferred name")
            records.any { it.text("Type") == "PTR" } -> Caption("Different from the inferred name")
            records.any { it.text("Type") == if (':' in entry.ip) "AAAA" else "A" } ->
                Caption("Recorded IP absent from reply")
        }
    }
    for (answer in answers) {
        val code = answer.text("Code")
        val rows = answer.rows("Records")
        Panel {
            Line(answer.text("Type") + " · " + when (code) {
                "NOERROR" -> if (rows.isEmpty()) "No records returned" else "Answered"
                "NXDOMAIN" -> "Name doesn’t exist"
                "REFUSED" -> "Server refused the lookup"
                "SERVFAIL" -> "Server couldn’t answer"
                else -> code
            }, joinFields(answer.text("Transport"), "${answer.optLong("Duration")} ms", response.text("server").substringBefore('#')))
            SelectionContainer { Caption(answer.text("Question")) }
            for (rr in rows) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                SelectionContainer { Text(rr.text("Value"), style = MaterialTheme.typography.bodyMedium) }
                val owner = rr.text("Name").takeUnless { it == answer.text("Question") }.orEmpty()
                HistoryCaption(joinFields(rr.text("Type"), owner, "TTL ${rr.optLong("TTL")} s"))
            }
            if (answer.optBoolean("Truncated")) Caption("Truncated records")
            Spacer(Modifier.height(8.dp))
        }
    }
}
