package com.lunanet.app

import kotlinx.coroutines.Dispatchers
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

// One explicit lookup per selection. Never substitute a different server or
// route. Native code rechecks the epoch and private names on each exchange.
internal suspend fun compareResolvers(
    name: String, record: String, menu: ResolverMenu, choices: List<ResolverChoice>,
    request: (String, Doc) -> Doc, started: (Int) -> Unit,
): List<Doc?> {
    require(choices.size in 2..MAX_COMPARISON_SERVERS && choices.distinct().size == choices.size)
    require(choices.all { (route, server) ->
        route in menu.routes && server.isNotBlank() && server != MAGIC_DNS_SERVER && (server in route.servers || route.custom)
    })
    val replies = choices.mapIndexed { index, (route, server) ->
        started(index)
        val args = doc("text" to name, "record" to record, "id" to route.id, "server" to server, "epoch" to menu.epoch)
        if (server !in route.servers) args.put("custom", true)
        try {
            withContext(Dispatchers.IO) { request("lookupDNS", args) }
        } catch (_: InvalidSettings) {
            if (resolverMenu(name, request) != menu) throw InvalidSettings("Route changed")
            null
        }
    }
    if (resolverMenu(name, request) != menu) throw InvalidSettings("Route changed")
    return replies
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
        val answers = replies.mapNotNull { reply ->
            reply?.rows("answers")?.singleOrNull { it.text("Type") == type }?.comparableAnswer()
        }
        when {
            answers.distinct().size > 1 -> AnswerComparison.DIFFERENT
            answers.size < replies.size || answers.size < 2 -> AnswerComparison.INCOMPLETE
            answers.first().code == "NXDOMAIN" -> AnswerComparison.ABSENT
            answers.first().records.isEmpty() -> AnswerComparison.EMPTY
            else -> AnswerComparison.MATCH
        }
    }
}
