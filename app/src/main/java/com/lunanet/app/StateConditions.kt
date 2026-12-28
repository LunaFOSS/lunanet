package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.runtime.*

private enum class SwitchState(val field: String, val title: String, val yes: String, val no: String) {
    CHARGING("charging", "Power", "Charging or full", "Not charging"),
    SCREEN("screenOn", "Screen", "Screen on", "Off or dozing"),
    LOCKED("locked", "Device lock", "Locked", "Unlocked"),
    METERED("metered", "Network cost", "Metered", "Unmetered"),
    ROAMING("roaming", "Roaming", "Roaming", "Not roaming");

    fun label(value: Boolean) = if (value) yes else no
    fun options(default: String) = linkedMapOf("" to default, "yes" to yes, "no" to no)
}

private val deviceConditionFields = SwitchState.entries.map { it.field } +
    listOf("batteryMin", "batteryMax", "tunnelId", "tunnelState")
internal val stateConditionFields = deviceConditionFields + listOf("observedApp", "observedPhase")
private val observedPhases = mapOf("foreground" to "Foreground", "background" to "Background")
private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*")
internal fun String.isPackageName() = packagePattern.matches(this)

private fun String.percent() = takeIf { it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..100 }

internal fun Doc.stateConditionProblem(): String? {
    val low = text("batteryMin").ifEmpty { "0" }.percent()
    val high = text("batteryMax").ifEmpty { "100" }.percent()
    return when {
        low == null || high == null -> "Enter a battery level from 0 to 100%."
        low > high -> "The minimum battery level can’t exceed the maximum."
        SwitchState.entries.any { text(it.field) !in listOf("", "yes", "no") } -> "Choose a device or network condition."
        text("tunnelId").isEmpty() && text("tunnelState").isNotEmpty() ||
            text("tunnelId").isNotEmpty() && text("tunnelState") !in listOf("up", "down") -> "Choose a VPN and its status."
        (text("observedApp").isNotEmpty() || text("observedPhase").isNotEmpty()) &&
            (!text("observedApp").isPackageName() || text("observedPhase") !in observedPhases) ->
            "Choose an app to check and its activity."
        else -> null
    }
}

internal fun Doc.stateConditionSummary(cfg: Doc): String {
    val pkg = text("observedApp")
    val phase = text("observedPhase")
    return joinFields(if (pkg.isNotEmpty()) "$pkg in the $phase" else "", deviceConditionSummary(cfg))
}

private fun Doc.deviceConditionSummary(cfg: Doc): String = buildList {
    for (state in SwitchState.entries) {
        val value = text(state.field)
        if (value.isNotEmpty()) add(state.label(value == "yes"))
    }
    val low = text("batteryMin")
    val high = text("batteryMax")
    when {
        low.isNotEmpty() && high.isNotEmpty() -> add("Battery $low–$high%")
        low.isNotEmpty() -> add("Battery ≥ $low%")
        high.isNotEmpty() -> add("Battery ≤ $high%")
    }
    val id = text("tunnelId")
    if (id.isNotEmpty()) {
        val vpn = cfg.connection(id)?.name ?: "Missing VPN"
        add(if (text("tunnelState") == "up") "$vpn confirmed" else "$vpn off or unconfirmed")
    }
}.joinToString(" · ")

