package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun FirewallBadge(app: NetApplication, open: () -> Unit) {
    val queue by app.firewall.queue.collectAsStateWithLifecycle()
    val count = queue.requests.size
    if (count == 0) return
    BadgedBox(badge = { Badge { Text(count.toString()) } }) {
        CompactAction("Firewall requests ($count)", Icons.Outlined.Shield, active = true, onClick = open)
    }
}

@Composable
internal fun FirewallInbox(app: NetApplication, cfg: Doc, profile: Doc, request: String, close: () -> Unit) {
    val queue by app.firewall.queue.collectAsStateWithLifecycle()
    val pending = remember(queue, profile.id) { queue.requests.filter { it.text("profile") == profile.id }
        .sortedBy { it.optLong("expires") } }
    var selected by remember { mutableStateOf(request) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) { delay(500); value = System.currentTimeMillis() }
    }
    SheetFrame("Firewall requests", close) {
        SheetList {
            if (pending.isEmpty()) item { Caption("No requests waiting") }
            items(pending, key = { it.id }) { row ->
                val pkg = row.text("app")
                Line(firewallAppName(pkg), row.firewallTarget(), leading = { AppIcon(pkg) },
                    description = joinFields(row.firewallService(), row.firewallRoute(cfg), "${row.firewallCountdown(now)} s"),
                    onClick = { selected = row.id })
            }
        }
    }
    if (selected.isEmpty()) return
    val current = pending.firstOrNull { it.id == selected }
    val original = remember(selected, profile.id) { current }
    val row = current ?: original
    val dismiss = { selected = "" }
    if (row == null) {
        Sheet("Firewall request", dismiss) {
            Caption("This request is no longer waiting.")
            MainButton("Done", onClick = if (pending.isEmpty()) close else dismiss)
        }
    } else key(row.id) {
        val latest by rememberUpdatedState(pending)
        FirewallAnswer(app, cfg, profile, row, now, current != null, dismiss) {
            if (latest.none { it.id != row.id }) close() else dismiss()
        }
    }
}

private val lifetimes = mapOf("300" to "5 minutes", "900" to "15 minutes", "3600" to "1 hour",
    "86400" to "24 hours", "-1" to "Always")

