package com.lunanet.app

import android.app.KeyguardManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class SettingsPage(val title: String, val icon: ImageVector) {
    TRUST("Trusted networks", Icons.Outlined.Wifi),
    PROFILES("Profiles and automation", Icons.Outlined.Schedule),
    AUTOMATIONS("Automations", Icons.Outlined.Bolt),
    AUTOMATION_HISTORY("Automation history", Icons.Outlined.History),
    GLOBAL("Global protections", Icons.Outlined.Lock),
    PROTECTION("Stay protected", Icons.Outlined.Security),
    HISTORY("Activity settings", Icons.Outlined.History),
    PERMISSIONS("Permissions and app lock", Icons.Outlined.Lock),
    APPEARANCE("Appearance", Icons.Outlined.Palette),
    SNAPSHOTS("Configuration history", Icons.Outlined.Restore),
    TRANSFER("Export and import", Icons.AutoMirrored.Outlined.CompareArrows),
    ABOUT("About", Icons.Outlined.Info),
}

private class Setting(val page: SettingsPage, val label: String, aliases: String) {
    val index = searchable("settings ${page.title} $label $aliases")
}

internal fun searchable(text: String) = text.lowercase().filter { it.isLetterOrDigit() || it == ' ' }

private fun availableSettings(
    secure: Boolean, customTheme: Boolean, historyReady: Boolean, canClear: Boolean, hasCaptures: Boolean,
    cellular: Boolean,
) = buildList {
    fun add(page: SettingsPage, label: String, aliases: String = "") = add(Setting(page, label, aliases))
    add(SettingsPage.PROFILES, "Switch automatically", "schedule triggers change profile wifi")
    add(SettingsPage.TRUST, "Trusted networks", "save current network home wifi bssid access point ssid gateway local subnet")
    add(SettingsPage.AUTOMATIONS, "Automations", "profile trigger delay rules vpn app foreground conditions priority pause resume")
    add(SettingsPage.AUTOMATION_HISTORY, "Automation history", "automation log decisions profile")
    add(SettingsPage.GLOBAL, "Global protections", "firewall restrictions rules all profiles block traffic")
    add(SettingsPage.PROFILES, "Edit profiles", "rename delete conditions manage switch")
    add(SettingsPage.PROFILES, "New profile", "copy blank add create")
    add(SettingsPage.PROTECTION, "Always-on VPN", "android reconnect")
    add(SettingsPage.PROTECTION, "Block connections without VPN", "kill switch killswitch android lockdown")
    if (historyReady) {
        add(SettingsPage.HISTORY, "Save new activity", "logging persistence recording history")
        add(SettingsPage.HISTORY, "How much to capture", "packet bytes limit")
        add(SettingsPage.HISTORY, "Automatic cleanup", "history retention auto delete")
        for (limit in RetentionLimit.entries) add(SettingsPage.HISTORY, limit.title, "cleanup retention limit")
    }
    if (canClear) add(SettingsPage.HISTORY, "Clear history", "delete activity")
    if (hasCaptures) add(SettingsPage.HISTORY, "Clear captured data", "delete packets")
    if (secure) {
        add(SettingsPage.PERMISSIONS, "Require screen lock", "unlock authentication")
        add(SettingsPage.PERMISSIONS, "App lock timeout", "delay")
    }
    add(SettingsPage.PERMISSIONS, "Block screenshots", "screen recordings recent apps")
    add(SettingsPage.PERMISSIONS, "Wi-Fi name access", "location ssid background allow all the time trusted networks")
    if (cellular) {
        add(SettingsPage.PERMISSIONS, "Cell details", "cellular analyzer precise location serving neighbors bands")
        add(SettingsPage.PERMISSIONS, "SIM details", "cellular analyzer phone dual sim esim carrier")
    }
    add(SettingsPage.PERMISSIONS, "App state access", "usage foreground background")
    if (Build.VERSION.SDK_INT >= 37) add(SettingsPage.PERMISSIONS, "Local network access", "nearby devices lan")
    add(SettingsPage.APPEARANCE, "Theme", "dark light mode")
    add(SettingsPage.APPEARANCE, if (customTheme) "Colors" else "Accent color", "accent colors colours custom")
    add(SettingsPage.APPEARANCE, "Interface size", "font text scale zoom")
    add(SettingsPage.SNAPSHOTS, "Save snapshot", "local version encrypted compare changes rollback restore undo profiles rules")
    add(SettingsPage.SNAPSHOTS, "Automatic snapshots", "retention cleanup delete limit")
    add(SettingsPage.TRANSFER, "Export settings", "backup encrypted")
    add(SettingsPage.TRANSFER, "Import settings", "restore backup")
    add(SettingsPage.ABOUT, "Open source licenses", "version build licence")
}

