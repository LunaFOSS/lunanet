package com.lunanet.app

import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

internal fun HistoryEntry.dnsChecks() =
    if (dns) detailFields("\"dnsChecks\"")?.rows("dnsChecks").orEmpty() else emptyList()

internal fun HistoryEntry.dnsCheckSummary(): String {
    val checks = dnsChecks()
    val strongest = checks.firstOrNull { it.text("action") == "block" }
        ?: checks.firstOrNull { it.text("action") == "warn" }
        ?: return if (checks.any { it.text("action") == "except" }) "DNS exception used" else ""
    val label = when (strongest.text("kind")) {
        "query" -> "DNS name blocked"
        "alias" -> "CNAME list match"
        "private" -> "Private DNS address"
        else -> "Invalid DNS answer"
    }
    return joinFields(if (strongest.text("action") == "warn") "DNS warning" else "", label,
        strongest.text("list").ifEmpty { strongest.text("address") })
}

// A saved lookup can belong to another profile. An exception must stay
// with the profile that processed it even after an automatic switch.
private fun HistoryEntry.exceptionFor(check: Doc): Doc? {
    val pkg = if (check.text("action") == "except") check.text("app") else app
    val target = doc("kind" to check.text("kind"), "domain" to domain, "alias" to check.opt("alias"),
        "app" to pkg.takeUnless { it in dnsResolverPackages }.orEmpty())
    return target.takeIf { it.dnsTargetProblem() == null }
}

@Composable
internal fun DnsActivity(entry: HistoryEntry, info: Doc, profile: Doc?) {
    val checks = remember(info) { info.rows("dnsChecks") }
    if (checks.isEmpty()) return
    val app = LocalContext.current.applicationContext as? NetApplication
    val current = profile?.takeIf { it.id.isNotEmpty() && it.id == info.text("dnsProfile") }
    var editing by rememberMenuState<Doc?>(null, entry.id to current?.id)
    Panel {
        checks.forEachIndexed { index, finding ->
            if (index > 0) HorizontalDivider()
            finding.dnsCheckFields().forEach { (label, value) -> DetailField(label, value) }
            val target = remember(entry, finding) { entry.exceptionFor(finding) }
            if (current != null && app != null && target != null) {
                val existing = current.matchingException(target)
                val label = when {
                    existing != null -> "Manage DNS exception"
                    target.text("app").isEmpty() -> "Add DNS exception for all apps"
                    else -> "Add DNS exception for this app"
                }
                TextButton(onClick = { editing = existing ?: target }) { Text(label) }
            }
        }
        if (current == null && info.text("profile").isNotEmpty())
            Caption("Manage DNS exceptions in the profile used for this lookup · ${info.text("profile")}")
    }
    if (current != null && app != null) editing?.let { initial ->
        DnsExceptionEditor(app, current, initial) { editing = null }
    }
}