@Composable
private fun FirewallAnswer(app: NetApplication, cfg: Doc, profile: Doc, row: Doc, now: Long, waiting: Boolean,
    close: () -> Unit, done: () -> Unit) {
    val pkg = row.text("app")
    var action by remember { mutableStateOf("") }
    var lifetime by remember { mutableStateOf("-1") }
    var draft by remember { mutableStateOf(row.requestScope()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val editor = rememberCoroutineScope()
    val seconds = row.firewallCountdown(now)
    val expiry = if (profile.interactive.text("expiry") == "allow") "Allows" else "Blocks"
    val enabled = seconds > 0 && !busy
    if (!busy && (!waiting || seconds == 0)) {
        Sheet("Firewall request", close) {
            Caption(error.ifBlank { "This request is no longer waiting." })
            MainButton("Done", onClick = done)
        }
        return
    }
    fun respond(choice: String, duration: Int = 0, scope: Doc? = null) {
        if (busy) return
        busy = true
        error = ""
        app.firewall.respond(profile, row.id, choice, duration, scope, done = {
            if (editor.isActive) done()
        }, error = { message ->
            if (editor.isActive) { busy = false; error = message }
        })
    }
    Sheet("Firewall request", close, titleAction = {
        HelpButton("About this request") {
            Text("One answer covers waiting retries of this request. A one-time DNS approval can also cover one matching connection from the same app within 15 seconds.")
            Text("Luna uses the route chosen by your rules. Other firewall blocks still apply.")
        }
    }) {
        Panel {
            Line(firewallAppName(pkg), pkg.takeUnless { it == "?" }.orEmpty(), leading = { AppIcon(pkg) })
            Text(row.firewallTarget(), style = MaterialTheme.typography.titleMedium)
            DetailField("Request", row.firewallService())
            DetailField("Route", row.firewallRoute(cfg))
            DetailField("Network", joinFields(activityNetworkLabel(row.text("network")), row.text("ssid")))
            DetailField("Operator", joinFields(row.text("operator").known(), row.text("asn").known().let { if (it.isEmpty()) "" else "AS$it" }))
            if (row.optInt("count") > 1) DetailField("Waiting together", row.text("count"))
        }
        Text("$expiry in $seconds s", style = MaterialTheme.typography.titleSmall)
        if (error.isNotEmpty() && action.isEmpty()) RuleWarning(error)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({ respond("block") }, Modifier.weight(1f), enabled) { Text("Block once") }
            Button({ respond("allow") }, Modifier.weight(1f), enabled) { Text("Allow once") }
        }
        Panel {
            Line("Always allow", icon = Icons.Outlined.CheckCircle, onClick = { action = "allow" })
            Line("Always block", icon = Icons.Outlined.Block, onClick = { action = "block" })
            Line("Temporary decision", "5 minutes to 24 hours", Icons.Outlined.Timer, {
                lifetime = "900"
                action = "allow"
            })
        }
    }
    if (action.isEmpty()) return
    val dismiss = { action = ""; lifetime = "-1" }
    val titles = mapOf("allow" to "Allow", "block" to "Block")
    Sheet("Review decision", dismiss, titleAction = { Text("$seconds s") }) {
        Panel {
            Pick("Action", action, titles) { action = it }
            Pick("Remember for", lifetime, lifetimes) { lifetime = it }
        }
        val company = rememberDomainCatalog()?.lookup(row.text("domain"))?.company.orEmpty()
        Section("Apply to")
        Panel {
            for (key in firewallKeys) {
                val value = row.text(key).known()
                if (key != "app" && (value.isEmpty() || key == "port" && value == "0")) continue
                val label = when (key) {
                    "app" -> firewallAppName(pkg)
                    "domain" -> "Exact website"
                    "ip" -> "IP address"
                    "company" -> "All domains from this company"
                    "operator" -> "Network operator"
                    "asn" -> "Network number"
                    "network" -> "Network type"
                    "ssid" -> "This Wi-Fi network"
                    "protocol" -> "Protocol"
                    "port" -> "Port"
                    else -> continue
                }
                val detail = when (key) {
                    "company" -> company.ifBlank { value }
                    "network" -> activityNetworkLabel(value)
                    "asn" -> "AS$value"
                    "protocol" -> value.uppercase()
                    else -> value
                }
                Toggle(label, detail, draft.has(key)) { checked ->
                    draft = draft.change(key to if (checked) row.opt(key) else null)
                    if (key == "app" && checked) draft = draft.change("appGroup" to null)
                }
            }
            val trusted = remember(row, cfg) { row.requestTrustedNetworks(cfg) }
            if (trusted.isNotEmpty()) Pick("Trusted network", draft.text("trustedNetwork"),
                mapOf("" to "None") + trusted) { id ->
                draft = draft.withTrustedCondition(id, row.requestOnTrusted(id) == false)
            }
            val groups = SharedGroup.entries.filter { profile.rows(it.collection).isNotEmpty() }
            if (groups.isNotEmpty()) Disclosure("Groups and schedules", joinFields(
                draft.groupLabel(SharedGroup.APPS, profile), draft.sharedConditions(profile))) {
                for (kind in groups) {
                    val options = remember(profile, row, kind) { row.requestGroups(profile, kind) }
                    if (options.isEmpty()) continue
                    Pick(kind.title, draft.text(kind.field), mapOf("" to "None") + options) { id ->
                        draft = draft.change(kind.field to id.ifEmpty { null })
                        if (id.isNotEmpty() && kind == SharedGroup.APPS) draft = draft.change("app" to null)
                        if (kind == SharedGroup.NETWORKS) {
                            val group = profile.sharedGroup(kind, id)
                            draft = draft.change("exceptNetworkGroup" to true.takeIf {
                                group != null && row.requestOnGroup(group) == false
                            })
                        }
                    }
                }
            }
        }
        if (row.text("otherName").isNotEmpty()) Caption("The two names differ. Future requests need approval for both.")
        if (draft.text("app") == "?") RuleWarning("This covers every app Android can’t identify.")
        if (lifetime != "-1") Caption("Ends early if Luna stops or the profile or network changes.")
        val title = titles.getValue(action)
        if (draft.hasFirewallTarget()) DecisionPreview(cfg, profile, draft, title, lifetimes.getValue(lifetime),
            if (draft.has("company")) company else "")
        else RuleWarning("Choose an app, destination or network.")
        if (error.isNotEmpty()) RuleWarning(error)
        MainButton(if (busy) "Applying…" else "$title and remember", enabled && draft.hasFirewallTarget()) {
            respond(action, lifetime.toInt(), draft)
        }
    }
}

private fun String.known() = takeUnless { it == "?" }.orEmpty()

@Composable
internal fun DecisionPreview(cfg: Doc, profile: Doc, draft: Doc, title: String, duration: String, company: String) {
    Panel {
        Line(joinFields(title, duration), draft.firewallApps(profile), leading = {
            if (draft.text("appGroup").isNotEmpty()) Icon(Icons.Outlined.Apps, null) else AppIcon(draft.text("app"))
        })
        DetailField("Destination", draft.firewallDestination(profile, company.ifEmpty { draft.text("company") }))
        DetailField("Conditions", draft.firewallConditions(profile, cfg).ifEmpty { "All networks and ports" })
    }
}
