package com.lunanet.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

// Only narrow the route picker when every match needs one of these
// exact virtual addresses. Mixed targets still need ordinary routes.
internal fun Doc.deviceTargets(rule: Doc): List<Doc> {
    if (rule.text("ips").isBlank() || rule.optBoolean("matchAnyTarget") && rule.targetCount() > 1) return emptyList()
    val devices = rows("devices").associateBy { it.text("virtual") }
    return ruleItems(rule.text("ips")).map { devices[it] ?: return emptyList() }
}

internal const val DEVICE_ROUTES = "Follow saved device paths"

internal fun Map<String, String>.forDeviceRoutes(routes: Set<String>, current: String): Map<String, String> {
    if (routes.isEmpty()) return this
    return filterKeys { it in routes || it == current || it in listOf("", "block", "default") }
        .mapValues { (id, label) ->
            when (id) {
                "default" -> DEVICE_ROUTES
                "direct" -> "Local network on the saved device"
                else -> label
            }
        }
}

internal fun Doc.addDeviceAddress(device: Doc) =
    (ruleItems(text("ips")) + device.text("virtual")).distinct().joinToString()

internal fun Doc.targetDevice(device: Doc, service: Doc?): Doc {
    val target = change("ips" to addDeviceAddress(device))
    return if (service == null) target else target.change("protocol" to service.text("protocol"),
        "ports" to service.getInt("port").toString())
}

@Composable
internal fun DevicePicker(
    cfg: Doc, title: String, services: Boolean = false, namedOnly: Boolean = false,
    choose: (Doc, Doc?) -> Unit,
) {
    val devices = remember(cfg, namedOnly) { cfg.rows("devices").filter { !namedOnly || it.text("hostname").isNotEmpty() } }
    if (devices.isEmpty()) return
    val options = remember(devices, services, namedOnly) {
        buildMap {
            for (device in devices.sortedBy { it.name.lowercase() }) {
                val address = device.text(if (namedOnly) "hostname" else "virtual")
                put(device.id, joinFields(device.name, address))
                if (services) for (service in device.rows("services")) {
                    put(device.id + "/" + service.id, joinFields(device.name, service.name,
                        service.text("protocol").uppercase() + " " + service.getInt("port")))
                }
            }
        }
    }
    Pick(title, "", options, placeholder = "Choose from saved devices") { key ->
        val device = devices.first { it.id == key.substringBefore('/') }
        val service = device.rows("services").firstOrNull { it.id == key.substringAfter('/', "") }
        choose(device, service)
    }
}
