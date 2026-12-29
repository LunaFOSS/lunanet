package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress

internal fun Doc.deviceRouteLabel(path: Doc): String {
    val route = path.text("route")
    if (route == "lan") return "Local network"
    val network = connection(route) ?: return "Missing connection"
    return joinFields(if (network.isTail) "Tailscale" else "WireGuard", network.name)
}

private fun Doc.serviceLabel() = "${text("protocol").uppercase()} · Port ${optInt("port")}"

// Index saved paths once per settings snapshot. Identical IPs on different tailnets
// must never share a device label. Keep the first saved match across IPv4 and IPv6.
internal class SavedPeers(cfg: Doc) {
    private val paths = buildMap<Pair<String, InetAddress>, IndexedValue<Doc>> {
        for (device in cfg.rows("devices").withIndex()) {
            for (path in device.value.devicePaths()) {
                val ip = deviceAddress(path.text("ip")) ?: continue
                putIfAbsent(path.text("route") to ip, device)
            }
        }
    }

    fun find(route: String, addresses: List<String>): Doc? {
        if (paths.isEmpty()) return null
        return addresses.mapNotNull { ip -> deviceAddress(ip)?.let { paths[route to it] } }
            .minByOrNull { it.index }?.value
    }
}

internal fun Doc.savedPeer(route: String, peer: Doc) = SavedPeers(this).find(route, peer.values("IPs"))

internal fun Doc.matchesSavedName(term: String) = name.contains(term, true) ||
    text("hostname").contains(term, true) || text("virtual").contains(term, true)

internal fun Doc.deviceEndpoint(service: Doc): String {
    val address = text("hostname").ifEmpty { text("virtual") }
    val host = if (':' in address) "[$address]" else address
    return "$host:${service.optInt("port")}"
}

internal fun Doc.deviceRule(service: Doc? = null): Doc = newRule().change(
    "name" to joinFields(name, service?.name.orEmpty()),
    "ips" to text("virtual"), "route" to if (devicePaths().size > 1) "default" else text("route"),
    "protocol" to service?.text("protocol"), "ports" to service?.text("port"),
)

@Composable
internal fun SavedDevices(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    var adding by rememberMenuState(false)
    var selected by rememberMenuState("")
    var query by retain { mutableStateOf("") }
    val devices = remember(cfg) { cfg.rows("devices").sortedBy { it.name.lowercase() } }
    val term = query.trim()
    val matches = remember(cfg, term) {
        val terms = term.vpnSearchTerms()
        if (term.isEmpty()) devices else devices.filter { device ->
            val fields = listOf(device.name, device.text("virtual"), device.text("hostname")) +
                device.devicePaths().flatMap { listOf(it.text("ip"), it.deviceWifiLabel(cfg), cfg.deviceRouteLabel(it)) } +
                device.rows("services").map { joinFields(it.name, it.serviceLabel()) }
            terms.all { word -> fields.any { it.contains(word, true) } }
        }
    }
    SheetFrame("Saved devices", close, titleAction = {
        if (devices.isNotEmpty()) CompactAction("Add device", Icons.Outlined.Add) { adding = true }
        HelpButton("About saved devices") {
            Line("Virtual IP", "Use this address in your apps while Luna Net is on. Two networks can use the same real IP and still have different virtual IPs.")
            Line("Access paths", "Choose which networks can reach a device, in order. For example, use a local IP on your home Wi-Fi and Tailscale elsewhere.")
            Line("When unavailable", "If no path is available, Luna blocks the connection. Rules and firewall restrictions still apply.")
            Line("All profiles", "Every profile shares the devices. Each profile chooses which networks to turn on.")
        }
    }) {
        if (devices.size > 4 || query.isNotEmpty()) Box(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Search devices and services", query) { query = it }
        }
        key(term) {
            SheetList {
                if (devices.isEmpty()) item {
                    Panel {
                        Line("One address for each device", "Use one hostname or virtual IP at home and away. Choose how to reach the device on each network.", Icons.Outlined.Devices)
                        MainButton("Add device", icon = Icons.Outlined.Add) { adding = true }
                    }
                } else if (matches.isEmpty()) item { Caption("No matches") }
                items(matches, key = { it.id }) { device ->
                    val paths = device.devicePaths().joinToString(" → ") { cfg.deviceRouteLabel(it) }
                    Line(device.name, joinFields(device.text("hostname"), device.text("virtual")),
                        Icons.Outlined.Devices, { selected = device.id }, description = paths)
                    HorizontalDivider()
                }
            }
        }
    }
    if (adding) SavedDeviceEditor(app, cfg, p, onSaved = {
        adding = false
        selected = it
    }) { adding = false }
    devices.firstOrNull { it.id == selected }?.let { device ->
        SavedDeviceDetails(app, cfg, p, device) { selected = "" }
    }
}

