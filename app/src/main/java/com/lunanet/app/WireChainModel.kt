package com.lunanet.app

import org.json.JSONArray

// A chain owns a route ID. Its ordered references include the exit and
// never duplicate the underlying servers' private keys.
internal val Doc.isChain get() = isVpn && has("hops")
internal val Doc.isWireServer get() = isVpn && !isChain
internal fun Doc.wireChain(id: String) = connection(id)?.values("hops").orEmpty().ifEmpty { listOf(id) }

internal fun Doc.isWireHop(id: String): Boolean {
    val library = optJSONArray("connections") ?: return false
    return (0 until library.length()).any { id in library.getJSONObject(it).values("hops") }
}

internal fun Doc.activeWireHops(profile: Doc): Set<String> {
    val enabled = profile.activeIds.toSet()
    return connections.filter { it.isChain && it.id in enabled }.flatMapTo(mutableSetOf()) { it.values("hops") }
}

private val exitFields = listOf("endpoint", "addresses", "allowed", "dns")

internal fun Doc.withWireChain(draft: Doc, hops: List<String>): Doc {
    val servers = connections.associateBy { it.id }
    if (hops.size < 2 || hops.any { servers[it]?.isWireServer != true })
        throw InvalidSettings(policyError("InvalidWireChain"))
    if (hops.distinct().size != hops.size) throw InvalidSettings(policyError("WireChainLoop"))
    val exit = servers.getValue(hops.last())
    val name = draft.name.trim().ifBlank { hops.joinToString(" → ") { servers.getValue(it).name } }
    val chain = draft.change("name" to name, "hops" to JSONArray(hops), "kind" to "wg",
        *exitFields.map { it to exit.opt(it) }.toTypedArray())
    return replace("connections", chain)
}

internal fun Doc.remapWireHops(ids: Map<String, String>): Doc =
    if (!isChain) this else change("hops" to JSONArray(values("hops").map { ids[it] ?: it }))

// A settings change can precede the service's next poll. Discard a
// handshake on the old path even if the named route ID is unchanged.
internal fun Doc.currentLinks(links: List<Doc>): List<Doc> {
    if (links.isEmpty()) return links
    val chains = connections.filter { it.isChain }.associateBy { it.id }
    if (chains.isEmpty() && links.none { it.has("Hops") }) return links
    return links.filter { link ->
        val expected = chains[link.text("ID")]?.values("hops").orEmpty()
        expected == link.rows("Hops").map { it.text("ID") }
    }
}

internal fun Doc.wireRemovalProblem(id: String): String? {
    val chain = connections.firstOrNull { it.isChain && id in it.values("hops") } ?: return null
    return "Remove this VPN from “${chain.name}” in Network → WireGuard chains first."
}

internal fun Doc.checkWireChains(previous: Doc? = null) {
    val library = connections
    val chains = library.filter { it.has("hops") }
    if (chains.isEmpty()) return
    val servers = library.associateBy { it.id }
    val required = mutableSetOf<String>()
    for (chain in chains) {
        val hops = chain.optJSONArray("hops")
        if (!chain.isChain || chain.has("config") || chain.name.isBlank() || hops == null || hops.length() < 2 ||
            (0 until hops.length()).any { hops.opt(it) !is String || servers[hops.getString(it)]?.isWireServer != true })
            throw InvalidSettings(policyError("InvalidWireChain"))
        val exit = servers.getValue(hops.getString(hops.length() - 1))
        if (exitFields.any { !sameContent(chain.opt(it), exit.opt(it)) })
            throw InvalidSettings("The exit details for “${chain.name}” don’t match its last VPN.")
        required.addAll(chain.values("hops"))
    }
    val prior = if (previous != null && opt("connections") === previous.opt("connections"))
        previous.profiles.associateBy { it.id } else emptyMap()
    // Partial backups can contain a dormant chain without any profiles.
    for (profile in profiles.ifEmpty { listOf(Doc()) }) {
        val old = prior[profile.id]
        if (old != null && profile.opt("enabled") === old.opt("enabled")) continue
        val enabled = profile.activeIds.toSet()
        val links = library.filter { it.isChain || it.id in required || it.isVpn && it.id in enabled }
        val settings = doc("profile" to doc("enabled" to profile.optJSONArray("enabled")),
            "connections" to JSONArray(links))
        try {
            Native.request("checkWireChain", doc("settings" to settings))
        } catch (e: InvalidSettings) {
            if (e.message == "WireChainConflict") {
                for (a in chains.filter { it.id in enabled }) {
                    val b = links.find { it.id in enabled && a.conflictsWithWireRoute(it) } ?: continue
                    throw InvalidSettings("“${a.name}” and “${b.name}” share a WireGuard server and can’t run together in “${profile.name}”. Turn one off or use a separate client key.")
                }
            }
            throw InvalidSettings(policyError(e.message.orEmpty()))
        }
    }
}

internal fun Doc.wirePathLabel(id: String): String {
    if (connection(id)?.isChain != true) return ""
    return connections.associateBy { it.id }.wirePathLabel(id)
}

internal fun Map<String, Doc>.wirePathLabel(id: String): String =
    get(id)?.values("hops").orEmpty().joinToString(" → ") { get(it)?.name ?: "Unavailable" }

internal fun Doc.wireServerLabel(server: Doc): String {
    val label = server.displayServer()
    if (!server.isChain) return label
    val path = wirePathLabel(server.id)
    return if (server.name == path) label else joinFields(label, path)
}

// Compare every underlying configuration before reusing approvals for a
// protected route, saved device, or automatic list download.
internal fun Map<String, Doc>.sameWireRoute(other: Map<String, Doc>, id: String): Boolean {
    val a = get(id) ?: return false
    val b = other[id] ?: return false
    if (!a.isVpn || !b.isVpn || a.values("hops") != b.values("hops")) return false
    return a.values("hops").ifEmpty { listOf(id) }.all { source ->
        val server = get(source) ?: return false
        server.isWireServer && other[source]?.isWireServer == true &&
            server.text("config") == other[source]?.text("config")
    }
}

// A quick hint for the picker. The engine also checks different imports
// that use the same WireGuard keys, which the editor cannot tell apart.
internal fun Doc.conflictsWithWireRoute(other: Doc?): Boolean {
    if (other == null || other.id == id || !isChain && !other.isChain) return false
    val a = values("hops").ifEmpty { listOf(id) }
    val b = other.values("hops").ifEmpty { listOf(other.id) }
    if (a == b) return true
    val shared = (0 until minOf(a.size, b.size)).firstOrNull { a[it] != b[it] } ?: return false
    return a.drop(shared).any { it in b }
}
