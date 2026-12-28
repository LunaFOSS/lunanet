package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

internal fun pathPriority(index: Int) = if (index == 0) "Preferred" else "Backup $index"

// While the VPN is off there is no service updating the environment. Take
// a fresh snapshot here without changing the active profile behind the editor.
@Composable
internal fun deviceEnvironment(app: NetApplication, cfg: Doc): Doc {
    val phase by app.phase.collectAsStateWithLifecycle()
    if (phase != Phase.OFF) return app.environment.collectAsStateWithLifecycle().value
    val snapshot = remember(app, cfg.optBoolean("readWifi"), cfg.optJSONArray(TRUSTED)) {
        flow {
            emit(withContext(Dispatchers.IO) {
                try { app.network() } catch (_: SecurityException) { Doc() }
            })
        }
    }
    val env by snapshot.collectAsStateWithLifecycle(remember { Doc() }, minActiveState = Lifecycle.State.RESUMED)
    return env
}

@Composable
internal fun DevicePathsEditor(
    app: NetApplication, cfg: Doc, p: Doc, paths: List<Doc>, peerRoute: String, peer: Doc?, env: Doc,
    edit: (List<Doc>, String) -> Unit,
) {
    val choices = remember(cfg) { mapOf("lan" to "Local network") + cfg.connections.associate { it.id to it.name } }
    val routes = paths.map { it.text("route") }
    val remaining = remember(choices, routes) { choices - routes.toSet() }
    val networks = rememberTailNetworks(app, cfg, p)
    val multi = paths.size > 1
    var add by rememberMenuState(false)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Section("Access paths")
        HelpButton("About access paths") {
            Line("One address", "Use the hostname or virtual IP in your apps. Connecting to a real IP directly skips this path list.")
            Line("In order", "For new connections, Luna uses the first available path your rules allow. If none is available, the connection is blocked.")
            Line("Local access", "Local traffic goes outside the VPN. Choose a trusted network to check more than the Wi-Fi name.")
        }
    }
    for ((index, path) in paths.withIndex()) {
        val route = path.text("route")
        val ip = path.text("ip")
        fun change(updated: Doc, name: String = "") = edit(paths.toMutableList().apply { set(index, updated) }, name)
        key(route, index) {
            Panel {
                if (multi) {
                    PathPriority(index, paths) { edit(it, "") }
                    HorizontalDivider()
                }
                val options = remember(choices, routes, route) { choices - (routes - route).toSet() }
                if (route in options && options.size == 1) Line("Connect through", cfg.wirePathLabel(route).ifEmpty { cfg.deviceRouteLabel(path) })
                else RoutePick(cfg, "Connect through", route, options, profile = p, placeholder = "Choose a network".takeIf { route.isEmpty() }) {
                    if (it != route) change(doc("route" to it))
                }
                if (peer != null && route == peerRoute && peer.values("IPs").size > 1) {
                    Pick("Device IP", ip, peer.values("IPs").associateWith { it }) { change(path.change("ip" to it)) }
                } else {
                    if (route.isEmpty() || cfg.connection(route)?.isTail == true) {
                        FillPeer(networks, route) { network, label, address ->
                            change(doc("route" to network, "ip" to address), label)
                        }
                    }
                    Field(if (multi && route == "lan") "Local IP" else "Device IP", ip,
                        placeholder = if (cfg.connection(route)?.isTail == true) "e.g. 100.64.0.1" else "e.g. 192.168.1.42") {
                        change(path.change("ip" to it.trim()))
                    }
                }
                if (route == "lan") {
                    Spacer(Modifier.height(8.dp))
                    WifiRestriction(app, cfg, env, multi, path) { change(it) }
                    Caption(if (p.optBoolean("noDirect")) "This profile blocks access outside the VPN."
                        else "Local traffic goes outside the VPN.")
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
    if (remaining.isEmpty() || paths.size >= MAX_DEVICE_PATHS || "" in routes) return
    fun append(route: String) {
        add = false
        edit(paths + doc("route" to route), "")
    }
    Panel {
        if (!multi && "lan" in remaining) {
            Line("Prefer home Wi-Fi", "Use the local IP at home and ${cfg.deviceRouteLabel(paths.first())} elsewhere.", Icons.Outlined.Wifi, {
                edit(listOf(doc("route" to "lan")) + paths, "")
            })
            if (remaining.size == 1) return@Panel
            HorizontalDivider()
        }
        Line("Add access path", icon = Icons.Outlined.Add, onClick = {
            if (remaining.size == 1) append(remaining.keys.single()) else add = true
        })
    }
    if (add) RoutePickerSheet(cfg, "Add access path", null, remaining, profile = p, close = { add = false }, choose = ::append)
}

@Composable
private fun PathPriority(index: Int, paths: List<Doc>, change: (List<Doc>) -> Unit) {
    fun move(to: Int) = change(paths.toMutableList().apply { add(to, removeAt(index)) })
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(pathPriority(index), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary)
        if (index > 0) CompactAction("Move path ${index + 1} up", Icons.Outlined.ArrowUpward) { move(index - 1) }
        if (index < paths.lastIndex) CompactAction("Move path ${index + 1} down", Icons.Outlined.ArrowDownward) { move(index + 1) }
        CompactAction("Remove path ${index + 1}", Icons.Outlined.Close) {
            change(paths.toMutableList().apply { removeAt(index) })
        }
    }
}

@Composable
private fun WifiRestriction(
    app: NetApplication, cfg: Doc, env: Doc, multi: Boolean, path: Doc, edit: (Doc) -> Unit,
) {
    val mode = when {
        path.has("trustedNetwork") -> "trusted"
        path.optBoolean("anyWifi") -> "wifi"
        multi || path.has("wifi") -> "named"
        else -> "local"
    }
    val choices = buildMap {
        put("trusted", "Trusted network")
        put("named", "Selected Wi-Fi networks")
        put("wifi", "Any Wi-Fi")
        if (!multi) put("local", "Any local network")
    }
    var pending by rememberMenuState("")
    var previousNames by remember { mutableStateOf(emptyList<String>()) }
    Pick("Use local IP on", mode, choices) { choice ->
        if (choice == mode) return@Pick
        if (path.has("wifi")) previousNames = path.deviceWifiNames()
        when (choice) {
            "trusted" -> edit(path.withDeviceWifiNames(emptyList()).change("trustedNetwork" to ""))
            "named" -> edit(path.withDeviceWifiNames(previousNames.ifEmpty { listOf("") }))
            else -> pending = choice
        }
    }
    if (pending.isNotEmpty()) {
        val wifiOnly = pending == "wifi"
        DecisionDialog(if (wifiOnly) "Use any Wi-Fi?" else "Use any local network?",
            "Another network could have a different device at this IP. Apps could send it private data or sign-in details outside the VPN.",
            "Allow", { pending = "" }) {
            edit(path.withDeviceWifiNames(emptyList()).change("anyWifi" to true.takeIf { wifiOnly }))
            pending = ""
        }
    }
    if (mode == "trusted") {
        TrustedNetworkPicker(app, cfg, path.text("trustedNetwork"), required = true) { edit(path.change("trustedNetwork" to it)) }
        return
    }
    if (mode != "named") {
        if (mode == "wifi") Caption("Uses the local IP on any Wi-Fi with a route to it, even when the Wi-Fi name is hidden.")
        return
    }
    val names = path.deviceWifiNames().ifEmpty { listOf("") }
    fun setNames(updated: List<String>) = edit(path.withDeviceWifiNames(updated))
    for ((index, name) in names.withIndex()) {
        Field(if (index == 0) "Wi-Fi name" else "Wi-Fi name ${index + 1}", name, trailingIcon = {
            if (names.size > 1) CompactAction("Remove Wi-Fi name ${index + 1}", Icons.Outlined.Close) {
                setNames(names.toMutableList().apply { removeAt(index) })
            } else HelpButton("About local Wi-Fi") {
                Line("Exact name", "Use the same capitalization and spaces. Add each Wi-Fi network that can reach this device at the same IP.")
                Line("Wi-Fi name access", "If Android hides the name, Luna skips this path.")
            }
        }) { value -> setNames(names.toMutableList().apply { set(index, value) }) }
    }
    val blank = names.indexOfFirst { it.isBlank() }
    val current = env.text("ssid").takeIf {
        cfg.optBoolean("readWifi") && env.text("network") == "wifi" && it.isNotBlank() && it != UNKNOWN_WIFI_NAME
    }
    if (current != null && current !in names && (blank >= 0 || names.size < MAX_DEVICE_WIFI_NAMES)) {
        Line(if (blank >= 0) "Use current Wi-Fi" else "Add current Wi-Fi", current, Icons.Outlined.Wifi, {
            setNames(if (blank >= 0) names.toMutableList().apply { set(blank, current) } else names + current)
        })
    }
    if (blank < 0 && names.size < MAX_DEVICE_WIFI_NAMES) {
        Line("Add Wi-Fi name", icon = Icons.Outlined.Add, onClick = { setNames(names + "") })
    }
    WifiNameAccess(app, cfg, env)
}

@Composable
private fun FillPeer(networks: List<TailRuleNetwork>, route: String, fill: (String, String, String) -> Unit) {
    val peers = remember(networks, route) {
        buildMap {
            for (network in networks) {
                if (route.isNotEmpty() && route != network.id) continue
                for (target in network.targets) {
                    if (target.subnet) continue
                    for (ip in target.addresses) {
                        put(network.id to ip, target.label to joinFields(network.name, target.label, ip))
                    }
                }
            }
        }
    }
    if (peers.isEmpty()) return
    val options = remember(peers) { peers.entries.associate { (pair, names) -> "${pair.first}|${pair.second}" to names.second } }
    Pick("Fill from Tailscale", "", options, placeholder = "Choose a device") { key ->
        val id = key.substringBefore('|')
        val ip = key.substringAfter('|')
        peers[id to ip]?.let { fill(id, it.first, ip) }
    }
}
