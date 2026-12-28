package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class Startup(val label: String) {
    ALWAYS("Always connected"), DEMAND("On demand"), OFF("Off")
}

private fun Doc.startup(id: String) = when {
    id !in activeIds -> Startup.OFF
    onDemandMinutes(id) > 0 -> Startup.DEMAND
    else -> Startup.ALWAYS
}

@Composable
internal fun VpnStartupRow(
    app: NetApplication, cfg: Doc, p: Doc, live: Doc, c: Doc, phase: Phase, onSaved: () -> Unit = {},
) {
    val mode = live.startup(c.id)
    val idle = if (mode == Startup.DEMAND) "Disconnect after ${timeoutLabel(live.onDemandMinutes(c.id) * 60)} idle" else ""
    val hop = remember(cfg, c.id) { cfg.isWireHop(c.id) }
    val title = if (hop) "Standalone use" else "When to connect"
    val owner = app.automationControls(p)["link/${c.id}"]
    if (owner != null) {
        Line(title, joinFields(mode.label, idle, "Controlled by $owner"), Icons.Outlined.Bolt)
        return
    }
    var open by rememberMenuState(false, p.id to c.id)
    val available = phase != Phase.STARTING && phase != Phase.STOPPING
    Line(title, joinFields(mode.label, idle), Icons.Outlined.Schedule,
        onClick = if (available) ({ open = true }) else null)
    if (open) Sheet(title, { open = false }) {
        Caption(joinFields(cfg.wireServerLabel(c), p.name, cfg.connectionUse(p, c)))
        if (hop) Caption("Chains can start and keep this VPN connected even when standalone use is off.")
        val original = p.startup(c.id)
        val saved = p.savedIdleMinutes(c.id)
        val fixed = p.internet == c.id
        var choice by retain(p, c.id) { mutableStateOf(original) }
        val idleTimer = retain(p, c.id) { VpnTimerInput(saved.takeIf { it > 0 } ?: DEFAULT_IDLE_MINUTES) }

        Panel {
            for (option in Startup.entries) {
                val enabled = option != Startup.DEMAND || !fixed
                val detail = when (option) {
                    Startup.ALWAYS -> "Keep this VPN connected while Luna Net is running."
                    Startup.DEMAND -> if (fixed) "Choose another default connection to use this VPN on demand."
                        else "Connect when needed, including for rules, backups and DNS lookups."
                    Startup.OFF -> if (hop) "Use this VPN only as a hop in a chain."
                        else "Keep this VPN disconnected in this profile."
                }
                Line(option.label, detail, onClick = if (enabled) ({ choice = option }) else null) {
                    RadioButton(choice == option, null, Modifier.semantics { selected = choice == option }, enabled = enabled)
                }
            }
        }
        if (fixed && saved > 0) Caption("On demand resumes when this VPN is no longer the default.")
        val idleMinutes = idleTimer.minutes
        if (choice == Startup.DEMAND) {
            Panel {
                idleTimer.Field("Disconnect when idle for")
                if (idleMinutes != null) Caption("The timer starts after the last connection or DNS lookup ends.")
            }
        }
        val next = when (choice) {
            Startup.ALWAYS -> p.toggleLink(c.id, true).withIdleMinutes(c.id, if (fixed) saved else 0)
            Startup.DEMAND -> idleMinutes?.let { p.toggleLink(c.id, true).withIdleMinutes(c.id, it) }
            Startup.OFF -> p.toggleLink(c.id, false)
        }
        val changed = original != choice || choice == Startup.DEMAND && idleMinutes != saved
        if (changed && next != null) {
            CustomModeNotice(cfg, p, next)
            if (choice == Startup.OFF) cfg.disconnectWarning(p, c, phase != Phase.OFF)?.let { RuleWarning(it) }
        }
        val button = if (choice == Startup.OFF && changed) {
            if (hop) "Turn off standalone use" else "Turn off VPN"
        } else "Apply"
        PolicySubmit(app, p, { open = false; onSaved() }, available && changed && next != null, button, null) { current ->
            if (app.currentProfile(current, app.network()) !== p || current.connections != cfg.connections)
                throw InvalidSettings("Connections changed. Try again.")
            current.withProfile(requireNotNull(next))
        }
    }
}

private val demandClock = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss")
internal fun demandTime(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(demandClock)

@Composable
private fun DemandReason(reason: String, title: String = "", time: String = "") {
    val pkg = reason.substringAfter(':').takeIf { '.' in it }
    val name = when {
        pkg != null && reason.startsWith("dns:") -> joinFields(appDisplayName(pkg), "DNS lookup")
        pkg != null -> appDisplayName(pkg)
        reason == "chain" -> "WireGuard chain"
        reason == "dns" -> "DNS lookup"
        reason == "check" -> "Connection check"
        reason == "download" -> "Download"
        reason == "traffic" -> "App traffic"
        else -> reason
    }
    Line(joinFields(title, name), time, leading = if (pkg == null) null else ({ AppIcon(pkg, 24.dp) }))
}

@Composable
internal fun VpnDemandDetails(demand: Doc) {
    val users = demand.optInt("Users")
    val idleUntil = demand.optLong("IdleUntil")
    if (users > 0) {
        Panel {
            Line("Using this VPN", if (users == 1) "1 open or pending connection" else "$users open or pending connections")
            for (reason in demand.values("Reasons")) DemandReason(reason)
        }
    } else if (idleUntil > 0) {
        Line("Disconnects if still idle", demandTime(idleUntil), Icons.Outlined.Schedule)
    }
    val history = demand.rows("History")
    if (history.isNotEmpty()) Disclosure("Recent starts and stops", "This session") {
        for (event in history) {
            val action = when (event.text("Action")) {
                "start" -> "Started"
                "failure" -> "Couldn’t start"
                "sleep" -> "Disconnected after ${timeoutLabel(event.optInt("Minutes") * 60)} idle"
                "always" -> "Always connected"
                else -> continue
            }
            DemandReason(event.text("Reason"), action, demandTime(event.optLong("Time")))
        }
    }
}
