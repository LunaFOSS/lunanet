package com.lunanet.app

import android.net.InetAddresses
import java.net.InetAddress

internal const val LOCAL_ANSWER = "answer"
internal const val LOCAL_ANSWER_LABEL = "Local DNS answer"
internal val Doc.localAnswer get() = text("dns") == LOCAL_ANSWER

// Compare addresses by bytes so a different spelling of an IPv6 address
// cannot bypass duplicate or virtual-interface checks. Never resolve a name.
private val virtualAddresses by lazy {
    listOf("10.111.0.1", "10.111.0.2", "fd91:7573:1::1", "fd91:7573:1::2")
        .map(InetAddresses::parseNumericAddress)
}

internal fun localAnswerAddress(value: String): InetAddress? {
    if (value.isEmpty() || value.length > 45 || '%' in value || '[' in value || ']' in value) return null
    val address = try { InetAddresses.parseNumericAddress(value) } catch (_: IllegalArgumentException) { return null }
    val bytes = address.address
    if (bytes.size == 4 && (':' in value || (bytes[0].toInt() and 255) !in 1..223)) return null
    return address.takeUnless {
        it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress || it in virtualAddresses
    }
}

internal fun Doc.localAnswerProblem(): String? {
    val hasNames = ruleItems(text("domains")).isNotEmpty()
    val hasGroup = text("destinationGroup").isNotBlank()
    if (!hasNames && !hasGroup) return "Enter a hostname for the local answer."
    if (hasNames && hasGroup) return "Choose either website names or a destination group for the local answer."
    if (text("ips").isNotBlank()) return "Remove IP targets. A DNS question matches a name."
    if (targetCount() > 1 && optBoolean("matchAnyTarget"))
        return "Choose All lists so every lookup must match a hostname."
    if (text("route") == "block") return "A block prevents the local answer. Choose another action or clear the DNS answer."
    val values = ruleItems(text("answer"))
    if (values.isEmpty()) return "Enter the IP address Luna should return."
    if (values.size > 8) return "Enter up to eight IP addresses."
    val addresses = mutableSetOf<InetAddress>()
    for (value in values) {
        val ip = localAnswerAddress(value) ?: return "Check the answer. Use IPv4 or IPv6 addresses without ports or ranges."
        if (!addresses.add(ip)) return "Enter each IP address only once."
        if (text("route") == "lan" && !ip.localAddress()) return "Local network only needs private or link-local addresses."
    }
    return null
}

// The shortcut accepts literal hostnames. Save the usual rule syntax so
// later edits, review, previews and exports all match the same names.
internal fun exactAnswerName(name: String): String = when {
    name.startsWith('=') || name.startsWith('.') || name.startsWith("*.") -> name
    else -> "=$name"
}

internal fun Doc.withDnsChoice(choice: String): Doc {
    val local = choice == LOCAL_ANSWER || choice == "block"
    return change(
        "dns" to choice,
        "answer" to text("answer").takeIf { choice == LOCAL_ANSWER },
        "resolver" to opt("resolver").takeUnless { local || choice.isEmpty() },
        "dnsNoFallback" to true.takeIf { optBoolean("dnsNoFallback") && !local && choice.isNotEmpty() },
    )
}
