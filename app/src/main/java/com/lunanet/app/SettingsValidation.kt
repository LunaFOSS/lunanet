package com.lunanet.app

import java.util.UUID

// Partial exports can omit the selected profile. Only an installable
// configuration needs to resolve a current profile and compile every policy.
internal fun Doc.checkForSave(previous: Doc) {
    check(opt("version") == SETTINGS_VERSION)
    checkPolicies(previous)
    profile(Doc())
    for (p in profiles) Native.validateProfile(p.withProtections(this))
}

private fun Doc.checkPolicies(previous: Doc? = null) {
    checkTrustedNetworks()
    checkAutomations()
    checkOnDemand()
    checkWireChains(previous)
    checkServerSelections()
    checkTrafficRules()
    for (p in profiles) {
        p.checkDnsProtection()
        require(p.text("hours").validHours())
    }
}

// Go accepts case variants of JSON field names. Reject alternate spellings
// of known fields so a restore cannot display one route and install another.
private fun canonicalNames(fields: Collection<String>) =
    fields.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) { it }

private val globalFields = canonicalNames(globalPolicyFields)
private val connectionFields = canonicalNames(listOf("id", "kind", "name", "config", "host", "exit", "hops", "provider", "group"))
private val profileFields = canonicalNames(listOf(
    "id", "name", "enabled", "rules", "lists", "route", "fallback", "tailRoutes", "noDirect", "requireOwner",
    "interactive", "serverSelection", POOL_SELECTIONS, ON_DEMAND, BUDGETS, DNS_EXCEPTIONS, ISOLATE_DNS,
) + dnsAnswerChecks.keys + SharedGroup.entries.map { it.collection })
private val ruleFields = canonicalNames(listOf(
    "serverSelection",
    "id", "name", "enabled", "route", "fallback", "bypass", "expires", "stop", "answer", "dnsNoFallback",
    "exceptDomains", "matchAnyTarget", "exceptTrustedNetwork", "exceptNetworkGroup",
) + ruleTargetFields + ruleConditionFields + bandwidthFields)

private fun Doc.checkFieldNames(fields: Map<String, String>) {
    for (key in keys()) {
        val canonical = fields[key] ?: continue
        require(canonical == key)
    }
}

// Ambiguous identities or missing folders can hide an active rule or send it
// to the wrong client. Check them before allocating replacement tailnet IDs.
internal fun Doc.checkStructure() {
    val ids = mutableSetOf<String>()
    fun checkId(id: String) = require(UUID.fromString(id).toString() == id && ids.add(id))
    activityViews().forEach { checkId(it.id) }
    rows(TRUSTED).forEach { checkId(it.id) }
    rows(AUTOMATIONS).forEach { checkId(it.id) }
    for (field in globalPolicyFields) if (has(field)) require(optJSONArray(field) != null)
    rows("devices").forEach { device ->
        checkId(device.id)
        device.checkDeviceFields()
    }
    rows("protections").forEach {
        checkId(it.id)
        require(it.opt("enabled") is Boolean && it.name.isNotBlank() && it.name == it.name.trim())
    }
    val folders = checkedFolders("vpnFolders")
    for (c in connections) {
        checkId(c.id)
        c.checkFieldNames(connectionFields)
        require(c.isVpn || c.isTail)
        require(c.vpnGroup.isEmpty() || c.vpnGroup in folders)
    }
    require(profiles.isEmpty() || profiles.any { it.id == text("selected") })
    for (profile in profiles) {
        profile.checkFieldNames(profileFields)
        require(profile.keys().asSequence().none { it in globalFields })
        checkId(profile.id)
        profile.checkSharedGroups()
        profile.checkResolverSettings()
        profile.optJSONObject("customPlan")?.checkResolverSettings()
        val groups = profile.checkedFolders("ruleFolders")
        val rules = profile.rows("rules")
        for (rule in rules) {
            rule.checkFieldNames(ruleFields)
            rule.checkResolverSettings(rule = true)
        }
        require(rules.all { it.ruleGroup.isEmpty() || it.ruleGroup in groups })
        require(rules.distinctBy { it.id }.size == rules.size)
    }
    checkPolicies()
}

private fun Doc.checkResolverSettings(rule: Boolean = false) {
    for (key in keys()) {
        val field = dnsSettingsFields.find { key.equals(it, ignoreCase = true) } ?: continue
        require(field == key && opt(key) is String)
        if (rule) require(key != "backupResolver" && key != "dnsFallback")
    }
    require(text("resolver").resolverProblem() == null)
    if (!rule) require(dnsBackupProblem() == null)
}

private fun Doc.checkedFolders(field: String): Set<String> {
    val names = values(field)
    val unique = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
    for (name in names) {
        require(name == name.trim() && name.isNotEmpty() && !name.equals("Ungrouped", true))
        require(unique.add(name))
    }
    return names.toSet()
}
