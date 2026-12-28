package com.lunanet.app

import android.net.InetAddresses
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

private const val DNS_QUERY = "/dns-query"
private val protocols = mapOf(
    "" to "Plain DNS",
    "tls" to dnsTransportLabel("tls"),
    "https" to dnsTransportLabel("https"),
    "quic" to dnsTransportLabel("quic"),
)

// Keep a numeric destination separate from the certificate name. Setting up
// an encrypted resolver must never depend on a second DNS lookup.
internal data class ResolverDraft(
    val ip: String,
    val protocol: String = "",
    val host: String = "",
    val port: String = "",
    val path: String = "",
) {
    private val endpoint get() = host + (if (port.isBlank()) "" else ":$port") + path

    fun encode(): String = when (protocol) {
        "" -> ip
        "tls" -> "$ip#$endpoint"
        else -> "$ip#$protocol://$endpoint"
    }

    fun switchTo(next: String) = if (protocol == next) this else copy(
        protocol = next, host = if (next.isEmpty()) "" else host, port = "",
        path = if (next == "https") DNS_QUERY else "",
    )

    fun label() = joinFields(protocols.getValue(protocol), endpoint, ip)

    companion object {
        fun parse(value: String): ResolverDraft {
            val ip = value.substringBefore('#')
            if ('#' !in value) return ResolverDraft(ip)
            val name = value.substringAfter('#')
            val protocol = when {
                name.startsWith("https://") -> "https"
                name.startsWith("quic://") -> "quic"
                else -> "tls"
            }
            val endpoint = name.removePrefix("$protocol://")
            val authority = endpoint.substringBefore('/')
            return ResolverDraft(ip, protocol, authority.substringBefore(':'), authority.substringAfter(':', ""),
                endpoint.removePrefix(authority))
        }
    }
}

internal fun String.resolverLabel() = when (this) {
    "", "Network DNS" -> this
    else -> ResolverDraft.parse(this).label()
}

internal fun String.resolverProblem(): String? {
    if (isEmpty()) return null
    val server = ResolverDraft.parse(this)
    val ip = server.ip
    if (ip.isEmpty()) return "Enter the DNS server’s IP address."
    val address = if (ip.length <= 45 && '%' !in ip && '[' !in ip && ']' !in ip) {
        try { InetAddresses.parseNumericAddress(ip) } catch (_: IllegalArgumentException) { null }
    } else null
    if (address == null || address.isAnyLocalAddress || address.isMulticastAddress ||
        address.address.size == 4 && ip != address.hostAddress) return "Enter a valid IPv4 or IPv6 server address."
    if (server.protocol.isEmpty()) return null
    if (server.host.any { it.code > 127 || it == '_' } || !server.host.lowercase().isHostName())
        return "Enter the certificate hostname, such as dns.example.org."
    if (server.port.isNotEmpty() && (server.port.startsWith('0') || server.port.any { it !in '0'..'9' } ||
            (server.port.toIntOrNull() ?: 0) !in 1..65535)) return "Enter a port from 1 to 65535 or leave it blank."
    val path = server.path
    if (server.protocol == "https") {
        if (path.length !in 1..255 || "//" in path || path.split('/').any { it == "." || it == ".." } ||
            path.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "/._~-" })
            return "Enter a path such as /dns-query, without a query string or fragment."
    } else if (path.isNotEmpty()) return "Only DNS over HTTPS uses a path."
    return if (server.encode() == this) null else "Check the DNS server hostname and port."
}

@Composable
internal fun ResolverFields(value: String, allowBlank: Boolean = true, edit: (String) -> Unit) {
    val server = ResolverDraft.parse(value)
    Field("DNS server IP address", server.ip, placeholder = "e.g. 192.0.2.53") {
        if ('#' !in it) edit(server.copy(ip = it.trim()).encode())
    }
    Pick("DNS protocol", server.protocol, protocols) { edit(server.switchTo(it).encode()) }
    if (server.protocol.isEmpty()) {
        if (value.isEmpty() && allowBlank) Caption("Leave the address blank for the connection’s own DNS.")
        else Caption("Plain DNS uses port 53. Outside a VPN, your network can see the names you look up.")
    } else {
        Field("Server hostname", server.host, placeholder = "e.g. dns.example.org") {
            if (':' !in it && '/' !in it) edit(server.copy(host = it.trim()).encode())
        }
        Caption("Use the name on the server’s certificate. Luna connects to the IP above.")
        Field("Server port (optional)", server.port, placeholder = if (server.protocol == "https") "443" else "853") {
            if ('/' !in it) edit(server.copy(port = it.trim()).encode())
        }
        if (server.protocol == "https") {
            Field("HTTPS path", server.path, placeholder = DNS_QUERY) {
                val path = it.trim()
                edit(server.copy(path = if (path.isEmpty() || path.startsWith('/')) path else "/$path").encode())
            }
        }
    }
    if (allowBlank && value.isNotEmpty()) TextButton(onClick = { edit("") }) { Text("Use the connection’s DNS") }
}
