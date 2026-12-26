package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal enum class DnsResponse(val meaning: String) {
    NOERROR("No error"),
    NODATA("No records of this type"),
    NXDOMAIN("Name doesn’t exist"),
    SERVFAIL("Server failed"),
    REFUSED("Request refused"),
    FORMERR("Invalid request format"),
    NOTIMP("Request type not supported"),
    TIMEOUT("No reply in time"),
    REFERRAL("Directed to another name server"),
    TRUNCATED("Incomplete reply"),
    PENDING("Waiting for a reply"),
    OTHER_ERROR("Other lookup failure"),
    OTHER_RESPONSE("Other reply"),
    UNKNOWN("No result recorded");

    val title = name.replace('_', ' ')
    val description = "$meaning ($title)"

    companion object {
        private val codes = entries.associateBy { it.name }

        // The result also covers outcomes such as a timeout followed by Luna’s
        // own SERVFAIL. Never infer NODATA from an empty list of IP addresses.
        fun forLookup(result: String, code: String, status: String): DnsResponse = when {
            result.isNotEmpty() -> codes[result] ?: OTHER_RESPONSE
            status == "active" -> PENDING
            code.isNotEmpty() -> codes[code] ?: OTHER_ERROR
            status == "failed" -> OTHER_ERROR
            else -> UNKNOWN
        }
    }
}

internal val HistoryEntry.dnsResponse: DnsResponse?
    get() = if (dns) DnsResponse.forLookup(dnsResult, dnsCode, status) else null

private val DnsResponse.icon get() = when (this) {
    DnsResponse.NOERROR -> Icons.Outlined.CheckCircleOutline
    DnsResponse.NODATA -> Icons.Outlined.RemoveCircleOutline
    DnsResponse.NXDOMAIN -> Icons.Outlined.Cancel
    DnsResponse.SERVFAIL -> Icons.Outlined.WarningAmber
    DnsResponse.REFUSED -> Icons.Outlined.GppBad
    DnsResponse.FORMERR -> Icons.Outlined.SimCardAlert
    DnsResponse.NOTIMP -> Icons.Outlined.Block
    DnsResponse.TIMEOUT -> Icons.Outlined.Schedule
    DnsResponse.REFERRAL -> Icons.Outlined.ArrowCircleRight
    DnsResponse.TRUNCATED -> Icons.Outlined.ContentCut
    DnsResponse.PENDING -> Icons.Outlined.DataUsage
    DnsResponse.OTHER_ERROR -> Icons.Outlined.ErrorOutline
    DnsResponse.OTHER_RESPONSE -> Icons.Outlined.Pending
    DnsResponse.UNKNOWN -> Icons.AutoMirrored.Outlined.HelpOutline
}

private fun DnsResponse.tint(surface: Color, neutral: Color): Color {
    val dark = surface.usesLightInk()
    val color = when (this) {
        DnsResponse.NOERROR -> if (dark) Color(0xFF5DCC96) else Color(0xFF08744B)
        DnsResponse.NXDOMAIN, DnsResponse.REFUSED, DnsResponse.OTHER_ERROR ->
            if (dark) Color(0xFFFF8984) else Color(0xFFBE3432)
        DnsResponse.SERVFAIL, DnsResponse.FORMERR, DnsResponse.TIMEOUT, DnsResponse.TRUNCATED ->
            if (dark) Color(0xFFF7B551) else Color(0xFF925000)
        DnsResponse.REFERRAL, DnsResponse.PENDING -> if (dark) Color(0xFF79B7FF) else Color(0xFF2563BA)
        else -> return neutral
    }
    val a = surface.luminance()
    val b = color.luminance()
    return if ((maxOf(a, b) + .05f) / (minOf(a, b) + .05f) >= 3f) color else surface.ink()
}

@Composable
internal fun DnsResponseIcon(
    response: DnsResponse,
    description: String? = null,
    surface: Color = MaterialTheme.colorScheme.background,
) {
    Icon(response.icon, description, Modifier.size(18.dp), tint = response.tint(surface, MaterialTheme.colorScheme.onSurfaceVariant))
}

private fun HistoryQuery.toggle(response: DnsResponse) =
    withResponses(if (response in dnsResponses) dnsResponses - response else dnsResponses + response)

@Composable
internal fun DnsResponseChips(query: HistoryQuery, change: (HistoryQuery) -> Unit) {
    for (response in DnsResponse.entries) {
        val checked = response in query.dnsResponses
        FilterChip(checked, { change(query.toggle(response)) }, label = { Text(response.title) }, leadingIcon = {
            val colors = MaterialTheme.colorScheme
            DnsResponseIcon(response, response.meaning, if (checked) colors.secondaryContainer else colors.background)
        })
    }
}

@Composable
internal fun DnsResponseChoices(query: HistoryQuery, change: (HistoryQuery) -> Unit) {
    val selected = query.dnsResponses
    val summary = when (selected.size) {
        0 -> "Any response"
        in 1..3 -> selected.joinToString { it.title }
        else -> "${selected.size} responses"
    }
    Disclosure(HistoryTab.DNS_RESPONSE.title, summary) {
        for (response in DnsResponse.entries) {
            val checked = response in selected
            Box(Modifier.toggleable(checked, role = Role.Checkbox) { change(query.toggle(response)) }) {
                Line(response.title, response.meaning, leading = { DnsResponseIcon(response) }) {
                    Checkbox(checked, onCheckedChange = null)
                }
            }
        }
    }
}
