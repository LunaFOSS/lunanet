package com.lunanet.app

import org.json.JSONArray
import java.util.UUID

private val deviceFields = devicePathFields + setOf("id", "name", "hostname", "virtual", "services", "paths", "wake")
private val serviceFields = setOf("id", "name", "protocol", "port")

// The native decoder accepts case variants. A second spelling of "route"
// could otherwise escape remapping in Kotlin and bind a local tunnel.
internal fun Doc.checkDeviceFields() {
    require(keys().asSequence().all { it in deviceFields })
    if (has("wake")) require(getJSONObject("wake").validWake())
    require(!has("paths") || optJSONArray("paths") != null)
    val backups = rows("paths")
    for (path in backups) require(path.keys().asSequence().all { it in devicePathFields })
    for (path in devicePaths()) {
        require(path.deviceWifiIssue(backups.isNotEmpty()) == null)
        if (path.has("trustedNetwork")) {
            val id = path.text("trustedNetwork")
            require(UUID.fromString(id).toString() == id)
        }
    }
    require(!has("services") || optJSONArray("services") != null)
    for (service in rows("services")) {
        require(service.keys().asSequence().all { it in serviceFields })
        require(UUID.fromString(service.id).toString() == service.id)
    }
}

// Only explicit device references pull VPN credentials into an export.
// Broad policies such as "local" or a domain wildcard remain general rules.
internal class DeviceReferences(devices: List<Doc>) {
    private val addresses = devices.associateBy { virtualAddress(it.text("virtual")) }
    private val names = devices.filter { it.text("hostname").isNotEmpty() }
        .associateBy { it.text("hostname").removeSuffix(".").lowercase() }

    fun required(policy: Doc): Set<String> = buildSet {
        if (addresses.isEmpty()) return@buildSet
        fun targets(scope: Doc) {
            for (key in listOf("ips", "answer", "ip")) for (entry in ruleItems(scope.text(key))) {
                val address = entry.removeSuffix(if (':' in entry) "/128" else "/32")
                virtualAddress(address)?.let { addresses[it]?.let { device -> add(device.id) } }
            }
            if (names.isEmpty()) return
            for (key in listOf("domains", "domain")) for (entry in ruleItems(scope.text(key))) {
                val host = entry.removePrefix("=").removePrefix(".").removeSuffix(".").lowercase()
                names[host]?.let { add(it.id) }
            }
        }
        targets(policy)
        policy.rows("rules").forEach(::targets)
        policy.rows("destinationGroups").forEach(::targets)
        policy.interactive.rows("grants").forEach(::targets)
    }
}

internal class DeviceImport(
    val settings: Doc,
    private val ids: Map<String, String>,
    private val routes: Map<String, String> = emptyMap(),
) {
    fun remap(view: SavedActivityView): SavedActivityView {
        if (ids.isEmpty() || view.query.exact.keys.none { it.deviceSubject }) return view
        val exact = view.query.exact.mapValues { (field, key) ->
            if (!field.deviceSubject) return@mapValues key
            val device = key.substringBefore('/')
            val copy = ids[device] ?: return@mapValues key
            if (copy == device) return@mapValues key
            if (field == HistoryField.DEVICE_PATH) {
                val route = key.substringAfter('/').substringBefore('/')
                devicePathKey(copy, routes[route] ?: route, key.substringAfterLast('/'))
            } else copy + key.removePrefix(device)
        }
        return view.copy(query = view.query.copy(exact = exact))
    }
}

internal fun Doc.sameSavedDevice(other: Doc): Boolean {
    if (!sameContent(optJSONObject("wake"), other.optJSONObject("wake"))) return false
    if (id != other.id || virtualAddress(text("virtual")) != virtualAddress(other.text("virtual")) ||
        text("hostname") != other.text("hostname")) return false
    val paths = devicePaths()
    val incomingPaths = other.devicePaths()
    if (paths.size != incomingPaths.size) return false
    if (paths.indices.any { !paths[it].sameDevicePath(incomingPaths[it]) }) return false
    val services = rows("services").associateBy { it.id }
    return other.rows("services").let { incoming ->
        services.size == incoming.size && incoming.all { service ->
            val existing = services[service.id]
            existing != null && serviceFields.all { existing.text(it) == service.text(it) }
        }
    }
}

internal fun Doc.importDevices(incoming: Doc, clients: Map<String, String>): DeviceImport {
    val existing = rows("devices")
    val incomingDevices = incoming.rows("devices")
    val retired = incoming.values("retiredVirtual")
    if (existing.isEmpty() && incomingDevices.isEmpty() && retired.isEmpty()) return DeviceImport(this, emptyMap())
    val local = existing.associateBy { virtualAddress(it.text("virtual")) }
    val localIds = existing.mapTo(hashSetOf()) { it.id }
    val reservations = (values("retiredVirtual") + retired).distinctBy(::virtualAddress)
    val retiredIPs = reservations.mapTo(hashSetOf(), ::virtualAddress)
    if (retiredIPs.any { it in local })
        throw InvalidSettings("This backup reserves a virtual address already assigned on this phone.")
    val ids = mutableMapOf<String, String>()
    val routes = clients.toMutableMap()
    val copies = mutableListOf<Doc>()
    for (device in incomingDevices) {
        val alias = virtualAddress(device.text("virtual"))
        val known = local[alias]
        if (alias in retiredIPs)
            throw InvalidSettings("The virtual address for “${device.name}” was retired on this phone.")
        // Compare before remapping clients. A round trip on this phone
        // keeps the existing device and never trusts a fresh sign-in.
        if (known != null) {
            if (!known.sameSavedDevice(device))
                throw InvalidSettings("“${device.name}” uses the virtual address of “${known.name}” on this phone. Review the saved devices before importing.")
            ids[device.id] = known.id
            continue
        }
        if (device.id in localIds)
            throw InvalidSettings("A device in this backup has a different virtual address on this phone.")
        val copyId = newId()
        val paths = device.devicePaths().map { path ->
            val route = path.text("route")
            val target = routes.getOrPut(route) { if (connection(route) != null) newId() else route }
            path.change("route" to target)
        }
        val wake = device.optJSONObject("wake")
        val relay = wake?.text("route").orEmpty()
        val remapped = if (relay.isEmpty()) wake else wake?.change("route" to
            routes.getOrPut(relay) { if (connection(relay) != null) newId() else relay })
        val copy = device.withDevicePaths(paths).change("id" to copyId, "wake" to remapped)
        copies.add(copy)
        ids[device.id] = copy.id
    }
    // Profiles without a matching source device must not acquire access
    // to a local device solely because its virtual IP or hostname matches.
    if (existing.isNotEmpty()) {
        val localRefs = DeviceReferences(existing)
        val policies = incoming.profiles + incoming.rows("protections")
        if (policies.any { policy -> localRefs.required(policy).any { it !in ids.values } })
            throw InvalidSettings("An imported policy refers to a device on this phone. Review the shared address or hostname before importing.")
    }
    val result = change(
        "devices" to if (copies.isEmpty()) optJSONArray("devices") else JSONArray(existing + copies),
        "retiredVirtual" to if (retired.isEmpty()) optJSONArray("retiredVirtual") else JSONArray(reservations),
    )
    if (copies.isNotEmpty()) Native.validateProfile(doc().withProtections(result))
    return DeviceImport(result, ids, routes)
}
