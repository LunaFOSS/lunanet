package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Personal machines can be both destinations and exits. Only provider exits
// belong exclusively to the exit picker. The engine keeps the complete map.
internal val Doc.isMullvadExit get() = optBoolean("Exit") && optBoolean("Mullvad")

// Keep live server names out of the saved profile and share one lookup per
// selected exit across the network card, default, rule and DNS pickers.
internal val LocalExitLabels = compositionLocalOf { emptyMap<String, String>() }

private val Doc.peerName get() = text("Name").ifBlank { values("IPs").firstOrNull() ?: "Unnamed device" }
private val Doc.exitName get() = if (isMullvadExit) peerName.substringBefore('.') else peerName

internal fun Doc.exitDescription(status: Doc?): String {
    val tail = status?.optJSONObject("Tail")?.takeIf { it.text("State") == "Running" }
        ?: return "Exit node selected"
    val peers = tail.optJSONArray("Peers") ?: return "Exit node unavailable"
    val exit = text("exit")
    for (i in 0 until peers.length()) {
        val peer = peers.getJSONObject(i)
        if (peer.text("ID") == exit && peer.optBoolean("Exit")) {
            val label = if (peer.isMullvadExit) "Mullvad exit" else "Exit node"
            val state = if (tail.optBoolean("ExitReady")) "" else " · Unavailable"
            return "$label · ${peer.exitName}$state"
        }
    }
    return "Exit node unavailable"
}

private enum class PeerPage { DEVICES, EXITS }

@Composable
internal fun TailPeerSettings(
    app: NetApplication, cfg: Doc, p: Doc, network: String, tail: Doc?, selected: String, saved: String,
    choose: (String) -> Unit,
) {
    var page by rememberMenuState<PeerPage?>(null)
    val running = tail?.text("State") == "Running"
    val peers = remember(tail) { tail?.takeIf { running }?.rows("Peers").orEmpty() }
    val devices = remember(peers) { peers.filterNot { it.isMullvadExit } }
    val exits = remember(peers) { peers.filter { it.optBoolean("Exit") && it.text("ID").isNotBlank() } }
    val current = exits.firstOrNull { it.text("ID") == selected }
    if (running) {
        HorizontalDivider()
        Line("Devices", if (devices.isEmpty()) "No other devices" else
            "${devices.count { it.optBoolean("Online") }} of ${devices.size} online", Icons.Outlined.Devices,
            if (devices.isEmpty()) null else ({ page = PeerPage.DEVICES }))
    }
    HorizontalDivider()
    val detail = when {
        current != null -> listOfNotNull(if (current.isMullvadExit) "Mullvad" else null, current.exitName, when {
            !current.optBoolean("Online") -> "Offline"
            selected == saved && tail?.optBoolean("ExitReady") != true -> "Unavailable"
            else -> null
        }).joinToString(" · ")
        selected.isNotEmpty() -> if (running) "Selected exit unavailable" else "Exit node selected"
        !running -> "Connect to see exit nodes"
        exits.isEmpty() -> "No exit nodes on this network"
        else -> {
            val managed = exits.count { it.isMullvadExit }
            val own = exits.size - managed
            listOfNotNull("None selected", if (own == 0) null else if (own == 1) "1 device" else "$own devices",
                if (managed == 0) null else if (managed == 1) "1 Mullvad server" else "$managed Mullvad servers").joinToString(" · ")
        }
    }
    Line("Exit node", detail, Icons.Outlined.Public,
        if (exits.isEmpty() && selected.isBlank()) null else ({ page = PeerPage.EXITS }))
    if (current != null && selected == saved) {
        Disclosure("Exit node details", current.tailPathLabel()) { TailPeerDetails(current) }
    }
    if (selected != saved) {
        Caption(if (selected.isBlank()) "Saving removes this exit from all profiles."
            else "All profiles share this exit. Only internet traffic routed to this network uses it.")
        Spacer(Modifier.height(8.dp))
    }
    val close = { page = null }
    when (page) {
        PeerPage.DEVICES -> DeviceList(app, cfg, p, network, devices, running, close)
        PeerPage.EXITS -> ExitPicker(exits, selected, running, close) {
            choose(it)
            close()
        }
        null -> Unit
    }
}

private fun Doc.matchesDevice(term: String) = text("Name").contains(term, true) ||
    values("IPs").any { it.contains(term, true) } || values("Routes").any { it.contains(term, true) }

@Composable
private fun PeerSearch(label: String, query: String, edit: (String) -> Unit) {
    Box(Modifier.padding(horizontal = 18.dp)) {
        SearchField(label, query, edit)
    }
}

