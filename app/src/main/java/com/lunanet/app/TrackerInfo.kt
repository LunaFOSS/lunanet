package com.lunanet.app

import java.net.URI

// The codes match the publisher's directories. Use a consistent order for
// downloads, file imports, and the initial sample in a domain report.
internal val radarRegions = setOf("US", "AU", "CA", "FR", "DE", "NL", "NO", "CH", "GB")

internal data class TrackerInfo(
    val service: String = "",
    val owner: String = "",
    val category: String = "",
    val description: String = "",
    val prevalence: Double? = null,
    val fingerprinting: Int? = null,
    val cookies: Double? = null,
    val privacyPolicy: String = "",
)

private val hostName = Regex("""[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+""")

internal fun trackerHost(value: String): String? {
    val host = value.trim().removeSuffix(".").lowercase()
    return host.takeIf { it.length in 3..253 && it.last().isLetter() && hostName.matches(it) }
}

internal fun trackerPolicy(value: String): String {
    val url = value.trim()
    if (url.length !in 10..2048 || !url.startsWith("https://", true)) return ""
    val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return "" }
    val host = trackerHost(uri.host ?: return "") ?: return ""
    if (uri.userInfo != null || uri.port !in listOf(-1, 443) ||
        host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".lan") ||
        host.endsWith(".home.arpa") || host.endsWith(".ts.net")) return ""
    return url
}
