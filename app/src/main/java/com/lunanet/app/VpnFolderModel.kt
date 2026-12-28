package com.lunanet.app

import org.json.JSONArray

internal val Doc.vpnGroup get() = text("group").ifBlank { "" }
internal fun Doc.vpnGroupNames() = values("vpnFolders").sortedWith(String.CASE_INSENSITIVE_ORDER)

private val groupTargets = listOf("route", "fallback", "dns", "dnsFallback", "bandwidthRoute")

private fun Doc.usesGroup(name: String, ignoreCase: Boolean = false, except: String = "", includeTrafficFilters: Boolean = true): Boolean {
    val target = "group:$name"
    fun Doc.targetsGroup() = groupTargets.any {
        val value = text(it)
        (it != "bandwidthRoute" || includeTrafficFilters) && value.equals(target, ignoreCase) && value != "group:$except"
    }
    return profiles.any { p ->
        p.targetsGroup() || p.optJSONObject("customPlan")?.targetsGroup() == true ||
            p.rows("rules").any { it.targetsGroup() } || includeTrafficFilters && p.rows(BUDGETS).any { it.targetsGroup() }
    }
}

internal fun Doc.vpnFolderNameError(original: String, name: String): String? {
    val folder = name.trim()
    folderNameError(values("vpnFolders"), original, folder)?.let { return it }
    return when {
        usesGroup(folder, ignoreCase = true, except = original) -> "A route already uses this name. Choose another."
        else -> null
    }
}

internal fun Doc.createVpnFolder(name: String): Doc {
    vpnFolderNameError("", name)?.let { throw InvalidSettings(it) }
    return change("vpnFolders" to JSONArray(vpnGroupNames() + name.trim()))
}

internal fun Doc.canDeleteVpnFolder(name: String) = name.isNotBlank() && name in values("vpnFolders") &&
    connections.none { it.vpnGroup == name } && !usesGroup(name)

internal fun Doc.deleteVpnFolder(name: String): Doc {
    if (!canDeleteVpnFolder(name)) throw InvalidSettings("Only empty folders with no routes, bandwidth controls or budgets can be deleted.")
    val next = profiles.map { it.withPoolSelection("group:$name", null) }
    return change("vpnFolders" to JSONArray(vpnGroupNames() - name), "profiles" to JSONArray(next))
}

// Only a deliberate rename may retarget existing rules. Moving members, even
// all members at once, must never merge two sets of routing permissions.
internal fun Doc.renameVpnGroup(from: String, name: String): Doc {
    val folders = vpnGroupNames()
    if (from !in folders) throw InvalidSettings("This folder no longer exists.")
    val folder = name.trim()
    vpnFolderNameError(from, folder)?.let { throw InvalidSettings(it) }
    if (from == folder) return this
    fun Doc.rename(): Doc {
        val updates = groupTargets.filter { text(it) == "group:$from" }
        return if (updates.isEmpty()) this else change(*updates.map { it to "group:$folder" }.toTypedArray())
    }
    val next = profiles.map { p ->
        var updated = p.rename()
        p.poolSelections["group:$from"]?.let {
            updated = updated.withPoolSelection("group:$from", null).withPoolSelection("group:$folder", it)
        }
        p.optJSONObject("customPlan")?.let { updated = updated.change("customPlan" to it.rename()) }
        if (p.has("rules")) updated = updated.change("rules" to JSONArray(p.rows("rules").map { it.rename() }))
        if (p.has(BUDGETS)) updated = updated.change(BUDGETS to JSONArray(p.rows(BUDGETS).map { it.rename() }))
        updated
    }
    return change(
        "vpnFolders" to JSONArray(folders - from + folder),
        "profiles" to JSONArray(next),
        "connections" to JSONArray(connections.map {
            if (it.vpnGroup == from) it.change("group" to folder) else it
        }),
    )
}

internal fun Doc.affectedVpnGroups(ids: Set<String>, name: String): List<String> {
    val changed = connections.filter { it.isVpn && it.id in ids && it.vpnGroup != name }
    if (changed.isEmpty()) return emptyList()
    return (changed.map { it.vpnGroup } + name).distinct().filter { it.isNotBlank() && usesGroup(it) }
}

internal fun Doc.moveToVpnGroup(ids: Set<String>, name: String): Doc {
    val folders = vpnGroupNames()
    val folder = name.trim()
    val creating = name.isNotEmpty() && folder !in folders
    if (creating) vpnFolderNameError("", folder)?.let { throw InvalidSettings(it) }
    val entries = connections
    if (ids.isEmpty() || entries.count { it.id in ids } != ids.size)
        throw InvalidSettings("Select the VPNs to move again.")
    val moved = entries.map { if (it.id in ids) it.change("group" to folder.ifEmpty { null }) else it }
    for (group in affectedVpnGroups(ids, folder)) {
        if (moved.none { it.isVpn && it.vpnGroup == group } && usesGroup(group, includeTrafficFilters = false))
            throw InvalidSettings("“$group” is a routing destination. Rename it or change its routes before moving the last VPN.")
    }
    return change("connections" to JSONArray(moved), "vpnFolders" to JSONArray(if (creating) folders + folder else folders))
        .pruneServerWeights()
}