@Composable
internal fun SavePeerDevice(app: NetApplication, cfg: Doc, p: Doc, route: String, peer: Doc, close: () -> Unit) {
    var selected by retain { mutableStateOf(cfg.savedPeer(route, peer)?.id) }
    if (selected == null) {
        SavedDeviceEditor(app, cfg, p, peerRoute = route, peer = peer, onSaved = { selected = it }, close = close)
    } else {
        val device = cfg.rows("devices").firstOrNull { it.id == selected }
        if (device != null) SavedDeviceDetails(app, cfg, p, device, close)
        else LaunchedEffect(cfg, selected) {
            // A completed save can reach this sheet before the updated settings do.
            if (app.settings.value?.rows("devices")?.none { it.id == selected } == true) close()
        }
    }
}

@Composable
internal fun SavedDeviceDetails(app: NetApplication, cfg: Doc, p: Doc, device: Doc, close: () -> Unit) {
    var edit by rememberMenuState(false)
    var service by rememberMenuState<Doc?>(null)
    var addService by rememberMenuState(false)
    var wake by rememberMenuState(false)
    var rule by rememberMenuState<Doc?>(null)
    Sheet(device.name, close, titleAction = {
        CompactAction("Edit device", Icons.Outlined.Edit) { edit = true }
    }) {
        PageColumns(first = {
            DeviceConnection(app, cfg, p, device) { edit = true }
            Panel {
                Line("Wake device", device.wakeLabel(), Icons.Outlined.PowerSettingsNew, { wake = true })
                HorizontalDivider()
                Line("Create a rule", joinFields(p.name, device.text("virtual")), Icons.AutoMirrored.Outlined.Rule, {
                    rule = device.deviceRule()
                })
            }
        }, second = {
            Section("Services")
            Panel {
                for (item in device.rows("services")) {
                    key(item.id) {
                        Line(item.name, item.serviceLabel(), onClick = { service = item })
                        HorizontalDivider()
                    }
                }
                Line("Add service", icon = Icons.Outlined.Add, onClick = { addService = true })
            }
        }, belowFirst = {
            SavedDeviceActivity(app, device, p)
        })
    }
    if (wake) WakeDevice(app, cfg, p, device) { wake = false }
    if (edit) SavedDeviceEditor(app, cfg, p, device, onSaved = { edit = false }, onRemoved = close) { edit = false }
    if (addService) DeviceServiceEditor(app, cfg, p, device) { addService = false }
    service?.let { item ->
        DeviceService(app, cfg, p, device, item, createRule = { rule = device.deviceRule(item) }) { service = null }
    }
    rule?.let { draft -> RuleEditor(app, cfg, p, draft) { rule = null } }
}