private val LocalSettingTarget = compositionLocalOf<String?> { null }

// Only a result chosen by the user moves the page. Back keeps the search
// and its scroll position, even after the user changes the setting.
@Composable
internal fun Modifier.revealSetting(label: String): Modifier {
    val target = LocalSettingTarget.current ?: return this
    if (target != label && !(target == "Local network access" && label == "Allow local network access")) return this
    val request = remember { BringIntoViewRequester() }
    LaunchedEffect(request) { request.bringIntoView() }
    return bringIntoViewRequester(request)
        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f), MaterialTheme.shapes.small)
        .padding(horizontal = 6.dp)
}

@Composable
internal fun SettingsDestination(target: String?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSettingTarget provides target, content = content)
}

@Composable
internal fun SettingsSearchField(query: String, change: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    OutlinedTextField(query, change, Modifier.fillMaxWidth().focusRequester(focus)
        .semantics { contentDescription = "Search features and settings" },
        placeholder = { Text("Search Luna Net", maxLines = 1) }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        trailingIcon = if (query.isEmpty()) null else ({
            CompactAction("Clear search", Icons.Outlined.Clear) { change("") }
        }))
    LaunchedEffect(Unit) { focus.requestFocus() }
}

private data class SearchResult(
    val title: String, val location: String, val icon: ImageVector,
    val page: SettingsPage? = null, val feature: FeatureLink? = null,
)

private fun Setting.result(): SearchResult {
    val path = when (page) {
        SettingsPage.AUTOMATIONS -> SettingsPage.PROFILES.title
        SettingsPage.AUTOMATION_HISTORY -> SettingsPage.AUTOMATIONS.title
        SettingsPage.GLOBAL -> "Rules · Firewall"
        else -> if (page.title == label) "Settings" else page.title
    }
    return SearchResult(label, path, page.icon, page = page)
}

@Composable
internal fun SettingsResults(
    query: String, featureLinks: List<FeatureLink>, history: HistoryState, customTheme: Boolean, open: (SettingsPage, String) -> Unit,
    launch: (FeatureLink) -> Unit, notification: @Composable () -> Unit, tile: (@Composable () -> Unit)?,
) {
    val words = remember(query) { searchable(query).split(' ').filter(String::isNotEmpty) }
    fun matches(index: String) = words.all { it in index }
    val secure = LocalContext.current.getSystemService(KeyguardManager::class.java).isDeviceSecure
    val cellular = LocalContext.current.supportsCellular()
    val canClear = history.unsupportedVersion || history.completedCount > 0 || history.daily.isNotEmpty()
    val captures = history.completedCaptureBytes > 0
    val results = remember(words, featureLinks, secure, customTheme, history.ready, canClear, captures, cellular) {
        val features = featureLinks.filter { matches(it.index) }.map {
            SearchResult(it.label, it.tab.label, it.tab.icon, feature = it)
        }
        val settings = if (words.isEmpty()) {
            SettingsPage.entries.map { SearchResult(it.title, "Settings", it.icon, page = it) }
        } else availableSettings(secure, customTheme, history.ready, canClear, captures, cellular)
            .filter { matches(it.index) }.map { it.result() }
        val phrase = words.joinToString(" ")
        if (words.isEmpty()) features + settings
        else (features + settings).sortedBy {
            val name = searchable(it.title)
            when {
                name == phrase -> 0
                matches(name) -> 1
                else -> 2
            }
        }
    }
    fun select(result: SearchResult) {
        if (result.feature != null) launch(result.feature)
        else open(requireNotNull(result.page), result.title)
    }
    val showNotification = matches("connection notification status android settings")
    val showTile = tile != null && matches("quick settings tile start stop shortcut")
    key(query) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            ScrollList(Modifier.widthIn(max = pageWidth()).fillMaxSize(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 24.dp)) {
                if (results.isEmpty() && !showNotification && !showTile) item { Caption("No matching features or settings") }
                if (words.isEmpty()) {
                    for ((section, links) in results.groupBy { it.location }) {
                        item { Section(section) }
                        items(links) { result -> Line(result.title, onClick = { select(result) }) }
                    }
                } else items(results) { result ->
                    Line(result.title, result.location, result.icon, { select(result) })
                }
                if (showNotification) item { notification() }
                if (showTile) item { tile?.invoke() }
            }
        }
    }
}
