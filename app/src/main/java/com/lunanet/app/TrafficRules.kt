package com.lunanet.app

import java.util.UUID

// These filters match the route carrying the traffic, including a backup.
// They never enable a VPN or select the route for a connection.
internal fun Doc.trafficRoutes() = buildMap {
    put("", "All routes")
    put("direct", "Direct, including local traffic")
    for (folder in vpnGroupNames()) put("group:$folder", "Folder · $folder")
    for (c in connections) {
        put(c.id, c.name)
        if (c.isVpn) c.text("provider").takeIf { it.isNotBlank() }?.let { put("provider:$it", "Provider · $it") }
    }
}

internal fun String.trafficUuid() = length == 36 && runCatching { UUID.fromString(this).toString() == this }.getOrDefault(false)

internal fun String.trafficRouteProblem(): String? = when {
    isServerPool && substringAfter(':').isBlank() -> "Choose a VPN folder or provider."
    isNotEmpty() && this != "direct" && !isServerPool && !trafficUuid() -> "Choose a connection."
    else -> null
}

internal fun Doc.checkTrafficRules() {
    val folders by lazy { values("vpnFolders").toSet() }
    fun checkFolder(route: String) {
        if (route.startsWith("group:")) require(route.removePrefix("group:") in folders)
    }
    for (profile in profiles) {
        require(!profile.has(BUDGETS) || profile.optJSONArray(BUDGETS) != null)
        val budgets = profile.rows(BUDGETS)
        val ids = hashSetOf<String>()
        if (budgets.isNotEmpty()) {
            val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
            val groups = profile.rows("appGroups").mapTo(hashSetOf()) { it.id }
            for (budget in budgets) {
                require(budget.budgetFieldsProblem(groups) == null && ids.add(budget.id) && names.add(budget.name))
                checkFolder(budget.text("route"))
            }
        }
        for (rule in profile.rows("rules")) {
            require(rule.keys().asSequence().none { it != "budgetId" && it.equals("budgetId", true) })
            if (rule.has("budgetId")) require(rule.opt("budgetId") is String && rule.text("budgetId").let { it.isEmpty() || it in ids })
            require(rule.trafficConditionProblem() == null)
            require(rule.bandwidthProblem() == null)
            checkFolder(rule.text("bandwidthRoute"))
        }
    }
}
