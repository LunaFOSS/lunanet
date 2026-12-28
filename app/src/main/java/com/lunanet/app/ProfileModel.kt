package com.lunanet.app

import java.time.LocalTime

internal fun Doc.hasConditions() = listOf("trigger", "wifi", "trustedNetwork", "hours", "foreground").any { text(it).isNotBlank() }

internal fun Doc.profile(env: Doc, now: LocalTime = LocalTime.now()): Doc {
    if (optBoolean("automatic") && manualProfile == null && has(AUTOMATIONS))
        return AutomationSession().evaluate(this, env, 0L, now).base
    return scheduledProfile(env, now)
}

// Prefer the installed decision when a timed automation is running.
internal fun Doc.currentProfile(env: Doc, applied: Doc?): Doc =
    if (manualProfile == null && optBoolean("automatic") && has(AUTOMATIONS) &&
        applied != null && applied in profiles) applied else profile(env)

internal fun Doc.startProfile(env: Doc) = AutomationSession().evaluate(this, env, 0L).effective

internal fun Doc.scheduledProfile(env: Doc, now: LocalTime): Doc {
    manualProfile?.let { return it }
    if (optBoolean("automatic")) profiles.firstOrNull { p ->
        p.hasConditions() && p.triggerMismatch(env, now) == null &&
            (p.text("foreground").isEmpty() || p.text("foreground") in env.values("foreground"))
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

internal fun Doc.copyProfile(name: String) = withLocalBudgetResets().change("name" to name.trim(), "id" to newId(),
    "hours" to "", "wifi" to "", "trigger" to "", "foreground" to "", "trustedNetwork" to null, "exceptTrustedNetwork" to null, "learning" to null)

internal fun Doc.createAndSwitch(name: String, source: String?): Doc {
    if (name.isBlank() || profileNameTaken(name)) throw InvalidSettings("Choose a different profile name.")
    val base = if (source == null) initial().profiles.single()
        else profiles.firstOrNull { it.id == source } ?: throw InvalidSettings("The original profile is no longer available.")
    val next = base.copyProfile(name)
    return withProfile(next).switchProfile(next.id)
}

private val profileFields = listOf("name", "trigger", "wifi", "trustedNetwork", "exceptTrustedNetwork", "foreground", "hours")

internal fun Doc.withProfileDetails(draft: Doc) = change(*profileFields.map { it to draft.opt(it) }.toTypedArray())

// Nested editors can refresh rule labels or save grants while this form is open.
internal fun Doc.saveProfileDetails(original: Doc?, submitted: Doc): Doc {
    if (profileNameTaken(submitted.name, submitted.id)) throw InvalidSettings("Choose a different profile name.")
    val latest = profiles.find { it.id == submitted.id }
    if ((original == null) != (latest == null) || profileFields.any { original?.opt(it) != latest?.opt(it) })
        throw InvalidSettings("This profile changed. Open it again.")
    return withProfile(latest?.withProfileDetails(submitted) ?: submitted)
}
