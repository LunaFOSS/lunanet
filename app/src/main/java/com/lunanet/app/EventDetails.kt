package com.lunanet.app

import android.net.InetAddresses
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.Inet6Address
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val stamp = DateTimeFormatter.ofPattern("MMM d, yyyy  HH:mm:ss.SSS z")
internal fun timestamp(time: Long) = stamp.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
private fun Doc.duration(key: String) = if (has(key)) "${optLong(key)} ms" else ""

@Composable
internal fun NameEvidence(entry: HistoryEntry, info: Doc, appLabel: String, history: ActivityRecords, inspect: (String) -> Unit) {
    val hint = info.text("dnsHint")
    val id = info.text("lookupId")
    val time = info.optLong("lookupTime")
    val age = if (time > 0 && time <= entry.time) historyDuration(entry.time - time) else ""
    val multiple = info.optBoolean("lookupMultiple")
    val scope = when (info.text("lookupScope")) {
        "app" -> if (entry.app.isBlank()) "Same app" else appLabel
        "shared" -> "Shared resolver"
        else -> ""
    }
    // The HTTP Host or TLS name is already in the overview. Only offer a DNS
    // section when the log contains evidence beyond the displayed name.
    val showHint = hint.isNotBlank() && (entry.observed || !hint.equals(entry.domain, ignoreCase = true))
    if (!showHint && id.isEmpty() && time == 0L && scope.isEmpty() && !multiple &&
        !info.has("lookupTtl") && !info.has("lookupExpires")) return
    Disclosure("DNS match") {
        if (showHint) DetailField("DNS name", if (hint.equals(entry.domain, ignoreCase = true)) "Matches ${entry.nameSource}" else hint)
        if (multiple) DetailField("Shared IP", "Multiple names")
        DetailField("Source", scope)
        if (time > 0) DetailField("Reply received", timestamp(time))
        DetailField("Age at connection", age)
        if (info.has("lookupTtl")) DetailField("Original TTL", "${info.optLong("lookupTtl")} seconds")
        if (info.has("lookupExpires")) DetailField("Match expires", timestamp(info.optLong("lookupExpires")))
        if (id.isNotBlank()) {
            val state by history.state.collectAsStateWithLifecycle()
            val linked by key(id, state.ready, state.removalRevision, state.sessionStart) {
                produceState<HistoryEntry?>(null) {
                    value = withContext(Dispatchers.Default) { history.links.lookup(history.state.value.events, id) }
                }
            }
            linked?.let { dns ->
                HorizontalDivider()
                Line("Open original DNS lookup", joinFields(dns.dnsType, dns.domain), onClick = { inspect(dns.id) })
            }
        }
    }
}

@Composable
internal fun ResolverDetails(info: Doc, capture: DetailCapture?) {
    val how = dnsTransportLabel(info.text("dnsTransport"))
    val resolver = info.text("dnsResolver")
    val fields = listOf(
        "DNS server" to resolver, "Transport" to how, "Server port" to info.text("dnsPort"),
        "Certificate name" to info.text("dnsServerName"),
        "HTTPS path" to ResolverDraft.parse(info.text("dnsEndpoint")).path,
        "Resolver attempt" to info.duration("dnsElapsedMs"),
        "Reply from" to if (info.optBoolean("dnsLocalReply") && info.text("dnsTransport") != "local") "Luna Net" else "",
        "Transaction ID" to info.text("dnsId"), "Reply flags" to info.values("dnsFlags").joinToString(", "),
        "Answer count" to info.text("dnsCount"), "Upstream aliases" to info.values("dnsAliases").joinToString("\n"),
        "Address lifetimes (TTL)" to info.values("dnsRecords").joinToString("\n"),
    ).filter { it.second.isNotBlank() }
    if (fields.isEmpty() && capture == null) return
    Disclosure("DNS records", joinFields(resolver, how)) {
        NetworkOwner(resolver, "DNS server country")
        fields.forEach { (name, value) -> DetailField(name, value) }
        val previous = info.rows("dnsPrevious")
        if (previous.isNotEmpty()) {
            Caption("Earlier DNS attempts")
            previous.forEachIndexed { index, miss ->
                val name = miss.name.ifEmpty { activityRouteLabel(miss.text("route")) }
                val result = if (miss.text("result") == "TIMEOUT") "Timed out" else "Failed"
                val role = if (miss.optBoolean("backup")) "Backup" else ""
                DetailField("${index + 1} · $name", joinFields(role, miss.text("server").resolverLabel(), result, miss.duration("ms")))
            }
            val omitted = info.optInt("attempts") - previous.size - 1
            if (omitted > 0) Caption("$omitted more attempts before the last server")
        }
        if (capture != null) TrafficInspection(capture)
    }
}

