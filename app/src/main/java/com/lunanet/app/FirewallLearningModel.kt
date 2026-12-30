package com.lunanet.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONException

// The encrypted profile remembers only which slice of Activity to review.
// Stopping a session or trimming History also removes that evidence here.
internal data class LearningWindow(val app: String, val from: Long, val until: Long) {
    fun encode() = doc("app" to app, "from" to from, "until" to until)
}

internal fun Doc.learningWindows(): List<LearningWindow> {
    val records = optJSONArray("learning") ?: return emptyList()
    return buildList {
        for (i in 0 until records.length()) {
            val row = records.optJSONObject(i) ?: continue
            val pkg = row.text("app")
            val start = row.optLong("from")
            val end = row.optLong("until")
            if (pkg.isNotBlank() && pkg != "?" && start > 0 && start < end) add(LearningWindow(pkg, start, end))
        }
    }.distinctBy { it.app }
}

internal fun Doc.withLearningWindows(windows: List<LearningWindow>) =
    change("learning" to if (windows.isEmpty()) null else JSONArray(windows.map { it.encode() }))

internal class LearnedDestination(val target: LookupTarget, val company: String = "") {
    val operators = sortedSetOf<String>()
    val paired = sortedSetOf<String>()
    var connections = 0
    var lookups = 0
    var bytes = 0L
    var last = 0L
    val frequency get() = connections + lookups

    fun matches(term: String) = target.value.contains(term, true) || company.contains(term, true) ||
        operators.any { it.contains(term, true) }
}

private fun HistoryEntry.openingFacts(): Doc? {
    if (dns) return null
    val details = diagnostics
    if (!details.contains("policyDomain") && !details.contains("dnsHint") && !details.contains("websiteDNS")) return null
    return try { Doc(details) } catch (_: JSONException) { null }
}

private fun HistoryEntry.suggestedHost(facts: Doc?): String {
    if (dns) return domain
    // Prefer the original decision name. A visible handshake is useful as
    // a suggestion even when Luna couldn't use it for that earlier decision.
    val opening = facts?.text("policyDomain").orEmpty()
    if (opening.isNotBlank()) return opening
    if (observed) return domain
    return if (facts != null && !facts.optBoolean("lookupMultiple")) facts.text("dnsHint") else ""
}

internal suspend fun LearningWindow.suggestions(
    events: List<HistoryEntry>, catalog: DomainCatalog, data: ActivityValues,
): List<LearnedDestination> {
    val destinations = mutableMapOf<LookupTarget, LearnedDestination>()
    // Repeated lookups for a busy service need only one IDN or IP parse.
    val targets = mutableMapOf<String, LookupTarget>()
    fun destination(value: String, address: Boolean): LearnedDestination? {
        val target = targets[value] ?: parseLookupTarget(value)?.also { targets[value] = it } ?: return null
        if (target.reverse != address) return null
        return destinations.getOrPut(target) {
            val match = if (address) null else catalog.lookup(target.value)
            LearnedDestination(target, match?.company.orEmpty())
        }
    }
    val context = currentCoroutineContext()
    for ((index, event) in events.withIndex()) {
        if (index % 256 == 0) context.ensureActive()
        if (event.app != app || event.time < from || event.time >= until ||
            event.status != "closed" && (event.status != "active" || event.bytes == 0L)) continue
        if (event.dns && event.dnsResponse != DnsResponse.NOERROR) continue
        val facts = event.openingFacts()
        val host = event.suggestedHost(facts)
        val row = when {
            host.isNotBlank() -> destination(host, false)
            event.dns -> null // Never offer the DNS resolver as the requested destination.
            else -> destination(event.ip, true)
        } ?: continue
        if (event.dns) row.lookups++ else {
            row.connections++
            val operator = joinFields(data.value(HistoryField.OPERATOR, event).orEmpty(),
                data.value(HistoryField.ASN, event).orEmpty())
            if (operator.isNotEmpty()) row.operators.add(operator)
            // A cover name and a separate DNS name both need approval. Offer
            // each independently without counting the traffic twice.
            val otherName = facts?.text("websiteDNS").orEmpty()
            if (otherName.isNotEmpty()) {
                val pair = destination(otherName, false)
                if (pair != null && pair !== row) {
                    row.paired.add(pair.target.value)
                    pair.paired.add(row.target.value)
                    pair.last = maxOf(pair.last, event.time)
                }
            }
        }
        row.last = maxOf(row.last, event.time)
        row.bytes += event.bytes
    }
    return destinations.values.sortedWith(compareByDescending<LearnedDestination> { it.connections }
        .thenByDescending { it.lookups }.thenBy { it.target.value })
}

internal fun Doc.exactDecisions(pkg: String): Map<LookupTarget, String> = buildMap {
    for (grant in rows("grants")) {
        if (grant.text("app") != pkg || firewallKeys.any {
                it != "app" && it != "domain" && it != "ip" && grant.text(it).isNotEmpty()
            }) continue
        val ip = grant.text("ip")
        val domain = grant.text("domain").removeSuffix(".").lowercase()
        if (ip.isBlank() == domain.isBlank()) continue
        val key = LookupTarget(ip.ifBlank { domain }, ip.isNotBlank())
        if (get(key) != "block") put(key, grant.text("action"))
    }
}

// Add only exact approvals. Existing restrictions, broader grants, other apps
// and the general firewall mode are independent of this review.
internal fun Doc.approveLearning(
    window: LearningWindow, selected: Set<LookupTarget>, mode: String,
): Doc {
    require(window.app.isNotBlank() && window.app != "?" && selected.isNotEmpty() && mode in setOf("ask", "block"))
    val policy = interactive
    val grants = policy.rows("grants")
    val existing = policy.exactDecisions(window.app)
    if (selected.any { existing[it] == "block" }) throw InvalidSettings("Edit the matching block in Saved decisions first.")
    val additions = (selected - existing.keys).map { target ->
        doc("id" to newId(), "app" to window.app, "action" to "allow",
            (if (target.reverse) "ip" else "domain") to target.value)
    }
    val changed = withInteractive(policy.withWatch(window.app, mode).change("grants" to JSONArray(grants + additions)))
    return changed.withLearningWindows(learningWindows() - window)
}

internal fun Doc.learningMode(pkg: String): String {
    val policy = interactive
    val overrideMode = policy.watchMode(pkg)
    if (overrideMode == "ask" || overrideMode == "block") return overrideMode
    val selected = watchedApps()
    return if (policy.text("mode") == "block" && (selected.isEmpty() || pkg in selected)) "block" else "ask"
}

internal fun Doc.otherApprovals(pkg: String, selected: Set<LookupTarget>): String? {
    var outside = false
    for (grant in interactive.rows("grants")) {
        if (grant.text("action") != "allow" || !grant.appliesToApp(this, pkg)) continue
        if (firewallKeys.all { it == "app" || it == "appGroup" || grant.text(it).isEmpty() })
            return "A saved decision allows this app to reach every destination. Edit it in Saved decisions to restrict access."
        val domain = grant.text("domain").removeSuffix(".").lowercase()
        val ip = grant.text("ip")
        if (LookupTarget(domain, false) !in selected && LookupTarget(ip, true) !in selected) outside = true
    }
    return if (outside) "Other approvals can allow destinations outside this list. Review them in Saved decisions." else null
}
