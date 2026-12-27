package com.lunanet.app

import org.json.JSONArray

private fun Doc.trustedPhrase(name: String) =
    if (optBoolean("exceptTrustedNetwork")) "Outside network “$name”" else "On network “$name”"

internal fun Doc.trustedCondition(cfg: Doc?): String {
    val network = text("trustedNetwork")
    return if (network.isEmpty()) "" else trustedPhrase(cfg?.trustedName(network) ?: "Trusted network")
}

internal fun Doc.withTrustedCondition(id: String, outside: Boolean = optBoolean("exceptTrustedNetwork")) =
    change("trustedNetwork" to id.ifEmpty { null }, "exceptTrustedNetwork" to true.takeIf { id.isNotEmpty() && outside })

// A generated title may include a different group or device with the same name.
internal fun Doc.refreshTrustedRuleNames(before: Doc, updated: Doc, onlyProfile: String = "", onlyRule: String = ""): Doc {
    if (before.name == updated.name) return this
    var result = this
    for (profile in profiles) {
        if (onlyProfile.isNotEmpty() && profile.id != onlyProfile) continue
        val rules = profile.rows("rules")
        val updatedRules = rules.map { rule ->
            if (onlyRule.isNotEmpty() && rule.id != onlyRule) return@map rule
            if (rule.text("trustedNetwork") != before.id || !rule.optBoolean("generatedName")) return@map rule
            val token = rule.trustedPhrase(before.name)
            if (token !in rule.name) rule
            else rule.change("name" to rule.name.replaceFirst(token, rule.trustedPhrase(updated.name)))
        }
        if (updatedRules != rules) result = result.withProfile(profile.change("rules" to JSONArray(updatedRules)))
    }
    return result
}
