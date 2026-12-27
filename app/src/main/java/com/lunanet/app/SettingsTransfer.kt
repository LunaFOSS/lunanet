package com.lunanet.app

import java.util.UUID
import org.json.JSONArray

private const val VIEWS = "activityViews"
private const val PROTECTIONS = "protections"
private const val DEVICES = "devices"
private const val RETIRED = "retiredVirtual"
private const val NETWORK = "network"
private const val ITEMS = "items"
internal const val COLORS = "colors"
internal const val SIZE = "size"
private val allParts = setOf(NETWORK, COLORS, SIZE, VIEWS, PROTECTIONS, DEVICES, TRUSTED)
private val colorKeys = appearanceKeys - "uiScale"
private val targetFields = listOf("route", "fallback", "dns", "dnsFallback", "via", "lastVpn", "tunnelId")

internal fun Doc.linkedIds(): Set<String> = buildSet {
    fun targets(item: Doc) {
        addAll(item.activeIds)
        addAll(item.values("lastTails"))
        for (key in targetFields) if (item.has(key)) add(item.text(key))
    }
    targets(this@linkedIds)
    addAll(onDemandIds())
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
    val devices = data.rows(DEVICES)
    val trusted = data.rows(TRUSTED)
    private val setup = (profiles + links).mapTo(mutableSetOf()) { it.id }
    val network = setup + devices.map { it.id } + trusted.map { it.id }
    val views = data.activityViews()
    val protections = data.rows(PROTECTIONS)
    val all = network + appearance + views.map { it.id } + protections.map { it.id }
    private val dependencies = run {
        val clients = links.mapTo(hashSetOf()) { it.id }
        val aliases = DeviceReferences(devices)
        profiles.associate { it.id to (it.linkedIds().intersect(clients) + aliases.required(it) + it.trustedReferences()) } +
            protections.associate { it.id to (setOf(it.text("requirement")).intersect(clients) + aliases.required(it)) } +
            devices.associate { device ->
                device.id to (device.devicePaths().map { it.text("route") }.intersect(clients) +
                    device.devicePaths().mapNotNull { it.text("trustedNetwork").ifEmpty { null } })
            }
    }

    fun required(selection: Set<String>) = buildSet {
        for (id in selection) addAll(dependencies[id].orEmpty())
        // A rule can require a device that in turn requires its own tunnel.
        for (device in devices) if (device.id in this) addAll(dependencies[device.id].orEmpty())
        if (complete(selection + this)) data.rows(AUTOMATIONS).forEach { item ->
            if (item.text("trigger") == "unknownWifi") trusted.forEach { add(it.id) }
            item.text("trustedNetwork").takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    fun complete(selection: Set<String>) = NETWORK in parts && selection.containsAll(setup)

    private fun validateBackup() {
        require(all.isNotEmpty() && (allParts + ITEMS).containsAll(parts))
        require((VIEWS in parts) == views.isNotEmpty())
        require((PROTECTIONS in parts) == protections.isNotEmpty())
        require((TRUSTED in parts) == trusted.isNotEmpty())
        require(!data.has(AUTOMATIONS) || NETWORK in parts)
        require((DEVICES in parts) == devices.isNotEmpty())
        require((NETWORK in parts || ITEMS in parts) == setup.isNotEmpty())
        if (NETWORK in parts) require(ITEMS !in parts && profiles.isNotEmpty())
        require(data.optJSONArray("profiles") != null && data.optJSONArray("connections") != null)
        data.checkAppearance()
        data.checkStructure()
        if (protections.isNotEmpty() || devices.isNotEmpty() || data.has(RETIRED)) Native.request("validate", doc("settings" to
            doc("profile" to doc().withProtections(data))))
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
        val savedProtections = protections.filter { it.id in chosen }
        if (savedProtections.isNotEmpty()) included.add(PROTECTIONS)
        val savedNetworks = trusted.filter { it.id in chosen }
        if (savedNetworks.isNotEmpty()) included.add(TRUSTED)
        val savedDevices = devices.filter { it.id in chosen }
        if (savedDevices.isNotEmpty()) included.add(DEVICES)
        if (chosen.any { it in setup }) included.add(if (full) NETWORK else ITEMS)
        val reserve = savedDevices.isNotEmpty() || savedProfiles.isNotEmpty() || savedProtections.isNotEmpty()
        return doc(
            TRUSTED to if (savedNetworks.isEmpty()) null else JSONArray(savedNetworks),
            AUTOMATIONS to data.optJSONArray(AUTOMATIONS)?.takeIf { full },
            DEVICES to if (savedDevices.isEmpty()) null else JSONArray(savedDevices),
            RETIRED to data.optJSONArray(RETIRED)?.takeIf { reserve },
            VIEWS to if (savedViews.isEmpty()) null else JSONArray(savedViews),
            PROTECTIONS to if (savedProtections.isEmpty()) null else JSONArray(savedProtections),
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
    val base = copyAppearance(incoming, selection).mergeNetworks(incoming)
    val merged = when {
        replace -> {
            require(NETWORK in incoming.values("backupParts"))
            val setup = incoming.freshIdentities(renew = changedPinnedVpns(incoming))
            base.change(*listOf("profiles", "connections", "vpnFolders", "selected", "manualProfile", "automatic", AUTOMATIONS)
                .map { it to setup.opt(it) }.toTypedArray())
        }
        incoming.profiles.isEmpty() && incoming.connections.isEmpty() -> base
        else -> base.addCopies(incoming)
    }
    val clients = incoming.connections.zip(merged.connections.takeLast(incoming.connections.size))
        .associate { (source, target) -> source.id to target.id }
    val devices = merged.importDevices(incoming, clients)
    // Copies have new profile and device IDs. Bind a view only to its own imported selections.
    val ids = incoming.profiles.zip(merged.profiles.takeLast(incoming.profiles.size)).associate { (a, b) -> a.id to b.id }
    val copies = incoming.activityViews().map { view ->
        devices.remap(view.mapAppGroup(ids)).copy(id = newId(), name = names.take(view.name), alert = view.alert?.copy(enabled = false))
    }
    val kept = if (replace) existing.map { it.mapAppGroup(emptyMap()) } else existing
    val restored = if (copies.isEmpty() && kept == existing) devices.settings else devices.settings.change(
        VIEWS to JSONArray((kept + copies).map { it.encode() }))
    var result = restored.addProtections(incoming, clients)
    for (entry in incoming.rows(TRUSTED)) {
        val local = result.rows(TRUSTED).find { it.id == entry.id } ?: continue
        if (local.name != entry.name) {
            for (profile in merged.profiles.takeLast(incoming.profiles.size))
                result = result.refreshTrustedRuleNames(entry, local, profile.id)
        }
    }
    result.checkStructure()
    return result
}

// A restored VPN must not inherit trust from a protection or device just
// by reusing an unavailable or different client's ID.
internal fun Doc.changedPinnedVpns(incoming: Doc): Set<String> {
    val pinned = rows(PROTECTIONS).mapTo(hashSetOf()) { it.text("requirement") }
    rows(DEVICES).forEach { device -> device.devicePaths().mapTo(pinned) { it.text("route") } }
    if (pinned.isEmpty()) return emptySet()
    val trusted = connections.filter { it.isVpn }.associate { it.id to it.text("config") }
    return incoming.connections.filter { it.isVpn && it.id in pinned && trusted[it.id] != it.text("config") }
        .mapTo(hashSetOf()) { it.id }
}

// Existing protections survive even a full replacement. Imported requirements
// refer only to the copies from their own backup, including fresh tailnet IDs.
private fun Doc.addProtections(incoming: Doc, ids: Map<String, String>): Doc {
    val added = incoming.rows(PROTECTIONS)
    if (added.isEmpty()) return this
    val local = rows(PROTECTIONS)
    val names = ImportNames(local.map { it.name })
    val fields = listOf("name", "enabled", "apps", "domains", "ips", "requirement")
    val copies = added.mapNotNull { item ->
        val target = item.text("requirement")
        val requirement = ids[target] ?: if (connection(target) != null) newId() else target
        val copy = item.change("requirement" to requirement)
        if (local.any { old -> fields.all { old.text(it) == copy.text(it) } }) null
        else copy.change("id" to newId(), "name" to names.take(item.name))
    }
    return if (copies.isEmpty()) this else change(PROTECTIONS to JSONArray(local + copies))
}

// Ambiguous identities or missing folders can hide an active rule or send it
// to the wrong client. Check them before allocating replacement tailnet IDs.
internal fun Doc.checkStructure() {
    val ids = mutableSetOf<String>()
    fun checkId(id: String) = require(UUID.fromString(id).toString() == id && ids.add(id))
    activityViews().forEach { checkId(it.id) }
    checkTrustedNetworks()
    checkAutomations()
    checkOnDemand()
    rows(TRUSTED).forEach { checkId(it.id) }
    rows(AUTOMATIONS).forEach { checkId(it.id) }
    if (has(DEVICES)) require(optJSONArray(DEVICES) != null)
    if (has(RETIRED)) require(optJSONArray(RETIRED) != null)
    rows(DEVICES).forEach { device ->
        checkId(device.id)
        device.checkDeviceFields()
    }
    rows(PROTECTIONS).forEach {
        checkId(it.id)
        require(it.opt("enabled") is Boolean && it.name.isNotBlank() && it.name == it.name.trim())
    }
    val folders = checkedFolders("vpnFolders")
    for (c in connections) {
        checkId(c.id)
        require(c.isVpn || c.isTail)
        require(c.vpnGroup.isEmpty() || c.vpnGroup in folders)
    }
    require(profiles.isEmpty() || profiles.any { it.id == text("selected") })
    for (profile in profiles) {
        // The native JSON decoder also recognizes case variants.
        require(profile.keys().asSequence().none { key ->
            key.equals(TRUSTED, true) || key.equals(PROTECTIONS, true) || key.equals(DEVICES, true) || key.equals(RETIRED, true) ||
                key.equals("serverSelection", true) && key != "serverSelection" ||
                key.equals(ON_DEMAND, true) && key != ON_DEMAND
        })
        checkId(profile.id)
        require(profile.text("hours").validHours())
        profile.checkSharedGroups()
        profile.checkServerSelection()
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
    reserved: Set<String> = emptySet(), renew: Set<String> = emptySet()): Doc {
    val clients = connections
    val ids = clients.associateTo(mutableMapOf()) { it.id to if (copyAll || it.isTail || it.id in renew) newId() else it.id }
    // Removed VPNs deliberately remain as unavailable rule targets. Keep them
    // unavailable if this phone still has the original client.
    for (id in reserved) if (id !in ids) ids[id] = newId()
    val vpnIds = clients.filter { it.isVpn }.associate { it.id to ids.getValue(it.id) }
    val links = clients.map { c ->
        var next = c.change("id" to ids.getValue(c.id))
        folders[c.vpnGroup]?.let { next = next.change("group" to it) }
        if (c.isTail) next.change("exit" to "") else next
    }
    val remapped = profiles.map { p ->
        val profile = p.remapProfileTargets(ids, vpnIds, folders)
        profile.change("learning" to null, "lastTails" to JSONArray(),
            "lists" to JSONArray(profile.rows("lists").map { it.change("auto" to false) }))
    }
    return remapAutomations(ids).change("connections" to JSONArray(links), "profiles" to JSONArray(remapped))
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
        return result
    }
    return mapTargets(this).change(
        ON_DEMAND to optJSONObject(ON_DEMAND)?.let { timers ->
            Doc().apply { for (id in timers.keys()) put(ids[id] ?: id, timers.get(id)) }
        },
        "lastTails" to optJSONArray("lastTails")?.let { JSONArray(values("lastTails").mapNotNull(enabled::get)) },
        "customPlan" to optJSONObject("customPlan")?.let(::mapTargets),
        "rules" to optJSONArray("rules")?.let { JSONArray(rows("rules").map(::mapTargets)) },
        "lists" to optJSONArray("lists")?.let { JSONArray(rows("lists").map(::mapTargets)) },
    )
}