private fun Doc.routeDescription(prefix: String): String {
    val id = text(prefix + "Route")
    return text(prefix + "Name").ifBlank {
        when {
            id == TAIL_BACKUP -> TAIL_BACKUP_LABEL
            id.startsWith("provider:") -> "Provider · " + id.removePrefix("provider:")
            id.startsWith("group:") -> "Group · " + id.removePrefix("group:")
            else -> activityRouteLabel(id)
        }
    }
}

internal fun Doc.recordedWirePath() = rows("wireHops").joinToString(" → ") { it.name.ifBlank { "Unnamed VPN" } }

@Composable
internal fun RouteDetails(entry: HistoryEntry, info: Doc) = with(entry) {
    val routeChoice = when {
        status == "blocked" && !stoppedByBudget -> ""
        routedByDevice -> "Saved device"
        !dns && device != null && ip == device.virtual && primaryReason == "Rule" -> "Routing rule"
        route == "direct" -> when (directReason(info)) {
            DirectReason.RULE -> "Routing rule"
            DirectReason.DEFAULT -> "Profile default"
            else -> ""
        }
        else -> ""
    }
    // History may also show names learned after choosing the route.
    val checkedName = if (observed && info.text("websiteSource") == visibility) joinFields(domain, nameSource) else ""
    val routeType = when (info.text("kind")) {
        "wg" -> "WireGuard"
        "tail" -> "Tailscale"
        "lan" -> "Local network only"
        "direct" -> "Direct (no VPN)"
        else -> ""
    }
    val backup = info.optBoolean("backupUsed")
    val selected = activityRouteLabel(connection)
    val requested = info.routeDescription("requested")
    val skipped = info.optBoolean("directSkipped")
    val failedBackup = !backup && (info.has("tailAttemptMs") || info.optBoolean("directBackupAttempt") ||
        device?.attempted == true && info.optInt("attempts") > 1)
    val backupLabel = when {
        failedBackup -> "Backup failed"
        backup -> "Backup used"
        else -> "Backup"
    }
    val backupName = info.routeDescription("fallback").ifBlank { if (backup) selected else "" }
    val pathReason = devicePathReason(info)
    val preferred = if (device != null && device.pathCount == 2 && ip == device.virtual && !dns &&
        (device.routeId != info.text("devicePrimaryRoute") || device.ip != info.text("devicePrimaryIP"))) {
        val network = info.text("devicePrimaryRouteName").ifEmpty {
            if (info.text("devicePrimaryRoute") == "lan") "Local network" else ""
        }
        joinFields(network, info.text("devicePrimaryIP"))
    } else ""
    val directAttempt = when {
        skipped -> "Skipped · No local route"
        info.has("directFailure") -> joinFields(info.text("deviceDirectIP"),
            info.text("directFailure"), info.duration("directAttemptMs"))
        info.has("directAttemptMs") && info.has("openMs") -> "Connected · ${info.duration("directAttemptMs")}"
        else -> ""
    }
    val chain = info.recordedWirePath()
    val fields = listOf(
        "Profile" to info.text("profile"),
        (if (dns) "DNS path" else "WireGuard chain") to chain,
        "Virtual IP" to device?.virtual.orEmpty(),
        "Preferred path" to preferred,
        "Path selection" to pathReason,
        (if (status == "failed") "Last path tried" else "Device path") to device?.pathTitle.orEmpty(),
        "Device response" to deviceObservation?.title.orEmpty(),
        "Global protection" to info.text("protection"),
        "Disallowed route" to info.routeDescription("denied"),
        "Backup restricted by" to info.text("protectedBackup"),
        "Route chosen by" to routeChoice,
        "On-demand start requested" to info.text("onDemandStart"),
        "App route at lookup" to info.routeDescription("app"),
        "DNS choice" to joinFields(dnsSourceLabel(dnsSource(info)),
            if (info.optBoolean("dnsFollowsApp")) "Via the app route" else ""),
        "DNS backup" to if (info.optBoolean("dnsNoFallback")) "Disabled by rule" else "",
        "DNS retry" to if (dns && info.dnsAttempt() == DnsAttempt.RETRY) DnsAttempt.RETRY.title else "",
        "Wait for approval" to info.duration("approvalMs"),
        "Name at rule check" to checkedName,
        "DNS name also checked" to info.text("websiteDNS"),
        "Operator at rule check" to info.ruleOperatorLabel(),
        "Country at rule check" to info.text("country").takeIf { it.isNotBlank() }?.let(::countryLabel).orEmpty(),
        "Connection type" to routeType.takeUnless { it == selected }.orEmpty(),
        "Requested" to requested.takeUnless { it == selected }.orEmpty(),
        "Local route" to if (info.optBoolean("lanUnknown")) "Unknown" else info.text("lanMatch"),
        "Direct attempt" to directAttempt,
        backupLabel to joinFields(info.backupPathLabel(backupName), info.duration("tailAttemptMs")),
        "Tailscale backup" to tailIssue(info.text("tailBackupReason")),
        "Attempts" to info.text("attempts"),
        (if (info.has("viaSubnet")) "Subnet router" else "Tailnet device") to info.text("peer"),
        "Advertised route" to info.text("viaSubnet"),
        "DNS rule" to info.text("dnsRule"),
        "Filter lists" to if (info.optBoolean("bypassFilters")) "Skipped by rule" else "",
    ).filter { it.second.isNotBlank() }
    val choice = info.optJSONObject("serverChoice")
    if (fields.isEmpty() && choice == null) return@with
    val summary = when {
        pathReason.isNotEmpty() && !routedByDevice -> pathReason
        skipped -> "No local route"
        info.has("tailBackupReason") -> "No Tailscale backup"
        failedBackup || backup -> backupLabel
        dns && info.dnsAttempt() == DnsAttempt.RETRY -> "DNS retry"
        chain.isNotEmpty() -> chain
        else -> ""
    }
    Disclosure("Routing and firewall", summary) {
        fields.forEach { (name, value) -> DetailField(name, value) }
        if (choice != null) ServerChoiceDetails(choice)
        val paths = recordedDevicePaths(info)
        if (paths.isNotEmpty()) Disclosure("Access paths", "${paths.size} in order") {
            paths.forEach { (label, detail) -> DetailField(label, detail) }
        }
    }
}

