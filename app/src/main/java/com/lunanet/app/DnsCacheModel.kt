package com.lunanet.app

internal const val ISOLATE_DNS = "isolateDns"
private const val SHARED_DNS = "Shared · Android or unknown app"

internal class DnsCacheEntry(row: Doc) {
    val key = row.getLong("Entry")
    val app = row.text("App")
    val ip = row.text("IP")
    val multiple = row.optBoolean("Multiple")
    val lookup = row.text("Lookup")
    val reply = row.getLong("ReplyMs")
    val ttl = row.getLong("TTL")
    val expires = row.getLong("Expires")
    val nameExpires = row.getLong("NameExpires")
    private val name = row.text("Name")

    // A conflict can outlive the latest answer. Keep the IP visible for
    // inspection without presenting an expired name as a live match.
    fun nameAt(now: Long) = if (now < nameExpires) name else ""

    fun source(labels: Map<String, String>) = if (app.isEmpty()) SHARED_DNS else labels[app] ?: app

    fun matches(query: String, labels: Map<String, String>, now: Long) = query.isEmpty() ||
        nameAt(now).contains(query, true) || ip.contains(query, true) ||
        app.contains(query, true) || source(labels).contains(query, true)
}

internal class DnsCacheSnapshot(response: Doc) {
    val running = response.optBoolean("Running")
    val profile = response.text("Profile")
    val isolated = response.optBoolean("Isolated")
    val removed = response.optInt("Removed")
    val entries = response.rows("Entries").map(::DnsCacheEntry).sortedByDescending { it.key }
    val packages = entries.mapTo(mutableSetOf()) { it.app }.apply { remove("") }
    private val epoch = response.optLong("Epoch")
    private val through = response.optLong("Through")

    fun clearRequest(filter: Doc) = doc("epoch" to epoch, "cache" to filter.change("through" to through))
}
