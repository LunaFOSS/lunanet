package com.lunanet.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal class RulePreviewRow(val event: HistoryEntry, val changes: Set<String>, val unknown: String?, val expectation: String = "")

private const val PREVIEW_BATCH = 256
private const val PREVIEW_DETAIL_CHARS = 256 * 1024

// A folder or provider can still have the same route ID after every
// enabled server in it has changed. Index the two selections once per plan.
private fun Doc.eligibleServers(profile: Doc): Map<String, List<List<Doc>>> {
    val enabled = profile.activeIds.toSet()
    val servers = connections.associateBy { it.id }
    val routes = mutableMapOf<String, MutableList<List<Doc>>>()
    for (c in connections) {
        if (c.id !in enabled) continue
        val path = listOf(c) + c.values("hops").mapNotNull { servers[it] }
        fun add(route: String) { routes.getOrPut(route) { mutableListOf() }.add(path) }
        add(c.id)
        if (c.isTail) add(TAIL_BACKUP)
        if (c.isVpn) for (key in listOf("group", "provider")) {
            val value = c.text(key)
            if (value.isNotBlank()) add("$key:$value")
        }
    }
    return routes
}

private fun List<Doc>.sameServers(other: List<Doc>): Boolean = size == other.size && indices.all { i ->
    val a = this[i]
    val b = other[i]
    a === b || a.id == b.id && a.text("kind") == b.text("kind") &&
        a.text("config") == b.text("config") && a.text("exit") == b.text("exit")
}

private fun Doc.previewLists() = rows("lists").filter { it.optBoolean("enabled") }.map { list ->
    doc("name" to list.name, "text" to list.text("text"), "enabled" to true, "allow" to list.optBoolean("allow"))
}

