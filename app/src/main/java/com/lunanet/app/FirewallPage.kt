package com.lunanet.app

import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray

internal val firewallModes = mapOf("off" to "Off", "ask" to "Ask first", "block" to "Block unless approved")
private val expiries = mapOf("block" to "Block", "allow" to "Allow once")
private val timeouts = listOf(5, 15, 30, 60, 120).associate { it.toString() to "$it seconds" } + ("" to "Custom")

@Composable
internal fun firewallAppName(pkg: String) = when (pkg) {
    "" -> "All apps"
    "?" -> "Unknown apps"
    else -> appDisplayName(pkg)
}

@Composable
internal fun Doc.firewallApps(profile: Doc) =
    if (text("appGroup").isNotEmpty()) groupLabel(SharedGroup.APPS, profile) else firewallAppName(text("app"))

@Composable
internal fun FirewallPage(app: NetApplication, cfg: Doc, profile: Doc) {
    val firewall = remember(profile) { profile.interactive }
    val queue by app.firewall.queue.collectAsStateWithLifecycle()
    val apps = remember(profile) { profile.watchedApps() }
    val mode = firewall.text("mode", "off")
    val detail = if (mode == "off") "Rules and filter lists still apply" else when (apps.size) {
        0 -> "All apps"
        1 -> firewallAppName(apps.first())
        else -> "${apps.size} apps"
    }
    val watches = firewall.rows("watches")
    var page by rememberMenuState("", profile.id)
    var groups by rememberMenuState<SharedGroup?>(null, profile.id)
    val close = { page = "" }
    Page {
        PageColumns(first = {
            Panel { GlobalProtectionLink(app, cfg, profile) }
            Section("Unfamiliar traffic")
            Panel {
                Line("Default for ${profile.name}", joinFields(firewallModes[mode].orEmpty(), detail),
                    Icons.Outlined.Shield, { page = "settings" })
                Line("App overrides", if (watches.isEmpty()) "Ask or block for specific apps" else
                    if (watches.size == 1) firewallAppName(watches.first().text("app")) else "${watches.size} apps",
                    Icons.Outlined.Apps, { page = "apps" })
                if (firewall.asksForTraffic) {
                    Line("Firewall requests", if (queue.requests.isEmpty()) "None waiting" else
                        "${queue.requests.size} pending", Icons.Outlined.NotificationsActive, { page = "inbox" })
                    FirewallNotificationSettings()
                }
            }
        }, second = {
            Section("Approvals and blocks")
            Panel {
                val saved = remember(firewall) {
                    val grants = firewall.rows("grants")
                    val blocks = grants.count { it.text("action") == "block" }
                    if (grants.isEmpty()) "Allow or block a destination" else
                        "${grants.size - blocks} allowed · $blocks blocked"
                }
                Line("Saved decisions", saved, Icons.AutoMirrored.Outlined.FactCheck, { page = "decisions" })
                if (queue.temporary.isNotEmpty()) Line("Temporary decisions", "${queue.temporary.size} active",
                    Icons.Outlined.Timer, { page = "temporary" })
                Line("Learn an allowlist", learningSummary(profile), Icons.Outlined.School, { page = "learn" })
            }
            Section("Groups and schedules")
            Panel {
                for (kind in SharedGroup.entries) {
                    val icon = when (kind) {
                        SharedGroup.APPS -> Icons.Outlined.Widgets
                        SharedGroup.DESTINATIONS -> Icons.Outlined.Language
                        SharedGroup.SERVICES -> Icons.Outlined.Router
                        SharedGroup.NETWORKS -> Icons.Outlined.Wifi
                        SharedGroup.SCHEDULE -> Icons.Outlined.Schedule
                    }
                    val items = profile.rows(kind.collection)
                    Line(kind.plural, if (items.isEmpty()) kind.hint else items.joinToString(limit = 3) { it.name },
                        icon, { groups = kind })
                }
            }
        })
    }
    when (page) {
        "settings" -> FirewallSettings(app, cfg, profile, close)
        "apps" -> AppOverrides(app, cfg, profile, close)
        "inbox" -> FirewallInbox(app, cfg, profile, "", close)
        "learn" -> FirewallLearning(app, profile, close)
        "decisions" -> SavedDecisions(app, cfg, profile, close)
        "temporary" -> TemporaryDecisions(app, cfg, profile, queue.temporary, close)
    }
    groups?.let { SharedGroupList(app, profile, it, { groups = null }) }
}

@Composable
internal fun FirewallNotificationSettings() {
    val context = LocalContext.current
    val manager = context.getSystemService(NotificationManager::class.java)
    var disabled by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        disabled = !context.notificationsAllowed() ||
            manager.getNotificationChannel(FIREWALL_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        onPauseOrDispose {}
    }
    if (disabled) Line("Request notifications are off", "Open Android settings", Icons.Outlined.NotificationsOff, {
        val intent = if (context.notificationsAllowed() && manager.getNotificationChannel(FIREWALL_CHANNEL) != null)
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, FIREWALL_CHANNEL)
        else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        runCatching { context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }
    })
}