private fun exactBytes(value: Long) = "%,d bytes".format(value)
private fun rate(value: Long, ms: Long) = trafficBytes((value * 1000.0 / ms).toLong()) + "/s"

@Composable
internal fun TimingDetails(entry: HistoryEntry, info: Doc) = with(entry) {
    Disclosure("Timing and data") {
        Panel {
            DetailField("Started", timestamp(time))
            if (status != "active") DetailField("Ended", timestamp(time + duration))
            DetailField("Duration", "$duration ms")
            DetailField("Sent by app", exactBytes(up))
            DetailField("Received by app", exactBytes(down))
            if (duration > 0 && bytes > 0) {
                DetailField("Average upload", rate(up, duration))
                DetailField("Average download", rate(down, duration))
            }
            if (info.has("limitKiB")) DetailField("Capture limit", captureLabel(info.optInt("limitKiB")))
            if (info.optBoolean("captureFailed")) DetailField("Capture", "Incomplete · Storage write failed")
        }
        if (info.has("websiteCheckMs") || info.has("openMs") || info.has("firstSentMs") || info.has("firstReceivedMs")) {
            Caption("Time since connection start")
            Panel {
                DetailField(if (info.optBoolean("appSilent")) "Wait for app ended" else "Website check ended",
                    info.duration("websiteCheckMs"))
                DetailField("Socket ready", info.duration("openMs"))
                DetailField("First data sent", info.duration("firstSentMs"))
                DetailField("First data received", info.duration("firstReceivedMs"))
            }
        }
    }
}

// Numeric parsing only. A detail view must never trigger a resolver request.
private fun addressDescription(ip: String): String {
    if (!InetAddresses.isNumericAddress(ip)) return ""
    val value = InetAddresses.parseNumericAddress(ip)
    val family = if (value is Inet6Address) "IPv6" else "IPv4"
    val raw = value.address
    val scope = when {
        value.isLoopbackAddress -> "Loopback"
        value.isAnyLocalAddress -> "Unspecified"
        value.isLinkLocalAddress -> "Link-local"
        value.isMulticastAddress -> "Multicast"
        value.isSiteLocalAddress -> "Private"
        value is Inet6Address && (raw[0].toInt() and 0xfe) == 0xfc -> "Unique local"
        raw.size == 4 && raw[0].toInt() == 100 && (raw[1].toInt() and 0xc0) == 0x40 -> "Shared address space"
        else -> ""
    }
    return joinFields(family, scope)
}

@Composable
private fun PackageDetails(entry: HistoryEntry) {
    val pm = LocalContext.current.packageManager
    val installed by produceState<InstalledRelease?>(null, entry.app) {
        value = withContext(Dispatchers.IO) { pm.installedRelease(entry.app) }
    }
    installed?.let {
        if (it.version != entry.appVersion || it.build != entry.appBuild) {
            DetailField("Installed now", joinFields(it.version, "Build ${it.build}"))
        }
    }
}

