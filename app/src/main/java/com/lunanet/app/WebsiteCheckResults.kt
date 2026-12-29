package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val certificateDate = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)

private fun Doc.httpStatus() = optInt("Status").takeIf { it > 0 }?.let { "$it ${text("Reason")}".trim() }.orEmpty()

@Composable
internal fun WebsiteSummary(response: WebsiteResponse, route: String, certificateOnly: Boolean) {
    val result = response.result
    val issue = result.text("Issue")
    val status = when {
        certificateOnly && result.optBoolean("Verified") -> "Certificate verified"
        certificateOnly -> "Certificate check failed"
        else -> result.httpStatus().ifEmpty { "No HTTP response" }
    }
    val icon = when {
        issue.isNotEmpty() || result.optInt("Status") >= 400 -> Icons.Outlined.ErrorOutline
        result.optInt("Status") in 300..399 -> Icons.Outlined.Public
        else -> Icons.Outlined.CheckCircle
    }
    Panel {
        Line(status, joinFields(result.text("Protocol"), result.text("TLS")), icon)
        if (issue.isNotEmpty()) RuleWarning(issue)
        WebsiteAddress(if (certificateOnly) "TLS host" else "Request URL",
            if (certificateOnly) response.target.authority else response.target.url)
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        DetailField("Connection", route)
        if (response.target.server.isNotEmpty()) DetailField("Resolver", displayResolver(response.target.server))
        DetailField("Address", result.text("IP"))
        if (result.optInt("Status") > 0) {
            val read = trafficBytes(result.optLong("Bytes"))
            DetailField("Body read", if (result.optBoolean("Limited")) "$read · Limit reached" else read)
        }
    }
}

@Composable
internal fun PreviousRequests(previous: List<WebsiteResponse>, route: String) {
    var selected by remember { mutableStateOf<WebsiteResponse?>(null) }
    DisclosureGroup {
        Disclosure("Redirect chain", if (previous.size == 1) "1 previous request" else "${previous.size} previous requests") {
            previous.forEachIndexed { index, response ->
                if (index > 0) HorizontalDivider()
                val url = response.target.url
                Line("${index + 1}. ${response.result.httpStatus()}", if (url.length > 160) url.take(160) + "…" else url,
                    onClick = { selected = response })
            }
        }
    }
    selected?.let { response ->
        Sheet("Previous request", { selected = null }) {
            PageColumns(first = { WebsiteSummary(response, route, false) }, second = { WebsiteDetails(response, false) })
        }
    }
}

@Composable
internal fun WebsiteDetails(response: WebsiteResponse, certificateOnly: Boolean) {
    val result = response.result
    val certificates = result.rows("Certificates")
    val verified = result.optBoolean("Verified")
    val headers = result.rows("Headers")
    val (cookies, fields) = headers.partition {
        val name = it.text("Name")
        name.equals("Set-Cookie", true) || name.equals("Set-Cookie2", true)
    }
    val total = result.optLong("TotalUs")
    DisclosureGroup {
        if (certificates.isNotEmpty()) {
            val validation = if (verified) "Verified" else "Not verified"
            val count = if (certificates.size == 1) "1 certificate" else "${certificates.size} certificates"
            Disclosure("Certificate chain", joinFields(validation, count), initiallyOpen = certificateOnly || !verified) {
                Caption(if (verified) "The certificate passed verification for ${result.text("Host")}."
                    else "The server presented these certificates, but verification failed.")
                if (result.optBoolean("ChainLimited")) Caption("Showing only the first certificates in the chain.")
                certificates.forEachIndexed { index, cert -> Certificate(index, cert) }
            }
        }
        if (total > 0) {
            Disclosure("Timing", "${tcpDuration(total)} total", initiallyOpen = !certificateOnly && (verified || certificates.isEmpty())) {
                WebsiteTiming(result, total, response.target.server == MAGIC_DNS_SERVER)
            }
        }
        if (fields.isNotEmpty() || result.optBoolean("HeadersLimited")) {
            Disclosure("Response headers", if (fields.size == 1) "1 header" else "${fields.size} headers") {
                if (cookies.isNotEmpty()) Caption("Set-Cookie headers appear under Cookies.")
                if (result.optBoolean("HeadersLimited")) Caption("Some headers or values were shortened or omitted.")
                HeaderList(fields)
            }
        }
        if (cookies.isNotEmpty()) {
            Disclosure("Cookies", if (cookies.size == 1) "1 cookie" else "${cookies.size} cookies") {
                Caption("Luna hides the values and discards these cookies. Redirects receive no cookies.")
                if (result.optBoolean("HeadersLimited")) Caption("Some headers or values were shortened or omitted.")
                HeaderList(cookies)
            }
        }
    }
}

@Composable
private fun WebsiteTiming(result: Doc, total: Long, magic: Boolean) {
    val colors = MaterialTheme.colorScheme
    val first = result.optLong("FirstByteUs")
    @Composable fun measurement(label: String, us: Long) {
        if (us <= 0) return
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(tcpDuration(us), style = MaterialTheme.typography.bodyMedium)
            }
            Box(Modifier.fillMaxWidth().height(4.dp).background(colors.surfaceVariant, MaterialTheme.shapes.small)) {
                Box(Modifier.fillMaxWidth((us.toFloat() / total).coerceAtMost(1f)).fillMaxHeight()
                    .background(colors.primary, MaterialTheme.shapes.small))
            }
        }
    }
    measurement(if (magic) "Device lookup" else "DNS lookup", result.optLong("DNSUs"))
    measurement("TCP setup", result.optLong("TCPUs"))
    measurement("TLS handshake", result.optLong("TLSUs"))
    measurement("Time to first byte", first)
    measurement("Body read", result.optLong("DownloadUs"))
    HorizontalDivider()
    DetailField("Total", tcpDuration(total))
    if (first > 0) Caption("Time to first byte includes lookup and connection setup. Body timing starts after the headers arrive.")
}

@Composable
private fun Certificate(index: Int, cert: Doc) {
    val label = if (index == 0) "Server certificate" else "Certificate ${index + 1}"
    Disclosure(label, cert.text("Subject"), initiallyOpen = index == 0) {
        if (cert.optBoolean("Limited")) Caption("Some certificate fields or names were shortened or omitted.")
        DetailField("Subject", cert.text("Subject"))
        DetailField("Issuer", cert.text("Issuer"))
        DetailField("Valid from", certificateDate.format(Instant.ofEpochMilli(cert.optLong("NotBefore"))))
        DetailField("Valid until", certificateDate.format(Instant.ofEpochMilli(cert.optLong("NotAfter"))))
        DetailField("Serial (hex)", cert.text("Serial"))
        val names = cert.values("Names")
        if (names.isNotEmpty()) {
            Disclosure("Covered names", "${names.size} listed", initiallyOpen = names.size <= 3) {
                SelectionContainer { CaptureList { items(names) { Text(it, style = MaterialTheme.typography.bodyMedium) } } }
            }
        }
        if (cert.text("Fingerprint").isNotEmpty()) CopyAddress("SHA-256 fingerprint", cert.text("Fingerprint"))
    }
}

@Composable
private fun HeaderList(headers: List<Doc>) {
    SelectionContainer {
        CaptureList {
            items(headers) { field ->
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(field.text("Name"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(field.text("Value"), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