@Composable
internal fun FirewallSave(app: NetApplication, cfg: Doc, profile: Doc, close: () -> Unit,
    enabled: Boolean = true, label: String = "Save", change: (Doc) -> Doc) {
    PolicySubmit(app, profile, close, enabled, label, cfg) { it.editFirewall(profile, change) }
}

@Composable
private fun FirewallSettings(app: NetApplication, cfg: Doc, profile: Doc, close: () -> Unit) {
    val initial = remember { profile.interactive }
    var mode by remember { mutableStateOf(initial.text("mode", "off")) }
    var apps by remember { mutableStateOf(initial.values("apps")) }
    var appGroup by remember { mutableStateOf(initial.text("appGroup")) }
    var picker by remember { mutableStateOf(false) }
    var timeout by remember { mutableStateOf(initial.text("timeout", "30")) }
    var custom by remember { mutableStateOf(timeout !in timeouts) }
    var expiry by remember { mutableStateOf(initial.text("expiry", "block")) }
    Sheet("Unfamiliar traffic", close, titleAction = {
        HelpButton("How approvals work") {
            Text("Luna checks your rules and filter lists first. An approval keeps the selected route. It can’t undo a block.")
            Text("Requests without a saved or temporary decision follow the app override, then this default. A saved block wins over an approval.")
            Text("Apps may give up before you answer. If that happens, try again after saving a decision.")
        }
    }) {
        Panel {
            Pick("Default action", mode, firewallModes) { mode = it }
            if (mode != "off") {
                Line("Applies to", when (apps.size) {
                    0 -> if (appGroup.isEmpty()) "All apps" else "Group only"
                    1 -> firewallAppName(apps.first())
                    else -> "${apps.size} apps"
                }, Icons.Outlined.Apps, { picker = true })
                SharedGroupPicker(app, profile, SharedGroup.APPS, appGroup) { appGroup = it }
                if (apps.isNotEmpty() && appGroup.isNotEmpty()) Caption("Includes the group and the apps above.")
                Caption("App overrides take priority.")
            }
        }
        if (mode == "block") RuleWarning("Selected apps need approval for each destination, including DNS lookups.")
        val asks = mode == "ask" || initial.rows("watches").any { it.text("mode") == "ask" }
        key(asks) {
            Disclosure("When Luna asks", initiallyOpen = asks) {
                Pick("Wait for an answer", if (custom) "" else timeout, timeouts) {
                    custom = it.isEmpty()
                    if (!custom) timeout = it
                }
                if (custom) Field("Seconds (5–120)", timeout) { timeout = it.filter(Char::isDigit).take(3) }
                Pick("If you don’t answer", expiry, expiries) { expiry = it }
                if (expiry == "allow") RuleWarning("Unanswered requests will go through, even when notifications are off.")
                FirewallNotificationSettings()
            }
        }
        val seconds = timeout.toIntOrNull()
        val chosen = mode
        val packages = JSONArray(apps)
        val onTimeout = expiry
        val group = appGroup.ifEmpty { null }
        FirewallSave(app, cfg, profile, close, seconds != null && seconds in 5..120 &&
            (group == null || profile.appGroup(group) != null)) {
            it.change("mode" to chosen, "apps" to packages, "appGroup" to group, "timeout" to seconds, "expiry" to onTimeout)
        }
    }
    if (picker) RuleAppPicker(app, apps, { picker = false }) { apps = it; picker = false }
}

@Composable
private fun AppOverrides(app: NetApplication, cfg: Doc, profile: Doc, close: () -> Unit) {
    val watches = remember(profile) { profile.interactive.rows("watches") }
    var selected by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    SheetFrame("App overrides", close) {
        SheetList {
            item { MainButton("Choose an app", icon = Icons.Outlined.Add) { picking = true } }
            items(watches, key = { it.text("app") }) { watch ->
                val pkg = watch.text("app")
                Line(firewallAppName(pkg), firewallModes[watch.text("mode")].orEmpty(), leading = { AppIcon(pkg) },
                    onClick = { selected = pkg })
            }
        }
    }
    if (picking) AppPicker(app, { picking = false }) { selected = it; picking = false }
    if (selected.isNotEmpty()) AppAccessEditor(app, cfg, profile, selected) { selected = "" }
}

@Composable
internal fun AppAccessEditor(app: NetApplication, cfg: Doc, profile: Doc, pkg: String, dismiss: () -> Unit) {
    val original = remember(profile, pkg) { profile.interactive.watchMode(pkg) }
    var mode by remember(pkg) { mutableStateOf(original) }
    Sheet("App access", dismiss) {
        Panel {
            Line(firewallAppName(pkg), pkg, leading = { AppIcon(pkg) })
            Pick("Unfamiliar traffic", mode, mapOf("" to "Use profile default") + firewallModes) { mode = it }
            if (mode == "off") Caption("This app skips approvals and saved decisions. Regular rules still apply.")
            if (mode == "ask") FirewallNotificationSettings()
            if (mode == "block") Caption("Only approved destinations can connect.")
        }
        val chosen = mode
        FirewallSave(app, cfg, profile, dismiss, chosen != original) { it.withWatch(pkg, chosen) }
    }
}
