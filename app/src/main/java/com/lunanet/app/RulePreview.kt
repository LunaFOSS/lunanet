package com.lunanet.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal class RulePreviewRow(val event: HistoryEntry, val changes: Set<String>, val unknown: String?)

private const val PREVIEW_BATCH = 256
private const val PREVIEW_DETAIL_CHARS = 256 * 1024

// Both decisions use the same settings snapshots and offline databases,
// including when a result is opened after new activity has arrived.
internal class RulePreviewPlan(
    private val cfg: Doc,
    private val profile: Doc,
    proposed: Doc,
    private val databases: IpDatabases,
) {
    private val draft by lazy { proposed.profiles.first { it.id == profile.id } }
    private val usesOperators by lazy { profile.needsOperators() || draft.needsOperators() }
    private val usesCountry by lazy {
        listOf(profile, draft).any { p ->
            p.rows("rules").any { it.optBoolean("enabled") && it.text("countries").isNotEmpty() }
        }
    }

    private suspend inline fun <T> withPlan(action: (String) -> T): T {
        // A rule edit shares the existing filter lists. Send their text once
        // and keep connection credentials out of the native preview entirely.
        check(profile.opt("lists") === draft.opt("lists"))
        val activeLists = profile.rows("lists").filter { it.optBoolean("enabled") }
        val command = doc(
            "current" to profile.change("lists" to JSONArray(activeLists)),
            "proposed" to draft.change("lists" to null),
            "tails" to JSONArray(cfg.connections.filter { it.isTail }.map { it.id }),
        )
        currentCoroutineContext().ensureActive()
        val id = Native.request("beginReplay", command).getString("id")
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
        if (event.details.isNotEmpty()) put("details", event.details)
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
                        chars += history[end].details.length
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
                            unknown?.let { reasons.getOrPut(it) { it } }))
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
