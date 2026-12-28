package com.lunanet.app

import org.json.JSONArray

internal const val POOL_SELECTIONS = "poolSelections"

internal val balancingStrategies = linkedMapOf(
    "leastBusy" to "Least busy", "lowestTraffic" to "Lowest traffic",
    "roundRobin" to "Round robin", "weighted" to "Weighted", "random" to "Random",
)

internal val serverStrategies = linkedMapOf(
    "balanced" to "Balanced", "latency" to "Fast connections",
    "speed" to "High transfer speeds", "reliability" to "Reliable connections",
) + balancingStrategies

internal val serverScopes = linkedMapOf(
    "" to "Per connection", "app" to "Per app",
    "destination" to "Per destination", "appDestination" to "Per app and destination",
)

internal val serverRotations = linkedMapOf("interval" to "At intervals", "session" to "Between sessions")

internal data class ServerSelection(
    val strategy: String = "balanced",
    val stick: String = "",
    val minutes: Int = 30,
    val rotation: String = "",
    val weights: Map<String, Int> = emptyMap(),
    val includeWaiting: Boolean = false,
) {
    val summary: String get() {
        val duration = timeoutLabel(minutes * 60)
        val reuse = when (rotation) {
            "interval" -> "Rotate per app every $duration"
            "session" -> "Rotate per app after $duration idle"
            else -> joinFields(serverScopes.getValue(stick), if (stick.isEmpty()) "" else duration)
        }
        return joinFields(serverStrategies.getValue(strategy), reuse, if (includeWaiting) "Include waiting VPNs" else "")
    }

    internal fun encode() = doc(
        "strategy" to strategy, "stick" to stick, "minutes" to minutes,
        "rotation" to rotation.ifEmpty { null }, "weights" to weights.takeIf { it.isNotEmpty() }?.let { Doc(it) },
        "includeWaiting" to true.takeIf { includeWaiting },
    )

    fun applyTo(profile: Doc): Doc = profile.change("serverSelection" to if (this == ServerSelection()) null else encode())
}

private fun Doc.selection(): ServerSelection {
    val weights = optJSONObject("weights")
    return ServerSelection(
        text("strategy", "balanced"), text("stick"), optInt("minutes", 30), text("rotation"),
        weights?.keys()?.asSequence()?.associateWith { weights.getInt(it) }.orEmpty(), optBoolean("includeWaiting"),
    )
}

internal val Doc.selectionOverride get() = optJSONObject("serverSelection")?.selection()
internal val Doc.serverSelection get() = selectionOverride ?: ServerSelection()

// Preserve a default target even when it currently uses a fixed server.
// A device's default instead follows that device's own access paths.
internal fun Doc.selectionTargets(device: Boolean = false): Set<String> = buildSet {
    val route = text("route")
    if (route == "block") return@buildSet
    if (!device && route.isNotEmpty()) {
        if (route == "default" || route.isServerPool) add(route)
        val backup = text("fallback")
        if (route != "default" && (backup == "default" || backup.isServerPool)) add(backup)
    }
    val dns = text("dns")
    if (dns.isServerPool) add(dns)
}

internal fun Doc.rulePools(profile: Doc, device: Boolean = false): Set<String> = buildSet {
    for (target in selectionTargets(device)) {
        if (target != "default") add(target)
        else {
            if (profile.internet.isServerPool) add(profile.internet)
            // A backup following the default stops after its first route.
            val fallback = profile.text("fallback")
            if (text("route") == "default" && fallback.isServerPool) add(fallback)
        }
    }
}

private fun Set<String>.allowsWeight(server: Doc?) = server != null && server.isVpn &&
    ("default" in this || any(server::matchesConnection))

// Weights on a default route can be dormant until a later profile change.
// A fixed group reference should never pull unrelated VPNs into an export.
internal fun Doc.pruneRuleWeights(servers: Map<String, Doc>): Doc {
    val preferences = selectionOverride ?: return this
    if (preferences.weights.isEmpty()) return this
    val targets = selectionTargets()
    val kept = preferences.weights.filterKeys { targets.allowsWeight(servers[it]) }
    return if (kept.size == preferences.weights.size) this
    else change("serverSelection" to preferences.copy(weights = kept).encode())
}

internal val Doc.poolSelections: Map<String, ServerSelection> get() {
    val pools = optJSONObject(POOL_SELECTIONS) ?: return emptyMap()
    return pools.keys().asSequence().associateWith { pools.getJSONObject(it).selection() }
}

