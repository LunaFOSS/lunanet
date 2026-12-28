package com.lunanet.app

import org.json.JSONArray

// Discovery and remapping must cover the same fields. A partial backup or
// snapshot may include only a subset of the original connection library.
private val targetFields = listOf("route", "fallback", "dns", "dnsFallback", "via", "lastVpn", "tunnelId", "bandwidthRoute")

internal fun Doc.linkedIds(includeTrafficFilters: Boolean = true): Set<String> = buildSet {
    fun targets(item: Doc) {
        addAll(item.activeIds)
        item.selectionOverride?.let { addAll(it.weights.keys) }
        addAll(item.values("lastTails"))
        for (key in targetFields) {
            if (key == "bandwidthRoute" && !includeTrafficFilters) continue
            if (item.has(key)) add(item.text(key))
        }
    }
    targets(this@linkedIds)
    addAll(onDemandIds())
    for (selection in poolSelections.values) addAll(selection.weights.keys)
    optJSONObject("customPlan")?.let(::targets)
    rows("rules").forEach(::targets)
    if (includeTrafficFilters) rows(BUDGETS).forEach(::targets)
    rows("lists").forEach(::targets)
}

// A target can remain selected for a rule even when its connection must
// start disabled, for example when a retired tailnet needs a fresh sign-in.
internal fun Doc.remapProfileTargets(
    ids: Map<String, String>, enabled: Map<String, String>, folders: Map<String, String> = emptyMap(),
): Doc {
    fun mapTargets(item: Doc): Doc {
        var result = item
        for (field in targetFields) {
            val key = item.text(field)
            val target = if (key.startsWith("group:")) folders[key.removePrefix("group:")]?.let { "group:$it" }
                else ids[key]
            if (target != null && target != key) result = result.change(field to target)
        }
        if (item.has("enabled") && item.optJSONArray("enabled") != null) {
            result = result.change("enabled" to JSONArray(item.activeIds.mapNotNull(enabled::get)))
        }
        return result.remapSelections(ids, folders)
    }
    return mapTargets(this).change(
        ON_DEMAND to optJSONObject(ON_DEMAND)?.let { timers ->
            Doc().apply { for (id in timers.keys()) put(ids[id] ?: id, timers.get(id)) }
        },
        "lastTails" to optJSONArray("lastTails")?.let { JSONArray(values("lastTails").mapNotNull(enabled::get)) },
        "customPlan" to optJSONObject("customPlan")?.let(::mapTargets),
        "rules" to optJSONArray("rules")?.let { JSONArray(rows("rules").map(::mapTargets)) },
        BUDGETS to optJSONArray(BUDGETS)?.let { JSONArray(rows(BUDGETS).map(::mapTargets)) },
        "lists" to optJSONArray("lists")?.let { JSONArray(rows("lists").map(::mapTargets)) },
    )
}
