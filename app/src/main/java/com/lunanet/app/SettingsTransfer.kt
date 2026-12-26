package com.lunanet.app

import java.util.UUID
import org.json.JSONArray

private const val VIEWS = "activityViews"
private const val NETWORK = "network"
private const val ITEMS = "items"
internal const val COLORS = "colors"
internal const val SIZE = "size"
private val allParts = setOf(NETWORK, COLORS, SIZE, VIEWS)
private val colorKeys = appearanceKeys - "uiScale"
private val targetFields = listOf("route", "fallback", "dns", "dnsFallback", "via", "lastVpn", "tunnelId")

private fun Doc.linkedIds(): Set<String> = buildSet {
    fun targets(item: Doc) {
        addAll(item.activeIds)
        addAll(item.values("lastTails"))
        for (key in targetFields) if (item.has(key)) add(item.text(key))
    }
    targets(this@linkedIds)
    optJSONObject("customPlan")?.let(::targets)
    rows("rules").forEach(::targets)
    rows("lists").forEach(::targets)
}

// Each profile travels with its rules, lists and the clients those policies use.
// Provider and folder routes can only use clients enabled in that profile.
internal class TransferCatalog private constructor(val data: Doc, private val parts: Set<String>) {
    constructor(settings: Doc) : this(settings, allParts)

    companion object {
        fun open(bytes: ByteArray, password: String): TransferCatalog {
            val file = Doc(Backup.restore(bytes, password))
            if (file.opt("version") != SETTINGS_VERSION || !file.has("backupParts")) {
                throw InvalidSettings("Unsupported backup format. Export a new backup from a version that can open it.")
            }
            val sections = file.values("backupParts")
            require(sections.isNotEmpty() && sections.distinct().size == sections.size)
            return TransferCatalog(file, sections.toSet()).also { it.validateBackup() }
        }
    }

    val profiles = data.profiles
    val links = data.connections
    val appearance = parts.intersect(setOf(COLORS, SIZE))
    val network = (profiles + links).mapTo(mutableSetOf()) { it.id }
    val views = data.activityViews()
    val all = network + appearance + views.map { it.id }
    private val dependencies = run {
        val clients = links.mapTo(hashSetOf()) { it.id }
        profiles.associate { it.id to it.linkedIds().intersect(clients) }
    }

    fun required(selection: Set<String>) = buildSet {
        for ((id, links) in dependencies) if (id in selection) addAll(links)
    }

    fun complete(selection: Set<String>) = NETWORK in parts && selection.containsAll(network)

    private fun validateBackup() {
        require(all.isNotEmpty() && (allParts + ITEMS).containsAll(parts))
        require((VIEWS in parts) == views.isNotEmpty())
        require((NETWORK in parts || ITEMS in parts) == network.isNotEmpty())
        if (NETWORK in parts) require(ITEMS !in parts && profiles.isNotEmpty())
        require(data.optJSONArray("profiles") != null && data.optJSONArray("connections") != null)
        data.checkAppearance()
        data.checkStructure()
        for (c in links) if (c.isVpn) Native.request("parse", doc("text" to c.text("config")))
    }

    fun selected(selection: Set<String>): Doc {
        require(selection.isNotEmpty() && all.containsAll(selection))
        val chosen = selection + required(selection)
        val full = complete(chosen)
        val savedProfiles = profiles.filter { it.id in chosen }.map { it.change("learning" to null) }
        val savedLinks = links.filter { it.id in chosen }
        val selected = data.text("selected").takeIf { it in chosen } ?: savedProfiles.firstOrNull()?.id
        val folders = if (full) data.values("vpnFolders") else {
            val used = savedLinks.mapTo(mutableSetOf()) { it.vpnGroup }
            for (p in savedProfiles) for (target in p.linkedIds()) {
                if (target.startsWith("group:")) used.add(target.removePrefix("group:"))
            }
            data.values("vpnFolders").filter { it in used }
        }
        val included = appearance.intersect(chosen).toMutableSet()
        val profileIds = savedProfiles.associate { it.id to it.id }
        val savedViews = views.filter { it.id in chosen }.map { it.mapAppGroup(profileIds).encode() }
        if (savedViews.isNotEmpty()) included.add(VIEWS)
        if (chosen.any { it in network }) included.add(if (full) NETWORK else ITEMS)
        return doc(
            VIEWS to if (savedViews.isEmpty()) null else JSONArray(savedViews),
            "version" to SETTINGS_VERSION, "backupParts" to JSONArray(included),
            "profiles" to JSONArray(savedProfiles), "connections" to JSONArray(savedLinks),
            "vpnFolders" to JSONArray(folders), "selected" to selected,
            "automatic" to (full && data.optBoolean("automatic")),
            "manualProfile" to data.manualProfile?.id?.takeIf { full },
            "lock" to false, "lockTimeoutSeconds" to 0, "blockScreenshots" to false,
        ).copyAppearance(data, chosen)
    }
}

private fun Doc.copyAppearance(source: Doc, selected: Set<String>): Doc {
    val keys = buildSet {
        if (COLORS in selected) addAll(colorKeys)
        if (SIZE in selected) add("uiScale")
    }
    return change(*keys.map { it to source.opt(it) }.toTypedArray())
}

internal fun TransferCatalog.exportSettings(password: String, selection: Set<String> = all): ByteArray =
    Backup.export(selected(selection).toString(), password)

