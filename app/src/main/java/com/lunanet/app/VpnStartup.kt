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

private val idleChoices = listOf(1, DEFAULT_IDLE_MINUTES, 15, 30, 60, 240, MAX_IDLE_MINUTES)
    .associate { it.toString() to timeoutLabel(it * 60) } + ("" to "Custom")

@Composable
internal fun VpnStartupRow(
    app: NetApplication, cfg: Doc, p: Doc, live: Doc, c: Doc, phase: Phase, onSaved: () -> Unit = {},
) {
    val mode = live.startup(c.id)
    val idle = if (mode == Startup.DEMAND) "Disconnect after ${timeoutLabel(live.onDemandMinutes(c.id) * 60)} idle" else ""
    val owner = app.automationControls(p)["link/${c.id}"]
    if (owner != null) {
        Line("When to connect", joinFields(mode.label, idle, "Controlled by $owner"), Icons.Outlined.Bolt)
        return
    }
    var open by rememberMenuState(false, p.id to c.id)
    val available = phase != Phase.STARTING && phase != Phase.STOPPING
    Line("When to connect", joinFields(mode.label, idle), Icons.Outlined.Schedule,
        onClick = if (available) ({ open = true }) else null)
    if (open) Sheet("When to connect", { open = false }) {
        Caption(joinFields(c.displayServer(), p.name, cfg.connectionUse(p, c)))
        val original = p.startup(c.id)
        val saved = p.savedIdleMinutes(c.id)
        val fixed = p.internet == c.id
        var choice by retain(p, c.id) { mutableStateOf(original) }
        var minutes by retain(p, c.id) { mutableStateOf((saved.takeIf { it > 0 } ?: DEFAULT_IDLE_MINUTES).toString()) }
        var custom by retain(p, c.id) { mutableStateOf(minutes !in idleChoices) }

        Panel {
            for (option in Startup.entries) {
                val enabled = option != Startup.DEMAND || !fixed
                val detail = when (option) {
                    Startup.ALWAYS -> "Keep this VPN connected while Luna Net is running."
                    Startup.DEMAND -> if (fixed) "Choose another default connection to use this VPN on demand."
                        else "Connect when needed, including for rules, backups and DNS lookups."
                    Startup.OFF -> "Keep this VPN disconnected in this profile."
                }
                Line(option.label, detail, onClick = if (enabled) ({ choice = option }) else null) {
                    RadioButton(choice == option, null, Modifier.semantics { selected = choice == option }, enabled = enabled)
                }
            }
        }
        if (fixed && saved > 0) Caption("On demand resumes when this VPN is no longer the default.")
        val idleMinutes = minutes.toIntOrNull()?.takeIf { it in 1..MAX_IDLE_MINUTES }
        if (choice == Startup.DEMAND) {
            Panel {
                Pick("Disconnect when idle for", if (custom) "" else minutes, idleChoices) {
                    custom = it.isEmpty()
                    if (!custom) minutes = it
                }
                if (custom) NumberField("Minutes (1–1,440)", minutes) { minutes = it }
                if (idleMinutes == null) RuleWarning("Enter 1 to 1,440 minutes.")
                else Caption("The timer starts after the last connection or DNS lookup ends.")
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
        val title = if (choice == Startup.OFF && changed) "Turn off VPN" else "Apply"
        PolicySubmit(app, p, { open = false; onSaved() }, available && changed && next != null, title, null) { current ->
            if (app.currentProfile(current, app.network()) !== p || current.connections != cfg.connections)
                throw InvalidSettings("Connections changed. Try again.")
            current.withProfile(requireNotNull(next))
        }
    }
}

private val demandClock = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss")
private fun demandTime(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(demandClock)

@Composable
private fun DemandReason(reason: String, title: String = "", time: String = "") {
    val pkg = reason.substringAfter(':').takeIf { '.' in it }
    val name = when {
        pkg != null && reason.startsWith("dns:") -> joinFields(appDisplayName(pkg), "DNS lookup")
        pkg != null -> appDisplayName(pkg)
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
