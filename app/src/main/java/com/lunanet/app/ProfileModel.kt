package com.lunanet.app

import java.time.LocalTime

internal fun Doc.hasConditions() = listOf("trigger", "wifi", "hours", "foreground").any { text(it).isNotBlank() }

internal fun Doc.profile(env: Doc, now: LocalTime = LocalTime.now()): Doc {
    manualProfile?.let { return it }
    if (optBoolean("automatic")) profiles.firstOrNull { p ->
        val trigger = p.text("trigger")
        val ssid = p.text("wifi")
        val hours = p.text("hours")
        val foreground = p.text("foreground")
        p.hasConditions() &&
            (foreground.isEmpty() || foreground in env.values("foreground")) &&
            (trigger.isEmpty() || trigger == env.text("network")) &&
            (ssid.isEmpty() || ssid == env.text("ssid")) &&
            (hours.isEmpty() || inWindow(now, hours))
    }?.let { return it }
    return profiles.first { it.id == text("selected") }
}

internal fun inWindow(now: LocalTime, hours: String): Boolean {
    val from = LocalTime.parse(hours.substringBefore("-"))
    val to = LocalTime.parse(hours.substringAfter("-"))
    return if (from < to) now >= from && now < to else now >= from || now < to
}

// A manual choice pauses automatic matching without overwriting its fallback.
internal val Doc.manualProfile: Doc? get() {
    if (!optBoolean("automatic") || !has("manualProfile")) return null
    return profiles.firstOrNull { it.id == text("manualProfile") }
}

internal fun Doc.switchProfile(id: String): Doc {
    if (profiles.none { it.id == id }) throw InvalidSettings("That profile is no longer available.")
    return if (optBoolean("automatic")) change("manualProfile" to id)
    else change("selected" to id, "manualProfile" to null)
}

internal fun Doc.profileNameTaken(name: String, except: String = "") =
    profiles.any { it.id != except && it.name.trim().equals(name.trim(), ignoreCase = true) }

internal fun Doc.copyProfile(name: String) = change("name" to name.trim(), "id" to newId(),
    "hours" to "", "wifi" to "", "trigger" to "", "foreground" to "", "learning" to null)

internal fun Doc.createAndSwitch(name: String, source: String?): Doc {
    if (name.isBlank() || profileNameTaken(name)) throw InvalidSettings("Choose a different profile name.")
    val base = if (source == null) initial().profiles.single()
        else profiles.firstOrNull { it.id == source } ?: throw InvalidSettings("The original profile is no longer available.")
    val next = base.copyProfile(name)
    return withProfile(next).switchProfile(next.id)
}
