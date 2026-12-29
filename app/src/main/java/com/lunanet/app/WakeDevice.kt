package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
internal fun WakeDevices(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    var selected by rememberMenuState("")
    var add by rememberMenuState(false)
    val devices = remember(cfg) { cfg.rows("devices").sortedWith(
        compareByDescending<Doc> { it.has("wake") }.thenBy { it.name.lowercase() }) }
    SheetFrame("Wake-on-LAN", close) {
        SheetList {
            item { Caption("Choose a saved device to send a wake packet or set up its network adapter.") }
            items(devices, key = { it.id }) { device ->
                Line(device.name, device.wakeLabel(), Icons.Outlined.PowerSettingsNew, { selected = device.id })
                HorizontalDivider()
            }
            item { Line("Add device", icon = Icons.Outlined.Add, onClick = { add = true }) }
        }
    }
    if (add) SavedDeviceEditor(app, cfg, p, onSaved = { selected = it; add = false }) { add = false }
    devices.firstOrNull { it.id == selected }?.let { WakeDevice(app, cfg, p, it) { selected = "" } }
}

@Composable
internal fun WakeDevice(app: NetApplication, cfg: Doc, p: Doc, device: Doc, close: () -> Unit) {
    var editing by rememberMenuState(false, device.id)
    val saved = device.optJSONObject("wake")
    // Removing settings disposes the editor before its save callback can run.
    if (editing && saved == null) {
        LaunchedEffect(device.id) { close() }
        return
    }
    if (saved == null || editing) {
        WakeSettings(app, cfg, p, device, saved, onDone = { editing = false },
            close = { if (saved == null) close() else editing = false })
        return
    }
    val phase by app.phase.collectAsStateWithLifecycle()
    val env by app.environment.collectAsStateWithLifecycle()
    val profile = app.liveProfile(cfg, p)
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        revision++
        onPauseOrDispose {}
    }
    Sheet("Wake device", close) {
        Panel {
            Line(device.name, saved.text("mac"), Icons.Outlined.Devices)
            MacVendorDetails(saved.text("mac"))
        }
        key(device, cfg, profile, phase, env.text("handle"), env.text("ssid"), revision) {
            val paths by produceState<WakePaths?>(null) {
                value = withContext(Dispatchers.IO) { app.wakePaths(cfg, profile, device) }
            }
            paths?.let { available ->
                WakeOptions(app, cfg, device, saved, available) { remote ->
                    withContext(Dispatchers.IO) { app.sendWake(cfg, profile, device, available, remote) }
                }
            } ?: DelayedProgress()
        }
        TextButton({ revision++ }) { Text("Refresh paths") }
        Panel { Line("Wake settings", device.wakeLabel(), Icons.Outlined.Settings, { editing = true }) }
    }
}

