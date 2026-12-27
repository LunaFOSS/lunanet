package com.lunanet.app

import java.time.LocalTime
import java.util.UUID
import org.json.JSONArray

internal const val AUTOMATIONS = "automations"
internal val automationActions = linkedMapOf(
    "profile" to "Switch profile", "connect" to "Turn on a VPN or Tailscale", "default" to "Use VPN as default",
    "disconnect" to "Turn off a VPN or Tailscale", "enable" to "Enable a rule", "disable" to "Disable a rule",
    "mute" to "Mute Activity notifications",
)
internal val triggerNetworks = linkedMapOf("" to "Any connection", "wifi" to "Wi-Fi", "mobile" to "Mobile data",
    "ethernet" to "Ethernet", "unknownWifi" to "Unrecognized Wi-Fi")
internal val triggerStates = linkedMapOf(
    "screenOn" to listOf("Screen", "On", "Off"), "locked" to listOf("Device", "Locked", "Unlocked"),
    "charging" to listOf("Power", "Charging or full", "On battery"), "metered" to listOf("Network cost", "Metered", "Unmetered"),
    "roaming" to listOf("Roaming", "Roaming", "Not roaming"),
)
internal val Doc.operation get() = text("action")
internal val Doc.targetId get() = text("target")
internal val Doc.scopeId get() = text("profileId")
internal val Doc.ruleAction get() = operation in listOf("enable", "disable")
internal fun Doc.triggerSet() = hasConditions() || triggerStates.keys.any { text(it).isNotBlank() }

internal fun Doc.automationAction(item: Doc): String {
    val label = when (item.operation) {
        "profile" -> profiles.find { it.id == item.targetId }?.name
        "enable", "disable" -> profiles.find { it.id == item.scopeId }?.rows("rules")
            ?.find { it.id == item.targetId }?.name
        "mute" -> null
        else -> connection(item.targetId)?.name
    }
    return joinFields(automationActions[item.operation].orEmpty(), label ?: if (item.operation == "mute") "" else "Unavailable")
}

internal fun Doc.automationProblem(item: Doc): String? {
    if (item.name.isBlank() || item.name.length > 80) return "Enter a name up to 80 characters."
    if (!item.triggerSet()) return "Choose at least one condition."
    if (item.text("trigger") !in triggerNetworks || !item.text("hours").validHours()) return "Check the network and time."
    if (triggerStates.keys.any { item.text(it) !in listOf("", "yes", "no") }) return "Check the device conditions."
    if (item.text("trustedNetwork").isNotEmpty() && rows(TRUSTED).none { it.id == item.text("trustedNetwork") })
        return "Choose an available trusted network."
    if (item.optBoolean("exceptTrustedNetwork") && item.text("trustedNetwork").isEmpty()) return "Choose a trusted network."
    if (item.text("wifi").isNotEmpty() && (item.text("wifi").isBlank() || item.text("wifi").toByteArray().size > 32 ||
            item.text("wifi") == UNKNOWN_WIFI_NAME)) return "Check the Wi-Fi name."
    if ((item.text("wifi").isNotEmpty() || item.text("trustedNetwork").isNotEmpty() && !item.optBoolean("exceptTrustedNetwork")) &&
        item.text("trigger") !in listOf("", "wifi")) return "Choose Wi-Fi for this condition."
    if (item.optInt("hold") > 0 && item.text("foreground").isEmpty()) return "Choose an app for the closing delay."
    if (!listOf("delay", "hold", "duration").all { item.optInt(it, 0) in 0..86400 }) return "Use a delay or duration up to 24 hours."
    if (item.scopeId.isNotEmpty() && profiles.none { it.id == item.scopeId }) return "The selected profile was removed."
    return when (item.operation) {
        "profile" -> if (item.scopeId.isNotEmpty() || profiles.none { it.id == item.targetId }) "Choose a profile." else null
        "enable", "disable" -> if (profiles.find { it.id == item.scopeId }?.rows("rules")?.any { it.id == item.targetId } == true)
            null else "Choose an available rule."
        "default" -> if (connection(item.targetId)?.canCarryInternet() == true && connection(item.targetId)?.isVpn == true)
            null else "Choose a VPN that carries internet traffic."
        "connect", "disconnect" -> if (connection(item.targetId) == null) "Choose an available connection." else null
        "mute" -> null
        else -> "Choose an action."
    }
}