@Composable
internal fun TechnicalDetails(entry: HistoryEntry, info: Doc, daily: Boolean) = with(entry) {
    Disclosure("Technical details", app) {
        Panel {
            DetailField("Package", app.ifEmpty { "Unknown" })
            DetailField("Android UID", info.text("uid"))
            if (!daily) {
                DetailField("Version at start", joinFields(appVersion, appBuild?.let { "Build $it" }.orEmpty()))
                appUpdated?.let { DetailField("App updated", timestamp(it)) }
                screenOn?.let { DetailField("Screen at start", if (it) "On" else "Off or dozing") }
                info.stateDetails().forEach { (name, value) -> DetailField(name, value) }
            }
            if (app.isNotBlank()) PackageDetails(entry)
            DetailField("App activity", HistoryField.PHASE.value(entry, ZoneId.systemDefault()))
            if (!daily) {
                DetailField("Transport", protocol.uppercase())
                DetailField("Source IP", info.text("sourceIp"))
                if (sourcePort > 0) DetailField("Source port", sourcePort.toString())
                DetailField(if (dns) "Original DNS address" else "Destination IP", ip)
                if (destPort > 0) DetailField("Destination port", destPort.toString())
                DetailField("Address type", remember(ip) { addressDescription(ip) })
                if (dns && (ip == "10.111.0.2" || ip == "fd91:7573:1::2"))
                    DetailField("Resolver", "Luna Net")
                if (!hasPayload && (!captureRemoved || status == "blocked")) {
                    Caption(when {
                        stoppedByBudget -> "Luna stopped this open connection to enforce a data budget."
                        info.optBoolean("budgetQuerySent") -> "Luna sent the query, then stopped the lookup to enforce a data budget."
                        refusedAnswer -> "The DNS server received this request. Luna returned REFUSED to the app."
                        status == "blocked" -> "Blocked before forwarding."
                        status == "active" && bytes == 0L -> "No data yet."
                        else -> "No payload captured."
                    })
                }
            }
        }
        Disclosure("Event metadata", "JSON") {
            SelectionContainer {
                Text(remember(entry) { entry.metadata().toString(2) }, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal class DestinationSummary(entry: HistoryEntry, rows: Iterable<HistoryEntry>) {
    val usage = TrafficSummary()
    val apps = mutableMapOf<String, TrafficSummary>()
    val names = mutableMapOf<String, Int>()
    var oldest = Long.MAX_VALUE
    var lookups = 0
    init {
        for (row in rows) {
            if (row.dns) {
                if (if (entry.dns) row.domain == entry.domain else entry.ip in row.dnsAnswers) lookups++
                continue
            }
            if (if (entry.dns) row.domain != entry.domain else row.ip != entry.ip) continue
            usage.add(row)
            if (row.app.isNotBlank()) apps.getOrPut(row.app) { TrafficSummary() }.add(row)
            if (row.domain.isNotBlank()) names[row.domain] = (names[row.domain] ?: 0) + 1
            oldest = minOf(oldest, row.time)
        }
    }
}

@Composable
internal fun RelatedSummary(entry: HistoryEntry, history: ActivityRecords, related: (HistoryField, String) -> Unit) {
    val target = if (entry.dns) entry.domain else entry.ip
    if (target.isBlank()) return
    Section(if (entry.dns) "History for this name" else "History for this IP")
    val state by history.state.collectAsStateWithLifecycle()
    key(target, state.ready, state.removalRevision, state.sessionStart) {
        val summary by produceState<DestinationSummary?>(null, entry.id) {
            value = withContext(Dispatchers.Default) { history.links.summary(entry, history.state.value.events) }
        }
        val stats = summary
        if (stats == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val usage = stats.usage
            Panel {
                DetailField("Connection attempts", usage.count.toString())
                DetailField("Matching lookups", stats.lookups.toString())
                if (usage.count > 0) {
                    DetailField("First seen", timestamp(stats.oldest))
                    DetailField("Last seen", timestamp(usage.newest))
                    DetailField("Total data", trafficBytes(usage.up + usage.down))
                    DetailField("Blocked / failed", "${usage.blocked} / ${usage.failed}")
                }
            }
            if (stats.apps.isNotEmpty()) {
                Caption("Apps by data used · ${stats.apps.size} identified")
                Panel {
                    for ((pkg, totals) in stats.apps.entries.sortedByDescending { it.value.up + it.value.down }.take(5)) {
                        Line(appDisplayName(pkg), joinFields(trafficBytes(totals.up + totals.down), requestCount(totals.count)),
                            onClick = { related(HistoryField.APP, pkg) }, leading = { AppIcon(pkg) })
                    }
                }
            }
            if (!entry.dns && stats.names.isNotEmpty()) {
                Caption("Names for this address · ${stats.names.size} distinct")
                Panel {
                    for ((name, count) in stats.names.entries.sortedByDescending { it.value }.take(5)) {
                        Line(name, requestCount(count), onClick = { related(HistoryField.DOMAIN, name) })
                    }
                }
            }
        }
    }
}