@Composable
internal fun OtherAppCondition(app: NetApplication, cfg: Doc, draft: Doc, set: (String, String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val pkg = draft.text("observedApp")
    Line("Check another app", if (pkg.isEmpty()) "No extra condition" else appDisplayName(pkg),
        Icons.Outlined.Widgets, { picking = true }, leading = if (pkg.isEmpty()) null else ({ AppIcon(pkg) }))
    if (pkg.isNotEmpty()) {
        Pick("Last observed activity", draft.text("observedPhase"), observedPhases + ("" to "Clear condition")) {
            if (it.isEmpty()) set("observedApp", "")
            set("observedPhase", it)
        }
        Caption("Uses the last resume or pause Android reported. This can lag and can’t tell whether the app is still running. If the reading is missing, Luna blocks otherwise matching traffic.")
        if (!cfg.optBoolean("importance") || !app.usage) RuleWarning("Enable App state access in Permissions and app lock.")
    }
    if (picking) AppPicker(app, { picking = false }) {
        set("observedApp", it)
        set("observedPhase", draft.text("observedPhase").ifEmpty { "foreground" })
        picking = false
    }
}

@Composable
internal fun StateConditions(cfg: Doc, profile: Doc, draft: Doc, set: (String, String) -> Unit) {
    Disclosure("Device and connection", draft.deviceConditionSummary(cfg).ifEmpty { "Battery, screen, lock, roaming, metering, VPN status" }) {
        for (state in SwitchState.entries) {
            Pick(state.title, draft.text(state.field), state.options("Any")) { set(state.field, it) }
            if (state == SwitchState.CHARGING) {
                Field("Minimum battery (%)", draft.text("batteryMin")) { set("batteryMin", it.trim()) }
                Field("Maximum battery (%)", draft.text("batteryMax")) { set("batteryMax", it.trim()) }
            }
        }
        val id = draft.text("tunnelId")
        val choices = remember(cfg) { mapOf("" to "Any") + cfg.connections.associate { it.id to it.name } }
        if (id.isNotEmpty() || choices.size > 1) {
            RoutePick(cfg, "Check VPN status", id, choices, profile = profile) {
                set("tunnelId", it)
                set("tunnelState", if (it.isEmpty()) "" else draft.text("tunnelState").ifEmpty { "up" })
            }
        }
        if (id.isNotEmpty()) {
            Pick("VPN status", draft.text("tunnelState"),
                mapOf("up" to "Confirmed", "down" to "Off or unconfirmed")) { set("tunnelState", it) }
            val vpn = cfg.connection(id)
            if (vpn == null) RuleWarning("This VPN is missing. Choose another VPN or clear this condition.")
            else {
                Caption(when {
                    vpn.isTail -> "Confirmed when Tailscale reports it’s running and the phone is online."
                    vpn.isChain -> "Confirmed when online with a handshake at every hop in the last 3 minutes. Checking status won’t start the chain."
                    profile.onDemandMinutes(id) > 0 -> "Confirmed while online with a WireGuard handshake in the last 3 minutes. Waiting for traffic counts as unconfirmed. Checking status won’t start this VPN."
                    else -> "Confirmed when the phone is online and WireGuard has had a handshake in the last 3 minutes. An idle VPN can be unconfirmed."
                })
                if (id !in profile.activeIds) {
                    if (id in cfg.activeWireHops(profile)) Caption("This VPN can connect as part of a chain.")
                    else Caption("This VPN is off in ${profile.name}.")
                }
            }
        }
        if (deviceConditionFields.any { draft.text(it).isNotEmpty() }) Caption("If a required reading is missing, Luna blocks matching traffic.")
    }
}

@Composable
internal fun StateTestFields(
    cfg: Doc, profile: Doc, packet: Doc, down: Set<String>, offline: Boolean, differentNetwork: Boolean, field: (String, Any) -> Unit
) {
    val appOverrides = packet.optJSONObject("test_appForeground") ?: Doc()
    for (pkg in remember(profile) { profile.observedApps().filterValues { it > System.currentTimeMillis() }.keys }) {
        Pick("Activity · ${appDisplayName(pkg)}", appOverrides.text(pkg),
            mapOf("" to "Current reading") + observedPhases + ("unknown" to "Unavailable")) {
            field("test_appForeground", appOverrides.change(pkg to it.ifEmpty { null }))
        }
    }
    Disclosure("Device and network state", "Use current readings or choose test values") {
        for (state in SwitchState.entries) {
            val key = "test_${state.field}"
            val unavailable = differentNetwork && (state == SwitchState.METERED || state == SwitchState.ROAMING)
            val options = if (unavailable) state.options("Unavailable")
                else state.options("Current reading") + ("unknown" to "Unavailable")
            Pick(state.title, packet.text(key).takeIf { it in options }.orEmpty(), options) { field(key, it) }
        }
        Field("Battery (%)", packet.text("test_battery"), placeholder = "Current reading") { field("test_battery", it.trim()) }
        val vpns = remember(cfg, profile) {
            val ids = profile.rows("rules").filter { it.optBoolean("enabled") }.map { it.text("tunnelId") }.toSet()
            cfg.connections.filter { it.id in ids }
        }
        val overrides = packet.optJSONObject("tunnelStates") ?: Doc()
        for (vpn in vpns) {
            if (offline || vpn.id in down || vpn.values("hops").any { it in down }) {
                Caption(if (offline) "${vpn.name} · Offline" else "${vpn.name} · Simulated failure")
                continue
            }
            Pick("VPN status · ${vpn.name}", overrides.text(vpn.id),
                mapOf("" to "Current status", "true" to "Confirmed", "false" to "Off or unconfirmed")) {
                field("tunnelStates", overrides.change(vpn.id to it.toBooleanStrictOrNull()))
            }
        }
    }
}

internal fun Doc.invalidTestBattery() = text("test_battery").let { it.isNotEmpty() && it.percent() == null }

// Never borrow the current network’s cost or roaming status when modelling
// a different Wi-Fi network or transport.
internal fun Doc.withTestState(device: Doc, env: Doc, simulatedNetwork: Boolean = false): Doc {
    val custom = simulatedNetwork || text("network") != env.text("network") || text("ssid") != env.text("ssid")
    val out = change("battery" to if (text("test_battery").isBlank()) device.opt("battery") else text("test_battery").percent())
    out.put("trusted", if (custom) null else env.optJSONObject("trusted"))
    for (state in SwitchState.entries) {
        val key = state.field
        val network = state == SwitchState.METERED || state == SwitchState.ROAMING
        val value = when (text("test_$key")) {
            "yes" -> true
            "no" -> false
            "unknown" -> null
            else -> if (!network) device.opt(key) else if (!custom) env.opt(key) else null
        }
        out.put(key, value)
        out.remove("test_$key")
    }
    out.remove("test_battery")
    val observed = device.optJSONObject("appForeground")?.change() ?: Doc()
    val overrides = out.remove("test_appForeground") as? Doc
    if (overrides != null) for (pkg in overrides.keys()) {
        val phase = overrides.text(pkg)
        observed.put(pkg, if (phase in observedPhases) phase == "foreground" else null)
    }
    out.put("appForeground", observed.takeIf { it.length() > 0 })
    return out
}

internal fun Doc.stateDetails(cfg: Doc? = null): List<Pair<String, String>> = buildList {
    for (state in SwitchState.entries) {
        val reading = opt(state.field) as? Boolean ?: continue
        add(state.title to state.label(reading))
    }
    (opt("battery") as? Number)?.let { add("Battery" to "$it%") }
    val observed = optJSONObject("appForeground")
    if (observed != null) for (pkg in observed.keys()) {
        add("Observed app" to joinFields(pkg, if (observed.optBoolean(pkg)) "Foreground" else "Background"))
    }
    val readings = optJSONObject("trusted")
    if (cfg != null && readings != null) {
        for (network in cfg.rows(TRUSTED)) {
            val verdict = when (readings.text(network.id)) {
                "match" -> "On this network"
                "away" -> "Outside this network"
                else -> "Unavailable"
            }
            add(network.name to verdict)
        }
    }
    val tunnels = optJSONObject("tunnelStates") ?: return@buildList
    val names = optJSONObject("tunnelNames")
    tunnels.keys().forEach { id ->
        val vpn = names?.text(id) ?: cfg?.connection(id)?.name ?: id
        add(vpn to if (tunnels.optBoolean(id)) "Confirmed" else "Off or unconfirmed")
    }
}

internal fun String.stateIssueDescription() = when (this) {
    "App activity unavailable" -> "Luna couldn’t confirm the selected app’s activity. Check App state access and open the app once."
    "App traffic unavailable" -> "Luna couldn’t check traffic for this app."
    "Data budget unavailable" -> "Luna couldn’t check this data budget."
    "Wi-Fi name unavailable" -> "Luna couldn’t read the Wi-Fi name. Check Wi-Fi name access in Settings."
    "Trusted network unavailable" -> "Luna couldn’t confirm whether this was a trusted network."
    "Network type unavailable" -> "Luna couldn’t tell which network was in use."
    "Metering status unavailable" -> "Luna couldn’t tell if the network was metered."
    "Roaming status unavailable" -> "Luna couldn’t tell if the phone was roaming."
    "Screen status unavailable" -> "Luna couldn’t tell if the screen was on."
    "Device lock status unavailable" -> "Luna couldn’t tell if the device was locked."
    "Battery level unavailable" -> "Luna couldn’t read the battery level."
    "Charging status unavailable" -> "Luna couldn’t tell if the battery was charging."
    "VPN status unavailable" -> "Luna couldn’t check the VPN status."
    else -> null
}