@Composable
private fun DeviceList(
    app: NetApplication, cfg: Doc, p: Doc, network: String, devices: List<Doc>, running: Boolean, close: () -> Unit,
) {
    var query by retain { mutableStateOf("") }
    var selected by rememberMenuState<String?>(null)
    val term = query.trim()
    val saved = remember(cfg) { SavedPeers(cfg) }
    val matches = remember(devices, network, term, saved) {
        if (term.isEmpty()) devices else devices.filter {
            it.matchesDevice(term) || saved.find(network, it.values("IPs"))?.matchesSavedName(term) == true
        }
    }
    SheetFrame("Devices", close) {
        if (devices.size > 6 || query.isNotEmpty()) {
            PeerSearch("Search devices, IPs or subnets", query) { query = it }
        }
        key(term) {
            SheetList {
                if (matches.isEmpty()) item {
                    Line(when {
                        !running -> "Connect to see devices"
                        devices.isEmpty() -> "No other devices"
                        else -> "No matches"
                    })
                }
                items(matches, key = { it.text("ID") }) { peer ->
                    val alias = saved.find(network, peer.values("IPs"))
                    val detail = buildList {
                        add(peer.tailPathLabel())
                        if (alias != null) add("Saved as ${alias.name}")
                        if (peer.optBoolean("Exit")) add("Exit node")
                        addAll(peer.values("IPs"))
                        addAll(peer.values("Routes"))
                    }
                    Line(peer.peerName, detail.joinToString(" · "),
                        if (alias == null) Icons.Outlined.Devices else Icons.Outlined.Bookmark, { selected = peer.text("ID") })
                    HorizontalDivider()
                }
            }
        }
    }
    selected?.let { TailDeviceSheet(app, cfg, p, network, it) { selected = null } }
}

@Composable
internal fun TailDeviceSheet(
    app: NetApplication, cfg: Doc, p: Doc, network: String, peerId: String, close: () -> Unit,
) {
    val links by app.links.collectAsStateWithLifecycle()
    val phase by app.phase.collectAsStateWithLifecycle()
    val profile = app.liveProfile(cfg, p)
    val tail = if (phase == Phase.ON && network in profile.activeIds) links.status(network)?.runningTail() else null
    val peer = remember(tail, peerId) {
        val peers = tail?.optJSONArray("Peers") ?: return@remember null
        for (index in 0 until peers.length()) {
            val candidate = peers.getJSONObject(index)
            if (candidate.text("ID") == peerId && !candidate.isMullvadExit) return@remember candidate
        }
        null
    }
    var savePeer by rememberMenuState<Doc?>(null)
    var exception by rememberMenuState<Doc?>(null, p.id)
    var test by rememberMenuState<TraceTarget?>(null, p.id)
    Sheet("Tailscale device", close) {
        if (peer == null || tail == null) {
            Caption(if (tail != null) "This device is no longer listed." else "Reconnect to see this device.")
            return@Sheet
        }
        val saved = remember(cfg) { SavedPeers(cfg) }.find(network, peer.values("IPs"))
        val targets = peer.tailDestinations(network, tail.text("Suffix"))
        val device = targets.firstOrNull { !it.subnet }
        val subnets = targets.filter { it.subnet }
        Panel {
            val detail = joinFields(cfg.connection(network)?.name.orEmpty(), if (peer.optBoolean("Exit")) "Offers exit node" else "")
            Line(peer.peerName, detail, Icons.Outlined.Devices)
            if (device != null) {
                DetailField("Tailscale IPs", device.addresses.joinToString("\n"))
                HorizontalDivider()
                if (saved == null) Line("Save device", "Add access paths and track activity",
                    Icons.Outlined.BookmarkBorder, { savePeer = peer })
                else Line(saved.name, "Activity, services and access paths",
                    Icons.Outlined.Bookmark, { savePeer = peer })
            }
        }
        if (saved != null) CurrentDeviceActivity(app, saved, p)
        Panel { TailPeerDetails(peer) }
        if (device != null) {
            Section("Device routing")
            Panel {
                TailRouteActions(device, { test = it }, { exception = it })
            }
        }
        if (subnets.isNotEmpty()) {
            Section("Shared subnets")
            DisclosureGroup {
                for (target in subnets) key(target.label) {
                    Disclosure(target.label) {
                        TailRouteActions(target, { test = it }, { exception = it })
                    }
                }
            }
        }
    }
    savePeer?.let { SavePeerDevice(app, cfg, p, network, it) { savePeer = null } }
    test?.let { Trace(app, cfg, p, deviceEnvironment(app, cfg), { test = null }, it) }
    exception?.let { RuleEditor(app, cfg, p, it) { exception = null } }
}