// Both decisions use the same settings snapshots and offline databases,
// including when a result is opened after new activity has arrived.
internal class RulePreviewPlan(
    val cfg: Doc,
    val profile: Doc,
    val proposed: Doc,
    private val databases: IpDatabases,
    val draft: Doc = proposed.profiles.first { it.id == profile.id },
    val scenario: FailureScenario = FailureScenario.empty,
) {
    private val changedRoutes by lazy {
        if (cfg.opt("connections") === proposed.opt("connections") && profile.activeIds == draft.activeIds) emptySet()
        else {
            val before = cfg.eligibleServers(profile)
            val after = proposed.eligibleServers(draft)
            (before.keys + after.keys).filterTo(mutableSetOf()) { route ->
                val a = before[route].orEmpty()
                val b = after[route].orEmpty()
                a.size != b.size || a.indices.any { !a[it].sameServers(b[it]) }
            }
        }
    }
    private val usesOperators by lazy { profile.needsOperators() || draft.needsOperators() }
    private val usesCountry by lazy {
        listOf(profile, draft).any { p ->
            p.rows("rules").any { it.optBoolean("enabled") && it.text("countries").isNotEmpty() }
        }
    }

    private val setup by lazy {
        // Omit only genuinely identical filters. An explicit empty list
        // removes all filters. Never send subscription URLs or VPN configs.
        val activeLists = profile.previewLists()
        val replacement = if (profile.opt("lists") === draft.opt("lists")) null else {
            val lists = draft.previewLists()
            if (lists.size == activeLists.size && lists.indices.all { i ->
                val a = activeLists[i]
                val b = lists[i]
                a.name == b.name && a.optBoolean("allow") == b.optBoolean("allow") && a.text("text") == b.text("text")
            }) null else JSONArray(lists)
        }
        doc(
            "current" to profile.withProtections(cfg).change("lists" to JSONArray(activeLists)),
            "proposed" to draft.withProtections(proposed).change("lists" to replacement),
            "links" to cfg.simulationLinks(),
            "proposedLinks" to proposed.simulationLinks(),
            "simulation" to scenario.payload(),
            "changedRoutes" to JSONArray(changedRoutes),
        )
    }

    private suspend inline fun <T> withPlan(action: (String) -> T): T {
        currentCoroutineContext().ensureActive()
        val id = Native.request("beginReplay", setup).getString("id")
        try {
            currentCoroutineContext().ensureActive()
            return action(id)
        } finally {
            Native.request("closeReplay", doc("id" to id))
        }
    }

    private fun input(event: HistoryEntry) = Doc().apply {
        put("time", event.time)
        put("app", event.app)
        put("network", event.network)
        if (event.ssid.isNotEmpty()) put("ssid", event.ssid)
        if (event.background != null) put("background", event.background)
        if (event.screenOn != null) put("screenOn", event.screenOn)
        put("ip", event.ip)
        put("destPort", event.destPort)
        put("protocol", event.protocol)
        if (event.dns) put("dns", true)
        if (event.domain.isNotEmpty()) put("domain", event.domain)
        put("visibility", event.visibility)
        val details = event.diagnostics
        if (details.isNotEmpty()) put("details", details)
        if (event.failure.isNotEmpty()) put("failure", event.failure)
        if (event.reason.isNotEmpty()) put("reason", event.reason)
        if (usesOperators && !event.dns && event.ip.isNotEmpty()) {
            val owner = try { databases.policyNetworkOwner(event.ip) } catch (_: Exception) { null }
            if (owner != null) {
                put("operator", owner.name)
                put("asn", owner.number)
            }
        }
        if (usesCountry && !event.dns && event.ip.isNotEmpty()) {
            val country = try { databases.policyCountry(event.ip).ifEmpty { UNKNOWN_COUNTRY } }
            catch (_: Exception) { null }
            if (country != null) put("country", country)
        }
    }

    private fun batch(id: String, rows: List<HistoryEntry>, details: Boolean): JSONArray {
        val inputs = JSONArray()
        for (event in rows) inputs.put(input(event))
        val request = doc("id" to id, "rows" to inputs, "details" to details)
        val items = Native.request("replayBatch", request).getJSONArray("items")
        check(items.length() == rows.size)
        return items
    }

    suspend fun previewRules(
        events: List<HistoryEntry>,
        since: Long = Long.MIN_VALUE,
        until: Long = Long.MAX_VALUE,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<RulePreviewRow> {
        val caller = currentCoroutineContext().minusKey(Job)
        return withContext(Dispatchers.Default) {
            val history = events.filterIndexed { index, row ->
                if (index % 2048 == 0) ensureActive()
                row.status != "total" && row.time >= since && row.time < until
            }
            withContext(caller) { onProgress(0, history.size) }
            if (history.isEmpty()) return@withContext emptyList()
            val results = ArrayList<RulePreviewRow>(history.size)
            // A large rule change can affect every row in a long history.
            // Share repeated summaries and compute full explanations on demand.
            val groups = mutableMapOf<List<String>, Set<String>>()
            val reasons = mutableMapOf<String, String>()
            withPlan { id ->
                var lastUpdate = System.nanoTime()
                var start = 0
                while (start < history.size) {
                    ensureActive()
                    // A long rule chain can produce a large metadata record.
                    // Keep the temporary JSON bounded even for those records.
                    var end = start
                    var chars = 0
                    while (end < history.size && end - start < PREVIEW_BATCH) {
                        chars += history[end].diagnosticsLength
                        if (chars > PREVIEW_DETAIL_CHARS && end > start) break
                        end++
                    }
                    val rows = history.subList(start, end)
                    val items = batch(id, rows, details = false)
                    for (i in rows.indices) {
                        val item = items.getJSONObject(i)
                        val changes = item.values("changes")
                        val unknown = item.text("unknown").takeIf { it.isNotBlank() }
                        results.add(RulePreviewRow(rows[i], groups.getOrPut(changes) { changes.toSet() },
                            unknown?.let { reasons.getOrPut(it) { it } }, item.text("expectation")))
                    }
                    if (end == history.size || start == 0 || System.nanoTime() - lastUpdate >= 100_000_000L) {
                        withContext(caller) { onProgress(end, history.size) }
                        lastUpdate = System.nanoTime()
                    }
                    start = end
                }
            }
            ensureActive()
            results.sortByDescending { it.event.time }
            results
        }
    }

    suspend fun previewRuleDetails(event: HistoryEntry): Doc = withContext(Dispatchers.Default) {
        require(event.status != "total")
        withPlan { id -> batch(id, listOf(event), details = true).getJSONObject(0) }
    }
}