@Composable
private fun DeviceConnection(app: NetApplication, cfg: Doc, p: Doc, device: Doc, edit: () -> Unit) {
    val env = deviceEnvironment(app, cfg)
    val profile = app.liveProfile(cfg, p)
    val phase by app.phase.collectAsStateWithLifecycle()
    val links by app.links.collectAsStateWithLifecycle()
    val paths = remember(device) { device.devicePaths() }
    val statuses by key(cfg, device, env, phase) {
        produceState(emptyMap<String, DevicePathStatus>(), links) {
            if (phase == Phase.ON) value = withContext(Dispatchers.Default) {
                cfg.devicePathStatuses(device, env, links)
            }
        }
    }
    Panel {
        val name = device.text("hostname")
        if (name.isNotBlank()) CopyAddress("Hostname", name)
        CopyAddress("Virtual IP", device.text("virtual"))
        if (paths.size > 1) Caption("Use this ${if (name.isBlank()) "IP" else "hostname or IP"} in your apps for automatic switching.")
    }
    CurrentDeviceActivity(app, device, p)
    if (phase == Phase.ON) {
        SavedDevicePreview(app, cfg, profile, device, env, statuses)
    }
    if (paths.size > 1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Section("Access paths")
            TextButton(onClick = edit) { Text("Edit paths") }
        }
    }
    for ((index, path) in paths.withIndex()) {
        val route = path.text("route")
        val network = cfg.connection(route)
        val link = if (phase == Phase.ON && route in profile.activeIds) links.status(route) else null
        val check = statuses[route]
        val peer = check?.peer?.takeIf { link?.isReady() == true }
        val status = when {
            route != "lan" && network == null -> "The chosen network was removed. Edit this device to choose another."
            route == "lan" && profile.optBoolean("noDirect") -> "This profile blocks traffic outside the VPN."
            route != "lan" && route !in profile.activeIds -> "Off in ${profile.name}. Turn on ${network?.name} in Network."
            phase == Phase.OFF -> "Luna Net is off"
            phase == Phase.STARTING -> "Starting…"
            phase == Phase.STOPPING -> "Stopping…"
            phase == Phase.ERROR -> "Connection error"
            route == "lan" && env.optBoolean("localAccessDenied") -> "Nearby devices permission needed"
            link?.sleeping == true -> check?.issue ?: joinFields("On demand", link.linkState())
            route != "lan" && link?.isReady() != true -> link?.linkState() ?: "Connecting…"
            check == null -> "Checking route…"
            check.issue != null -> check.issue
            peer != null -> if (peer.optBoolean("Online")) "Device online" else "Device offline"
            route == "lan" -> "Local route available"
            else -> "Network connected"
        }
        key(route) {
            Panel {
                if (paths.size > 1) Section(pathPriority(index))
                DetailField("Route", cfg.deviceRouteLabel(path))
                DetailField("Device IP", path.text("ip"))
                if (path.has("trustedNetwork")) DetailField("Trusted network", cfg.trustedReason(path.text("trustedNetwork"), env))
                else if (path.has("wifi") || path.optBoolean("anyWifi")) DetailField("Wi-Fi", path.deviceWifiLabel())
                DetailField("Status", status)
                if (route == "lan" && !profile.optBoolean("noDirect")) {
                    LocalNetworkAccess(app)
                    if (path.has("wifi") || path.has("trustedNetwork")) WifiNameAccess(app, cfg, env)
                }
            }
            if (peer != null) Disclosure("Tailscale details", peer.text("Name")) { TailPeerDetails(peer) }
        }
    }
}

@Composable
private fun DeviceService(
    app: NetApplication, cfg: Doc, p: Doc, device: Doc, service: Doc, createRule: () -> Unit, close: () -> Unit,
) {
    var edit by rememberMenuState(false)
    var preview by rememberMenuState(false)
    var test by rememberMenuState(false, p.id)
    var reference by rememberMenuState(false, service.id)
    Sheet(service.name, close, titleAction = {
        CompactAction("Edit service", Icons.Outlined.Edit) { edit = true }
    }) {
        Panel {
            CopyAddress("Address", device.deviceEndpoint(service))
            DetailField("Device", device.name)
            DetailField("Protocol", service.text("protocol").uppercase())
            HorizontalDivider()
            Line("Port reference", service.serviceLabel(), Icons.AutoMirrored.Outlined.MenuBook, { reference = true })
        }
        Panel {
            Line("Preview rules", "Simulate this service without sending traffic", Icons.Outlined.Science, { preview = true })
            if (service.text("protocol") == "tcp") {
                HorizontalDivider()
                Line("Test connection", "Check TCP port ${service.optInt("port")} on a chosen path",
                    Icons.Outlined.Speed, { test = true })
            }
            HorizontalDivider()
            Line("Create a rule", joinFields(p.name, service.serviceLabel()), Icons.AutoMirrored.Outlined.Rule, createRule)
            HorizontalDivider()
            SavedServiceActivity(app, device, service, p)
        }
    }
    if (preview) Trace(app, cfg, p, deviceEnvironment(app, cfg), { preview = false }, device.serviceTarget(service))
    if (reference) PortReference(service.optInt("port"), service.text("protocol")) { reference = false }
    if (test) {
        val phase by app.phase.collectAsStateWithLifecycle()
        val target = ConnectionTarget(device.text("virtual"), service.optInt("port"), deviceId = device.id)
        ConnectionTest(app, cfg, app.liveProfile(cfg, p), phase == Phase.ON, target) { test = false }
    }
    if (edit) DeviceServiceEditor(app, cfg, p, device, service, onSaved = close) { edit = false }
}
