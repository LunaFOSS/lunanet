package com.lunanet.app

// A profile is applied together with the connection library and global tables.
// Publish one snapshot so an observer cannot mix two different configurations.
internal class AppliedPolicy(cfg: Doc, val profile: Doc) {
    private val connections = cfg.optJSONArray("connections")
    private val routing = profile.withProtections(cfg)

    fun matchesSettings(cfg: Doc) = connections === cfg.optJSONArray("connections") && routing.hasGlobals(cfg)

    fun matches(cfg: Doc, selected: Doc) = profile === selected && matchesSettings(cfg)
}

internal val globalPolicyFields = listOf(TRUSTED, "protections", "devices", "retiredVirtual")

private fun Doc.hasGlobals(cfg: Doc) = globalPolicyFields.all { opt(it) === cfg.optJSONArray(it) }

// Attach global policy only at the engine boundary. A profile change or
// snapshot restore must never discard a protected or retired address.
internal fun Doc.withProtections(cfg: Doc): Doc =
    if (hasGlobals(cfg)) this else change(*globalPolicyFields.map { it to cfg.optJSONArray(it) }.toTypedArray())

// Local tools check the direct-traffic switch and global protections. Leave
// large rule lists and unrelated device settings out of these requests.
internal fun Doc.localToolSettings(cfg: Doc) = doc("profile" to doc(
    "noDirect" to optBoolean("noDirect"), "protections" to cfg.optJSONArray("protections"),
))

internal fun Doc.payload(profile: Doc, env: Doc) =
    doc("profile" to profile.withProtections(this), "connections" to get("connections"), "env" to env)

// Observation windows only select local history. A shallow profile edit preserves
// the exact nested objects used by the router, including rules and permissions.
internal fun Doc.sameNetworkPolicy(other: Doc?): Boolean {
    if (this === other) return true
    if (other == null) return false
    val fields = keys().asSequence().filter { it != "learning" }.toSet()
    return fields.size == other.length() - (if (other.has("learning")) 1 else 0) &&
        fields.all { other.has(it) && opt(it) == other.opt(it) }
}
