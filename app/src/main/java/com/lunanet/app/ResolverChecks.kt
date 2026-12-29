package com.lunanet.app

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class ResolverRoute(
    val id: String,
    val name: String,
    val servers: List<String>,
    val custom: Boolean,
    val primary: List<String>,
    val backup: List<String>,
    val peerOnly: Boolean,
) {
    fun role(server: String) = when {
        server == MAGIC_DNS_SERVER -> ""
        server in primary && server in backup -> "Primary and backup DNS"
        server in primary -> "Primary DNS"
        server in backup -> "Backup DNS"
        server !in servers -> "Custom server"
        else -> ""
    }
}

internal fun Doc.resolverRoute() = ResolverRoute(
    text("ID"), text("Name"), values("Servers").filter { it != MAGIC_DNS_SERVER }, optBoolean("Custom"),
    values("PrimaryServers"), values("BackupServers"), optBoolean("PeerOnly"),
)

internal data class ResolverMenu(val epoch: Long, val routes: List<ResolverRoute>, val preferred: String)

internal data class ResolverChoice(val route: ResolverRoute, val server: String)

internal suspend fun resolverMenu(name: String, request: (String, Doc) -> Doc): ResolverMenu = withContext(Dispatchers.IO) {
    val menu = request("lookupOptions", doc("text" to name, "custom" to true))
    val routes = menu.rows("Routes").map { it.resolverRoute() }.filter { it.servers.isNotEmpty() || it.custom }
    ResolverMenu(menu.getLong("Epoch"), routes, menu.text("Default"))
}

internal const val MAX_COMPARISON_SERVERS = 4

internal data class ResolverReply(val response: Doc?, val receivedMs: Long)
internal data class ResolverRound(val time: Long, val replies: List<ResolverReply>) {
    val answers = replies.map { it.response }
}

// One explicit lookup per selection. Never substitute a different server or
// route. Native code rechecks the epoch and private names on each exchange.
internal suspend fun compareResolvers(
    name: String, record: String, menu: ResolverMenu, choices: List<ResolverChoice>,
    request: (String, Doc) -> Doc, pending: (String?) -> Unit = {}, started: (Int) -> Unit,
): ResolverRound {
    require(choices.size in 2..MAX_COMPARISON_SERVERS && choices.distinct().size == choices.size)
    require(choices.all { (route, server) ->
        route in menu.routes && server.isNotBlank() && server != MAGIC_DNS_SERVER && (server in route.servers || route.custom)
    })
    val replies = choices.mapIndexed { index, (route, server) ->
        started(index)
        val token = newId()
        val args = doc("text" to name, "record" to record, "id" to route.id, "server" to server, "epoch" to menu.epoch,
            "token" to token)
        if (server !in route.servers) args.put("custom", true)
        pending(token)
        try {
            withContext(Dispatchers.IO) {
                ensureActive()
                ResolverReply(request("lookupDNS", args), SystemClock.elapsedRealtime())
            }
        } catch (_: InvalidSettings) {
            if (resolverMenu(name, request) != menu) throw InvalidSettings("Route changed")
            ResolverReply(null, SystemClock.elapsedRealtime())
        } finally {
            pending(null)
        }
    }
    val round = ResolverRound(System.currentTimeMillis(), replies)
    if (resolverMenu(name, request) != menu) throw InvalidSettings("Route changed")
    return round
}

private data class ResourceRecord(val owner: String, val type: String, val value: String)
private data class Answer(val code: String, val records: Set<ResourceRecord>)

private fun Doc.comparableAnswer(): Answer? {
    val code = text("Code")
    if (optBoolean("Truncated") || code != "NOERROR" && code != "NXDOMAIN") return null
    val records = rows("Records").mapTo(mutableSetOf()) {
        val type = it.text("Type")
        val value = it.text("Value")
        ResourceRecord(it.text("Name").lowercase(), type, if (type == "TXT") value else value.lowercase())
    }
    return Answer(code, records)
}

internal enum class AnswerComparison(val label: String) {
    DIFFERENT("Answers differ"), INCOMPLETE("Incomplete comparison"), ABSENT("All report the name doesn’t exist"),
    EMPTY("All returned no records"), MATCH("Answers match"),
}

internal fun compareAnswers(record: String, replies: List<Doc?>): Map<String, AnswerComparison> {
    val types = if (record == "addresses") listOf("A", "AAAA") else listOf(record)
    return types.associateWith { type ->
        val answers = replies.map { reply ->
            reply?.rows("answers")?.singleOrNull { it.text("Type") == type }?.comparableAnswer()
        }
        compareCompleteAnswers(answers)
    }
}

private fun compareCompleteAnswers(replies: List<Answer?>): AnswerComparison {
    val answers = replies.filterNotNull()
    return when {
        answers.distinct().size > 1 -> AnswerComparison.DIFFERENT
        answers.size < replies.size || answers.size < 2 -> AnswerComparison.INCOMPLETE
        answers.first().code == "NXDOMAIN" -> AnswerComparison.ABSENT
        answers.first().records.isEmpty() -> AnswerComparison.EMPTY
        else -> AnswerComparison.MATCH
    }
}

internal data class ResolverSample(
    val group: Int?, val changed: Boolean, val firstValue: String, val ttl: Long?, val receivedMs: Long,
) {
    fun remaining(nowMs: Long): Long? = ttl?.let { (it - (nowMs - receivedMs).coerceAtLeast(0) / 1000).coerceAtLeast(0) }
}

internal data class ResolverSnapshot(
    val time: Long, val samples: List<ResolverSample>, val result: AnswerComparison, val converged: Boolean,
)

// Number each distinct complete answer once per record type. A timeout has
// no answer identity and cannot by itself indicate a change or agreement.
internal fun resolverTimeline(type: String, rounds: List<ResolverRound>): List<ResolverSnapshot> {
    val groups = mutableMapOf<Answer, Int>()
    val previous = mutableMapOf<Int, Int>()
    var differed = false
    return rounds.map { round ->
        val answers = mutableListOf<Answer?>()
        val samples = round.replies.mapIndexed { index, reply ->
            val records = reply.response?.rows("answers").orEmpty()
            val source = records.singleOrNull { it.text("Type") == type }
            val answer = source?.comparableAnswer()
            answers.add(answer)
            val group = answer?.let { groups.getOrPut(it) { groups.size + 1 } }
            val before = group?.let { previous.put(index, it) }
            val rows = source?.rows("Records").orEmpty()
            val first = when {
                source == null -> "Unavailable"
                source.optBoolean("Truncated") -> "Truncated answer"
                source.text("Code") != "NOERROR" -> source.text("Code")
                rows.isEmpty() -> "No records"
                else -> (rows.firstOrNull { it.text("Type") == type } ?: rows.first()).text("Value")
            }
            val ttl = if (answer == null) null else rows.filter { it.has("TTL") }.minOfOrNull { it.optLong("TTL") }
            // Native A + AAAA checks run in sequence. Account for time spent
            // awaiting the second family before the pair reached the UI.
            val later = if (type == "A") records.lastOrNull { it.text("Type") == "AAAA" }?.optLong("Duration") else null
            ResolverSample(group, before != null && before != group, first, ttl, reply.receivedMs - (later ?: 0))
        }
        val result = compareCompleteAnswers(answers)
        val agree = result != AnswerComparison.DIFFERENT && result != AnswerComparison.INCOMPLETE
        if (result == AnswerComparison.DIFFERENT) differed = true
        ResolverSnapshot(round.time, samples, result, agree && differed)
    }
}