// Status polls create fresh JSON objects. Compare just the display fields
// before grouping and sorting hundreds of servers again.
private data class ExitOption(
    val id: String, val name: String, val host: String, val online: Boolean, val mullvad: Boolean,
    val country: String, val city: String, val codes: String, val addresses: List<String>,
) {
    constructor(peer: Doc) : this(peer.text("ID"), peer.exitName, peer.peerName, peer.optBoolean("Online"),
        peer.isMullvadExit, peer.text("Country").ifBlank { peer.text("CountryCode") },
        peer.text("City").ifBlank { peer.text("CityCode") },
        peer.text("CountryCode") + " " + peer.text("CityCode"), peer.values("IPs"))

    fun matches(word: String) = host.contains(word, true) || country.contains(word, true) ||
        city.contains(word, true) || codes.contains(word, true) || addresses.any { it.contains(word, true) }
}

@Composable
private fun ExitOptionRow(exit: ExitOption, selected: Boolean, choose: (String) -> Unit) {
    val detail = buildList {
        if (!exit.online) add("Offline")
        if (exit.city.isNotBlank()) add(exit.city)
        if (selected && exit.mullvad) add(exit.country.ifBlank { "Mullvad" })
        if (!exit.mullvad && exit.country.isNotBlank()) add(exit.country)
        addAll(exit.addresses)
    }
    Line(exit.name, detail.joinToString(" · "), onClick = { choose(exit.id) }) {
        RadioButton(selected, onClick = null)
    }
}

@Composable
private fun ExitPicker(
    peers: List<Doc>, selected: String, running: Boolean, close: () -> Unit, choose: (String) -> Unit,
) {
    val exits = remember(peers) { peers.map(::ExitOption) }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val matches = remember(exits, term) {
        val words = term.split(Regex("\\s+"))
        if (term.isEmpty()) exits else exits.filter { words.all(it::matches) }
    }
    val current = matches.firstOrNull { it.id == selected }
    val (mullvad, personal) = remember(matches, selected) {
        matches.filter { it.id != selected }.partition { it.mullvad }
    }
    val countries = remember(mullvad) {
        mullvad.sortedWith(compareBy({ it.country }, { it.city }, { it.name }))
            .groupBy { it.country.ifBlank { "Other locations" } }
    }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    SheetFrame("Exit node", close, titleAction = {
        HelpButton("Using an exit node") {
            Line("Default connection", "Save your choice, then tap Use as default on the Tailscale card in Network.")
            Line("Selected apps", "On the same card, open ⋮ and choose Route apps through. All profiles share one exit per network.")
            Line("DNS", "MagicDNS handles device names. To look up public sites through the exit, add a DNS server in Network → DNS or in the app’s rule.")
        }
    }) {
        if (exits.size > 6 || mullvad.isNotEmpty() || query.isNotEmpty()) {
            PeerSearch("Search by name, place or IP", query) { query = it }
        }
        key(term) {
            SheetList {
                if (term.isEmpty()) item("none") {
                    Line("None", "Private devices and shared networks only", onClick = { choose("") }) {
                        RadioButton(selected.isEmpty(), onClick = null)
                    }
                }
                if (current != null) {
                    item("selected") {
                        Section("Selected")
                        ExitOptionRow(current, true, choose)
                    }
                } else if (term.isEmpty() && selected.isNotBlank()) {
                    item("missing") { Line("Selected exit unavailable", "Keep your choice or select None to remove it.") }
                } else if (personal.isEmpty() && countries.isEmpty()) {
                    item("empty") { Line(when {
                        !running -> "Connect to see exit nodes"
                        exits.isEmpty() -> "No exit nodes on this network"
                        else -> "No matches"
                    }) }
                }
                if (personal.isNotEmpty()) item("devices") { Section("Tailscale devices") }
                items(personal, key = { "peer:${it.id}" }) { ExitOptionRow(it, false, choose) }
                if (term.isEmpty() && countries.isNotEmpty()) item("provider") { Section("Mullvad") }
                for ((country, servers) in countries) {
                    val open = term.isNotEmpty() || country in expanded
                    item("country:$country") {
                        if (term.isNotEmpty()) Section("Mullvad · $country")
                        else {
                            val count = if (servers.size == 1) "1 server" else "${servers.size} servers"
                            Line(country, count, onClick = { expanded = if (open) expanded - country else expanded + country }) {
                                Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    if (open) "Collapse $country" else "Expand $country")
                            }
                            HorizontalDivider()
                        }
                    }
                    if (open) items(servers, key = { "peer:${it.id}" }) {
                        Box(Modifier.padding(start = 12.dp)) { ExitOptionRow(it, false, choose) }
                    }
                }
            }
        }
    }
}