internal fun Doc.checkAutomations() {
    require(!has(AUTOMATIONS) || optJSONArray(AUTOMATIONS) != null)
    val items = rows(AUTOMATIONS)
    require(items.size <= 128 && items.distinctBy { it.id }.size == items.size)
    val textKeys = setOf("id", "name", "action", "target", "profileId", "trigger", "wifi", "trustedNetwork",
        "hours", "foreground") + triggerStates.keys
    for (item in items) {
        require(UUID.fromString(item.id).toString() == item.id && item.opt("enabled") is Boolean)
        require(item.name.isNotBlank() && item.name.length <= 80 && item.name == item.name.trim())
        for (key in item.keys()) when (key) {
            in textKeys -> require(item.opt(key) is String)
            "exceptTrustedNetwork", "enabled" -> require(item.opt(key) is Boolean)
            "delay", "hold", "duration" -> require(item.opt(key) is Int && item.optInt(key) in 0..86400)
            else -> throw InvalidSettings("Unknown automation setting.")
        }
        require(!item.optBoolean("exceptTrustedNetwork") || item.text("trustedNetwork").isNotEmpty())
        require(item.operation in automationActions && item.triggerSet() && item.text("hours").validHours())
        require(item.text("trigger") in triggerNetworks && triggerStates.keys.all { item.text(it) in listOf("", "yes", "no") })
        // Deleted targets remain visible as unavailable. Never rebind by display name.
        if (item.operation != "mute") require(item.targetId.isNotBlank())
        if (item.ruleAction) require(item.scopeId.isNotBlank())
    }
}

internal fun Doc.triggerSummary(cfg: Doc, appName: String = text("foreground")) = buildList {
    if (text("trigger").isNotEmpty()) add(triggerNetworks[text("trigger")].orEmpty())
    if (text("wifi").isNotBlank()) add(text("wifi"))
    if (text("trustedNetwork").isNotEmpty()) add(trustedCondition(cfg))
    if (text("hours").isNotEmpty()) add(text("hours"))
    if (appName.isNotEmpty()) add(appName)
    for ((key, labels) in triggerStates) when (text(key)) {
        "yes" -> add(labels[1])
        "no" -> add(labels[2])
    }
}.joinToString(" · ")

internal fun Doc.networkMismatch(env: Doc): String? {
    val network = env.text("network")
    when (val expected = text("trigger")) {
        "" -> Unit
        "unknownWifi" -> {
            if (network != "wifi") return "Not on Wi-Fi"
            val matches = env.optJSONObject("trusted")
            if (matches?.keys()?.asSequence()?.any { matches.text(it) == "match" } == true) return "On a trusted network"
        }
        else -> if (network != expected) return "Waiting for ${triggerNetworks[expected]}"
    }
    if (text("wifi").isNotEmpty()) {
        if (network != "wifi") return "Not on Wi-Fi"
        if (env.text("ssid").isEmpty()) return "Wi-Fi name unavailable"
        if (text("wifi") != env.text("ssid")) return "Different Wi-Fi name"
    }
    val trusted = text("trustedNetwork")
    if (trusted.isNotEmpty()) when (env.optJSONObject("trusted")?.text(trusted)) {
        "match" -> if (optBoolean("exceptTrustedNetwork")) return "Still on the selected network"
        "away" -> if (!optBoolean("exceptTrustedNetwork")) return "Outside the selected network"
        else -> return "Can’t verify the selected network"
    }
    return null
}

internal fun Doc.triggerMismatch(env: Doc, now: LocalTime): String? {
    networkMismatch(env)?.let { return it }
    if (text("hours").isNotEmpty() && !inWindow(now, text("hours"))) return "Outside scheduled hours"
    for ((key, labels) in triggerStates) {
        if (text(key).isEmpty()) continue
        val value = env.opt(key) as? Boolean ?: return "${labels.first()} unavailable"
        if (value != (text(key) == "yes")) return "${labels.first()} · ${labels[if (value) 1 else 2]}"
    }
    return null
}

internal fun Doc.applyActions(items: List<Doc>): Doc {
    if (items.isEmpty()) return this
    val enabled = activeIds.toMutableSet()
    val toggles = mutableMapOf<String, Boolean>()
    var profile = this
    for (item in items) when (item.operation) {
        "default" -> {
            enabled.add(item.targetId)
            profile = profile.withDefault(item.targetId)
        }
        "connect" -> {
            enabled.add(item.targetId)
            // Keep it connected only while this action applies. The saved profile keeps its timer.
            profile = profile.withIdleMinutes(item.targetId, 0)
        }
        "disconnect" -> enabled.remove(item.targetId)
        "enable", "disable" -> toggles[item.targetId] = item.operation == "enable"
    }
    if (enabled != activeIds.toSet()) profile = profile.change("enabled" to JSONArray(enabled.toList()))
    if (toggles.isNotEmpty()) {
        val rules = rows("rules")
        val updated = rules.map { rule ->
            val value = toggles[rule.id]
            if (value == null || value == rule.optBoolean("enabled")) rule else rule.change("enabled" to value)
        }
        if (updated != rules) profile = profile.change("rules" to JSONArray(updated))
    }
    return profile
}

internal fun Doc.remapAutomations(ids: Map<String, String>): Doc {
    if (!has(AUTOMATIONS)) return this
    return change(AUTOMATIONS to JSONArray(rows(AUTOMATIONS).map { item ->
        val target = ids[item.targetId]
        if (target != null && item.operation in setOf("connect", "disconnect", "default"))
            item.change("target" to target) else item
    }))
}
