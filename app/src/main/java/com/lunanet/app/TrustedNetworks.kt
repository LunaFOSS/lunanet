package com.lunanet.app

import org.json.JSONArray
import java.security.MessageDigest

internal const val TRUSTED = "trustedNetworks"
internal val trustFields = linkedMapOf("ssids" to "Wi-Fi name", "bssids" to "Access point",
    "gateways" to "Gateway", "subnets" to "Local subnet")

internal fun Doc.trustedName(id: String) = rows(TRUSTED).firstOrNull { it.id == id }?.name
    ?: if (id.isEmpty()) "None" else "Network unavailable"

private val macPattern = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")
internal fun usableBssid(value: String?) = value?.lowercase()?.takeIf {
    it.matches(macPattern) && it.take(2).toInt(16) and 1 == 0 &&
        it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00"
}

private fun normalizeReading(field: String, value: String): String? = when (field) {
    "ssids" -> value.takeIf { it.isNotBlank() && it != UNKNOWN_WIFI_NAME &&
        it.toByteArray().size <= 32 && it.none(Char::isISOControl) }
    "bssids" -> usableBssid(value)
    "gateways" -> localAnswerAddress(value)?.hostAddress
    "subnets" -> localAnswerAddress(value.substringBefore('/'))?.let { ip ->
        val bits = value.substringAfter('/', "").toIntOrNull() ?: return@let null
        val bytes = ip.address
        if (bits !in 2..bytes.size * 8) return@let null
        if (bytes.indices.any { index ->
                val hostBits = (8 * (index + 1) - bits).coerceIn(0, 8)
                bytes[index].toInt() and ((1 shl hostBits) - 1) != 0
            }) return@let null
        "${ip.hostAddress}/$bits"
    }
    else -> null
}

// A saved decision is reusable in a preview only while its actual criteria are
// unchanged. Renaming and reordering alternatives preserve that meaning.
internal fun Doc.normalizedNetwork(): Doc {
    if (name.isBlank() || name.trim().length > 80) throw InvalidSettings("Enter a network name up to 80 characters.")
    val result = doc("id" to id, "name" to name.trim())
    val canonical = JSONArray()
    for ((field, label) in trustFields) {
        val raw = if (has(field)) optJSONArray(field) ?: throw InvalidSettings("Check $label.") else JSONArray()
        if (field == "ssids" && raw.length() == 0) throw InvalidSettings("Enter at least one Wi-Fi name.")
        if (raw.length() > 32) throw InvalidSettings("Enter up to 32 entries for $label.")
        val normalized = List(raw.length()) { index ->
            val value = raw.opt(index) as? String ?: throw InvalidSettings("Check $label.")
            normalizeReading(field, value) ?: throw InvalidSettings(when (field) {
                "ssids" -> "Check the Wi-Fi name. Use up to 32 bytes."
                "bssids" -> "Check the access point ID. Example · 02:11:22:33:44:55"
                "gateways" -> "Enter a gateway IP address."
                else -> "Enter a network prefix, e.g. 192.168.50.0/24."
            })
        }
        if (normalized.distinct().size != normalized.size) throw InvalidSettings("Remove duplicate entries for $label.")
        canonical.put(JSONArray(normalized.sorted()))
        result.put(field, JSONArray(normalized))
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().toByteArray())
    return result.put("fingerprint", digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') })
}

internal data class Recognition(val status: String, val reason: String)

internal fun Doc.recognize(env: Doc): Recognition {
    when (env.text("network")) {
        "mobile", "ethernet" -> return Recognition("away", "Not on Wi-Fi")
        "wifi" -> Unit
        else -> return Recognition("unknown", "Network unavailable")
    }
    var missing = ""
    val checks = mutableListOf<String>()
    for ((field, label) in trustFields) {
        val expected = values(field)
        if (expected.isEmpty() && field != "ssids") continue
        val observed = env.observedValues(field)
        if (observed.isEmpty() || expected.isEmpty()) {
            if (missing.isEmpty()) missing = "$label unavailable"
        } else if (observed.none { it in expected }) return Recognition("away", "$label differs")
        else checks.add(label)
    }
    if (missing.isNotEmpty()) return Recognition("unknown", missing)
    return Recognition("match", "Matched · " + checks.joinToString())
}

internal fun Doc.observedValues(field: String) = if (field == "ssids")
    listOfNotNull(normalizeReading(field, text("ssid"))) else optJSONObject("wifiEvidence")?.values(field).orEmpty()

internal fun Doc.trustedReason(id: String, env: Doc): String {
    val network = rows(TRUSTED).firstOrNull { it.id == id } ?: return "Network unavailable"
    return joinFields(network.name, network.recognize(env).reason)
}

internal fun Doc.withRecognition(cfg: Doc?): Doc {
    val networks = cfg?.rows(TRUSTED).orEmpty()
    if (networks.isEmpty()) return this
    val readings = Doc()
    for (item in networks) readings.put(item.id, item.recognize(this).status)
    return change("trusted" to readings)
}

internal fun Doc.trustedReferences(): Set<String> = buildSet {
    fun put(item: Doc) { item.text("trustedNetwork").takeIf { it.isNotEmpty() }?.let(::add) }
    put(this@trustedReferences)
    rows("networkGroups").forEach { addAll(it.values(TRUSTED)) }
    rows("rules").forEach(::put)
    interactive.rows("grants").forEach(::put)
}

internal fun Doc.networkUses(id: String) = buildList {
    profiles.filter { id in it.trustedReferences() }.forEach { add("Profile · ${it.name}") }
    rows("devices").filter { it.devicePaths().any { path -> path.text("trustedNetwork") == id } }
        .forEach { add("Device · ${it.name}") }
    rows("automations").filter { it.text("trustedNetwork") == id }.forEach { add("Automation · ${it.name}") }
}

internal fun Doc.checkTrustedNetworks() {
    require(!has(TRUSTED) || optJSONArray(TRUSTED) != null)
    val networks = rows(TRUSTED)
    require(networks.size <= 128 && networks.distinctBy { it.id }.size == networks.size)
    require(networks.distinctBy { it.name.lowercase() }.size == networks.size)
    val ids = networks.mapTo(hashSetOf()) { it.id }
    for (item in networks) {
        val normalized = item.normalizedNetwork()
        require(item.name == normalized.name && item.text("fingerprint") == normalized.text("fingerprint") &&
            trustFields.keys.all { item.values(it) == normalized.values(it) })
    }
    if (profiles.any { !ids.containsAll(it.trustedReferences()) } ||
        rows("devices").any { it.devicePaths().any { p -> p.text("trustedNetwork").let { id -> id.isNotEmpty() && id !in ids } } } ||
        rows("automations").any { it.text("trustedNetwork").let { id -> id.isNotEmpty() && id !in ids } })
        throw InvalidSettings("A trusted network is missing. Review its references first.")
}

// A restore must never silently redefine the Wi-Fi accepted by an existing device.
internal fun Doc.mergeNetworks(incoming: Doc): Doc {
    var result = this
    for (entry in incoming.rows(TRUSTED)) {
        val existing = result.rows(TRUSTED)
        val same = existing.find { it.id == entry.id }
        if (same != null) {
            if (same.text("fingerprint") != entry.text("fingerprint"))
                throw InvalidSettings("The checks for ${same.name} differ. Resolve the trusted network conflict first.")
        } else {
            if (existing.any { it.name.equals(entry.name, true) })
                throw InvalidSettings("Another trusted network is named ${entry.name}. Rename it first.")
            result = result.replace(TRUSTED, entry)
        }
    }
    return result
}