internal fun Doc.selectionFor(pool: String) = optJSONObject(POOL_SELECTIONS)?.optJSONObject(pool)?.selection() ?: serverSelection

// A folder can deliberately use the default strategy even when its profile uses another.
internal fun Doc.withPoolSelection(pool: String, selection: ServerSelection?): Doc {
    val pools = optJSONObject(POOL_SELECTIONS) ?: Doc()
    if (selection == null && !pools.has(pool)) return this
    val next = pools.change(pool to selection?.encode())
    return change(POOL_SELECTIONS to next.takeIf { it.length() > 0 })
}

internal fun Doc.checkServerSelections() {
    val vpns by lazy { connections.filter { it.isVpn }.associateBy { it.id } }
    val folders by lazy { values("vpnFolders").toSet() }
    fun check(settings: Doc, pools: Set<String>? = null) {
        val strategy = settings.text("strategy")
        for (key in settings.keys()) {
            val value = settings.get(key)
            require(when (key) {
                "strategy" -> value is String && value in serverStrategies
                "stick" -> value is String && value in serverScopes
                "minutes" -> value is Int && value in 1..MAX_VPN_TIMER_MINUTES
                "rotation" -> value == "" || value is String && value in serverRotations && settings.text("stick") == "app"
                "includeWaiting" -> value is Boolean && (!value || strategy in balancingStrategies)
                "weights" -> strategy == "weighted" && value is Doc && value.keys().asSequence().all { id ->
                    val weight = value.get(id)
                    val server = vpns[id]
                    weight is Int && weight in 1..100 && server != null && (pools == null || pools.allowsWeight(server))
                }
                else -> false
            })
        }
    }
    for (p in profiles) {
        if (p.has("serverSelection")) check(requireNotNull(p.optJSONObject("serverSelection")))
        for (rule in p.rows("rules")) {
            if (rule.has("serverSelection")) {
                require(rule.id.isNotBlank())
                check(requireNotNull(rule.optJSONObject("serverSelection")), rule.selectionTargets())
            }
        }
        if (!p.has(POOL_SELECTIONS)) continue
        val pools = requireNotNull(p.optJSONObject(POOL_SELECTIONS))
        for (pool in pools.keys()) {
            val name = pool.substringAfter(':')
            require(pool.isServerPool && name.isNotBlank() && (!pool.startsWith("group:") || name in folders))
            check(requireNotNull(pools.optJSONObject(pool)), setOf(pool))
        }
    }
}

internal fun Doc.remapSelections(ids: Map<String, String>, folders: Map<String, String>): Doc {
    fun ServerSelection.remap() = copy(weights = weights.mapKeys { (id, _) -> ids[id] ?: id })
    var next = if (has("serverSelection")) change("serverSelection" to serverSelection.remap().encode()) else this
    if (has(POOL_SELECTIONS)) {
        val pools = Doc()
        for ((key, selection) in poolSelections) {
            val rename = if (key.startsWith("group:")) folders[key.removePrefix("group:")] else null
            pools.put(if (rename == null) key else "group:$rename", selection.remap().encode())
        }
        next = next.change(POOL_SELECTIONS to pools)
    }
    return next
}

// Weights follow a VPN across copies and a folder rename. Leaving a pool
// removes only its own weight, even if another pool includes the same VPN.
internal fun Doc.pruneServerWeights(): Doc {
    val servers by lazy { connections.associateBy { it.id } }
    var changed = false
    val updated = profiles.map { p ->
        var next = p
        val main = p.serverSelection
        val weights = main.weights.filterKeys { it in servers }
        if (weights.size != main.weights.size) next = main.copy(weights = weights).applyTo(p)
        val rules = p.rows("rules")
        if (rules.any { it.has("serverSelection") }) {
            val cleaned = rules.map { it.pruneRuleWeights(servers) }
            if (cleaned.indices.any { cleaned[it] !== rules[it] }) next = next.change("rules" to JSONArray(cleaned))
        }
        for ((pool, selection) in p.poolSelections) {
            val kept = selection.weights.filterKeys { servers[it]?.matchesConnection(pool) == true }
            if (kept.size != selection.weights.size) next = next.withPoolSelection(pool, selection.copy(weights = kept))
        }
        if (next !== p) changed = true
        next
    }
    return if (changed) change("profiles" to JSONArray(updated)) else this
}