// Copy only recognized selections. Device access, app lock and screenshots
// always belong to the receiving device, even for a full restore.
internal fun Doc.restoreSettings(file: TransferCatalog, selection: Set<String>, replace: Boolean): Doc {
    val incoming = file.selected(selection)
    val existing = activityViews()
    val names = ImportNames(existing.map { it.name })
    val base = copyAppearance(incoming, selection)
    val merged = when {
        replace -> {
            require(NETWORK in incoming.values("backupParts"))
            val setup = incoming.freshIdentities()
            base.change(*listOf("profiles", "connections", "vpnFolders", "selected", "manualProfile", "automatic")
                .map { it to setup.opt(it) }.toTypedArray())
        }
        incoming.profiles.isEmpty() && incoming.connections.isEmpty() -> base
        else -> base.addCopies(incoming)
    }
    // Copies have new profile IDs. Bind a view only to its own imported profile.
    val ids = incoming.profiles.zip(merged.profiles.takeLast(incoming.profiles.size)).associate { (a, b) -> a.id to b.id }
    val copies = incoming.activityViews().map { view ->
        view.mapAppGroup(ids).copy(id = newId(), name = names.take(view.name), alert = view.alert?.copy(enabled = false))
    }
    val kept = if (replace) existing.map { it.mapAppGroup(emptyMap()) } else existing
    val result = if (copies.isEmpty() && kept == existing) merged else merged.change(
        VIEWS to JSONArray((kept + copies).map { it.encode() }))
    result.checkStructure()
    return result
}

// Ambiguous identities or missing folders can hide an active rule or send it
// to the wrong client. Check them before allocating replacement tailnet IDs.
private fun Doc.checkStructure() {
    val ids = mutableSetOf<String>()
    fun checkId(id: String) = require(UUID.fromString(id).toString() == id && ids.add(id))
    activityViews().forEach { checkId(it.id) }
    val folders = checkedFolders("vpnFolders")
    for (c in connections) {
        checkId(c.id)
        require(c.isVpn || c.isTail)
        require(c.vpnGroup.isEmpty() || c.vpnGroup in folders)
    }
    require(profiles.isEmpty() || profiles.any { it.id == text("selected") })
    for (profile in profiles) {
        checkId(profile.id)
        require(profile.text("hours").validHours())
        profile.checkSharedGroups()
        val groups = profile.checkedFolders("ruleFolders")
        val rules = profile.rows("rules")
        require(rules.all { it.ruleGroup.isEmpty() || it.ruleGroup in groups })
        require(rules.distinctBy { it.id }.size == rules.size)
    }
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

private class ImportNames(names: List<String>) {
    private val used = names.toCollection(sortedSetOf(String.CASE_INSENSITIVE_ORDER))
    fun take(name: String): String {
        var candidate = name
        var index = 2
        while (!used.add(candidate)) candidate = "$name (${index++})"
        return candidate
    }
}

// Copies cannot activate a new automation or attach to an existing signed-in
// network. Remap folder routes too, so a name collision never merges permissions.
private fun Doc.addCopies(incoming: Doc): Doc {
    fun Doc.referencedFolders() = profiles.flatMap { it.linkedIds() }
        .filter { it.startsWith("group:") }.map { it.removePrefix("group:") }
    val groupNames = ImportNames(values("vpnFolders") + referencedFolders())
    val declared = incoming.values("vpnFolders")
    // A missing group must stay unavailable on both sides of a merge.
    val folders = (declared + incoming.referencedFolders()).distinct().associateWith(groupNames::take)
    val copies = incoming.freshIdentities(copyAll = true, folders = folders,
        reserved = connections.mapTo(hashSetOf()) { it.id })
    val profileNames = ImportNames(profiles.map { it.name })
    val clientNames = ImportNames(connections.map { it.name })
    return change(
        "profiles" to JSONArray(profiles + copies.profiles.map { it.copyProfile(profileNames.take(it.name)) }),
        "connections" to JSONArray(connections + copies.connections.map { it.change("name" to clientNames.take(it.name)) }),
        "vpnFolders" to JSONArray(values("vpnFolders") + declared.map(folders::getValue)),
    )
}

private fun Doc.freshIdentities(copyAll: Boolean = false, folders: Map<String, String> = emptyMap(),
    reserved: Set<String> = emptySet()): Doc {
    val clients = connections
    val ids = clients.associateTo(mutableMapOf()) { it.id to if (copyAll || it.isTail) newId() else it.id }
    // Removed VPNs deliberately remain as unavailable rule targets. Keep them
    // unavailable if this phone still has the original client.
    for (id in reserved) if (id !in ids) ids[id] = newId()
    val vpnIds = clients.filter { it.isVpn }.associate { it.id to ids.getValue(it.id) }
    fun mapTargets(item: Doc): Doc {
        var result = item
        for (field in targetFields) {
            val key = item.text(field)
            val target = if (key.startsWith("group:")) folders[key.removePrefix("group:")]?.let { "group:$it" }
                else ids[key]
            if (target != null && target != key) result = result.change(field to target)
        }
        if (item.has("enabled") && item.optJSONArray("enabled") != null) {
            result = result.change("enabled" to JSONArray(item.activeIds.mapNotNull(vpnIds::get)))
        }
        return result
    }
    val links = clients.map { c ->
        var next = c.change("id" to ids.getValue(c.id))
        folders[c.vpnGroup]?.let { next = next.change("group" to it) }
        if (c.isTail) next.change("exit" to "") else next
    }
    val remapped = profiles.map { p ->
        mapTargets(p).change(
            "learning" to null,
            "lastTails" to JSONArray(),
            "customPlan" to p.optJSONObject("customPlan")?.let(::mapTargets),
            "rules" to JSONArray(p.rows("rules").map(::mapTargets)),
            "lists" to JSONArray(p.rows("lists").map { mapTargets(it).change("auto" to false) }),
        )
    }
    return change("connections" to JSONArray(links), "profiles" to JSONArray(remapped))
}
