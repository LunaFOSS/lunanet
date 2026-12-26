package com.lunanet.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal suspend fun validateRuleList(field: String, values: List<String>): String? = withContext(Dispatchers.Default) {
    if (values.isEmpty()) return@withContext null

    fun valid(start: Int, end: Int): Boolean {
        ensureActive()
        val rule = doc(field to values.subList(start, end).joinToString(","))
        val profile = doc("rules" to JSONArray().put(rule))
        return try {
            Native.request("validate", doc("settings" to doc("profile" to profile)))
            true
        } catch (_: InvalidSettings) {
            false
        }
    }

    // A valid list takes one native call. On failure, narrow the search to
    // the first invalid item using the same parser that enforces the rule.
    var start = 0
    var end = values.size
    if (valid(start, end)) return@withContext null
    while (end - start > 1) {
        val middle = start + (end - start) / 2
        if (valid(start, middle)) start = middle else end = middle
    }
    val value = values[start].let { if (it.length > 64) it.take(64) + "…" else it }
    val fix = when (field) {
        "domains" -> "Use a domain like example.org or *.example.org without a protocol or path."
        "ips" -> "Use an IP address, range or subnet like 192.168.1.0/24."
        "ports" -> "Use ports from 1 to 65535 or a range like 8000-8080."
        else -> "Enter a package name or ? for unidentified apps."
    }
    "Check item ${start + 1} (“$value”). $fix"
}
