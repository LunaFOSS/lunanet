package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun RateGraph(totals: TrafficTotals) {
    val samples = remember { mutableStateListOf<Pair<Long, Long>>() }
    val latest by rememberUpdatedState(totals)
    LaunchedEffect(Unit) {
        while (true) {
            samples.add(latest.downSpeed to latest.upSpeed)
            if (samples.size > 60) samples.removeAt(0)
            kotlinx.coroutines.delay(1000)
        }
    }
    val colors = MaterialTheme.colorScheme
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().padding(top = 14.dp).height(48.dp)) {
        val high = (samples.maxOfOrNull { maxOf(it.first, it.second) } ?: 0L).coerceAtLeast(1024L)
        val step = size.width / 59
        for (i in 1..3) {
            val y = size.height * i / 4
            drawLine(colors.outlineVariant.copy(alpha = .45f), androidx.compose.ui.geometry.Offset(0f, y),
                androidx.compose.ui.geometry.Offset(size.width, y))
        }
        for (down in listOf(true, false)) {
            val path = androidx.compose.ui.graphics.Path()
            samples.forEachIndexed { index, sample ->
                val x = size.width - step * (samples.lastIndex - index)
                val speed = if (down) sample.first else sample.second
                val y = size.height * (1 - speed.toFloat() / high)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, if (down) colors.primary else colors.tertiary,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.6.dp.toPx(),
                    pathEffect = if (down) null else androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx()))))
        }
    }
}

@Composable
internal fun AddConnections(import: () -> Unit, tail: () -> Unit, newFolder: () -> Unit) {
    var help by remember { mutableStateOf(false) }
    Panel {
        Line("Import VPN file", "WireGuard files (.conf) or ZIP", Icons.Outlined.FileOpen, import)
        HorizontalDivider()
        Line("Add Tailscale", "Access your private devices", Icons.Outlined.Hub, tail)
        HorizontalDivider()
        Line("New folder", icon = Icons.Outlined.CreateNewFolder, onClick = newFolder)
    }
    TextButton(onClick = { help = true }) { Text("Where do I get a VPN file?") }
    if (help) ImportHelp({ help = false }, import)
}

@Composable
internal fun ImportHelp(close: () -> Unit, import: () -> Unit) {
    Sheet("Get a VPN file", close) {
        Text("Get a WireGuard file from your VPN provider or your own server.")
        Panel {
            Line("1. Sign in on your provider’s website", "Look for WireGuard under Downloads or Manual setup.")
            Line("2. Choose a server", "Select Android, a location and any filters such as NetShield.")
            Line("3. Download and import", "Select one or more .conf files or a ZIP.")
        }
        Caption("Keep the file private. It contains your VPN key.")
        MainButton("Import VPN file", icon = Icons.Outlined.FileOpen) {
            close()
            import()
        }
    }
}