@Composable
private fun WakeOptions(
    app: NetApplication, cfg: Doc, device: Doc, saved: Doc, paths: WakePaths, send: suspend (Boolean) -> Unit,
) {
    var remote by remember { mutableStateOf(device.preferRelay(paths)) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val relay = saved.text("route")
    val lan = device.wakeLan()
    val localLabel = "Local network · No VPN"
    val relayLabel = "Tailscale relay"
    val both = paths.epoch != null && paths.local != null
    if (saved.optBoolean("local")) LocalNetworkAccess(app)
    if (paths.localIssue.isNotBlank()) Caption("Local network · ${paths.localIssue}")
    if (paths.relayIssue.isNotBlank()) Caption("Tailscale · ${paths.relayIssue}")
    if (paths.local == null && paths.epoch == null) return
    Panel {
        if (both) Pick("Send through", remote.toString(), mapOf("false" to localLabel, "true" to relayLabel)) {
            if (!busy) { remote = it.toBoolean(); result = "" }
        } else DetailField("Send through", if (remote) relayLabel else localLabel)
        if (remote) {
            DetailField("Network", cfg.connection(relay)?.name.orEmpty())
            DetailField("Relay IP", saved.text("ip"))
            DetailField("UDP port", saved.text("port"))
        } else {
            DetailField("Use local IP on", lan?.deviceWifiLabel(cfg).orEmpty())
            DetailField("Broadcast", "${paths.local?.broadcast} · UDP 9")
        }
    }
    if (paths.local != null && lan != null && !lan.has("wifi") && !lan.has("trustedNetwork")) {
        Caption("This local path accepts any matching subnet. Check your network before broadcasting the MAC address.")
    }
    Caption(if (remote) "The selected relay must be running and set up to wake this adapter."
        else "One packet containing the MAC address goes to devices on this subnet.")
    if (result.isNotEmpty()) Caption(result)
    MainButton(if (busy) "Sending…" else if (remote) "Send through Tailscale" else "Send on local network",
        !busy, Icons.Outlined.PowerSettingsNew) {
        if (busy) return@MainButton
        busy = true
        result = ""
        scope.launch {
            try {
                send(remote)
                result = "Packet sent. Check the device to confirm it woke up."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                result = "Couldn’t send on this path. Refresh paths and check your network and permissions."
            } finally { busy = false }
        }
    }
}

@Composable
private fun WakeSettings(
    app: NetApplication, cfg: Doc, p: Doc, device: Doc, saved: Doc?, onDone: () -> Unit, close: () -> Unit,
) {
    val lan = device.wakeLan()
    var input by retain(device.id) { mutableStateOf(saved?.text("mac").orEmpty()) }
    var local by retain(device.id) { mutableStateOf(lan != null && (saved?.optBoolean("local") ?: true)) }
    var remote by retain(device.id) { mutableStateOf(saved?.has("route") ?: (lan == null)) }
    val networks = remember(cfg) { cfg.connections.filter { it.isTail }.associate { it.id to it.name } }
    var route by retain(device.id) { mutableStateOf(saved?.text("route").orEmpty().ifEmpty { networks.keys.singleOrNull().orEmpty() }) }
    var peer by retain(device.id) { mutableStateOf(saved?.text("peer").orEmpty()) }
    var address by retain(device.id) { mutableStateOf(saved?.text("ip").orEmpty()) }
    var port by retain(device.id) { mutableStateOf(saved?.text("port", "40009") ?: "40009") }
    val original = retain(device.id) { device }
    val links by app.links.collectAsStateWithLifecycle()
    val peers = remember(links, route, device, remote) {
        val target = device.devicePaths().firstOrNull { it.text("route") == route }?.let { deviceAddress(it.text("ip")) }
        if (!remote) emptyMap() else links.status(route)?.optJSONObject("Tail")?.rows("Peers").orEmpty()
            .filter { !it.isMullvadExit && it.text("ID").isNotBlank() &&
                (target == null || it.values("IPs").none { ip -> deviceAddress(ip) == target }) }
            .associateBy { it.text("ID") }
    }
    val addresses = peers[peer]?.values("IPs").orEmpty()
    val mac = wakeMac(input)
    val wake = doc("mac" to mac, "local" to local)
    if (remote) wake.put("route", route).put("peer", peer).put("ip", address).put("port", port.toIntOrNull())
    Sheet("Wake settings", close) {
        Line(device.name, "Enable Wake-on-LAN on the computer and enter the MAC of its wake-capable adapter.")
        Field("MAC address", input, placeholder = "e.g. 00:11:22:33:44:55") { input = it }
        if (input.isNotBlank() && mac == null) RuleWarning("Enter a full, individual MAC address.")
        if (mac != null) MacVendorDetails(mac)
        Section("Wake paths")
        Panel {
            if (lan != null) Toggle("Local network", joinFields(lan.text("ip"), lan.deviceWifiLabel(cfg)), local) { local = it }
            else Caption("Add a local IPv4 path in Edit device to wake it directly.")
            HorizontalDivider()
            Toggle("Tailscale relay", "Use another always-on device on the same LAN", remote) { remote = it }
        }
        if (remote) {
            Panel {
                if (networks.isEmpty()) Caption("Add a Tailscale network under Network.")
                else Pick("Tailscale network", route, networks, placeholder = "Choose a network".takeIf { route !in networks }) {
                    if (it != route) { route = it; peer = ""; address = "" }
                }
                if (route in networks && peers.isEmpty()) Caption("Connect to this network to choose a relay computer.")
                if (peers.isNotEmpty()) Pick("Relay computer", peer, peers.mapValues { (_, v) ->
                    joinFields(v.text("Name"), v.values("IPs").firstOrNull().orEmpty())
                }, placeholder = "Choose a relay".takeIf { peer !in peers }) {
                    peer = it
                    val ips = peers[it]?.values("IPs").orEmpty()
                    address = ips.firstOrNull { ip -> ':' !in ip } ?: ips.firstOrNull().orEmpty()
                }
                if (addresses.size > 1) Pick("Relay IP", address, addresses.associateWith { it }) { address = it }
                else if (address.isNotEmpty()) DetailField("Relay IP", address)
                Field("Relay UDP port", port) { port = it }
            }
            Caption("Run a Wake-on-LAN relay on this computer. Luna’s Linux helper uses its Tailscale IPv4 address and UDP port 40009 by default. See the Wake-on-LAN section in the guide.")
            val phone = links.status(route)?.optJSONObject("Tail")?.text("SelfIPv4").orEmpty()
            if (phone.isNotEmpty()) {
                CopyAddress("This phone’s Tailscale IPv4", phone)
                Caption("Use this address for --phone and the target adapter’s MAC for --mac on the relay.")
            }
            if (port.toIntOrNull() !in 1..65535) RuleWarning("Use a port from 1 to 65535.")
        }
        if (!remote && !local) Caption("Enable a wake path to continue.")
        if (remote && local) Caption("Luna suggests the local path on your selected Wi-Fi or trusted network. Otherwise it prefers the relay. You review the destination before sending.")
        val originalRelay = saved?.text("peer") == peer && saved.text("route") == route && saved.text("ip") == address
        val ready = wake.validWake() && (!remote || route in networks && (originalRelay || address in addresses))
        PolicySubmit(app, p, onDone, ready, "Save wake settings", previewRulesIn = null) { current ->
            current.checkSavedDevice(device.id, original)
            if (wake.has("route") && current.connection(wake.text("route"))?.isTail != true)
                throw InvalidSettings("Choose a Tailscale network.")
            current.replace("devices", device.change("wake" to wake))
        }
        if (saved != null) RemoveDeviceItem(app, "wake settings",
            "Remove the MAC address and wake paths for ${device.name}? Its access paths and services stay saved.", {}) { current ->
            current.checkSavedDevice(device.id, original)
            current.replace("devices", device.change("wake" to null))
        }
    }
}
