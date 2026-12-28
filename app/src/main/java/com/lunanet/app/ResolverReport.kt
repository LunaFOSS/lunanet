package com.lunanet.app

import java.util.EnumMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ResolverKey(val route: String, val endpoint: String, val transport: String)

internal class ResolverStats(val key: ResolverKey, val routeName: String) {
    val outcomes = EnumMap<DnsResponse, Int>(DnsResponse::class.java)
    var backups = 0
    var timeouts = 0
    var failed = 0
    var stopped = 0
    var blockedAnswers = 0
    var replies = 0
    var totalMs = 0L
    val attempts get() = replies + failed + timeouts + stopped
    val averageMs get() = if (replies == 0) null else (totalMs + replies / 2) / replies

    fun miss(result: String) {
        if (result == "TIMEOUT") timeouts++ else failed++
    }
}

internal data class ResolverReport(val servers: List<ResolverStats>, val omitted: Int)

// Work from a single Activity snapshot. The whole lookup duration can include
// other resolvers, retries and bandwidth waits, so only average timed replies.
internal suspend fun resolverReport(events: List<HistoryEntry>): ResolverReport {
    val servers = mutableMapOf<ResolverKey, ResolverStats>()
    var omitted = 0
    val context = currentCoroutineContext()
    for ((index, row) in events.withIndex()) {
        if (index % 256 == 0) context.ensureActive()
        if (!row.dns || row.status == "active") continue
        val info = row.detailFields("\"dnsEndpoint\"") ?: continue
        val previous = info.rows("dnsPrevious")
        omitted += (info.optInt("attempts") - previous.size - 1).coerceAtLeast(0)
        for (miss in previous) {
            val server = miss.text("server")
            val transport = ResolverDraft.parse(server).protocol.ifEmpty { row.protocol }
            val key = ResolverKey(miss.text("route"), server, transport)
            val stats = servers.getOrPut(key) { ResolverStats(key, miss.name.ifBlank { activityRouteLabel(key.route) }) }
            if (miss.optBoolean("backup")) stats.backups++
            stats.miss(miss.text("result"))
        }
        // A route can be selected before a local limit stops the query.
        val elapsed = info.optLong("dnsElapsedMs", -1)
        val server = info.text("dnsEndpoint")
        if (elapsed < 0 || server.isEmpty()) continue
        val key = ResolverKey(row.route, server, info.text("dnsTransport"))
        val stats = servers.getOrPut(key) { ResolverStats(key, activityRouteLabel(row.connection)) }
        if (info.optBoolean("dnsBackupRoute")) stats.backups++
        when {
            info.optBoolean("dnsInterrupted") || row.status == "blocked" && !row.refusedAnswer -> stats.stopped++
            row.status == "failed" -> stats.miss(row.dnsResult)
            else -> {
                stats.replies++
                stats.totalMs += elapsed
                // Luna can return REFUSED after it receives an upstream answer.
                if (row.refusedAnswer) stats.blockedAnswers++
                else stats.outcomes.merge(requireNotNull(row.dnsResponse), 1, Int::plus)
            }
        }
    }
    return ResolverReport(servers.values.sortedByDescending { it.attempts }, omitted)
}