@Composable
internal fun Dashboard(
    app: NetApplication, cfg: Doc, p: Doc, env: Doc, phase: Phase, links: List<Doc>, draft: ModeChoice?,
    change: (ModeChoice?) -> Unit, import: () -> Unit, tail: () -> Unit, edit: (Doc) -> Unit,
    customize: () -> Unit, activity: () -> Unit, stop: () -> Unit,
    apply: (ModeChoice) -> Unit, saving: Boolean, connections: () -> Unit, switchVpn: (() -> Unit)?,
) {
    val enrolling by app.enrolling.collectAsStateWithLifecycle()
    val issue by app.signInIssue.collectAsStateWithLifecycle()
    val importing by app.importing.collectAsStateWithLifecycle()
    val applied by app.appliedProfile.collectAsStateWithLifecycle()
    val protections by app.appliedProtections.collectAsStateWithLifecycle()
    val trusted by app.appliedTrustedNetworks.collectAsStateWithLifecycle()
    val fault by app.serviceFault.collectAsStateWithLifecycle()
    val updating = phase == Phase.ON && (applied !== p || protections !== cfg.optJSONArray("protections") ||
        trusted !== cfg.optJSONArray(TRUSTED))
    val on = phase != Phase.OFF
    val working = phase == Phase.STOPPING || phase == Phase.STARTING || updating
    val live = app.liveProfile(cfg, p)
    val mode = cfg.modeOf(live)
    val active = remember(cfg, live) {
        val ids = live.activeIds.toSet()
        cfg.connections.filter { it.id in ids }
    }
    val statuses = remember(links) { links.associateBy { it.text("ID") } }
    val vpn = cfg.connection(live.internet)
    val primary = statuses[live.internet]
    val needsLogin = active.firstOrNull { statuses[it.id]?.needsLogin() == true }
    val offline = phase == Phase.ON && env.text("network") == "offline"
    val missingExit = vpn?.isTail == true && primary?.optJSONObject("Tail")?.optBoolean("ExitReady") != true
    val health = live.linkHealth(links)
    val noReply = health == LinkHealth.ATTENTION
    val ready = health == LinkHealth.NORMAL
    val warning = cfg.planWarning(live)
    val title = when {
        phase == Phase.OFF -> "Luna Net is off"
        phase == Phase.STOPPING -> "Stopping…"
        phase == Phase.STARTING -> "Starting…"
        phase == Phase.ERROR -> "Connection problem"
        updating -> "Applying changes…"
        offline -> "Waiting for internet"
        needsLogin != null -> "Sign in to Tailscale"
        noReply -> "Check connections"
        !ready -> "Connecting…"
        missingExit -> "Exit node unavailable"
        mode == NetMode.TAILSCALE && live.internet == "block" -> "Private devices only"
        mode == NetMode.CUSTOM -> "Custom mode is on"
        warning != null -> "Check your settings"
        mode == NetMode.FIREWALL -> "Firewall is on"
        else -> "${mode.title} connected"
    }
    val current = cfg.homeChoice(p)
    val preview = draft ?: current
    val overridden = on && live !== p && (live.internet != p.internet || live.activeIds != p.activeIds)
    val changing = current != preview || overridden
    val detail = when {
        !on -> null
        phase == Phase.STOPPING -> null
        phase == Phase.ERROR -> fault.ifEmpty { "Couldn’t start Luna Net." } + " Retrying…"
        phase == Phase.STARTING || updating -> null
        offline -> "Luna Net will reconnect automatically."
        needsLogin != null -> needsLogin.name
        missingExit -> "Check the exit node in Tailscale settings."
        noReply -> null
        mode == NetMode.TAILSCALE && live.internet == "block" -> if (changing) "Internet blocked unless a rule allows it." else null
        warning != null -> warning
        mode == NetMode.FIREWALL -> "Regular internet · No VPN"
        mode == NetMode.TAILSCALE && changing -> "Internet access outside Tailscale"
        !changing -> null
        else -> "Internet · ${cfg.routeDescription(live)}"
    }
    Page {
        ModePanel(cfg, p, on, overridden, working || saving || importing || enrolling.isNotEmpty(), draft, change,
            import, tail, edit, customize, apply, connections, switchVpn, status = { startLabel, startIcon, canStart, start ->
            StatusControl(title, if (on) "Stop Luna Net" else startLabel, if (on) Icons.Filled.Stop else startIcon, working,
                if (on) phase != Phase.STOPPING else canStart, if (on) stop else start)
            if (detail != null) Caption(detail)
            AutomationSummary(app, cfg, p)
            if (phase == Phase.ON && !updating && remember(cfg, live) { cfg.usesLocalNetwork(live) }) LocalNetworkAccess(app)
            if (importing) Caption("Checking VPN files…")
            if (enrolling.isNotEmpty()) cfg.connection(enrolling)?.let { c ->
                Line("Tailscale sign-in", if (links.status(c.id)?.needsLogin() == true) "Continue in your browser" else "Contacting Tailscale…",
                    Icons.Outlined.Hub, { edit(c) })
            }
            if (!on && issue?.first in preview.tails) Caption(issue?.second.orEmpty())
        }, session = {
            if (on && active.isNotEmpty() && !updating &&
                (active.size > 1 || active.any { it.isTail } || !ready || mode == NetMode.CUSTOM || changing)) {
                // Standard modes already show the selected names and overall status above.
                // Bring individual statuses back into view as soon as a link needs attention.
                val showLinks = changing || mode == NetMode.CUSTOM || phase != Phase.ON || warning != null ||
                    !ready || offline || noReply || missingExit || needsLogin != null
                key(showLinks) {
                    Disclosure("Connection status", initiallyOpen = showLinks) {
                        Panel {
                            active.forEach { c ->
                                val state = statuses[c.id]
                                val summary = if (state?.needsLogin() == true) "Tap to sign in" else state?.linkState() ?: "Connecting…"
                                val role = remember(cfg, live, c) {
                                    if (mode == NetMode.CUSTOM && active.size > 1)
                                        cfg.connectionUse(live, c).ifEmpty { "No traffic assigned" }
                                    else ""
                                }
                                Line(if (c.isVpn) c.displayServer() else c.name, joinFields(summary, role),
                                    if (c.isTail) Icons.Outlined.Hub else Icons.Outlined.VpnKey, { edit(c) })
                            }
                        }
                    }
                }
            }
            if (phase == Phase.ON) SessionPanel(app.history, activity)
        })
    }
}

// The icon, status and action are one stable touch target. Editing a live
// mode never replaces Stop with Apply or changes the connection without review.
@Composable
private fun StatusControl(
    title: String, action: String, icon: ImageVector, waiting: Boolean, enabled: Boolean, click: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = click, enabled = enabled, shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth().semantics { role = Role.Button }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 300.dp * LocalDensity.current.fontScale
            Row(Modifier.heightIn(min = 80.dp).padding(horizontal = if (compact) 12.dp else 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp)) {
                Box(Modifier.size(if (compact) 40.dp else 48.dp).background(if (enabled) colors.primary else colors.surfaceVariant, CircleShape),
                    contentAlignment = Alignment.Center) {
                    val tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant
                    if (waiting) CircularProgressIndicator(Modifier.size(24.dp), color = tint, strokeWidth = 2.dp)
                    else Icon(icon, null, Modifier.size(28.dp), tint = tint)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold)
                    Text(action, style = MaterialTheme.typography.titleSmall,
                        color = if (enabled) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SessionPanel(history: History, activity: () -> Unit) {
    val state by history.state.collectAsStateWithLifecycle()
    if (!state.recordingReady) {
        if (state.error != null) Panel {
            Line("Activity unavailable", "Review activity storage", Icons.Outlined.WarningAmber, activity)
        } else DelayedProgress()
        return
    }
    val totals by history.totals.collectAsStateWithLifecycle()
    Panel {
        Line("Activity since start", "${totals.active} open now  ·  ${totals.blocked} blocked  ·  ${totals.failed} failed", Icons.Outlined.Insights, activity)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Download  ↓ ${trafficBytes(totals.downSpeed)}/s", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
            Text("Upload  ↑ ${trafficBytes(totals.upSpeed)}/s", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.titleSmall)
        }
        RateGraph(totals)
        Spacer(Modifier.height(8.dp))
        Caption("${trafficBytes(totals.down)} received · ${trafficBytes(totals.up)} sent")
        Spacer(Modifier.height(6.dp))
    }
}
