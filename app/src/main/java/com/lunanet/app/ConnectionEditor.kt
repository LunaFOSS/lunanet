package com.lunanet.app

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun ConnectionEditor(app: NetApplication, cfg: Doc, p: Doc, initial: Doc, status: Doc?, start: () -> Unit, forMode: ((String) -> Unit)?, close: () -> Unit) {
    if (initial.isChain) {
        WireChainEditor(app, cfg, p, initial, close = close)
        return
    }
    val phase by app.phase.collectAsStateWithLifecycle()
    val existing = cfg.connection(initial.id)
    val offline = app.signIn.state.collectAsStateWithLifecycle().value
    val registration = offline?.takeIf { it.id == initial.id }
    val waiting = registration is SignInState.Waiting
    var draft by retain(initial.id) { mutableStateOf(initial) }
    var routing by rememberMenuState(false, p.id)
    var delete by remember { mutableStateOf(false) }
    val fresh = existing == null
    val connected = phase != Phase.OFF
    val profile = app.liveProfile(cfg, p)
    val active = initial.id in profile.activeIds
    val tail = initial.isTail
    val firstTail = fresh && cfg.connections.none { it.isTail }
    var setupRouting by retain(p.id) { mutableStateOf(p.optBoolean("tailRoutes") || firstTail) }
    val privateAccess = if (fresh) setupRouting else p.optBoolean("tailRoutes")
    val chooseInternet = fresh && p.awaitingMode() && !connected && forMode == null
    var internet by retain(p.id) { mutableStateOf(if (chooseInternet) "" else p.internet) }
    val context = LocalContext.current
    var browser by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val url = status?.optJSONObject("Tail")?.text("URL").orEmpty()
    val validUrl = url.startsWith("https://") && url.toUri().host?.let { it == "tailscale.com" || it.endsWith(".tailscale.com") } == true
    val nameOk = draft.name.isNotBlank()
    val hostOk = !tail || draft.text("host").matches(Regex("[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?"))
    val valid = nameOk && hostOk && !saving && !waiting && internet.isNotEmpty()
    fun update(key: String, value: String) { draft = draft.change(key to value) }
    fun openBrowser() {
        if (!validUrl) return
        try { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
        catch (_: Exception) { issue = "Couldn’t open the browser. Check your default browser and try again." }
    }
    LaunchedEffect(url, browser) {
        if (browser && validUrl) {
            browser = false
            openBrowser()
        }
    }
    fun persist(signIn: Boolean) {
        if (!valid) return
        issue = ""
        val c = draft
        saving = true
        val signingInOffline = signIn && !connected
        app.save(onSaved = {
            saving = false
            forMode?.invoke(c.id)
            if (signIn) {
                browser = true
                if (signingInOffline) app.registerTailnet(c.id)
            } else close()
        }, onError = { issue = it; saving = false }) { old ->
            val next = if (existing != null && existing.vpnGroup != c.vpnGroup) {
                if (old.connection(c.id) !== existing || old.profiles != cfg.profiles || old.vpnGroupNames() != cfg.vpnGroupNames())
                    throw InvalidSettings("VPNs or rules changed. Reopen the editor to try again.")
                old.moveToVpnGroup(setOf(c.id), c.vpnGroup).replace("connections", c)
            } else if (existing == null && c.vpnGroup.isNotBlank()) {
                old.replace("connections", c.change("group" to null)).moveToVpnGroup(setOf(c.id), c.vpnGroup)
            } else old.replace("connections", c)
            if (!tail && existing != null && existing.text("provider") != c.text("provider")) next.pruneServerWeights()
            else if (!tail || forMode != null || (!fresh && !signIn)) next else next.updateProfile(p.id) { cur ->
                var result = if (fresh) cur.change("tailRoutes" to privateAccess) else cur
                if (chooseInternet) {
                    if (!cur.untouched() || app.serviceStarted) throw InvalidSettings("This profile changed. Close and reopen setup.")
                    result = result.change("route" to internet, "explicitRoute" to true)
                    if (old.connection(internet) != null) result = result.toggleLink(internet, true)
                }
                if (signIn) result.toggleLink(c.id, true) else result
            }
        }
    }

    Sheet(when { fresh -> "Connect to Tailscale"; tail -> "Tailscale"; else -> "VPN details" }, close) {
        if (tail) {
            val node = status?.optJSONObject("Tail")
            val signedIn = registration is SignInState.Registered || status?.isReady() == true
            if (fresh) Field("Network name in Luna Net", draft.name) { update("name", it) }
            if (fresh && forMode != null && connected) Caption("Switch modes on Home to finish signing in.")
            if (!fresh) {
                Panel {
                    Line(draft.name, when {
                        validUrl -> "Sign-in pending"
                        status?.text("State") == "NeedsMachineAuth" -> "Ask your administrator to approve this phone."
                        signedIn && !connected -> "Signed in"
                        waiting -> "Contacting Tailscale…"
                        status != null -> status.linkState()
                        active -> "Connects on start"
                        else -> "Off"
                    }, Icons.Outlined.Hub)
                    if (validUrl) MainButton("Open Tailscale sign-in") { openBrowser() }
                    if (validUrl && connected) Caption("If your browser is blocked, stop Luna Net to sign in.")
                    if (waiting) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(onClick = { app.signIn.cancel(initial.id) }) { Text("Cancel sign-in") }
                    } else if (signedIn && !connected && forMode != null) MainButton("Back to Home", onClick = close)
                    else if (signedIn && !connected && active) MainButton("Start Luna Net") { close(); start() }
                    if (!connected && registration is SignInState.Failed) {
                        Text(registration.message, color = MaterialTheme.colorScheme.error)
                    }
                    TailPeerSettings(app, cfg, p, initial.id, node, draft.text("exit"), initial.text("exit")) {
                        update("exit", it)
                    }
                    if (forMode == null) {
                        HorizontalDivider()
                        val state = if (p.optBoolean("tailRoutes")) "On" else "Off"
                        Line("Automatic routing", "$state · Private devices and subnets in ${p.name}",
                            Icons.Outlined.Route, { routing = true })
                    }
                }
            }
            if (chooseInternet) {
                Section("Other internet traffic")
                Panel {
                    val choices = cfg.connections.filter { it.isVpn }.associate { it.id to it.name }
                    if (choices.isNotEmpty()) RoutePick(cfg, "Use a saved VPN", internet.takeIf(choices::containsKey).orEmpty(), mapOf("" to "Choose a VPN") + choices, profile = p) { internet = it }
                    Line("Use Wi-Fi or mobile data", "Outside the VPN", onClick = { internet = "direct" }) {
                        RadioButton(internet == "direct", null)
                    }
                    Line("Block other traffic", "Most websites and apps won’t work.", onClick = { internet = "block" }) {
                        RadioButton(internet == "block", null)
                    }
                }
            } else if (fresh && forMode == null) {
                Line("Other internet traffic", cfg.routeDescription(p), Icons.Outlined.Language)
            }
            if (fresh && forMode == null) {
                Panel {
                    Toggle(TAIL_RULE_TITLE, TAIL_RULE_DETAIL, privateAccess) { setupRouting = it }
                }
            }
            if (forMode == null && privateAccess && p.text("dns") == "block")
                Caption("DNS is blocked. Use device IPs or allow lookups in Network → DNS.")
            if (fresh && chooseInternet && cfg.connection(internet) != null) {
                cfg.planWarning(p.toggleLink(internet, true).change("route" to internet))?.let { RuleWarning(it) }
            }
            if (!waiting && !validUrl && (fresh || !connected && !signedIn || connected && !active)) {
                if (connected && forMode != null) MainButton("Add network", valid) { persist(false) }
                else MainButton(if (connected) "Save and connect" else "Sign in to Tailscale", valid && offline !is SignInState.Waiting) { persist(true) }
            }
            Disclosure("Names and advanced settings", "Device name · ${draft.text("host")}") {
                if (!fresh) Field("Network name in Luna Net", draft.name) { update("name", it) }
                VpnGroupField(cfg, draft) { update("group", it) }
                Field("Device name", draft.text("host")) { update("host", it) }
                if (!hostOk) Caption("Use up to 63 letters, numbers or hyphens. Start and end with a letter or number.")
                node?.text("Suffix")?.takeIf { it.isNotEmpty() }?.let { Line("MagicDNS domain", it) }
            }
        } else {
            PageColumns(first = {
                Panel {
                    val state = status?.linkState() ?: when {
                        !active -> "Saved on this phone"
                        profile.onDemandMinutes(initial.id) > 0 -> if (connected) "Waiting for traffic" else "Luna Net is off"
                        else -> "Starts with Luna Net"
                    }
                    Line(initial.name, joinFields(state, cfg.connectionUse(profile, initial)), Icons.Outlined.VpnKey)
                    if (existing != null) {
                        VpnStartupRow(app, cfg, p, profile, existing, phase)
                        WireChainRow(app, cfg, p, existing)
                    }
                    Line("DNS in this file", initial.values("dns").joinToString().ifBlank { "None" }, Icons.Outlined.Dns)
                }
                status?.optJSONObject("Demand")?.let { VpnDemandDetails(it) }
                if (status != null) VpnPerformance(status)
                Disclosure("WireGuard details") {
                    Line("Endpoint", draft.text("endpoint"))
                    val endpoints = status?.values("Endpoints").orEmpty().ifEmpty { listOf(draft.text("endpoint")) }
                    AddressLocations("VPN server locations", endpoints)
                    AddressLocations("DNS server locations", draft.values("dns"))
                    Line("Addresses", draft.values("addresses").joinToString())
                    Line("Allowed IPs", draft.values("allowed").joinToString())
                    status?.optLong("Handshake")?.takeIf { it > 0 }?.let {
                        Line("Last handshake", Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, HH:mm:ss")))
                    }
                }
            }, second = {
                Section("Organize this VPN")
                Field("Name", draft.name) { update("name", it) }
                VpnGroupField(cfg, draft) { update("group", it) }
                for ((key, title) in mapOf("provider" to "Provider", "country" to "Country or region", "city" to "City"))
                    Field(title, draft.text(key)) { update(key, it) }
            })
        }
        if (issue.isNotEmpty()) Text(issue, color = MaterialTheme.colorScheme.error)
        if (!nameOk) Caption("Enter a connection name.")
        if (!waiting && !validUrl && !fresh) MainButton("Save changes", valid) { persist(false) }
        if (fresh && (forMode == null || !connected)) TextButton(onClick = { persist(false) }, enabled = valid) { Text("Save and sign in later") }
        if (!fresh) {
            val problem = remember(cfg, initial.id) { cfg.wireRemovalProblem(initial.id) }
            if (problem != null) Caption("Can’t remove this VPN. $problem")
            else TextButton(onClick = { delete = true }, enabled = !saving) {
                Text(if (tail) "Remove Tailscale network" else "Remove VPN", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (routing) TailRuleSheet(app, cfg, p, { routing = false })
    if (delete && existing != null) {
        val disconnect = connected && active || status != null
        val detail = cfg.removalDetails(p, existing, disconnect, waiting)
        DecisionDialog("Remove ${existing.name}?", detail, "Remove", { delete = false }) {
            delete = false
            saving = true
            issue = ""
            app.save(onSaved = close, onError = { saving = false; issue = it }) { current ->
                current.removeConnection(existing)
            }
        }
    }
}
