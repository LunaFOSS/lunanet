package com.lunanet.app

private fun Doc.dnsCheckLabel() = when (text("kind")) {
    "query" -> "Requested name"
    "alias" -> "CNAME alias"
    "private" -> "Private address"
    "invalid" -> "Invalid DNS answer"
    else -> "DNS check"
}

internal fun Doc.dnsCheckFields(): List<Pair<String, String>> = buildList {
    val action = when (text("action")) {
        "block" -> if (text("kind") == "query") "Lookup blocked" else "Answer refused"
        "warn" -> "Warning"
        "except" -> "Exception applied"
        else -> "Unknown"
    }
    add(dnsCheckLabel() to action)
    if (text("alias").isNotBlank()) add("CNAME target" to text("alias"))
    if (text("address").isNotBlank()) add("Answer IP" to text("address"))
    if (text("list").isNotBlank()) add("Filter list" to text("list"))
    if (text("action") == "except") {
        val expires = optLong("expires")
        add("Exception scope" to text("app").ifBlank { "All apps" })
        add("Duration" to when {
            expires == 0L -> "Never expires"
            expires <= System.currentTimeMillis() -> "Expired · ${timestamp(expires)}"
            else -> "Expires · ${timestamp(expires)}"
        })
    }
}

// Compare checks by kind even when one side has several matching aliases.
internal fun List<Doc>.dnsCheckSummaries() = groupBy { it.dnsCheckLabel() }.mapValues { (_, checks) ->
    checks.joinToString("\n") { check -> check.dnsCheckFields().joinToString(" · ") { it.second } }
}

internal fun List<Doc>.refusedAnswer() = any { it.text("kind") != "query" && it.text("action") == "block" }
