package com.lunanet.app

// Use the destination chosen at the time of the event. A later edit, deletion
// or another tailnet advertising the same IP must never move a record.
internal data class RecordedDevice(
    val id: String, val name: String, val ip: String, val virtual: String, val route: String,
    val routeId: String, val pathCount: Int, val service: String, val serviceKey: String,
    val firstReceivedMs: Long, val openMs: Long, val attempted: Boolean,
) {
    val title get() = joinFields(name, if (pathCount > 1) "" else route, virtual)
    val pathKey get() = devicePathKey(id, routeId, ip)
    val pathTitle get() = joinFields(route, ip)

    fun addLabels(labels: MutableMap<String, String>) {
        labels.getOrPut(deviceLabelKey(id)) { title }
        val path = pathKey
        if (path.isNotEmpty()) labels.getOrPut(deviceLabelKey(path)) { joinFields(name, pathTitle) }
        if (serviceKey.isNotEmpty()) labels.getOrPut(deviceLabelKey(serviceKey)) { joinFields(service, title) }
    }
}

// Only the chosen endpoint and explicit failures are evidence of an
// attempt. An eligible backup may never have been tried.
internal fun HistoryEntry.recordedDevicePaths(info: Doc): List<Pair<String, String>> {
    val saved = device ?: return emptyList()
    if (dns || ip != saved.virtual || saved.pathCount < 3) return emptyList()
    return info.rows("devicePaths").mapIndexed { index, path ->
        val route = path.text("route")
        val address = path.text("ip")
        val name = if (route == "lan") "Local network" else path.name
        val note = when {
            route == saved.routeId && address == saved.ip -> if (status == "failed") "Last attempt" else "Used"
            route == "lan" && address == info.text("deviceDirectIP") && info.has("directFailure") -> "Failed"
            else -> deviceDecisionLabel(path.text("issue"), this).orEmpty()
        }
        pathPriority(index) to joinFields(name, address, note)
    }
}

// Opening Luna can make the Wi-Fi name visible again. Explain the choice
// using only what the router could see when this connection started.
private val HistoryEntry.deviceWifiIssue get() = when (network) {
    "wifi" -> when (ssid) {
        "", UNKNOWN_WIFI_NAME -> "Wi-Fi name unavailable at start"
        else -> "Wi-Fi name didn’t match at start"
    }
    "mobile", "ethernet", "offline", "other" -> joinFields("Wi-Fi required", activityNetworkLabel(network))
    else -> "Required Wi-Fi unavailable"
}

internal fun HistoryEntry.devicePathReason(info: Doc) = when (val why = info.text("devicePathReason")) {
    "Selected Wi-Fi unavailable" -> joinFields("Skipped local path", deviceWifiIssue)
    "Skipped local path · Trusted network unavailable" -> "Skipped local path · Couldn’t verify the network at start"
    "Skipped local path · Outside trusted network" -> "Skipped local path · Outside the trusted network at start"
    else -> why
}

internal fun deviceDecisionLabel(reason: String, event: HistoryEntry? = null): String? = when (reason) {
    "Saved device" -> "Route set by the saved device"
    "Retired virtual address" -> "This virtual address is no longer assigned to a device."
    "Virtual address conflict" -> "This virtual address overlaps another network. Choose a different address."
    "Device Wi-Fi unavailable" -> event?.deviceWifiIssue ?: "The local path requires matching Wi-Fi."
    "Trusted network unavailable" -> "Luna couldn’t verify the trusted network."
    "Outside trusted network" -> "Outside the trusted network."
    "Device route unavailable" -> "The saved device’s network is unavailable."
    "Device route conflict" -> "The selected route conflicts with the saved device’s network."
    "Device DNS port" -> "Virtual addresses can’t be used as DNS servers on port 53."
    else -> null
}

internal fun devicePathKey(deviceId: String, routeId: String, ip: String) =
    if (routeId.isBlank() || ip.isBlank()) "" else "$deviceId/$routeId/$ip"

internal fun deviceServiceKey(deviceId: String, serviceId: String) =
    if (serviceId.isBlank()) "" else "$deviceId/$serviceId"

internal fun Doc.forMappedDevice(row: HistoryEntry, service: Boolean): Doc {
    val device = requireNotNull(row.device)
    return if (service) change("name" to joinFields(device.name, device.service), "ips" to device.virtual,
        "protocol" to row.protocol, "ports" to row.destPort.toString())
    else change("name" to device.name, "ips" to device.virtual)
}

internal fun Doc.recordedDevice(event: HistoryEntry? = null): RecordedDevice? {
    val id = text("deviceId").ifBlank { return null }
    val attempted = optBoolean("devicePathAttempted", optInt("attempts") > 0)
    // A local DNS answer describes the alias. It doesn't use the first path.
    // A rule can also reject a virtual destination before picking a path.
    val selected = event == null || !event.dns && (event.status != "blocked" || event.stoppedByBudget) && (event.status != "failed" || attempted)
    val routeId = if (selected) text("deviceRoute") else ""
    val routeName = text("deviceRouteName")
    val route = when {
        routeId.isEmpty() -> ""
        routeId == "lan" -> "Local network"
        text("kind") == "tail" -> joinFields("Tailscale", routeName)
        text("kind") == "wg" -> joinFields("WireGuard", routeName)
        else -> routeName
    }
    return RecordedDevice(id, text("deviceName"), if (selected) text("deviceIP") else "", text("deviceVirtual"), route,
        routeId, optInt("devicePathCount", 1),
        text("deviceService"), deviceServiceKey(id, text("deviceServiceId")),
        optLong("firstReceivedMs", -1), optLong("openMs", -1), attempted)
}

internal enum class DeviceObservation(val title: String) {
    REPLY("Received data"), TCP("TCP connected · No reply data"), FAILURE("Connection attempt failed")
}

// UDP socket creation and a DNS answer from Luna give no evidence that
// the device responded. A failed attempt alone can't prove it was offline.
internal val HistoryEntry.deviceObservation: DeviceObservation? get() = when {
    device == null || dns || status == "blocked" && !stoppedByBudget -> null
    down > 0 -> DeviceObservation.REPLY
    protocol == "tcp" && device.openMs >= 0 -> DeviceObservation.TCP
    status == "failed" && device.attempted -> DeviceObservation.FAILURE
    else -> null
}

internal val HistoryField.deviceSubject get() = this == HistoryField.DEVICE ||
    this == HistoryField.DEVICE_SERVICE || this == HistoryField.DEVICE_PATH

// Android package names cannot contain a slash. Keep the keys distinct in
// the shared display dictionary, including when a service and device share an ID.
internal fun deviceLabelKey(key: String) = "/device/$key"
internal fun isDeviceLabel(key: String) = key.startsWith("/device/")
