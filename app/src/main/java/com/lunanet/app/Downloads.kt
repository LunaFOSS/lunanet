package com.lunanet.app

import androidx.compose.material3.*
import androidx.compose.runtime.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

internal fun Doc.downloadRoutes(p: Doc) = buildMap {
    put("", "Choose a connection")
    if (!p.optBoolean("noDirect")) put("direct", "Regular internet · no VPN")
    for (c in connections) if (c.id in p.activeIds) put(c.id, c.name)
}

private fun download(id: String, url: String): String =
    Native.request("fetch", doc("id" to id, "url" to url)).getString("text")

private fun InvalidSettings.explain() = when (message) {
    "Connection unavailable" -> "Check that the selected connection is available in this profile."
    "Invalid filter list" -> "Use a text file of website names or IP addresses."
    "Public HTTPS address required" -> "Use a public web address starting with https://."
    else -> "Couldn’t download. Check the connection and use a direct link to the text file."
}

@Composable
private fun DownloadAdvice(cfg: Doc, p: Doc, url: String, id: String, routes: Map<String, String>, running: Boolean) {
    if (!running) Caption("Start Luna Net first.")
    if (url.isNotEmpty() && !url.startsWith("https://")) RuleWarning("The address must start with https://.")
    val server = cfg.connection(id)
    if (running && p.onDemandMinutes(id) > 0)
        Caption("Downloads and automatic updates start this VPN if needed.")
    when {
        id !in routes -> RuleWarning("Connection unavailable. Enable it or choose another.")
        id == "direct" -> RuleWarning("Uses network DNS and exposes your regular IP to the site.")
        server?.isVpn == true && server.values("dns").isNotEmpty() ->
            Caption("Uses VPN DNS. App rules don’t apply.")
        server?.isTail == true && server.text("exit").isEmpty() ->
            RuleWarning("Select a Tailscale exit node to contact public sites.")
        server?.isTail == true && p.text("resolver").isNotBlank() && p.text("dns", "route") in listOf("route", id) ->
            Caption("Uses custom DNS through the exit node.")
        server != null -> Caption("No DNS server. Use an IP address or another connection.")
    }
}

@Composable
internal fun DownloadOptions(cfg: Doc, p: Doc, running: Boolean, draft: Doc, update: (Doc) -> Unit) {
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(draft)
    val routes = cfg.downloadRoutes(p)
    val url = draft.text("url")
    val id = draft.text("via")
    var error by remember(url, id) { mutableStateOf("") }
    var pending by remember { mutableStateOf(false) }
    Field("Link to list (https://…)", url) {
        if (!pending) update(draft.change("url" to it.trim(), "auto" to false, "updated" to 0L))
    }
    if (url.isBlank()) return
    Caption("Downloading replaces this list. Use a text file up to 4 MB.")
    RoutePick(cfg, "Download through", id, routes, profile = p) {
        if (!pending) update(draft.change("via" to it, "auto" to false, "updated" to 0L))
    }
    DownloadAdvice(cfg, p, url, id, routes, running)
    MainButton(if (pending) "Downloading…" else "Download list",
        enabled = running && !pending && id.isNotBlank() && id in routes && url.startsWith("https://")) {
        pending = true
        error = ""
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) { download(id, url) }
                if (current.text("text") == draft.text("text")) {
                    update(current.change("text" to text, "updated" to System.currentTimeMillis()))
                } else error = "The list changed while downloading. Download again to replace your edits."
            } catch (e: InvalidSettings) { error = e.explain() }
            finally { pending = false }
        }
    }
    if (error.isNotEmpty()) RuleWarning(error)
    if (draft.optLong("updated") > 0) {
        Caption("Updated " + Instant.ofEpochMilli(draft.optLong("updated")).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMM d, HH:mm")))
        Toggle("Update daily", "While this list and profile are active",
            draft.optBoolean("auto")) { update(draft.change("auto" to it)) }
    }
}

internal fun Doc.updatesAutomatically() =
    optBoolean("enabled") && optBoolean("auto") && text("url").startsWith("https://")

internal class ListUpdates(private val app: NetApplication) {
    private val attempted = mutableMapOf<Pair<String, String>, Long>()
    private var job: Job? = null
    fun check(p: Doc) {
        if (job?.isActive == true) return
        val now = System.currentTimeMillis()
        val item = p.rows("lists").firstOrNull { list ->
            list.updatesAutomatically() &&
                now - list.optLong("updated") >= 86_400_000 && now - (attempted[p.id to list.id] ?: 0) >= 3_600_000
        } ?: return
        attempted[p.id to item.id] = now
        job = app.worker.launch {
            try {
                val text = withContext(Dispatchers.IO) { download(item.text("via"), item.text("url")) }
                app.save { current ->
                    val active = app.currentProfile(current, app.environment.value)
                    if (active.id != p.id || active.rows("lists").none { it === item }) current
                    else current.withProfile(active.replace("lists", item.change("text" to text, "updated" to now)))
                }
            } catch (_: InvalidSettings) {
                app.error.value = "List update failed"
            }
        }
    }
    fun close() { job?.cancel() }
}
