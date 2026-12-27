package com.lunanet.app

import android.net.InetAddresses
import org.json.JSONArray
import java.net.InetAddress

private val separators = Regex("""[ \t]+""")
private val systemAliases = setOf("localhost", "localhost.localdomain", "localhost4", "localhost4.localdomain4",
    "localhost6", "localhost6.localdomain6", "ip6-localhost", "ip6-loopback", "ip6-localnet", "ip6-mcastprefix",
    "ip6-allnodes", "ip6-allrouters", "broadcasthost")

internal data class HostEntry(val name: String, val answer: String)

internal class HostsFile(val entries: List<HostEntry>, val skipped: Int) {
    val blocks = entries.count { it.answer.isEmpty() }
    val rules: List<Doc>

    init {
        val grouped = entries.groupBy { it.answer }
        if (grouped.size > 2_000) throw InvalidSettings("Split the file into parts with up to 2,000 different answers each.")
        rules = grouped.map { (answer, names) ->
            val block = answer.isEmpty()
            val label = if (block) "Block DNS" else LOCAL_ANSWER_LABEL
            val extra = if (names.size > 1) " + ${names.size - 1}" else ""
            newRule().change(
                "name" to "$label · ${names.first().name}$extra",
                "icon" to if (block) "block" else "dns",
                "route" to "", "dns" to if (block) "block" else LOCAL_ANSWER,
                "answer" to answer.ifEmpty { null },
                "domains" to names.joinToString { exactAnswerName(it.name) },
            )
        }
    }

    fun applyTo(profile: Doc, folder: String, first: Boolean, enabled: Boolean): Doc {
        val existing = profile.rows("rules")
        val added = rules.map { it.change("enabled" to enabled) }
        val ordered = if (first) added + existing else existing + added
        val result = profile.change("rules" to JSONArray(ordered))
        return if (folder.isEmpty()) result else result.groupRules(added.mapTo(hashSetOf()) { it.id }, folder)
    }
}

// A hosts file often uses loopback or an unspecified address as a sinkhole.
// Never answer with those addresses, which could direct apps to the phone.
private fun isSinkhole(value: String): Boolean {
    if (value.length > 45 || '%' in value || '[' in value || ']' in value) return false
    val ip = try { InetAddresses.parseNumericAddress(value) } catch (_: IllegalArgumentException) { return false }
    return (ip.address.size == 16 || ':' !in value) && (ip.isAnyLocalAddress || ip.isLoopbackAddress)
}

internal fun String.isHostName() = length in 1..253 && any { it in 'a'..'z' || it == '_' } &&
    split('.').all { label ->
        label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
    }

internal fun parseHosts(text: String): HostsFile {
    val answers = linkedMapOf<String, MutableList<String>>()
    val spellings = mutableMapOf<InetAddress, String>()
    var skipped = 0
    for ((index, raw) in text.removePrefix("\uFEFF").lineSequence().withIndex()) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty()) continue
        fun invalid(issue: String): Nothing = throw InvalidSettings("Line ${index + 1} · $issue")
        val fields = line.splitToSequence(separators).iterator()
        val value = fields.next()
        if (!fields.hasNext()) invalid("Enter an IP address followed by one or more names.")
        val ip = localAnswerAddress(value)
        val block = ip == null && isSinkhole(value)
        for (field in fields) {
            val name = field.removeSuffix(".").lowercase()
            if (name in systemAliases || block && name == value) {
                skipped++
                continue
            }
            if (field.any { it.code > 127 } || !name.isHostName()) invalid("Use a plain ASCII hostname without wildcards or paths.")
            if (!block && ip == null) invalid("Check the IPv4 or IPv6 address.")
            val previous = answers[name]
            if (previous != null && previous.isEmpty() != block) invalid("A name has both an address and a block.")
            val addresses = previous ?: mutableListOf<String>().also { answers[name] = it }
            if (answers.size > 50_000) invalid("Use up to 50,000 names. For larger blocklists, use Filter lists.")
            if (ip != null) {
                val address = spellings.getOrPut(ip) { value }
                if (address !in addresses) addresses.add(address)
                if (addresses.size > 8) invalid("Use up to eight different addresses for each name.")
            }
        }
    }
    if (answers.isEmpty()) throw InvalidSettings("No hostnames to import. System aliases such as localhost are skipped.")
    return HostsFile(answers.map { (name, ips) -> HostEntry(name, ips.joinToString()) }, skipped)
}
