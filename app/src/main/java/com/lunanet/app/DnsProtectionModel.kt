package com.lunanet.app

import org.json.JSONArray

internal const val DNS_EXCEPTIONS = "dnsExceptions"
internal const val DNS_PROTECTION = "DNS answer protection"
internal val dnsAnswerChecks = mapOf("cnamePolicy" to "CNAME aliases", "rebindPolicy" to "Private addresses")
internal val dnsCheckChoices = mapOf("off" to "Off", "warn" to "Warn in Activity", "block" to "Block")
internal val dnsResolverPackages = setOf("android", "com.android.resolv")
internal val dnsExceptionKinds = mapOf(
    "query" to "Filter list · Requested name",
    "alias" to "Filter list · CNAME alias",
    "private" to "Private address check",
)

private const val MAX_EXCEPTIONS = 1_000
private val exceptionFields = setOf("id", "kind", "domain", "alias", "app", "expires")

internal fun Doc.dnsCheck(key: String) = text(key, "off")

internal fun Doc.withDnsChecks(original: Doc, draft: Doc): Doc {
    val changes = dnsAnswerChecks.keys.filter { original.dnsCheck(it) != draft.dnsCheck(it) }
    if (changes.any { dnsCheck(it) != original.dnsCheck(it) })
        throw InvalidSettings("DNS protection changed. Reopen it to review the latest settings.")
    return change(*changes.map { key -> key to draft.dnsCheck(key).takeUnless { it == "off" } }.toTypedArray())
}

// These are exact names. A wildcard or an empty package substituted for a
// malformed package would silently grant a broader exception.
private fun String.exactDnsName() = trim().removeSuffix(".").let { name ->
    if (name.all { it.code < 128 }) name.lowercase() else name
}

internal fun Doc.dnsExceptionDraft() = doc(
    "id" to id.ifEmpty { newId() }, "kind" to text("kind", "query"),
    "domain" to text("domain").exactDnsName(),
    "alias" to text("alias").exactDnsName().takeIf { text("kind") == "alias" },
    "app" to text("app"),
)

internal fun Doc.dnsTargetProblem(): String? = when {
    text("kind") !in dnsExceptionKinds -> "Choose a DNS check."
    !text("domain").isHostName() -> "Enter one exact hostname without a wildcard, IP address or URL."
    text("kind") == "alias" && !text("alias").isHostName() -> "Enter the exact CNAME target."
    text("kind") == "alias" && text("alias") == text("domain") -> "The alias must differ from the requested name."
    text("kind") != "alias" && has("alias") -> "Only CNAME exceptions can include an alias."
    text("app") in dnsResolverPackages || text("app").isNotEmpty() && !text("app").isPackageName() ->
        "Choose an app or select all apps."
    else -> null
}

private fun Doc.dnsScope() = listOf(text("kind"), text("domain"), text("alias"), text("app"))

internal fun Doc.checkDnsProtection() {
    require(!has(ISOLATE_DNS) || opt(ISOLATE_DNS) is Boolean)
    for (key in dnsAnswerChecks.keys) {
        require(!has(key) || opt(key) is String && dnsCheck(key) in dnsCheckChoices)
    }
    if (!has(DNS_EXCEPTIONS)) return
    val entries = requireNotNull(optJSONArray(DNS_EXCEPTIONS))
    require(entries.length() <= MAX_EXCEPTIONS)
    val ids = hashSetOf<String>()
    val scopes = hashSetOf<List<String>>()
    for (entry in rows(DNS_EXCEPTIONS)) {
        require(entry.keys().asSequence().all { key ->
            key in exceptionFields && (key == "expires" || entry.opt(key) is String)
        })
        require(entry.id.trafficUuid() && ids.add(entry.id))
        require(entry.has("app") && entry.dnsTargetProblem() == null && scopes.add(entry.dnsScope()))
        val expires = entry.opt("expires")
        require((expires is Long || expires is Int) && entry.getLong("expires") >= 0L)
    }
}

internal fun Doc.matchingException(draft: Doc): Doc? {
    val scope = draft.dnsScope()
    return rows(DNS_EXCEPTIONS).find { it.id != draft.id && it.dnsScope() == scope }
}

internal fun Doc.withDnsException(exception: Doc): Doc {
    exception.dnsTargetProblem()?.let { throw InvalidSettings(it) }
    if (matchingException(exception) != null)
        throw InvalidSettings("This DNS exception already exists. Open it to change its duration.")
    val entries = rows(DNS_EXCEPTIONS)
    if (entries.size >= MAX_EXCEPTIONS && entries.none { it.id == exception.id })
        throw InvalidSettings("Remove an exception first. A profile can have up to 1,000.")
    return replace(DNS_EXCEPTIONS, exception, first = true)
}

internal fun Doc.removeDnsException(original: Doc): Doc {
    checkPolicyEdit(DNS_EXCEPTIONS, original, existing = true)
    val remaining = rows(DNS_EXCEPTIONS).filterNot { it.id == original.id }
    return change(DNS_EXCEPTIONS to remaining.takeIf { it.isNotEmpty() }?.let { JSONArray(it) })
}
